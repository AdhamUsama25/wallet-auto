package app.walletauto

import android.content.Context
import app.walletauto.data.AccountMapping
import app.walletauto.data.CacheKind
import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.CardStatus
import app.walletauto.data.FeeType
import app.walletauto.data.OutboxItem
import app.walletauto.data.OutboxKind
import app.walletauto.data.ReviewCard
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.math.BigDecimal
import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import kotlin.math.absoluteValue
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * The user's answer to a card. Nothing reaches Wallet without [accept].
 * Accepting is not cancelled when its screen closes, or a card could be queued without [SyncWorker] being started.
 */
class Acceptance @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: WalletDao,
    private val enricher: CardEnricher,
    // Lazy, so that injecting this on the main thread does not load the templates there.
    private val parser: Lazy<SmsParser>,
) {
    /**
     * Puts a fixed copy of the card and its fee in the queue. Returns false, and changes nothing, if the card is
     * incomplete, deleted or already answered, so a second tap makes no second copy.
     */
    suspend fun accept(cardId: Long): Boolean = withContext(NonCancellable) {
        var accepted = false
        dao.inTransaction { accepted = queue(cardId) }
        if (accepted) SyncWorker.start(context) // only now, because the worker cannot see the card before the commit
        accepted
    }

    /**
     * [CardEnricher.edit], then [accept], in one transaction. Returns whether the edit was saved. A card that is still
     * incomplete after it stays in the review list with the edit.
     */
    suspend fun saveAndAccept(cardId: Long, fee: FeeDraft?, edit: (ReviewCard) -> ReviewCard): Boolean =
        withContext(NonCancellable) {
            var saved = false
            var accepted = false
            dao.inTransaction {
                saved = enricher.edit(cardId, fee, edit)
                accepted = saved && queue(cardId)
            }
            if (accepted) SyncWorker.start(context)
            saved
        }

    /** Deletes a card that is still waiting for an answer, and keeps only its hashes. */
    suspend fun reject(cardId: Long, now: Long = System.currentTimeMillis()) = dao.inTransaction {
        if (pending(cardId) != null) dao.deleteCard(cardId, now)
    }

    private suspend fun pending(cardId: Long) = dao.card(cardId)?.takeIf { it.status == CardStatus.PENDING }

    private suspend fun queue(cardId: Long): Boolean {
        val card = pending(cardId) ?: return false
        val fee = dao.fee(cardId)
        val items = dao.walletItemsNow()
        if (missing(card, fee, currencyOf(items, card.accountId)).isNotEmpty()) return false

        val message = dao.message(card.smsId)
        val parsed = message?.let { parser.get().parse(it.sender, it.body) } as? ParsedSms
        val feeType = dao.feeTypesNow().find { it.id == fee?.feeTypeId }
        for ((kind, payload) in recordsOf(card, fee, feeType, items, parsed)) {
            dao.insert(OutboxItem(cardId = cardId, kind = kind, payload = payload.toString()))
        }
        dao.update(card.copy(status = CardStatus.QUEUED))

        val digits = card.last4
        // The number may have been linked since the user chose this, and that link wins.
        if (card.linkNumber && digits != null && dao.linksOf(digits).isEmpty()) {
            enricher.changeAndRecalculate {
                insert(
                    AccountMapping(
                        sender = message?.sender.orEmpty(), kind = kindOf(card.type), digits = digits,
                        accountId = card.accountId!!,
                    ),
                )
            }
        }
        return true
    }
}

/** Null for no account, or if Wallet's lists do not say. */
internal fun currencyOf(items: List<WalletCacheItem>?, accountId: String?): String? =
    items?.find { it.kind == CacheKind.ACCOUNT && it.id == accountId }?.currency

/**
 * CARD-2 and MAP-6: what stops [card] from being accepted. An amount in another currency than the account's is still
 * missing. An amount without a currency was typed by hand, so it counts as the account's.
 * [WalletDao.cards] has the same rule in SQL.
 */
internal fun missing(card: ReviewCard, fee: CardFee?, accountCurrency: String?): Set<CardField> = buildSet {
    if ((card.amountMinor ?: 0L) == 0L || differ(card.currency, accountCurrency)) add(CardField.AMOUNT)
    if (fee?.enabled == true && (fee.amountMinor ?: 0) <= 0) add(CardField.FEE)
    if (card.accountId == null) add(CardField.ACCOUNT)
}

/** Whether both are known and not the same. */
internal fun differ(one: String?, other: String?) = one != null && other != null && one != other

/** Wallet would refuse a category it no longer has, so that counts as none. */
internal fun hasCategory(card: ReviewCard, items: List<WalletCacheItem>): Boolean =
    card.categoryId != null && gone(items, CacheKind.CATEGORY, setOf(card.categoryId)).isEmpty()

/**
 * The "Record data" of the SRS for a card with nothing [missing], and for its fee if that is on. [message] is what the
 * bank's text says, whatever was edited since.
 */
internal fun recordsOf(
    card: ReviewCard, fee: CardFee?, feeType: FeeType?, items: List<WalletCacheItem>, message: ParsedSms?,
): Map<OutboxKind, JSONObject> = buildMap {
    val ref = card.refNumber?.let { "ref $it" }
    val original = message?.takeIf { differ(it.currency, currencyOf(items, card.accountId) ?: card.currency) }
        ?.let { "${formatMinor(it.amountMinor.absoluteValue)} ${it.currency}" }
    val note = card.note.orEmpty()
    // The duplicate search (task 023) needs the reference number, so it must survive the cut.
    val whole = joined(note, original, ref.takeUnless { card.refNumber.orEmpty() in note })
    put(
        OutboxKind.MAIN,
        record(
            card, card.amountMinor!!, card.merchant,
            if (whole.length <= MOST_CHARACTERS) whole else withTail(note, joined(original, ref)),
            card.categoryId, card.labelIds, items,
        ),
    )
    if (fee?.enabled != true) return@buildMap
    val name = feeType?.name.orEmpty()
    // "Other fee" does not become "Other fee fee".
    val title = if (name.endsWith("fee", ignoreCase = true)) name else "$name fee".trim()
    put(
        OutboxKind.FEE,
        record(
            card, -fee.amountMinor!!, name, if (ref != null) withTail(title, ref) else joined(title, card.merchant),
            feeType?.categoryId, feeType?.labelIds.orEmpty(), items,
        ),
    )
}

private const val SEPARATOR = " · "

private fun joined(vararg parts: String?) = parts.filterNot { it.isNullOrEmpty() }.joinToString(SEPARATOR)

/** Cuts only [text] to make room for [tail]. */
private fun withTail(text: String, tail: String) =
    if (tail.isEmpty()) text
    else joined(cut(text, (MOST_CHARACTERS - SEPARATOR.length - tail.length).coerceAtLeast(0)), tail)

/** Leaves out what is empty, and the category and labels that Wallet no longer has. */
private fun record(
    card: ReviewCard, minor: Long, name: String?, note: String, categoryId: String?, labelIds: Set<String>,
    items: List<WalletCacheItem>,
) = JSONObject().apply {
    put("accountId", card.accountId)
    // ponytail: exact up to 9 quadrillion pounds, above which Android's JSONObject may drop the piasters.
    put("amount", JSONObject().put("value", BigDecimal.valueOf(minor, 2)))
    if (!name.isNullOrEmpty()) put("counterParty", cut(name, MOST_CHARACTERS))
    if (note.isNotEmpty()) put("note", cut(note, MOST_CHARACTERS))
    if (categoryId != null && gone(items, CacheKind.CATEGORY, setOf(categoryId)).isEmpty()) put("categoryId", categoryId)
    val labels = labelIds - gone(items, CacheKind.LABEL, labelIds)
    if (labels.isNotEmpty()) put("labelIds", JSONArray(labels))
    // Whole seconds, as in the SRS example. Wallet stores the time exactly as sent.
    put("recordDate", Instant.ofEpochMilli(card.occurredAt).truncatedTo(ChronoUnit.SECONDS).toString())
}

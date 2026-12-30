package app.walletauto

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.CacheKind
import app.walletauto.data.CardFee
import app.walletauto.data.CardStatus
import app.walletauto.data.PendingCard
import app.walletauto.data.ReviewCard
import app.walletauto.data.SmsMessage
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "filters-test.db"

@RunWith(AndroidJUnit4::class)
class FiltersTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = TimeZone.getDefault()
    private lateinit var db: WalletDatabase
    private var added = 0

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
    }

    @After
    fun close() {
        TimeZone.setDefault(zone)
        db.close()
        context.deleteDatabase(NAME)
    }

    /** The rule is written twice, in [missing] and in SQL. */
    @Test
    fun readyIsExactlyWhatCanBeAccepted() = runBlocking {
        val accounts = listOf(
            WalletCacheItem(CacheKind.ACCOUNT, "egp", "A", "EGP"),
            WalletCacheItem(CacheKind.ACCOUNT, "usd", "B", "USD", archived = true),
            WalletCacheItem(CacheKind.ACCOUNT, "unknown", "C"),
            WalletCacheItem(CacheKind.CATEGORY, "egp", "D", "USD"), // not an account, whatever its ID
        )
        db.dao().insert(accounts)
        val fees = listOf(null) +
            listOf(true, false).flatMap { on -> listOf(null, -1L, 0L, 1L).map { CardFee(0, enabled = on, amountMinor = it) } }
        db.dao().inTransaction {
            for (amount in listOf(null, 0L, -100L, 100L)) for (currency in listOf(null, "EGP", "USD", "egp"))
                for (account in listOf(null, "egp", "usd", "unknown", "deleted")) for (fee in fees)
                    add(card(account).copy(amountMinor = amount, currency = currency), fee)
        }
        val (ready, incomplete) = db.dao().pendingCards().first().partition {
            missing(it.card, it.fee, currencyOf(accounts, it.card.accountId)).isEmpty()
        }
        assertEquals(4 * 4 * 5 * 9, ready.size + incomplete.size)
        assertTrue(ready.isNotEmpty())
        assertEquals(ready, matching(CardFilter(CardState.READY)))
        assertEquals(incomplete, matching(CardFilter(CardState.INCOMPLETE)))
        assertEquals(ready.filter { it.card.accountId == "usd" }, matching(CardFilter(CardState.READY, "usd")))
    }

    @Test
    fun everyStatusBelongsToOneScreenAndOneFilter() = runBlocking {
        val ids = CardStatus.entries.associateWith { add(card(status = it)) }
        fun of(vararg statuses: CardStatus) = statuses.map { ids.getValue(it) }.toSet()
        suspend fun shown(state: CardState?, states: List<CardState>) = matching(CardFilter(state), states).ids()
        val waiting = of(CardStatus.QUEUED, CardStatus.SENDING, CardStatus.VERIFYING)
        assertEquals(of(CardStatus.PENDING), shown(null, REVIEW_STATES))
        assertEquals(of(CardStatus.PENDING), shown(CardState.INCOMPLETE, REVIEW_STATES))
        assertEquals(waiting + of(CardStatus.FAILED, CardStatus.PARTIAL), shown(null, NOT_RECORDED_STATES))
        assertEquals(of(CardStatus.FAILED), shown(CardState.FAILED, NOT_RECORDED_STATES))
        assertEquals(waiting, shown(CardState.WAITING, NOT_RECORDED_STATES))
        assertEquals(of(CardStatus.PARTIAL), shown(CardState.PARTIAL, NOT_RECORDED_STATES))
    }

    @Test
    fun filtersCombineAndNoAccountIsAChoice() = runBlocking {
        val none = add(card())
        val atm = add(card(account = "a", type = TransactionType.ATM))
        val transfer = add(card(account = "a", type = TransactionType.IPN_OUT))
        val failed = add(card(account = "b", type = TransactionType.ATM, status = CardStatus.FAILED))
        assertEquals(setOf(none), matching(CardFilter(account = NO_ACCOUNT)).ids())
        assertEquals(setOf(atm, transfer), matching(CardFilter(account = "a")).ids())
        assertEquals(setOf(atm), matching(CardFilter(account = "a", type = TransactionType.ATM)).ids())
        assertEquals(emptySet<Long>(), matching(CardFilter(account = "b")).ids())
        assertEquals(setOf(failed), matching(CardFilter(CardState.FAILED, "b", TransactionType.ATM), NOT_RECORDED_STATES).ids())
        assertEquals(listOf("a"), db.dao().accountsOfCards(statusesOf(REVIEW_STATES)).first())
        assertEquals(listOf("b"), db.dao().accountsOfCards(statusesOf(NOT_RECORDED_STATES)).first())
    }

    /** On the two days when the clocks change in Egypt, and in the phone's time zone rather than in UTC. */
    @Test
    fun theDatesIncludeBothEndDays() = runBlocking {
        TimeZone.setDefault(TimeZone.getTimeZone("Africa/Cairo"))
        for ((from, to) in listOf("2026-04-24" to "2026-04-25", "2026-10-28" to "2026-10-29", "2026-12-03" to "2026-12-03")) {
            val first = LocalDate.parse(from)
            val last = LocalDate.parse(to)
            val start = first.atStartOfDay(ZoneId.of("Africa/Cairo")).toInstant().toEpochMilli()
            val end = last.plusDays(1).atStartOfDay(ZoneId.of("Africa/Cairo")).toInstant().toEpochMilli()
            add(card(at = start - 1))
            val inside = setOf(add(card(at = start)), add(card(at = end - 1)))
            add(card(at = end))
            assertEquals(inside, matching(CardFilter(dates = first to last)).ids())
        }
    }

    private suspend fun matching(filter: CardFilter, states: List<CardState> = REVIEW_STATES): List<PendingCard> =
        db.dao().cards(filter, states).first().also { assertEquals(filter, it.filter) }.cards

    private fun List<PendingCard>.ids() = map { it.card.id }.toSet()

    private fun card(
        account: String? = null, type: TransactionType = TransactionType.ATM, status: CardStatus = CardStatus.PENDING, at: Long = 0,
    ) = ReviewCard(smsId = 0, type = type, accountId = account, status = status, occurredAt = at)

    private suspend fun add(card: ReviewCard, fee: CardFee? = null): Long {
        val sms = db.dao().insert(SmsMessage(sender = "CIB", body = "text", sentAt = 0, receivedAt = 0, fingerprint = "${added++}"))
        return db.dao().insert(card.copy(smsId = sms)).also { id -> fee?.let { db.dao().insert(it.copy(cardId = id)) } }
    }
}

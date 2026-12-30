package app.walletauto

import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.ReviewCard
import app.walletauto.data.TransactionType
import java.io.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.absoluteValue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** The Wallet API's limit for the merchant and the description. */
internal const val MOST_CHARACTERS = 255

/**
 * What the user has changed on a card but not saved yet. Null means untouched, so the field keeps
 * following the database. Empty means cleared. Serializable, so that it survives in saved instance state.
 */
data class CardDraft(
    /** As typed, without a sign: the type decides it. */
    val amount: String? = null,
    val type: TransactionType? = null,
    val merchant: String? = null,
    val account: String? = null,
    val category: String? = null,
    val labels: Set<String>? = null,
    val note: String? = null,
    val occurredAt: Long? = null,
    val linkNumber: Boolean? = null,
    val fee: FeeDraft? = null,
    /** What [amount] was typed in. Null if the screen showed none. */
    val currency: String? = null,
) : Serializable {
    /** A field put back to what [card] holds counts as untouched again. */
    fun withoutUnchanged(card: ReviewCard): CardDraft {
        // The same number in another currency is another amount.
        val typed = amount.takeIf {
            if (differ(currency, card.currency)) !it.isNullOrBlank() else it != unsignedAmount(card)
        }
        return CardDraft(
            typed,
            type.takeIf { it != card.type },
            merchant.takeIf { it != card.merchant.orEmpty() },
            account.takeIf { it != card.accountId.orEmpty() },
            category.takeIf { it != card.categoryId.orEmpty() },
            labels.takeIf { it != card.labelIds },
            note.takeIf { it != card.note.orEmpty() },
            occurredAt.takeIf { it != card.occurredAt },
            linkNumber.takeIf { it != card.linkNumber },
            fee, // depends on more than the card: see [withFee]
            currency.takeIf { typed != null },
        )
    }

    /** For an account in [new], or an unknown currency. A number typed in another one says nothing about it. */
    fun inCurrency(new: String?) = when {
        amount == null || new == null || new == currency -> this
        currency == null -> copy(currency = new)
        else -> copy(amount = null, currency = null)
    }

    /** What a fee depends on, as edited so far. An amount that is not a number yet leaves the old one. */
    fun feeBasis(card: ReviewCard) =
        card.copy(type = type ?: card.type, amountMinor = amount?.let(::parseTyped) ?: card.amountMinor)

    /** [untouched] is what the fee would be without this. Going back to it counts as untouched again. */
    fun withFee(fee: FeeDraft, untouched: FeeDraft) =
        copy(fee = fee.takeIf { it != untouched && (it.on || untouched.on) })

    /** Whether the account is one the user picked. Only then can the number be linked to it (MAP-4). */
    fun accountPicked(card: ReviewCard): Boolean {
        val id = changed(account, card.accountId)
        return id != null && (id != card.accountId || CardField.ACCOUNT in card.editedFields)
    }

    /**
     * What stops saving: a string resource for each wrong field, in the order of the screen. [newFee] is what [fee]
     * comes to. A fee the user did not touch stops nothing.
     */
    fun problems(card: ReviewCard, now: Long, newFee: CardFee? = null): Map<CardField, Int> = buildMap {
        val understood = (type ?: card.type) != TransactionType.NOT_UNDERSTOOD
        val amount = amount ?: unsignedAmount(card)
        val minor = parseTyped(amount)
        when {
            amount.isBlank() -> if (understood) put(CardField.AMOUNT, R.string.edit_amount_missing)
            minor == null || minor < 0 -> put(CardField.AMOUNT, R.string.edit_amount_wrong)
            minor == 0L -> put(CardField.AMOUNT, R.string.edit_amount_zero)
        }
        // Without a type the amount would have no sign.
        if (!understood && amount.isNotBlank()) put(CardField.TYPE, R.string.edit_type_missing)
        fee?.problem(newFee)?.let { put(CardField.FEE, it) }
        if (tooLong(merchant)) put(CardField.MERCHANT, R.string.edit_too_long)
        if (tooLong(note)) put(CardField.NOTE, R.string.edit_too_long)
        if ((occurredAt ?: card.occurredAt) > now + 24.hours.inWholeMilliseconds) {
            put(CardField.OCCURRED_AT, R.string.edit_time_too_late)
        }
    }

    /** What would still stop accepting [card] with this saved. A value that is there but wrong is one of the [problems]. */
    fun stillMissing(card: ReviewCard, newFee: CardFee?, accountCurrency: String?): Set<CardField> {
        val typed = amount?.isNotBlank()
        if (typed == true && (type ?: card.type) == TransactionType.NOT_UNDERSTOOD) return setOf(CardField.TYPE)
        val edited = applyTo(card)
        return missing(if (typed == false) edited.copy(amountMinor = null) else edited, newFee, accountCurrency)
    }

    /** The edited card without its [fee], for a draft without [problems]. Marks only the fields that end up different. */
    fun applyTo(card: ReviewCard): ReviewCard {
        val newType = type ?: card.type
        val oldSize = card.amountMinor?.absoluteValue
        val newSize = if (amount == null) oldSize else parseTyped(amount)
        val edited = card.copy(
            type = newType,
            amountMinor =
                if (newSize == null || (newSize == oldSize && newType == card.type)) card.amountMinor
                else SmsParser.signOf(newType) * newSize,
            currency = if (newSize != null && amount != null) currency ?: card.currency else card.currency,
            merchant = changed(merchant, card.merchant),
            accountId = changed(account, card.accountId),
            categoryId = changed(category, card.categoryId),
            labelIds = labels ?: card.labelIds,
            note = changed(note, card.note),
            occurredAt = occurredAt ?: card.occurredAt,
            linkNumber = (linkNumber ?: card.linkNumber) && accountPicked(card),
        )
        val fields = buildSet {
            // A new type may turn the sign, but that is not an edit of the amount.
            if (newSize != oldSize || differ(edited.currency, card.currency)) add(CardField.AMOUNT)
            if (edited.type != card.type) add(CardField.TYPE)
            if (edited.merchant != card.merchant) add(CardField.MERCHANT)
            if (edited.accountId != card.accountId) add(CardField.ACCOUNT)
            if (edited.categoryId != card.categoryId) add(CardField.CATEGORY)
            if (edited.labelIds != card.labelIds) add(CardField.LABELS)
            if (edited.note != card.note) add(CardField.NOTE)
            if (edited.occurredAt != card.occurredAt) add(CardField.OCCURRED_AT)
        }
        return edited.copy(editedFields = card.editedFields + fields)
    }
}

private fun changed(new: String?, old: String?) = if (new == null) old else new.trim().ifEmpty { null }
private fun tooLong(text: String?) = text != null && text.trim().length > MOST_CHARACTERS

internal fun unsignedAmount(card: ReviewCard): String =
    card.amountMinor?.let { formatMinor(it.absoluteValue) }.orEmpty()

/** [date] is midnight UTC, as the date picker gives it. The seconds stay, so going back to the old date is no change. */
internal fun withDate(time: Long, date: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
    time.at(zone).with(LocalDate.ofEpochDay(Math.floorDiv(date, 1.days.inWholeMilliseconds))).toInstant().toEpochMilli()

/** Midnight UTC of the date that [time] falls on here, as the date picker wants it. */
internal fun dateOf(time: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
    time.at(zone).toLocalDate().toEpochDay() * 1.days.inWholeMilliseconds

internal fun withTime(time: Long, hour: Int, minute: Int, zone: ZoneId = ZoneId.systemDefault()): Long =
    time.at(zone).let { it.with(it.toLocalTime().withHour(hour).withMinute(minute)) }.toInstant().toEpochMilli()

internal fun Long.at(zone: ZoneId): ZonedDateTime = Instant.ofEpochMilli(this).atZone(zone)

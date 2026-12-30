package app.walletauto

import app.walletauto.data.CardField
import app.walletauto.data.ReviewCard
import app.walletauto.data.TransactionType
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.time.Duration.Companion.hours
import org.junit.Assert.assertEquals
import org.junit.Test

private const val NOW = 1_798_000_000_000

class CardDraftTest {
    private val card = ReviewCard(
        id = 1, smsId = 1, type = TransactionType.CC_PURCHASE, amountMinor = -125_000, currency = "EGP", merchant = "SHOP",
        accountId = "a1", categoryId = "c1", labelIds = setOf("l1"), note = "note", occurredAt = NOW,
        editedFields = setOf(CardField.NOTE),
    )
    private val unclear = ReviewCard(smsId = 1, type = TransactionType.NOT_UNDERSTOOD, occurredAt = NOW)

    /** What saving [draft] adds to the fields edited earlier. */
    private fun added(draft: CardDraft, to: ReviewCard = card.copy(editedFields = emptySet())) = draft.applyTo(to).editedFields

    @Test
    fun `each changed field is saved and marked alone, and earlier ones stay`() {
        val cases = mapOf(
            CardDraft(amount = "99.5") to card.copy(amountMinor = -9_950) to CardField.AMOUNT,
            CardDraft(type = TransactionType.ATM) to card.copy(type = TransactionType.ATM) to CardField.TYPE,
            CardDraft(merchant = " CAFE ") to card.copy(merchant = "CAFE") to CardField.MERCHANT,
            CardDraft(account = "a2") to card.copy(accountId = "a2") to CardField.ACCOUNT,
            CardDraft(category = "") to card.copy(categoryId = null) to CardField.CATEGORY,
            CardDraft(labels = emptySet()) to card.copy(labelIds = emptySet()) to CardField.LABELS,
            CardDraft(occurredAt = NOW - 1) to card.copy(occurredAt = NOW - 1) to CardField.OCCURRED_AT,
        )
        for ((change, field) in cases) {
            val (draft, expected) = change
            assertEquals(expected.copy(editedFields = setOf(CardField.NOTE, field)), draft.applyTo(card))
        }
        assertEquals(setOf(CardField.NOTE), added(CardDraft(note = "")))
    }

    @Test
    fun `a value that is not different marks nothing`() {
        assertEquals(card, CardDraft().applyTo(card))
        val same = CardDraft("1,250", card.type, "SHOP ", "a1", "c1", setOf("l1"), " note", NOW)
        assertEquals(card, same.applyTo(card))
        val shown = CardDraft("1250.00", card.type, "SHOP", "a1", "c1", setOf("l1"), "note", NOW)
        assertEquals(CardDraft(), shown.withoutUnchanged(card))
        assertEquals(CardDraft(), CardDraft("", merchant = "", account = "", note = "").withoutUnchanged(unclear))
    }

    @Test
    fun `the link choice is kept only with an account the user picked`() {
        val on = CardDraft(linkNumber = true)
        assertEquals(false, on.applyTo(card).linkNumber) // the app selected this account
        val linked = on.copy(account = "a2").applyTo(card)
        assertEquals(true, linked.linkNumber)
        assertEquals(setOf(CardField.NOTE, CardField.ACCOUNT), linked.editedFields)
        assertEquals(true, CardDraft(account = "a3").applyTo(linked).linkNumber)
        assertEquals(false, CardDraft(account = "").applyTo(linked).linkNumber)
        assertEquals(false, CardDraft(linkNumber = false).applyTo(linked).linkNumber)
        assertEquals(CardDraft(), on.withoutUnchanged(linked))
    }

    @Test
    fun `the type decides the sign`() {
        val refund = CardDraft(type = TransactionType.CC_REFUND)
        assertEquals(125_000L, refund.applyTo(card).amountMinor)
        assertEquals(setOf(CardField.TYPE), added(refund))
        assertEquals(500L, refund.copy(amount = "5").applyTo(card).amountMinor)
        assertEquals(-125_000L, CardDraft(type = TransactionType.ATM).applyTo(refund.applyTo(card)).amountMinor)
    }

    @Test
    fun `an unclear card is completed with a type and an amount together`() {
        val done = CardDraft("٧٥٫٥٠", TransactionType.IPN_OUT)
        assertEquals(emptyMap<CardField, Int>(), done.problems(unclear, NOW))
        assertEquals(-7_550L, done.applyTo(unclear).amountMinor)
        assertEquals(setOf(CardField.AMOUNT, CardField.TYPE), added(done, unclear))
        assertEquals(mapOf(CardField.TYPE to R.string.edit_type_missing), CardDraft("5").problems(unclear, NOW))
        assertEquals(
            mapOf(CardField.AMOUNT to R.string.edit_amount_missing),
            CardDraft(type = TransactionType.ATM).problems(unclear, NOW),
        )
        // The rest can still be saved without them.
        assertEquals(emptyMap<CardField, Int>(), CardDraft(note = "later").problems(unclear, NOW))
    }

    @Test
    fun `the limits`() {
        val wrong = R.string.edit_amount_wrong
        val amounts = mapOf("" to R.string.edit_amount_missing, "0" to R.string.edit_amount_zero, "٠" to R.string.edit_amount_zero,
            "-5" to wrong, "1.234" to wrong, "1,25" to wrong, "abc" to wrong, "5" to null, "١٬٢٥٠٫٧٥" to null, "۵" to null)
        for ((text, problem) in amounts) assertEquals(text, problem, CardDraft(text).problems(card, NOW)[CardField.AMOUNT])

        val fits = "x".repeat(255)
        val day = NOW + 24.hours.inWholeMilliseconds
        assertEquals(emptyMap<CardField, Int>(), CardDraft(merchant = "$fits ", note = fits, occurredAt = day).problems(card, NOW))
        assertEquals(
            listOf(CardField.MERCHANT, CardField.NOTE, CardField.OCCURRED_AT),
            CardDraft(merchant = fits + "x", note = fits + "x", occurredAt = day + 1).problems(card, NOW).keys.toList(),
        )
    }

    @Test
    fun `date and time change in the phone's zone and go back exactly`() {
        for (zone in listOf("Africa/Cairo", "America/New_York", "UTC").map(ZoneId::of)) {
            fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
            val start = at("2026-12-28T00:30:15.250") // the day before in UTC, for Cairo
            assertEquals(at("2026-12-28T23:05:15.250"), withTime(start, 23, 5, zone))
            assertEquals(start, withTime(withTime(start, 23, 5, zone), 0, 30, zone))
            val july = LocalDateTime.parse("2026-07-01T00:00").atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
            assertEquals(at("2026-07-01T00:30:15.250"), withDate(start, july, zone)) // across a clock change
            assertEquals(start, withDate(withDate(start, july, zone), dateOf(start, zone), zone))
        }
    }
}

package app.walletauto

import app.walletauto.data.CacheKind
import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import app.walletauto.data.OutboxItem
import app.walletauto.data.OutboxKind
import app.walletauto.data.ReviewCard
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import java.math.BigDecimal
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AcceptanceTest {
    private val transfer = ReviewCard(
        id = 1, smsId = 1, type = TransactionType.IPN_OUT, amountMinor = -125_000, currency = "EGP", refNumber = "a1b2c3d4",
        accountId = "a1", categoryId = "c1", note = "InstaPay transfer",
        occurredAt = Instant.parse("2026-12-28T12:05:00Z").toEpochMilli(),
    )
    private val fee = CardFee(1, 1, enabled = true, amountMinor = 125)
    private val instaPay = FeeType(1, "InstaPay", FeeMethod.PERCENTAGE, categoryId = "c2", order = 1)
    private val wallet = listOf(
        WalletCacheItem(CacheKind.ACCOUNT, "a1", "Everyday", "EGP"),
        WalletCacheItem(CacheKind.CATEGORY, "c1", "Transfers"),
        WalletCacheItem(CacheKind.CATEGORY, "c2", "Charges, Fees"),
        WalletCacheItem(CacheKind.LABEL, "l1", "Home"),
    )
    private val dollars = ParsedSms("t", TransactionType.CC_PURCHASE, -119_950, "USD", "1111", "SHOP", null, null, null)

    private fun records(
        card: ReviewCard, fee: CardFee? = null, type: FeeType? = instaPay, message: ParsedSms? = null,
    ) = recordsOf(card, fee, type, wallet, message)

    private fun main(card: ReviewCard, message: ParsedSms? = null) = records(card, message = message).getValue(OutboxKind.MAIN)
    private fun JSONObject.fields() = keys().asSequence().associateWith { get(it).toString() }
    private fun JSONObject.note() = getString("note")

    @Test
    fun `a transfer and its fee match the example of the SRS`() {
        val time = "2026-12-28T12:05:00Z"
        val records = records(transfer, fee)
        val main = """{"accountId": "a1", "amount": {"value": -1250.00}, "note": "InstaPay transfer · ref a1b2c3d4",
            "categoryId": "c1", "recordDate": "$time"}"""
        val second = """{"accountId": "a1", "amount": {"value": -1.25}, "counterParty": "InstaPay",
            "note": "InstaPay fee · ref a1b2c3d4", "categoryId": "c2", "recordDate": "$time"}"""
        assertEquals(setOf(OutboxKind.MAIN, OutboxKind.FEE), records.keys)
        assertEquals(JSONObject(main).fields(), records.getValue(OutboxKind.MAIN).fields())
        assertEquals(JSONObject(second).fields(), records.getValue(OutboxKind.FEE).fields())
        assertEquals(setOf(OutboxKind.MAIN), records(transfer, fee.copy(enabled = false)).keys)
    }

    @Test
    fun `amounts stay exact and money in is positive`() {
        val value = { minor: Long -> main(transfer.copy(amountMinor = minor)).getJSONObject("amount").get("value") }
        assertEquals(BigDecimal("0.01"), value(1))
        assertEquals(BigDecimal("-90071992547409.93"), value(-9_007_199_254_740_993))
    }

    @Test
    fun `empty fields and what Wallet deleted are left out`() {
        val bare = transfer.copy(refNumber = null, note = null, categoryId = null)
        assertEquals(setOf("accountId", "amount", "recordDate"), main(bare).fields().keys)
        assertEquals(setOf("accountId", "amount", "recordDate"), main(bare.copy(categoryId = "x", labelIds = setOf("y"))).fields().keys)
        assertEquals("[\"l1\"]", main(bare.copy(labelIds = setOf("l1", "y"))).getJSONArray("labelIds").toString())
        assertFalse(records(bare, fee, instaPay.copy(categoryId = "x")).getValue(OutboxKind.FEE).has("categoryId"))
        // Lists that were never loaded say nothing about any of them.
        val unknown = recordsOf(bare.copy(categoryId = "x"), null, null, emptyList(), null).getValue(OutboxKind.MAIN)
        assertEquals("x", unknown.getString("categoryId"))
    }

    @Test
    fun `the fee has its own labels and falls back to the merchant`() {
        val withdrawal = transfer.copy(refNumber = null, merchant = "SAMPLE ATM", labelIds = setOf("l1"))
        fun feeOf(name: String, card: ReviewCard = withdrawal) =
            records(card, fee, instaPay.copy(name = name)).getValue(OutboxKind.FEE)
        assertFalse(feeOf("Bank").has("labelIds"))
        assertEquals("Bank fee · SAMPLE ATM", feeOf("Bank").note())
        assertEquals("Other fee · SAMPLE ATM", feeOf("Other fee").note())
        assertEquals("Bank fee", feeOf("Bank", withdrawal.copy(merchant = null)).note())
        assertEquals("fee · SAMPLE ATM", records(withdrawal, fee, null).getValue(OutboxKind.FEE).note())
        val long = feeOf("n".repeat(255), transfer)
        assertEquals("n".repeat(255), long.getString("counterParty"))
        assertEquals("n".repeat(255 - 15) + " · ref a1b2c3d4", long.note())
    }

    @Test
    fun `the reference number is there once and survives the cut`() {
        fun note(text: String?, message: ParsedSms? = null) = main(transfer.copy(note = text), message).note()
        assertEquals("ref a1b2c3d4", note(null))
        assertEquals("Paid, a1b2c3d4", note("Paid, a1b2c3d4"))
        val end = " · ref a1b2c3d4"
        assertEquals("x".repeat(255 - end.length) + end, note("x".repeat(255)))
        // An emoji takes two characters, and the cut falls in the middle of this one.
        assertEquals("x".repeat(254 - end.length) + end, note("x".repeat(254 - end.length) + "\uD83D\uDE00"))
        // One inside a description that has to be cut.
        assertEquals("x".repeat(255 - 14 - end.length) + " · 1199.50 USD" + end, note("x".repeat(247) + "a1b2c3d4", dollars))
    }

    /** T14 */
    @Test
    fun `another currency needs a new amount and keeps the original`() {
        val card = transfer.copy(type = TransactionType.CC_PURCHASE, amountMinor = -119_950, currency = "USD", refNumber = null)
        assertEquals(setOf(CardField.AMOUNT), missing(card, null, "EGP"))
        assertEquals(emptySet<CardField>(), missing(card, null, "USD"))

        val typed = CardDraft(amount = "60000", currency = "EGP").applyTo(card)
        assertEquals(-6_000_000L to "EGP", typed.amountMinor to typed.currency)
        assertEquals(emptySet<CardField>(), missing(typed, null, "EGP"))
        assertEquals("InstaPay transfer · 1199.50 USD", main(typed, dollars).note())
        assertEquals("the account has the message's currency", "InstaPay transfer", main(typed, dollars.copy(currency = "EGP")).note())
        assertEquals("the account moved", setOf(CardField.AMOUNT), missing(typed, null, "USD"))
    }

    @Test
    fun `the error that decides how a card is sent again`() {
        fun error(vararg errors: SendError?) =
            errorOf(errors.map { OutboxItem(cardId = 1, kind = OutboxKind.MAIN, payload = "", lastError = it?.with("why")) })
        val (refused, unclear, similar) = SendError.entries
        assertEquals(null, error(null, null))
        assertEquals(refused, error(refused, null))
        assertEquals("search first", unclear, error(refused, unclear))
        assertEquals("already searched for", similar, error(similar, unclear))
    }

    @Test
    fun `what stops acceptance`() {
        assertEquals(emptySet<CardField>(), missing(transfer.copy(categoryId = null), fee, "EGP"))
        assertEquals(setOf(CardField.ACCOUNT), missing(transfer.copy(accountId = null), null, null))
        assertEquals(setOf(CardField.AMOUNT), missing(transfer.copy(amountMinor = null, currency = null), null, "EGP"))
        assertEquals(setOf(CardField.FEE), missing(transfer, fee.copy(amountMinor = null), "EGP"))
        assertEquals(emptySet<CardField>(), missing(transfer, fee.copy(enabled = false, amountMinor = null), "EGP"))
        assertEquals("typed by hand", emptySet<CardField>(), missing(transfer.copy(currency = null), null, "USD"))
    }
}

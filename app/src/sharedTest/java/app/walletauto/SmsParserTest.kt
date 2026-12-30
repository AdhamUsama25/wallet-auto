package app.walletauto

import app.walletauto.data.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Runs on the desktop and on Android, because the two have different regex engines. */
class SmsParserTest {
    private val parser = SmsParser(resource("templates.json"))

    /** The file alternates template ID and message, with blank lines between pairs. */
    private val messages = resource("cib-messages.txt").lines().filter { it.isNotBlank() }
        .chunked(2).associate { (id, text) -> id to text }

    @Test
    fun readsEveryFieldOfTheSevenMessagesWithExactlyOneTemplate() {
        val expected = listOf(
            ParsedSms("CIB_IPN_OUT", TransactionType.IPN_OUT, -125_000, "EGP", "1111", null, "a1b2c3d4", "28-12-2026", "14:05"),
            ParsedSms("CIB_IPN_IN", TransactionType.IPN_IN, 300_000, "EGP", "1111", "TEST SENDER NAME", "e5f6a7b8", "27-12-2026", "10:15"),
            ParsedSms("CIB_CC_PURCHASE", TransactionType.CC_PURCHASE, -19_900, "EGP", "2222", "PAYMOBS Sample Store", null, "26/12/26", "21:30"),
            ParsedSms("CIB_CC_REFUND", TransactionType.CC_REFUND, 8_000, "EGP", "2222", "SAMPLE CAFE", null, "20/11/26", "20:49"),
            ParsedSms("CIB_DEBIT_PURCHASE", TransactionType.DEBIT_PURCHASE, -6_000, "EGP", "3333", "SAMPLE GROCERY", null, "18/12/26", "18:34"),
            ParsedSms("CIB_DEBIT_REFUND", TransactionType.DEBIT_REFUND, 1_500, "EGP", "3333", "Sample Rides", null, null, null),
            ParsedSms("CIB_ATM", TransactionType.ATM, -100_000, "EGP", "3333", "SAMPLE ATM CAIRO", null, "27/12/26", "23:53"),
        )
        assertEquals(expected.map { it.templateId }, messages.keys.toList())
        expected.forEach { assertEquals(listOf(it), parser.matches("CIB", normalize(messages.getValue(it.templateId)))) }
    }

    /** T15 uses an amount of 20. T16 to T20 are the messages above. */
    @Test
    fun readsOutgoingTransferOf20() {
        val text = messages.getValue("CIB_IPN_OUT").replace("1250.00", "20")
        val parsed = parser.parse("CIB", normalize(text))!!
        assertEquals(-2_000, parsed.amountMinor)
        assertNull(parsed.merchant)
        assertEquals("a1b2c3d4", parsed.refNumber)
    }

    @Test
    fun readsThousandsAndForeignCurrency() {
        val text = messages.getValue("CIB_CC_PURCHASE").replace("EGP 199.00", "USD 1,199.50")
        val parsed = parser.parse("CIB", normalize(text))!!
        assertEquals(-119_950, parsed.amountMinor)
        assertEquals("USD", parsed.currency)
    }

    @Test
    fun ignoresOtherSendersNegationAndUnreadableAmounts() {
        val purchase = messages.getValue("CIB_DEBIT_PURCHASE")
        assertNull(parser.parse("OTHER", normalize(purchase)))
        assertNull(parser.parse("CIB", normalize(purchase.replace("تم خصم", "لم يتم خصم"))))
        assertNull(parser.parse("CIB", normalize(purchase.replace("60.00", "60,00"))))
    }

    @Test
    fun newSenderNeedsOnlyJson() {
        val nbe = SmsParser(json("NBE_ATM", "ATM", "Withdrew (?<amount>[0-9.]+)"))
        assertEquals(
            ParsedSms("NBE_ATM", TransactionType.ATM, -5_000, null, null, null, null, null, null),
            nbe.parse("NBE", "Withdrew 50.00 today"),
        )
    }

    @Test
    fun brokenTemplatesFailOnLoading() {
        listOf(
            json("X", "ATM", "(?<amount>[0-9]+"), // unclosed group
            json("X", "ATM", "Withdrew [0-9]+"), // no amount
            json("X", "TYPO", "(?<amount>[0-9]+)"),
            json("X", "NOT_UNDERSTOOD", "(?<amount>[0-9]+)"),
        ).forEach { assertThrows(it, IllegalArgumentException::class.java) { SmsParser(it) } }
    }

    private fun json(id: String, type: String, pattern: String) =
        """{"templates": {"NBE": [{"id": "$id", "type": "$type", "pattern": "$pattern"}]}}"""

    private fun resource(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()
}

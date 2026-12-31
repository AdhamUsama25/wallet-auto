package app.walletauto

import app.walletauto.data.TransactionType
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
        // Through the exclusions too, including the refund that ends with "Please try again".
        expected.forEach { assertEquals(it, parser.parse("CIB", messages.getValue(it.templateId))) }
    }

    /** NFR-6, with loading the templates, and with texts of ten parts that make a pattern try the most. */
    @Test
    fun parsesEveryMessageWithin500Milliseconds() {
        val hard = listOf("EGP ", "1", "1,1.", "جم 5 ", "رسوم ", "EGP 5 at ", "ABC 1.1 ", " ").map { it.repeat(700).take(700) }
        for (text in messages.values + hard + hard.flatMap { listOf("$it EGP 5.00", "${messages.getValue("CIB_IPN_OUT").dropLast(9)}$it") }) {
            val time = measureTime { SmsParser(resource("templates.json")).parse("CIB", text) }
            assertTrue("$time for ${text.take(20)}", time < 500.milliseconds)
        }
    }

    /** T15 uses an amount of 20. T16 to T20 are the messages above. */
    @Test
    fun readsOutgoingTransferOf20() {
        val text = messages.getValue("CIB_IPN_OUT").replace("1250.00", "20")
        val parsed = parser.parse("CIB", text) as ParsedSms
        assertEquals(-2_000, parsed.amountMinor)
        assertNull(parsed.merchant)
        assertEquals("a1b2c3d4", parsed.refNumber)
    }

    @Test
    fun readsThousandsAndForeignCurrency() {
        val text = messages.getValue("CIB_CC_PURCHASE").replace("EGP 199.00", "USD 1,199.50")
        val parsed = parser.parse("CIB", text) as ParsedSms
        assertEquals(-119_950, parsed.amountMinor)
        assertEquals("USD", parsed.currency)
    }

    /** T11, and the other kinds in SMS-7. Each would become a card without the exclusions. */
    @Test
    fun excludesMessagesThatMovedNoMoney() {
        val withoutExclusions = SmsParser(json("X", "ATM", "(?<amount>x)"))
        listOf(
            // OTP codes
            "Your OTP for the transaction of EGP 500.00 at SAMPLE STORE is 123456. Do not share it",
            "OTP: 123456 for EGP 500 at SAMPLE STORE",
            "Use 123456 as your OTP to pay EGP 500.00",
            "رمز التحقق الخاص بك هو 123456 لعملية شراء بمبلغ 500.00 جم",
            "رمز التحقق لعملية شراء بمبلغ EGP 500.00 هو ١٢٣٤٥٦",
            "123456 هو رمز التحقق لعملية بمبلغ 500 جم",
            // negated wording
            messages.getValue("CIB_DEBIT_PURCHASE").replace("تم خصم", "لم يتم خصم"),
            "لم تتم العملية بمبلغ 500 جم",
            "Your card was not charged for EGP 500.00",
            // declined
            "عفوا، تم رفض المعاملة بمبلغ EGP 500.00 على بطاقتك المنتهية بـ **3333",
            "تعذر إتمام عملية بمبلغ 500 جم",
            "Your transaction of EGP 500.00 at SAMPLE STORE was declined. Please try again",
            "Your payment failed due to insufficient balance, amount EGP 500",
            // refund requests
            "تم استلام طلب استرداد مبلغ 500 جم",
            "طلبكم لاسترداد مبلغ 500 جم قيد المراجعة",
            "We have received your refund request for EGP 500.00 from SAMPLE STORE",
            "Your refund request of EGP 500.00 is under review",
            // promotions
            "عميلنا العزيز، احصل على خصم 20% حتى 500 جم عند الشراء ببطاقتك",
            "Enjoy 20% cashback up to EGP 500 with your credit card",
            "Dear customer, get EGP 500 off your next purchase",
        ).forEach {
            assertNull(it, parser.parse("CIB", it))
            assertEquals(NotUnderstood(it), withoutExclusions.parse("CIB", it))
        }
    }

    /** Dropping a real transaction is worse than an extra card. */
    @Test
    fun keepsTransactionsThatOnlyMentionExcludedWords() {
        val purchase = messages.getValue("CIB_DEBIT_PURCHASE")
        val charge = messages.getValue("CIB_CC_PURCHASE")
        listOf(
            "$purchase لن يتم خصم أي رسوم",
            "$purchase لم يتم خصم أي رسوم",
            "$purchase إذا لم يتم تنفيذ العملية بواسطتك اتصل بـ 19666",
            "$purchase لا تشارك الرقم السري مع أحد، للمزيد اتصل بـ: 19666",
            "$charge. Never share your OTP, call 19666",
            "$charge. Enjoy 0% installments",
            charge.replace("Sample Store", "OTP Win Shop"),
            "تم خصم 500 جم من حسابك",
            "Your refund of EGP 80.00 has been processed",
        ).forEach { assertNotNull(it, parser.parse("CIB", it)) }
    }

    /** Invented: no real fee message of CIB was available. */
    @Test
    fun readsWhatAMessageAboutAFeeWasFor() {
        mapOf(
            "تم خصم رسوم بمبلغ 1.25 جم من حسابك المنتهي بـ ****1111 الرصيد المتاح 400.00 جم" to "EGP",
            "تم خَصم رســوم تحويل لحظي بقيمة ١٫٢٥ جم".replace('٫', '.') to "EGP",
            "تم خصم مبلغ 1.25 جم من حسابك المنتهي بـ ****1111 مقابل رسوم تحويل لحظي" to "EGP",
            "تم خصم مبلغ EGP 1.25 كعمولة. الرصيد المتاح EGP 400.00" to "EGP",
            "تم خصم العمولة: 1.25 جنيه من حسابك" to "EGP",
            "مصاريف إدارية بمبلغ 1.25 من حسابك" to null,
            "A transfer fee of EGP 1.25 was charged to your account ending with 1111. Balance EGP 400.00" to "EGP",
            "USD 1.25 was deducted from your account as a Service Fee" to "USD",
            "Your account was charged LE 1.25 fees, call 19666" to "EGP",
        ).forEach { (text, currency) -> assertEquals(text, FeeInText(-125, currency), fee(text)) }
    }

    @Test
    fun aMessageThatOnlyMentionsAFeeIsNotAboutOne() {
        val purchase = messages.getValue("CIB_DEBIT_PURCHASE")
        // Fits a template, so it is a purchase whatever else it says.
        assertEquals(-6_000L, (parser.parse("CIB", "$purchase رسوم 5 جم") as ParsedSms).amountMinor)
        listOf(
            purchase.replace("60.00", "60,00") + " رسوم 5 جم",
            "تم خصم 500 جم من حسابك",
            "تم خصم 500 جم عند SAMPLE رسوم",
            "تم خصم 500 جم ورسوم 5 جم من حسابك",
            "تم خصم 500 جم رسوم 5 جم",
            "تم خصم 500 جم شامل الرسوم",
            "تم خصم 500 جم بدون رسوم",
            "تم تحويل 500 جم من حسابك، الرسوم على المرسل",
            "تم خصم 500 جم من حسابك. تطبق الرسوم حسب التعريفة",
            "تم خصم 500 جم ثمن رسومات",
            "تم رد رسوم بمبلغ 5 جم الى حسابك",
            "Instant purchase of EGP 500.00 from SAMPLE STORE fees apply",
            "Paid EGP 500.00 at SCHOOL FEES OFFICE",
            "Paid EGP 500.00 to SAMPLE COFFEE",
            "Paid EGP 500.00 plus a fee",
            "Your refund of a EGP 5.00 fee has been processed",
            "No fee was charged for EGP 500.00",
            "A fee of $5.00 was charged",
        ).forEach {
            assertNull(it, fee(it))
            assertTrue(it, parser.parse("CIB", it) is NotUnderstood)
        }
    }

    private fun fee(text: String) = (parser.parse("CIB", text) as NotUnderstood).fee

    @Test
    fun unknownMessageWithAnAmountIsNotUnderstoodAndKeepsItsText() {
        val purchase = messages.getValue("CIB_DEBIT_PURCHASE")
        listOf(
            "تم  خصم ٥٠٠ جم من حسابك إلى SAMPLE \u200F",
            "Instant purchase of EGP 1,250.00 at SAMPLE STORE",
            "Paid 500 egp",
            "مبلغ 500 خصم من حسابك",
            "Paid JPY 5000.00",
            purchase.replace("60.00", "60,00"), // unreadable amount
        ).forEach { assertEquals(NotUnderstood(it), parser.parse("CIB", it)) }
        // A chosen sender that has no templates at all
        assertEquals(NotUnderstood(purchase), parser.parse("OTHER", purchase))
    }

    @Test
    fun ignoresUnknownMessagesWithoutAnAmount() {
        listOf("", "Branches close at 15:00 on 28-12-2026", "للمزيد، برجاء الاتصال بـ 19666", "Call CIB 19666").forEach {
            assertNull(it, parser.parse("CIB", it))
        }
    }

    @Test
    fun readsTheWrittenTimeInTheGivenZone() {
        val cairo = ZoneId.of("Africa/Cairo")
        fun at(id: String) = (parser.parse("CIB", messages.getValue(id)) as ParsedSms).bodyTime(cairo)
        assertEquals(Instant.parse("2026-12-28T12:05:00Z").toEpochMilli(), at("CIB_IPN_OUT"))
        assertEquals(Instant.parse("2026-12-27T21:53:00Z").toEpochMilli(), at("CIB_ATM"))
        assertNull(at("CIB_DEBIT_REFUND"))
        val impossible = messages.getValue("CIB_IPN_OUT").replace("28-12-2026", "31-02-2026")
        assertNull((parser.parse("CIB", impossible) as ParsedSms).bodyTime(cairo))
    }

    @Test
    fun flagsAWrittenTimeMoreThan10MinutesAwayExceptForRefunds() {
        val written = 1_000_000_000L
        fun flagged(type: TransactionType, minutes: Int) = timeDiffers(type, written, written + minutes * 60_000L)
        for (minutes in listOf(9, -9, 10)) assertFalse(flagged(TransactionType.ATM, minutes))
        for (minutes in listOf(11, -11)) assertTrue(flagged(TransactionType.ATM, minutes))
        for (type in listOf(TransactionType.CC_REFUND, TransactionType.DEBIT_REFUND)) assertFalse(flagged(type, 50_000))
        assertFalse(timeDiffers(TransactionType.ATM, null, written))
    }

    @Test
    fun recognizesInstaPayMarkers() {
        val markers = DEFAULT_INSTAPAY_MARKERS
        listOf(messages.getValue("CIB_IPN_IN"), "via INSTAPAY", "IPN transfer", "عبر إنستاباي", "عبر انستاباي", "بإنستاباي")
            .forEach { assertTrue(it, isInstaPay(it, markers)) }
        listOf(messages.getValue("CIB_ATM"), "at SHIPNOW").forEach { assertFalse(it, isInstaPay(it, markers)) }
        assertTrue(isInstaPay("via NewPay", markers + "newpay"))
        assertFalse(isInstaPay("anything", setOf("", " ")))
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
            json("X", "ATM", "(?<amount>[0-9]+)", exclusion = "(otp"),
        ).forEach { assertThrows(it, IllegalArgumentException::class.java) { SmsParser(it) } }
    }

    private fun json(id: String, type: String, pattern: String, exclusion: String = "never sent") = """
        {"exclusions": {"X": "$exclusion"},
        "templates": {"NBE": [{"id": "$id", "type": "$type", "pattern": "$pattern"}]}}"""

    private fun resource(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()
}

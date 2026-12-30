package app.walletauto

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.ReviewCard
import app.walletauto.data.Sender
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletDatabase
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "ingest-test.db"
private const val SENT = 1_798_000_000_000
private const val RECEIVED = SENT + 5_000

private const val OUT = "يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 1250.00 جم من حسابك المنتهي بـ ********1111 " +
    "برقم مرجعي a1b2c3d4 بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666"

/** The same reference number and account as [OUT], in the opposite direction. */
private const val IN = "يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 1250.00 جم إلى حسابك المنتهي بـ ********1111 " +
    "من TEST SENDER NAME برقم مرجعي a1b2c3d4 بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666"

/** Has no reference number, so only the fingerprint can stop a duplicate. */
private const val ATM = "تم سحب مبلغ  EGP 1000.00  من بطاقة الخصم المباشر المنتهية بـ **3333 من SAMPLE ATM CAIRO " +
    "في 27/12/26 23:53 ، الرصيد المتاح EGP 400.00"

@RunWith(AndroidJUnit4::class)
class MessageIngestTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: WalletDatabase
    private lateinit var messages: MessageIngest

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        val parser = SmsParser.open(context)
        messages = MessageIngest(db.dao(), CardEnricher(db.dao())) { parser }
        runBlocking {
            db.dao().insert(Sender("CIB"))
            db.dao().insert(Sender("OFF", enabled = false))
        }
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun savesTheMessageAndEveryParsedField() {
        val card = card(ingest(OUT))
        assertEquals(
            ReviewCard(
                id = card.id, smsId = card.smsId, type = TransactionType.IPN_OUT, amountMinor = -125_000, currency = "EGP",
                last4 = "1111", refNumber = "a1b2c3d4", bodyTime = card.bodyTime, occurredAt = SENT,
            ),
            card,
        )
        assertNotNull(card.bodyTime)
        assertEquals(1, count("sms_message WHERE body = ? AND sentAt = $SENT AND receivedAt = $RECEIVED", OUT))
    }

    @Test
    fun messageThatFitsNoTemplateBecomesANotUnderstoodCard() {
        val card = card(ingest("New kind of message, EGP 500.00"))
        assertEquals(TransactionType.NOT_UNDERSTOOD, card.type)
        assertNull(card.amountMinor)
        assertEquals(1, count("sms_message WHERE body = ?", "New kind of message, EGP 500.00"))
    }

    @Test
    fun sameMessageTwiceGivesOneCard() {
        assertNotNull(ingest(ATM))
        assertNull(ingest(ATM, receivedAt = RECEIVED + 60_000))
        assertEquals(1, count("review_card"))
    }

    /** Different sent times are different messages, even with the same text. */
    @Test
    fun sameTextSentAgainGivesASecondCard() {
        assertNotNull(ingest(ATM))
        assertNotNull(ingest(ATM, sentAt = SENT + 1))
    }

    @Test
    fun sameMessageAtTheSameMomentGivesOneCard() {
        repeat(20) { round ->
            // By fingerprint with ATM, then by reference number alone with OUT.
            for (sentTimes in listOf(listOf(0, 0, 0, 0), listOf(1, 2, 3, 4))) {
                val byRef = sentTimes.first() != 0
                val text = if (byRef) OUT.replace("a1b2c3d4", "ref$round") else ATM
                val before = count("review_card")
                val start = CountDownLatch(sentTimes.size)
                val ids = runBlocking {
                    sentTimes.map { offset ->
                        async(Dispatchers.IO) {
                            start.countDown()
                            start.await()
                            messages.ingest("CIB", text, SENT + round * 1_000 + offset, RECEIVED + round * 1_000)
                        }
                    }.awaitAll()
                }
                assertEquals(1, ids.count { it != null })
                assertEquals(before + 1, count("review_card"))
            }
        }
    }

    @Test
    fun deletedCardDoesNotComeBackAndLeavesOnlyHashes() {
        delete(ingest(ATM), RECEIVED)
        delete(ingest(OUT), RECEIVED)
        assertNull(ingest(ATM))
        assertNull(ingest(OUT))
        assertNull("the reference number alone", ingest(OUT, sentAt = SENT + 1))
        assertEquals(0, count("sms_message"))
        assertEquals(0, count("review_card"))
        assertEquals(3, count("processed_fingerprint")) // two fingerprints and one reference number
        assertEquals(3, count("processed_fingerprint WHERE length(hash) = 64 AND hash NOT GLOB '*[^0-9a-f]*'"))
    }

    @Test
    fun sameReferenceGivesOneCardPerDirection() {
        assertNotNull(ingest(OUT))
        assertNull(ingest(OUT, sentAt = SENT + 1))
        assertNotNull(ingest(IN))
        assertNull(ingest(IN, sentAt = SENT + 1))
        assertEquals(2, count("review_card"))
    }

    @Test
    fun sameReferenceOnAnotherAccountGivesASecondCard() {
        assertNotNull(ingest(OUT))
        assertNotNull(ingest(OUT.replace("*1111", "*4444")))
    }

    /** The user can change the type of a card, but the bank's message still had the old direction. */
    @Test
    fun editingTheTypeDoesNotLetTheReferenceIn() {
        val id = ingest(OUT)
        db.openHelper.writableDatabase.execSQL("UPDATE review_card SET type = 'IPN_IN', amountMinor = 125000")
        assertNull(ingest(OUT, sentAt = SENT + 1))
        delete(id, RECEIVED)
        assertNull(ingest(OUT, sentAt = SENT + 1))
    }

    @Test
    fun otherSendersLeaveNoTrace() {
        assertNull(ingest(OUT, sender = "SOMEONE"))
        assertNull(ingest(OUT, sender = "OFF"))
        assertNull("an excluded message", ingest("Your OTP is 123456 for EGP 500.00"))
        for (table in listOf("sms_message", "review_card", "processed_fingerprint")) assertEquals(table, 0, count(table))
        assertEquals(2, count("sender"))
    }

    @Test
    fun missingSentTimeUsesTheTimeOfReceipt() {
        assertEquals(RECEIVED, card(ingest(ATM, sentAt = null)).occurredAt)
        // The scan reports a missing time as 0, and may know a different time of receipt.
        assertNull(ingest(ATM, sentAt = 0, receivedAt = RECEIVED + 1_000))
        assertEquals(RECEIVED, card(ingest(OUT, sentAt = 0)).occurredAt)
    }

    @Test
    fun futureSentTimeUsesTheTimeOfReceipt() {
        assertEquals(RECEIVED, card(ingest(ATM, sentAt = RECEIVED + 1)).occurredAt)
        assertNull(ingest(ATM, sentAt = RECEIVED + 1, receivedAt = RECEIVED + 9_000))
        assertEquals(RECEIVED, card(ingest(OUT, sentAt = RECEIVED)).occurredAt)
    }

    @Test
    fun hashesAreDeletedAfter30Days() {
        val deletedAt = RECEIVED
        delete(ingest(OUT), deletedAt)
        cleanUp(now = deletedAt + 30.days.inWholeMilliseconds)
        assertEquals(2, count("processed_fingerprint"))
        cleanUp(now = deletedAt + 30.days.inWholeMilliseconds + 1)
        assertEquals(0, count("processed_fingerprint"))
    }

    /** The phone was off for 40 days, so the next scan still starts 24 hours before the last one. */
    @Test
    fun hashesStayWhileTheNextScanReachesTheirMessage() {
        val lastScan = SENT - 1.hours.inWholeMilliseconds
        delete(ingest(OUT), RECEIVED)
        val now = RECEIVED + 40.days.inWholeMilliseconds
        cleanUp(now, lastScan)
        assertNull(ingest(OUT))
        // That scan finished, so the one after it starts long after the message.
        cleanUp(now, lastScan = now)
        assertEquals(0, count("processed_fingerprint"))
    }

    private fun ingest(text: String, sentAt: Long? = SENT, receivedAt: Long = RECEIVED, sender: String = "CIB"): Long? =
        runBlocking { messages.ingest(sender, text, sentAt, receivedAt) }

    private fun card(id: Long?): ReviewCard = runBlocking { db.dao().card(id!!)!! }

    private fun delete(id: Long?, now: Long) = runBlocking { db.dao().deleteCard(id!!, now) }

    private fun cleanUp(now: Long, lastScan: Long = now) =
        runBlocking { messages.deleteOldHashes(now, nextScanStart = lastScan - 24.hours.inWholeMilliseconds) }

    private fun count(from: String, vararg args: String): Int =
        db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM $from", args).use { it.moveToFirst(); it.getInt(0) }
}

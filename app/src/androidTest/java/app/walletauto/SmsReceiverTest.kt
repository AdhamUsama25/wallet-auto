package app.walletauto

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Telephony.Sms.Intents
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

private const val TEXT = "تم سحب مبلغ  EGP 1000.00  من بطاقة الخصم المباشر المنتهية بـ **3333 من SAMPLE ATM CAIRO " +
    "في 27/12/26 23:53 ، الرصيد المتاح EGP 400.00"

/** Only the phone service can send the real broadcast, so these check how it is read and who may send it. */
@RunWith(AndroidJUnit4::class)
class SmsReceiverTest {
    @Test
    fun joinsThePartsAndTakesTheTimeOfTheFirst() {
        val parts = TEXT.chunked(60)
        val sms = incomingSms(received(parts.mapIndexed { i, text -> pdu(text, i + 1, parts.size, second = i) }))
        assertEquals(IncomingSms("CIB", TEXT, Instant.parse("2026-12-28T12:05:00Z").toEpochMilli()), sms)
    }

    @Test
    fun formFeedBecomesALineBreakAsInTheInbox() {
        assertEquals("a\nb", incomingSms(received(listOf(pdu("a\u000Cb", 1, 1, 0))))?.text)
    }

    @Test
    fun ignoresAnIntentWithoutAMessage() {
        assertNull(incomingSms(Intent(Intents.SMS_RECEIVED_ACTION)))
    }

    @Test
    fun onlyTheSystemMaySendToTheReceiver() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val info = context.packageManager.getReceiverInfo(ComponentName(context, SmsReceiver::class.java), 0)
        assertEquals(Manifest.permission.BROADCAST_SMS, info.permission)
    }

    private fun received(pdus: List<ByteArray>) = Intent(Intents.SMS_RECEIVED_ACTION)
        .putExtra("pdus", pdus.toTypedArray())
        .putExtra("format", "3gpp")

    /** One part as the network delivers it: from "CIB", in UCS-2, sent at 2026-12-28 14:05:[second] +02:00. */
    @OptIn(ExperimentalStdlibApi::class)
    private fun pdu(text: String, part: Int, parts: Int, second: Int): ByteArray {
        val body = byteArrayOf(5, 0, 3, 7, parts.toByte(), part.toByte()) + text.toByteArray(Charsets.UTF_16BE)
        // Service centre, deliver with header, sender length and type, "CIB" in 7 bits, protocol, UCS-2, time.
        return "004406D0C3A41000086221824150${second}080".hexToByteArray() + body.size.toByte() + body
    }
}

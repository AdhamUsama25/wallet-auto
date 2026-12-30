package app.walletauto

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.time.measureTime
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsParserSpeedTest {
    /** NFR-6. Includes loading the templates, as when a message wakes the app. */
    @Test
    fun firstMessageTakesUnder500Milliseconds() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val message = "تم سحب مبلغ EGP 1000.00 من بطاقة الخصم المباشر المنتهية بـ **3333 من SAMPLE ATM CAIRO في 27/12/26 23:53"
        val duration = measureTime {
            assertNotNull(SmsParser.open(context).parse("CIB", normalize(message)))
        }
        Log.i("SmsParserSpeedTest", "load and parse took $duration")
        assertTrue("took $duration", duration.inWholeMilliseconds < 500)
    }
}

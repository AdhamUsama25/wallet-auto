package app.walletauto

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

internal const val TEST_STATE = "test_sending"

/** With nothing saved, and apart from the state of the app itself. */
internal fun testSendState(context: Context, now: () -> Long = System::currentTimeMillis): SendState {
    context.getSharedPreferences(TEST_STATE, Context.MODE_PRIVATE).edit().clear().commit()
    return SendState(context, TEST_STATE, now)
}

@RunWith(AndroidJUnit4::class)
class SendStateTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var now = 1_800_000_000_000
    private lateinit var state: SendState

    @Before
    fun open() {
        if (Build.VERSION.SDK_INT >= 33) {
            val command = "pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .use { it.readBytes() }
        }
        manager.cancelAll()
        waitUntil { manager.activeNotifications.isEmpty() }
        state = testSendState(context) { now }
    }

    @After
    fun close() {
        state.resume()
    }

    private fun reopened() = SendState(context, TEST_STATE) { now }

    @Test
    fun aWaitSurvivesARestartAndEndsOnTime() {
        state.waitFor(5.minutes)
        now += 2.minutes.inWholeMilliseconds
        assertEquals(3.minutes, reopened().waitLeft())
        state.waitFor(1.minutes)
        assertEquals("not shortened", 3.minutes, state.waitLeft())
        state.waitFor(4.minutes)
        assertEquals(4.minutes, state.waitLeft())
        now += 4.minutes.inWholeMilliseconds
        assertEquals(Duration.ZERO, reopened().waitLeft())
    }

    @Test
    fun aClockThatIsMovedBackCannotMakeTheWaitLonger() {
        state.waitFor(5.minutes)
        now -= 30.days.inWholeMilliseconds
        assertEquals(5.minutes, reopened().waitLeft())
        now += 5.minutes.inWholeMilliseconds
        assertEquals(Duration.ZERO, reopened().waitLeft())
        now -= 30.days.inWholeMilliseconds
        assertEquals("one that was over may start again, but only once", 5.minutes, state.waitLeft())
        now += 5.minutes.inWholeMilliseconds
        assertEquals(Duration.ZERO, state.waitLeft())
    }

    @Test
    fun aPauseSurvivesARestartAndIsAnnouncedOnce() {
        state.pause(PauseReason.NO_ACCESS) { false }
        assertNull("about an old token", state.paused.value)

        state.pause(PauseReason.WRONG_TOKEN) { true }
        val shown = alert()!!
        assertEquals(context.getString(R.string.paused_title), shown.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(context.getString(R.string.paused_wrong_token), shown.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertTrue(shown.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)

        manager.cancelAll() // the user swiped it away
        waitUntil { find() == null }
        state.pause(PauseReason.WRONG_TOKEN) { true }
        reopened().pause(PauseReason.WRONG_TOKEN) { true }
        Thread.sleep(500)
        assertNull("not again for the same reason", find())
        assertEquals(PauseReason.WRONG_TOKEN, reopened().paused.value)

        reopened().showAlert() // as after a restart of the phone
        alert()
        state.pause(PauseReason.LIMIT_REACHED) { true }
        waitUntil {
            find()?.extras?.getCharSequence(Notification.EXTRA_TEXT) == context.getString(R.string.paused_limit)
        }
        assertEquals("one only", 1, manager.activeNotifications.size)

        state.resume()
        waitUntil { find() == null }
        assertNull(reopened().paused.value)
        state.showAlert()
        Thread.sleep(500)
        assertNull(find())
    }

    @Test
    fun anUnknownSavedReasonIsNoPause() {
        context.getSharedPreferences(TEST_STATE, Context.MODE_PRIVATE).edit().putString("paused", "OLD_NAME").commit()
        assertNull(reopened().paused.value)
    }

    @Test
    fun theAlertOpensTheTokenScreen() {
        assertTrue(isForToken(openTokenIntent(context)))
        assertFalse(isForToken(openTokenIntent(context).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
        assertFalse(isForToken(openCardIntent(context, 7)))
        assertNull(cardToShow(openTokenIntent(context)))
    }

    @Test
    fun everyReasonHasItsOwnTextInBothLanguages() {
        val messages = PauseReason.entries.map { it.message } + SendError.entries.map { it.message }
        val texts = listOf("en", "ar").map { language ->
            val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
            messages.map(context.createConfigurationContext(configuration)::getString)
        }
        assertEquals(2 * messages.size, texts.flatten().toSet().size)
        assertTrue(texts[0].none { text -> text.any { it in '\u0600'..'\u06FF' } })
        assertTrue(texts[1].all { text -> text.any { it in '\u0600'..'\u06FF' } })

        assertEquals(SendError.REFUSED to "No such category", sendError(SendError.REFUSED.with("No such category")))
        assertEquals(SendError.UNCLEAR to null, sendError(SendError.UNCLEAR.with(null)))
        assertEquals(SendError.SIMILAR_RECORD to null, sendError("similar_record_in_wallet"))
        assertEquals("from before there were codes", SendError.REFUSED to "Bad account", sendError("Bad account"))
        assertNotEquals(null, sendError(SendError.REFUSED.with("x".repeat(10_000))).second?.takeIf { it.length < 300 })
    }

    private fun find() = manager.activeNotifications.find { it.tag == "sending paused" }?.notification

    private fun alert(): Notification? {
        waitUntil { find() != null }
        return find()
    }

    /** Android shows and removes notifications a moment after the call. */
    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            assertTrue("Timed out", System.currentTimeMillis() < deadline)
            Thread.sleep(20)
        }
    }
}

package app.walletauto

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val PIN = "1234"

/** With a real PIN and Android's own question, so the phone must have no screen lock before. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AppLockTest {
    @get:Rule(order = 0)
    val setup = SetupIs(done = true)

    @get:Rule(order = 1)
    val rule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var lock: AppLock? = null

    @Before
    fun setPin() {
        check(!keyguard.isDeviceSecure) { "The phone has a screen lock already" }
        shell("locksettings set-pin $PIN")
        waitUntil("the PIN is set") { keyguard.isDeviceSecure }
    }

    @After
    fun removePin() {
        shell("locksettings clear --old $PIN")
        waitUntil("the PIN is gone") { !keyguard.isDeviceSecure }
        // Without a screen lock it turns off unasked. The object outlives this test.
        lock?.let { rule.runOnUiThread { it.ask(false) {} } }
        prefs.edit(commit = true) { remove("lock") }
    }

    @Test
    fun nothingShowsUntilItIsUnlocked() {
        launch(openCardIntent(context, null)).use { app ->
            // Turning it on takes an unlock.
            waitFor(R.string.review_newest_first)
            assertFalse(secure(app))
            tap(R.string.settings_title)
            rule.onNode(hasText(text(R.string.lock_title)) and isToggleable()).performScrollTo().performClick()
            waitForQuestion()
            assertFalse(lock!!.on)
            answer()
            waitUntil("the lock is on") { lock!!.on }
            waitFor(R.string.lock_title)
            assertTrue(secure(app))

            // A rotation does not lock.
            app.recreate()
            waitFor(R.string.lock_title)

            // Leaving does. The question comes by itself, and unlocking restores the place.
            app.moveToState(Lifecycle.State.CREATED)
            app.moveToState(Lifecycle.State.RESUMED)
            waitForQuestion()
            cancel()
            assertLocked()

            // A tapped notification does not lead around it, and is not forgotten either.
            context.startActivity(openTokenIntent(context))
            instrumentation.waitForIdleSync()
            assertLocked()
            rule.onNodeWithText(text(R.string.token_why)).assertDoesNotExist()
            app.recreate()
            assertLocked()
            rule.onNodeWithText(text(R.string.lock_unlock)).performClick()
            waitForQuestion()
            answer()
            waitFor(R.string.token_why)
        }
    }

    @Test
    fun withoutAScreenLockTheAppStillOpens() {
        launch(openCardIntent(context, null)).use { app ->
            waitFor(R.string.review_newest_first)
            rule.runOnUiThread { lockNow() }
            waitForQuestion()
            cancel()
            assertLocked()
            shell("locksettings clear --old $PIN")
            waitUntil("the PIN is gone") { !keyguard.isDeviceSecure }
            app.moveToState(Lifecycle.State.CREATED)
            app.moveToState(Lifecycle.State.RESUMED)
            waitFor(R.string.review_newest_first)
            assertTrue("it works again with the next PIN", lock!!.on)
        }
        shell("locksettings set-pin $PIN") // for removePin
        waitUntil("the PIN is set") { keyguard.isDeviceSecure }
    }

    /** As if it had been turned on before. */
    private fun lockNow() {
        prefs.edit(commit = true) { putBoolean("lock", true) }
        AppLock::class.java.declaredMethods.first { it.name == "setOn" }.apply { isAccessible = true }.invoke(lock, true)
        lock!!.leave()
    }

    private fun launch(intent: Intent) = ActivityScenario.launch<MainActivity>(intent).onActivity { lock = it.lock }

    private fun secure(app: ActivityScenario<MainActivity>): Boolean {
        var flags = 0
        app.onActivity { flags = it.window.attributes.flags }
        return flags and FLAG_SECURE != 0
    }

    private fun assertLocked() {
        waitFor(R.string.lock_locked)
        rule.onNodeWithText(text(R.string.review_title)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.lock_title)).assertDoesNotExist()
    }

    private fun waitForQuestion() = waitUntil("Android asks", ::asking)

    /** Its window has the focus, not the app's. */
    private fun asking(): Boolean {
        val focus = shell("dumpsys window").lines().filter { "mCurrentFocus" in it }.joinToString()
        return if (Build.VERSION.SDK_INT >= 30) "BiometricPrompt" in focus else "com.android.settings" in focus
    }

    private fun answer() {
        Thread.sleep(1_500) // it has the focus before its animation ends, and drops keys until then
        if (Build.VERSION.SDK_INT < 30) { // there its Cancel button can have the focus, and Enter would press it
            instrumentation.uiAutomation.rootInActiveWindow
                .findAccessibilityNodeInfosByViewId("com.android.settings:id/password_entry").single()
                .performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        shell("input text $PIN")
        shell("input keyevent 66")
    }

    private fun cancel() {
        Thread.sleep(1_500)
        shell("input keyevent 4")
        waitUntil("the question is closed") { !asking() }
    }

    private fun tap(id: Int) = rule.onNode(hasText(text(id)) and hasClickAction()).performClick()
    private fun waitFor(id: Int) = rule.waitUntilExactlyOneExists(hasText(text(id)), 10_000)
    private fun text(id: Int) = context.getString(id)

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue(what, System.currentTimeMillis() < end)
            rule.waitForIdle() // the screens stand still without it
            Thread.sleep(100)
        }
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { String(it.readBytes()) }
}

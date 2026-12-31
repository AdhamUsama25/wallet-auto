package app.walletauto

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * NFR-5. Locks the screens only: receiving, scanning and sending know nothing of it. Locked again each time the app
 * leaves the screen. One instance, so a rotation keeps the app open, and a new process starts locked.
 *
 * It asks for what unlocks the phone, so without a screen lock there is nothing to ask for and the app opens. Whoever
 * removed the screen lock had to know it. The option stays on, and works again with the next screen lock.
 */
@Singleton
class AppLock @Inject constructor(@ApplicationContext private val context: Context, private val settings: Settings) {
    private val keyguard = context.getSystemService(KeyguardManager::class.java)

    var on by mutableStateOf(settings.lockOn)
        private set
    var locked by mutableStateOf(on)
        private set

    /** The phone has a PIN, pattern or password. */
    val possible get() = keyguard.isDeviceSecure

    /** Since it was locked. A cancelled question does not come back by itself. */
    private var asked = false

    /** The open question, since Android 11. */
    private var prompt: CancellationSignal? = null

    /** Before Android 11 the question is a screen of its own over the app, which [answered] ends. */
    private var confirming = false
    private var turnOn: Boolean? = null

    /** The app left the screen, for whatever reason. */
    fun leave() {
        locked = on
        if (confirming) return
        asked = false
        prompt?.cancel()
        prompt = null
    }

    fun askOnce(confirm: (Intent) -> Unit) {
        if (!asked) ask(null, confirm)
    }

    /** Unlocks, and turns the lock on or off unless [turnOn] is null. [confirm] opens a screen for [answered]. */
    fun ask(turnOn: Boolean?, confirm: (Intent) -> Unit) {
        if (prompt != null) return
        asked = true
        val title = context.getString(R.string.lock_confirm)
        if (!possible) {
            if (turnOn != true) succeeded(turnOn)
        } else if (Build.VERSION.SDK_INT >= 30) {
            showPrompt(title, turnOn)
        } else {
            @Suppress("DEPRECATION") // its replacement cannot fall back to the screen lock on these versions
            val screen = keyguard.createConfirmDeviceCredentialIntent(title, null) ?: return
            this.turnOn = turnOn
            confirming = true
            confirm(screen)
        }
    }

    fun answered(yes: Boolean) {
        confirming = false
        if (yes) succeeded(turnOn)
        turnOn = null
    }

    @RequiresApi(30)
    private fun showPrompt(title: String, turnOn: Boolean?) {
        val signal = CancellationSignal()
        prompt = signal
        BiometricPrompt.Builder(context)
            .setTitle(title)
            .setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL)
            .build()
            .authenticate(signal, context.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                // An answer can arrive after leave(), which has locked the app again.
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (prompt === signal) succeeded(turnOn)
                    onAuthenticationError(0, null)
                }

                override fun onAuthenticationError(code: Int, message: CharSequence?) {
                    if (prompt === signal) prompt = null
                }
            })
    }

    private fun succeeded(turnOn: Boolean?) {
        if (turnOn != null) {
            settings.lockOn = turnOn
            on = turnOn
        }
        locked = false
    }
}

/** Instead of everything else, so it must say nothing about the cards. */
@Composable
fun LockScreen(onOpened: () -> Unit, onUnlock: () -> Unit) {
    LifecycleResumeEffect(Unit) {
        onOpened()
        onPauseOrDispose {}
    }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(32.dp),
            Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.lock_locked), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Button(onUnlock) { Text(stringResource(R.string.lock_unlock)) }
        }
    }
}

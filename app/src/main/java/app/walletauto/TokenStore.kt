package app.walletauto

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

private const val KEYSTORE = "AndroidKeyStore"
private const val IV_BYTES = 12

/**
 * The Wallet API token, encrypted with a key that never leaves the Android Keystore (NFR-1).
 * It has its own file, apart from [Settings], so that an export of the settings cannot include it.
 * Slow enough to keep off the main thread. One instance, so that no read falls between a new key and its token.
 */
@Singleton
class TokenStore(context: Context, name: String) {
    @Inject constructor(@ApplicationContext context: Context) : this(context, "token")

    /** The tests use another [name], so that no background refresh sends their made-up token to Wallet. */
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val keyName = "wallet_$name"

    /** True with [read] null means that the token was saved but its key is lost. */
    val exists get() = "token" in prefs

    /** Why there is no token to use, as a string resource, or null if there is one. */
    fun problem(): Int? = if (read() != null) null else if (exists) R.string.token_lost else R.string.token_missing

    /** Null if there is no token, or if it can no longer be decrypted: the user has to enter it again. */
    @Synchronized
    fun read(): String? = try {
        prefs.getString("token", null)?.let { stored ->
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            KeyStore.getInstance(KEYSTORE).apply { load(null) }.getKey(keyName, null)?.let { key ->
                val cipher = cipher()
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_BYTES))
                String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
            }
        }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) { // how the Keystore reports its own failures
        null
    } catch (_: IllegalArgumentException) { // damaged text
        null
    }

    /** False if the phone could not store it. A new key every time, so a broken old one cannot get in the way. */
    @SuppressLint("ApplySharedPref", "UseKtx") // the result of commit() is needed
    @Synchronized
    fun save(token: String): Boolean = try {
        val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(keyName, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
        val cipher = cipher()
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val bytes = cipher.iv + cipher.doFinal(token.toByteArray())
        prefs.edit().putString("token", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
    } catch (_: GeneralSecurityException) {
        false
    } catch (_: ProviderException) {
        false
    }

    @Synchronized
    fun delete() = prefs.edit(commit = true) { remove("token") }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")
}

/**
 * Drops what a paste can add (spaces, line breaks, invisible marks) and everything else a header cannot hold.
 * OkHttp would throw on those characters.
 */
fun cleanToken(typed: String) = typed.filter { it in '!'..'~' }

/** Only the last four characters, and none of a token too short to hide the rest. */
fun maskToken(token: String) = "••••••••" + if (token.length >= 16) token.takeLast(4) else ""

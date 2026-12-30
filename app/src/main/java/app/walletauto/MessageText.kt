package app.walletauto

import java.security.MessageDigest

// Ranges are spelled out because \d, \s and \p{...} match different characters on the JVM and on Android.
// Direction marks, then tatweel, then diacritics.
private val REMOVED = Regex("[\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\u0640\\u064B-\\u065F\\u0670]")
private val ALEF = Regex("[\\u0622\\u0623\\u0625\\u0671]")
private val SPACES = Regex("[ \\t\\r\\n\\u00A0\\u2000-\\u200A\\u202F]+")

/**
 * The one cleaning used by parsing, fingerprints and rules.
 * Changing it changes every fingerprint, so messages already handled could come back as new cards.
 */
fun normalize(text: String): String = text
    .replace(REMOVED, "") // before the spaces, so "a <mark> b" does not keep two of them
    .replace(ALEF, "\u0627")
    .map {
        when (it) {
            in '\u0660'..'\u0669' -> '0' + (it - '\u0660')
            in '\u06F0'..'\u06F9' -> '0' + (it - '\u06F0') // Persian keyboard digits
            else -> it
        }
    }
    .joinToString("")
    .replace(SPACES, " ")
    .trim()

/** SHA-256 in hex. [sentAt] is epoch milliseconds, and [normalizedText] comes from [normalize]. */
fun fingerprint(sender: String, sentAt: Long, normalizedText: String): String =
    sha256("$sender\n$sentAt\n$normalizedText")

/** SMS-11: identifies a reference number within one sender, account (its last four digits) and direction. */
fun refHash(sender: String, last4: String?, moneyOut: Boolean, refNumber: String): String =
    sha256("ref\n$sender\n${last4.orEmpty()}\n${if (moneyOut) "out" else "in"}\n$refNumber")

private fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()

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

/**
 * [normalize] for a regular expression that will run on normalized text. It keeps what the pattern means:
 * nothing is trimmed, a range such as "[أ-ي]" keeps its ends, and a quantifier keeps something to repeat.
 */
fun normalizePattern(pattern: String): String = buildString {
    var inClass = false
    var i = 0
    while (i < pattern.length) {
        val char = pattern[i++]
        val text = char.toString()
        val plain = normalize(text)
        when {
            char == '\\' && i < pattern.length && pattern[i].code < 128 -> append(char).append(pattern[i++])
            char == '\\' && i < pattern.length -> {} // the next character is not special, and may be replaced
            SPACES.matches(text) -> if (inClass || !endsWith(' ')) append(' ')
            inClass && pattern.startsWith("[:", i - 1) && pattern.indexOf(":]", i) > 0 -> {
                val end = pattern.indexOf(":]", i) + 2
                append(pattern, i - 1, end)
                i = end
            }
            inClass && ALEF.matches(text) -> if (endsWith('-')) append(char).append(plain) else append(plain).append(char)
            inClass && plain.isEmpty() -> append(char) // normalized text never has it, so it changes nothing
            plain.isEmpty() -> if (i < pattern.length && pattern[i] in "*+?{") append("(?:)")
            char == '[' && !inClass -> {
                inClass = true
                append(char)
                if (pattern.startsWith("^", i)) append(pattern[i++])
                if (pattern.startsWith("]", i)) append(pattern[i++]) // here it is a plain character
            }
            else -> {
                if (char == ']') inClass = false
                append(plain)
            }
        }
    }
}

/** SHA-256 in hex. [sentAt] is epoch milliseconds, and [normalizedText] comes from [normalize]. */
fun fingerprint(sender: String, sentAt: Long, normalizedText: String): String =
    sha256("$sender\n$sentAt\n$normalizedText")

/** SMS-11: identifies a reference number within one sender, account (its last four digits) and direction. */
fun refHash(sender: String, last4: String?, moneyOut: Boolean, refNumber: String): String =
    sha256("ref\n$sender\n${last4.orEmpty()}\n${if (moneyOut) "out" else "in"}\n$refNumber")

private fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()

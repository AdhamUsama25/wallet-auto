package app.walletauto

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

val DEFAULT_INSTAPAY_MARKERS = setOf("تحويل لحظي", "InstaPay", "IPN", "إنستاباي")

/** Read on every use, so an edit applies to the next message. */
class Settings @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var instaPayMarkers: Set<String>
        get() = prefs.getStringSet("instapay_markers", null)?.toSet() ?: DEFAULT_INSTAPAY_MARKERS
        set(value) = prefs.edit { putStringSet("instapay_markers", value) }

    /** The order of the review cards. */
    var oldestFirst: Boolean
        get() = prefs.getBoolean("oldest_first", false)
        set(value) = prefs.edit { putBoolean("oldest_first", value) }

    /** Messages that arrived before this are never imported. It is the first launch until something sets it. */
    var importStart: Long
        get() {
            if ("import_start" !in prefs) importStart = System.currentTimeMillis()
            return prefs.getLong("import_start", 0)
        }
        set(value) = prefs.edit { putLong("import_start", value) }

    /** When the last complete inbox scan started, or 0 if there was none. */
    var lastScan: Long
        get() = prefs.getLong("last_scan", 0)
        // Written before returning: old hashes are deleted next, and a scan from an older time would need them.
        set(value) = prefs.edit(commit = true) { putLong("last_scan", value) }
}

/**
 * Whether a message mentions InstaPay, ignoring case and the spelling differences [normalize] removes.
 * A marker inside a longer Latin word does not count: "IPN" is not in "SHIPNOW".
 */
fun isInstaPay(text: String, markers: Set<String>): Boolean {
    val normalized = normalize(text)
    return markers.map(::normalize).filter { it.isNotEmpty() }.any {
        Regex("(?<![A-Za-z0-9])${Regex.escape(it)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE).containsMatchIn(normalized)
    }
}

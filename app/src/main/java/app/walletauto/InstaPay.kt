package app.walletauto

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlin.time.Duration.Companion.days

val DEFAULT_INSTAPAY_MARKERS = setOf("تحويل لحظي", "InstaPay", "IPN", "إنستاباي")

/** Read on every use, so an edit applies to the next message. */
class Settings @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var instaPayMarkers: Set<String>
        get() = prefs.getStringSet("instapay_markers", null)?.toSet() ?: DEFAULT_INSTAPAY_MARKERS
        set(value) = prefs.edit { putStringSet("instapay_markers", value) }

    /** NFR-5. Only [AppLock] changes it. Written before returning, or the app could start unlocked after a crash. */
    var lockOn: Boolean
        get() = prefs.getBoolean("lock", false)
        set(value) = prefs.edit(commit = true) { putBoolean("lock", value) }

    /** The order of the review cards. */
    var oldestFirst: Boolean
        get() = prefs.getBoolean("oldest_first", false)
        set(value) = prefs.edit { putBoolean("oldest_first", value) }

    /** The same for the cards that are not recorded. */
    var notRecordedOldestFirst: Boolean
        get() = prefs.getBoolean("not_recorded_oldest_first", false)
        set(value) = prefs.edit { putBoolean("not_recorded_oldest_first", value) }

    /** Null once the user has closed its summary. Written before returning, so that it never counts a deleted card. */
    var resendRun: ResendRun?
        get() = prefs.getStringSet("resend_cards", null)?.let { cards ->
            ResendRun(cards.mapTo(mutableSetOf()) { it.toLong() }, prefs.getInt("resend_skipped", 0))
        }
        set(value) = prefs.edit(commit = true) {
            putStringSet("resend_cards", value?.cards?.mapTo(mutableSetOf()) { it.toString() })
            putInt("resend_skipped", value?.skipped ?: 0)
        }

    /** Null until [isSetUp] has decided. */
    val setupDone: Boolean?
        get() = if ("setup_done" in prefs) prefs.getBoolean("setup_done", false) else null

    /** Where the setup wizard goes on. */
    var setupStep: SetupStep
        get() = prefs.getString("setup_step", null).let { saved -> SetupStep.entries.find { it.name == saved } }
            ?: SetupStep.TOKEN
        set(value) = prefs.edit { putString("setup_step", value.name) }

    /**
     * Messages from before this moment are old, whatever an earlier version saved: it made no cards. Those that arrive
     * while the user is in the wizard are not.
     */
    fun startSetup() {
        if (setupDone == null) prefs.edit(commit = true) {
            putBoolean("setup_done", false)
            putLong("import_start", System.currentTimeMillis())
        }
    }

    fun finishSetup() = prefs.edit(commit = true) {
        putBoolean("setup_done", true)
        // The clock can have been ahead when the setup started, and nothing would be imported until that time.
        putLong("import_start", minOf(importStart, System.currentTimeMillis()))
    }

    /** Only for [InboxScan.importFrom], which says why there is a limit. Makes the next scan go back all the way. */
    fun importFrom(time: Long) = prefs.edit(commit = true) {
        val now = System.currentTimeMillis()
        putLong("import_start", time.coerceIn(now - 30.days.inWholeMilliseconds, now))
        putLong("last_scan", 0)
    }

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

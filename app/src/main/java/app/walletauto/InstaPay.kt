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

package app.walletauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Log
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Headers
import org.json.JSONException
import org.json.JSONObject
import retrofit2.Response

private const val CHANNEL = "sending paused"

/** Apart from the cards, whose notifications have no tag. */
private const val TAG = "sending paused"

/** Saved by name. [message] says what the user has to do. */
enum class PauseReason(val message: Int) {
    WRONG_TOKEN(R.string.paused_wrong_token),
    NO_ACCESS(R.string.paused_no_access),
    LIMIT_REACHED(R.string.paused_limit),
}

/**
 * Whether the queue may contact Wallet now. A pause lasts until the user has fixed its cause, a wait until its time is
 * over. Both are kept on disk, so neither ends early when the app or the phone restarts.
 */
@Singleton
class SendState(private val context: Context, name: String, private val now: () -> Long) {
    @Inject constructor(@ApplicationContext context: Context) : this(context, "sending", System::currentTimeMillis)

    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val manager = context.getSystemService(NotificationManager::class.java)

    private val reason =
        MutableStateFlow(prefs.getString("paused", null)?.let { saved -> PauseReason.entries.find { it.name == saved } })

    /** Null while the queue is not paused. */
    val paused: StateFlow<PauseReason?> = reason.asStateFlow()

    /** Notifies once for each new [why]. [stillApplies] is false if the refused token was replaced meanwhile. */
    @Synchronized
    fun pause(why: PauseReason, stillApplies: () -> Boolean) {
        if (reason.value == why || !stillApplies()) return
        prefs.edit(commit = true) { putString("paused", why.name) }
        reason.value = why
        showAlert()
    }

    /** Only for a new token or a successful connection test. A wait goes on. */
    @Synchronized
    fun resume() {
        prefs.edit(commit = true) { remove("paused") }
        reason.value = null
        manager.cancel(TAG, 0)
    }

    /** Does not shorten a longer wait. */
    @Synchronized
    fun waitFor(length: Duration) {
        if (length > waitLeft()) saveWait(length)
    }

    /** Zero if there is nothing to wait for. */
    @Synchronized
    fun waitLeft(): Duration {
        val length = prefs.getLong("wait_length", 0).milliseconds
        val left = (prefs.getLong("wait_end", 0) - now()).milliseconds
        if (left <= length) return left.coerceAtLeast(Duration.ZERO)
        saveWait(length) // the clock was moved back, so how much is left is not known
        return length
    }

    private fun saveWait(length: Duration) = prefs.edit(commit = true) {
        putLong("wait_length", length.inWholeMilliseconds)
        putLong("wait_end", now() + length.inWholeMilliseconds)
    }

    /**
     * Keeps what a 401, 403, 409 or 429 asks for, whichever request got it. [stillApplies] as in [pause]. Reads the body
     * of [response].
     */
    fun refused(response: Response<*>, stillApplies: () -> Boolean) {
        when (response.code()) {
            401 -> pause(PauseReason.WRONG_TOKEN, stillApplies)
            403 -> pause(PauseReason.NO_ACCESS, stillApplies)
            409, 429 -> waitFor(askedWait(response.headers(), response.errorBody()?.string().orEmpty(), now()))
        }
    }

    /** Only for a new pause, and after a restart of the phone, which removes notifications. */
    fun showAlert() {
        val text = context.getString((reason.value ?: return).message)
        try {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.paused_title), NotificationManager.IMPORTANCE_DEFAULT),
            )
            // Android ignores this if the user refused notifications. The banner in the app is still there.
            manager.notify(
                TAG,
                0,
                Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_card)
                    .setCategory(Notification.CATEGORY_ERROR)
                    .setContentTitle(context.getString(R.string.paused_title))
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setOnlyAlertOnce(true)
                    .setContentIntent(
                        PendingIntent.getActivity(
                            context,
                            -1, // no card has this number
                            openTokenIntent(context),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        ),
                    )
                    .build(),
            )
        } catch (e: RuntimeException) {
            Log.w("SendState", "Could not notify", e)
        }
    }
}

/**
 * How long a 409 or 429 asks to wait: the longer of `retry_after_minutes` in the [body] and Retry-After, as seconds or as
 * a date. Without a usable value 5 minutes, the example in Wallet's reference. At most 6 hours, so that a wrong value
 * cannot stop the queue for good.
 */
internal fun askedWait(headers: Headers, body: String, now: Long): Duration {
    val minutes = try {
        JSONObject(body).optDouble("retry_after_minutes").takeUnless { it.isNaN() }?.minutes
    } catch (_: JSONException) {
        null
    }
    val header = headers["Retry-After"]?.trim()?.toLongOrNull()?.seconds
        // Compared with the server's own clock if it says so, because the phone's may be wrong.
        ?: headers.getDate("Retry-After")?.let { (it.time - (headers.getDate("Date")?.time ?: now)).milliseconds }
    return listOfNotNull(minutes, header).filter { it.isPositive() }.maxOrNull()?.coerceAtMost(6.hours) ?: 5.minutes
}

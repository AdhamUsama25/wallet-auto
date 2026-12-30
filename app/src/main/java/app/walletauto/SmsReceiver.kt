package app.walletauto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony.Sms.Intents
import app.walletauto.data.WalletDao
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Android starts the app for this if needed. The manifest lets only the system call it. */
@AndroidEntryPoint
class SmsReceiver : BroadcastReceiver() {
    @Inject lateinit var messages: MessageIngest
    @Inject lateinit var notifications: CardNotifications
    @Inject lateinit var settings: Settings
    @Inject lateinit var dao: WalletDao

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intents.SMS_RECEIVED_ACTION) return
        val receivedAt = System.currentTimeMillis()
        val sms = incomingSms(intent) ?: return
        val pending = goAsync() // keeps the process alive until finish(), for about 10 seconds at most
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!isSetUp(settings, dao)) return@launch // it stays in the inbox for the first scan
                val cardId = messages.ingest(sms.sender, sms.text, sms.sentAt, receivedAt)
                if (cardId != null) {
                    notifications.show(listOf(cardId))
                    FeeSearchWorker.start(context) // last, so that it delays neither the card nor its notification
                }
            } finally {
                pending.finish()
            }
        }
    }
}

internal data class IncomingSms(val sender: String, val text: String, val sentAt: Long)

/**
 * The whole message, or null if [intent] holds none. Every field is read the way Android's SMS apps
 * fill `address`, `body` and `date_sent` in the inbox, so that a scan makes the same fingerprint.
 */
internal fun incomingSms(intent: Intent): IncomingSms? {
    // Null without any parts, and a part that cannot be decoded is null too.
    val parts = Intents.getMessagesFromIntent(intent)?.filterNotNull().orEmpty()
    val first = parts.firstOrNull() ?: return null
    return IncomingSms(
        sender = first.displayOriginatingAddress ?: return null,
        // The inbox stores a form feed as a line break.
        text = parts.joinToString("") { it.displayMessageBody.orEmpty() }.replace('\u000C', '\n'),
        sentAt = first.timestampMillis,
    )
}

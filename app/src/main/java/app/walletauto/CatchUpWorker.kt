package app.walletauto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony.Sms
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.walletauto.data.WalletDao
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Finds the messages that [SmsReceiver] missed. A failed scan needs no retry: the next one covers its time too. */
class CatchUpWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        // For a card that was accepted just before the app was killed, or that is waiting for its missing part.
        SyncWorker.start(applicationContext)
        EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java).inboxScan().run()
        FeeSearchWorker.start(applicationContext) // for the new cards, and for a search that was stopped by a pause
        return Result.success()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun inboxScan(): InboxScan
    }

    companion object {
        /** Scans now, and every 6 hours from the first call on. */
        fun start(context: Context) {
            val work = WorkManager.getInstance(context)
            // Not KEEP: a scan that was interrupted waits 30 seconds or more to retry, and would hold this one back.
            work.enqueueUniqueWork(
                "scan now",
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<CatchUpWorker>().build(),
            )
            work.enqueueUniquePeriodicWork(
                "scan every 6 hours",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<CatchUpWorker>(6, TimeUnit.HOURS).setInitialDelay(6, TimeUnit.HOURS).build(),
            )
        }
    }
}

/** WorkManager keeps the 6-hour schedule over a restart, but does not scan right after it. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        CatchUpWorker.start(context)
        SyncWorker.state(context).showAlert()
    }
}

/** Shared by every [InboxScan], because the scan on open and the 6-hour one are separate jobs in one process. */
private val oneAtATime = Mutex()

class InboxScan @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: WalletDao,
    private val messages: MessageIngest,
    private val settings: Settings,
    private val notifications: CardNotifications,
) {
    suspend fun run() = oneAtATime.withLock { withContext(Dispatchers.IO) { scan() } }

    /**
     * Imports from [time] on. The next scan goes back to it, and may find messages whose cards were answered. Only
     * their hashes stop those, and hashes are kept for 30 days, so an older [time] becomes 30 days ago. Existing cards
     * stay. Waits for a running scan, which would otherwise save its own time over this.
     */
    suspend fun importFrom(time: Long) = oneAtATime.withLock { withContext(Dispatchers.IO) { settings.importFrom(time) } }

    private suspend fun scan() {
        if (!isSetUp(settings, dao)) return // the scan at the end of the setup finds what arrives until then
        val startedAt = System.currentTimeMillis()
        val importStart = settings.importStart
        // Without a permission or a sender nothing is scanned, so the scan time must not move.
        if (!hasSmsPermission(context)) return
        val senders = dao.senders().first().filter { it.enabled }.map { it.address }
        if (senders.isEmpty()) return

        // minOf, or a scan made while the clock was ahead would stop every scan until that time comes.
        val from = scanStart(minOf(settings.lastScan, startedAt), importStart)
        val cursor = context.contentResolver.query(
            Sms.Inbox.CONTENT_URI,
            arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE_SENT, Sms.DATE),
            // DATE is when the phone got the message, which a delay on the network does not make older.
            "${Sms.DATE} >= ? AND ${Sms.ADDRESS} IN (${senders.joinToString { "?" }})",
            arrayOf(from.toString(), *senders.toTypedArray()),
            Sms.DATE,
        )
        checkNotNull(cursor) { "The inbox did not answer" } // not the same as an empty inbox
        val newCards = mutableListOf<Long>()
        try {
            cursor.use {
                while (it.moveToNext()) {
                    messages.ingest(it.getString(0), it.getString(1).orEmpty(), it.getLong(2), receivedAt = it.getLong(3))
                        ?.let(newCards::add)
                }
            }
        } finally {
            // Also when the scan is stopped halfway: the next one does not report these cards as new.
            withContext(NonCancellable) { notifications.show(newCards) }
        }

        // The start, not the end: a message may have arrived since the query.
        settings.lastScan = startedAt
        messages.deleteOldHashes(startedAt, nextScanStart = scanStart(startedAt, importStart))
    }
}

/** 24 hours early to cover messages that reached the inbox late. */
private fun scanStart(lastScan: Long, importStart: Long) = maxOf(lastScan - 24.hours.inWholeMilliseconds, importStart)

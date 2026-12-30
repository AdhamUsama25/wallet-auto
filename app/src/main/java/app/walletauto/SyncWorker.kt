package app.walletauto

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.walletauto.data.CardStatus
import app.walletauto.data.OutboxStatus
import app.walletauto.data.ReviewCard
import app.walletauto.data.WalletDao
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Sends accepted cards to Wallet. A card is SENDING from before its request leaves the phone until the answer is saved.
 * Without a clear answer it stays SENDING, and nothing here sends such a card again: Wallet may have recorded it.
 */
class RecordSender @Inject constructor(
    private val api: WalletApi,
    private val tokens: TokenStore,
    private val dao: WalletDao,
) {
    private enum class Next { NEXT_CARD, TRY_LATER, STOP }

    /** Tries each waiting card once, one at a time. Returns whether to try again later without the user. */
    suspend fun sendAll(): Boolean = withContext(Dispatchers.IO) {
        val token = tokens.read()
        var last = 0L
        var next = if (token != null) Next.NEXT_CARD else Next.STOP
        while (next == Next.NEXT_CARD) {
            ensureActive()
            // Stopping the worker halfway through a card would throw away an answer that is on its way.
            next = withContext(NonCancellable) {
                val card = dao.takeCardToSend(after = last)
                last = card?.id ?: last
                if (card != null) send(card, token!!) else Next.STOP
            }
        }
        next == Next.TRY_LATER
    }

    /** [card] is as it was before it became SENDING. */
    private suspend fun send(card: ReviewCard, token: String): Next {
        val items = dao.itemsToSend(card.id)
        val body = RecordsBody(items.map { it.payload })
        val response = try {
            api.createRecords(bearer(token), body)
        } catch (_: IOException) {
            if (!body.started) dao.setStatus(card.id, card.status) // there was no connection to send it on
            return Next.TRY_LATER
        }
        val code = response.code()
        when (code) {
            200, 207, 400 -> {}
            // Refused as a whole, by Wallet or by HourlyLimit, so nothing was recorded.
            401, 403, 409, 429 -> {
                dao.setStatus(card.id, card.status)
                // The first two need the user: another token, or a subscription.
                return if (code == 401 || code == 403) Next.STOP else Next.TRY_LATER
            }
            else -> return Next.TRY_LATER
        }
        val results = recordResults((response.body() ?: response.errorBody())?.string().orEmpty(), items.size)
        if (results == null && code != 400) return Next.TRY_LATER
        dao.inTransaction {
            if (results != null && results.all { it.id != null }) {
                dao.deleteCard(card.id, System.currentTimeMillis())
            } else {
                results?.forEachIndexed { index, result ->
                    dao.update(
                        items[index].copy(
                            status = if (result.id != null) OutboxStatus.SENT else OutboxStatus.FAILED,
                            walletRecordId = result.id,
                            lastError = result.error,
                        ),
                    )
                }
                dao.setStatus(card.id, if (code == 400) CardStatus.FAILED else CardStatus.PARTIAL)
            }
        }
        return Next.NEXT_CARD
    }
}

class SyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val sender = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java).recordSender()
        return if (sender.sendAll()) Result.retry() else Result.success()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun recordSender(): RecordSender
    }

    companion object {
        const val NAME = "send records"

        /** Sends what is waiting as soon as there is a connection, also after the app was closed. */
        fun start(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                NAME,
                // Not KEEP or APPEND: a run that waits to retry would hold this one back, and one that is just ending
                // would miss the new card. A run that is replaced still finishes the card it is sending.
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }
    }
}

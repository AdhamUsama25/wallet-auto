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
import app.walletauto.data.OutboxItem
import app.walletauto.data.OutboxStatus
import app.walletauto.data.ReviewCard
import app.walletauto.data.WalletDao
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import retrofit2.HttpException

/** Shared by every [RecordSender], because a replaced worker may still be finishing a card when the next one starts. */
private val oneRunAtATime = Mutex()

/** [OutboxItem.lastError] when a record in Wallet may or may not be this one, so only the user can tell. */
const val SIMILAR_RECORD = "similar_record_in_wallet"

/**
 * Sends accepted cards to Wallet. A card is SENDING from before its request leaves the phone until the answer is saved.
 * Without a clear answer it becomes VERIFYING, because Wallet may have recorded it, and is only sent again after two
 * searches did not find it (API-2).
 */
class RecordSender(
    private val api: WalletApi,
    private val tokens: TokenStore,
    private val dao: WalletDao,
    private val wait: suspend (Duration) -> Unit,
) {
    @Inject constructor(api: WalletApi, tokens: TokenStore, dao: WalletDao) : this(api, tokens, dao, { delay(it) })

    /**
     * Records of cards that were finished and deleted in this run, so that another card with the same account, second,
     * amount and texts is not taken for recorded too.
     */
    private val used = mutableSetOf<String>()

    private enum class Next {
        NEXT_CARD,
        /** Wallet may have recorded this card. */
        VERIFY,
        /** This card has to wait, but that says nothing about the others. */
        SKIP_CARD,
        TRY_LATER,
        STOP,
    }

    /** Tries each waiting card once, one at a time. Returns whether to try again later without the user. */
    suspend fun sendAll(): Boolean = oneRunAtATime.withLock {
        withContext(Dispatchers.IO) { tokens.read()?.let { sendAll(it) } ?: false }
    }

    private suspend fun sendAll(token: String): Boolean {
        dao.verifyInterruptedCards()
        var last = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            // Stopping the worker halfway through a card would throw away an answer that is on its way.
            val (card, sent) = withContext(NonCancellable) {
                dao.takeCardToSend(after = last)?.let { it to send(it, token) }
            } ?: break
            last = card.id
            val next = if (sent == Next.VERIFY) verify(card, token) else sent
            // An unclear answer may well be about all of Wallet, so the other new cards wait.
            if (next != Next.NEXT_CARD) return next != Next.STOP
        }
        // After the new cards, so that one that can never be verified does not hold them back.
        var later = false
        for (card in dao.cardsToVerify()) {
            when (verify(card, token)) {
                Next.NEXT_CARD -> {}
                Next.VERIFY, Next.SKIP_CARD -> later = true
                Next.TRY_LATER -> return true
                Next.STOP -> return false
            }
        }
        return later
    }

    /** The card is already SENDING. [card] is as it was before that. */
    private suspend fun send(card: ReviewCard, token: String): Next {
        val items = dao.itemsToSend(card.id)
        val body = RecordsBody(items.map { it.payload })
        val response = try {
            api.createRecords(bearer(token), body)
        } catch (_: IOException) {
            if (body.started) return unclear(card)
            dao.setStatus(card.id, card.status) // there was no connection to send it on
            return Next.TRY_LATER
        }
        val code = response.code()
        when (code) {
            200, 207, 400 -> {}
            // Refused as a whole, by Wallet or by HourlyLimit, so nothing was recorded.
            401, 403, 409, 429 -> {
                dao.setStatus(card.id, card.status)
                return refused(code)
            }
            else -> return unclear(card)
        }
        val text = try {
            (response.body() ?: response.errorBody())?.string().orEmpty()
        } catch (_: IOException) {
            return unclear(card)
        }
        val results = recordResults(text, items.size)
        if (results == null && code != 400) return unclear(card)
        results?.mapNotNullTo(used) { it.id }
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

    private suspend fun unclear(card: ReviewCard): Next {
        dao.setStatus(card.id, CardStatus.VERIFYING)
        return Next.VERIFY
    }

    /** The first two need the user: another token, or a subscription. */
    private fun refused(code: Int) = if (code == 401 || code == 403) Next.STOP else Next.TRY_LATER

    /**
     * Looks a VERIFYING card up in Wallet, and sends once more only what two searches did not find. Until both have
     * succeeded it stays VERIFYING. Safe to stop at any point: the next run starts over with the first search.
     */
    private suspend fun verify(card: ReviewCard, token: String): Next {
        val items = dao.itemsToSend(card.id)
        val wanted = items.map { walletRecord(JSONObject(it.payload)) }
        val taken = used + dao.confirmedRecordIds()
        val records = mutableMapOf<String?, WalletRecord>() // of both searches: what was seen once is recorded
        var found = emptyList<WalletRecord?>()
        for (pause in listOf(5.seconds, 10.seconds)) {
            wait(pause)
            val answer = try {
                // One search covers the fee too: it has the account and the time of its transaction.
                api.recordsLike(wanted.first(), token) ?: return Next.SKIP_CARD
            } catch (e: HttpException) {
                return if (e.code() in listOf(401, 403, 409, 429)) refused(e.code()) else Next.SKIP_CARD
            } catch (_: IOException) {
                return Next.TRY_LATER
            } catch (_: JSONException) {
                return Next.SKIP_CARD
            }
            answer.filter { it.id !in taken }.associateByTo(records) { it.id }
            found = matchRecords(wanted, records.values)
            if (null !in found) break
        }
        val others = records.values - found.filterNotNull().toSet()
        val doubtful = wanted.filterIndexed { index, item -> found[index] == null && others.any(item::looksLike) }
        return withContext(NonCancellable) {
            dao.inTransaction {
                if (null !in found) {
                    dao.deleteCard(card.id, System.currentTimeMillis())
                } else {
                    items.forEachIndexed { index, item ->
                        val id = found[index]?.id
                        if (id != null) {
                            dao.update(item.copy(status = OutboxStatus.SENT, walletRecordId = id, lastError = null))
                        } else if (wanted[index] in doubtful) {
                            dao.update(item.copy(status = OutboxStatus.FAILED, lastError = SIMILAR_RECORD))
                        }
                    }
                    dao.setStatus(card.id, if (doubtful.isEmpty()) CardStatus.SENDING else CardStatus.FAILED)
                }
            }
            found.mapNotNullTo(used) { it?.id }
            if (null !in found || doubtful.isNotEmpty()) Next.NEXT_CARD
            else send(card.copy(status = CardStatus.VERIFYING), token)
        }
    }
}

/** For each of the [wanted] records the one of [records] that it became, or null. One record is never used twice. */
fun matchRecords(wanted: List<WalletRecord>, records: Collection<WalletRecord>): List<WalletRecord?> {
    val free = records.toMutableList()
    return wanted.map { item -> free.find(item::matches)?.also { free.remove(it) } }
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

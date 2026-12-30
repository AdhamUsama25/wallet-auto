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
import java.util.concurrent.TimeUnit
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
import retrofit2.Response

/** Shared by every [RecordSender], because a replaced worker may still be finishing a card when the next one starts. */
private val oneRunAtATime = Mutex()

/**
 * Why an item is not in Wallet, for [OutboxItem.lastError]: [code], then a space and Wallet's own words if it gave any.
 * In the order of [errorOf].
 */
enum class SendError(val code: String, val message: Int) {
    /** Sending the same again is of no use. */
    REFUSED("refused", R.string.error_refused),
    /** Wallet failed, and may have recorded it. Search before sending it again. */
    UNCLEAR("unclear", R.string.error_unclear),
    /** A record in Wallet may or may not be this one, so only the user can tell. */
    SIMILAR_RECORD("similar_record_in_wallet", R.string.error_similar);

    fun with(detail: String?) = if (detail == null) code else "$code ${cut(detail, MOST_CHARACTERS)}"
}

/** The error in [lastError] and Wallet's own words. Those are for the screen only, never for a log. */
fun sendError(lastError: String): Pair<SendError, String?> {
    val error = SendError.entries.find { it.code == lastError.substringBefore(' ') }
        ?: return SendError.REFUSED to lastError // saved before there were codes
    return error to lastError.substringAfter(' ', "").ifEmpty { null }
}

/**
 * What decides how a card with these [items] may be sent again. SIMILAR_RECORD comes from the two searches that also
 * settled the other item, so it wins over an older UNCLEAR.
 */
fun errorOf(items: List<OutboxItem>): SendError? = items.mapNotNull { it.lastError }.maxOfOrNull { sendError(it).first }

/**
 * Sends accepted cards to Wallet. A card is SENDING from before its request leaves the phone until the answer is saved.
 * Without a clear answer it becomes VERIFYING, because Wallet may have recorded it, and is only sent again after two
 * searches did not find it (API-2).
 */
class RecordSender(
    private val api: WalletApi,
    private val tokens: TokenStore,
    private val dao: WalletDao,
    private val state: SendState,
    private val wait: suspend (Duration) -> Unit,
) {
    @Inject constructor(api: WalletApi, tokens: TokenStore, dao: WalletDao, state: SendState) :
        this(api, tokens, dao, state, { delay(it) })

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
            blocked()?.let { return it != Next.STOP }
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

    /** Checked before every card and every search: a list refresh can also be told to stop or to wait. */
    private fun blocked(): Next? = when {
        state.paused.value != null -> Next.STOP
        state.waitLeft().isPositive() -> Next.TRY_LATER
        else -> null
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
                return refused(response, token)
            }
            else -> return unclear(card)
        }
        val text = try {
            (response.body() ?: response.errorBody())?.string().orEmpty()
        } catch (_: IOException) {
            return unclear(card)
        }
        val error = if (code == 400) errorOf(text) else null
        if (error == "limit_exceeded") { // about the account and not this card, and nothing was recorded
            dao.setStatus(card.id, card.status)
            state.pause(PauseReason.LIMIT_REACHED) { tokens.read() == token }
            return Next.STOP
        }
        val results = recordResults(text, items.size)
            ?: if (code == 400) items.map { RecordResult(null, error) } else return unclear(card)
        results.mapNotNullTo(used) { it.id }
        // Everything in a 400 is a client error. Any other failure than that is as unclear as a 500.
        fun refused(result: RecordResult) = result.id == null && (code == 400 || result.clientError)
        val done = results.all { it.id != null }
        val needsUser = results.any(::refused)
        dao.inTransaction {
            if (done) {
                dao.keepFoundFees(card.id, all = true)
                dao.deleteCard(card.id, System.currentTimeMillis())
            } else {
                results.forEachIndexed { index, result ->
                    dao.update(
                        items[index].copy(
                            status = when {
                                result.id != null -> OutboxStatus.SENT
                                needsUser -> OutboxStatus.FAILED
                                else -> OutboxStatus.QUEUED
                            },
                            walletRecordId = result.id,
                            lastError = when {
                                result.id != null -> null
                                refused(result) -> SendError.REFUSED.with(result.error)
                                else -> SendError.UNCLEAR.with(result.error)
                            },
                        ),
                    )
                }
                if (needsUser) dao.leaveToUser(card.id) else dao.setStatus(card.id, CardStatus.VERIFYING)
            }
        }
        return if (done || needsUser) Next.NEXT_CARD else Next.VERIFY
    }

    private suspend fun unclear(card: ReviewCard): Next {
        dao.setStatus(card.id, CardStatus.VERIFYING)
        return Next.VERIFY
    }

    /** A 401 or 403 needs the user: another token, or a subscription. A 409 or 429 needs time. */
    private fun refused(response: Response<*>, token: String): Next {
        state.refused(response) { tokens.read() == token }
        return if (response.code() == 401 || response.code() == 403) Next.STOP else Next.TRY_LATER
    }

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
            blocked()?.let { return it }
            val answer = try {
                // One search covers the fee too: it has the account and the time of its transaction.
                api.recordsLike(wanted.first(), token) ?: return Next.SKIP_CARD
            } catch (e: HttpException) {
                return if (e.code() in listOf(401, 403, 409, 429)) refused(e.response()!!, token) else Next.SKIP_CARD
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
                    dao.keepFoundFees(card.id, all = true)
                    dao.deleteCard(card.id, System.currentTimeMillis())
                } else {
                    items.forEachIndexed { index, item ->
                        val id = found[index]?.id
                        if (id != null) {
                            dao.update(item.copy(status = OutboxStatus.SENT, walletRecordId = id, lastError = null))
                        } else if (wanted[index] in doubtful) {
                            dao.update(item.copy(status = OutboxStatus.FAILED, lastError = SendError.SIMILAR_RECORD.code))
                        }
                    }
                    if (doubtful.isEmpty()) dao.setStatus(card.id, CardStatus.SENDING) else dao.leaveToUser(card.id)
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
        val app = dependencies(applicationContext)
        if (!app.recordSender().sendAll()) return Result.success()
        if (!app.sendState().waitLeft().isPositive()) return Result.retry()
        start(applicationContext) // replaces this run by one at the time Wallet asked for
        return Result.success()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun recordSender(): RecordSender
        fun sendState(): SendState
    }

    companion object {
        const val NAME = "send records"

        private fun dependencies(context: Context) =
            EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)

        fun state(context: Context): SendState = dependencies(context).sendState()

        /**
         * Sends what is waiting as soon as there is a connection and Wallet's waiting time is over, also after the app
         * was closed.
         */
        fun start(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                NAME,
                // Not KEEP or APPEND: a run that waits to retry would hold this one back, and one that is just ending
                // would miss the new card. A run that is replaced still finishes the card it is sending.
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInitialDelay(state(context).waitLeft().inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    .build(),
            )
        }
    }
}

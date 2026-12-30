package app.walletauto

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.walletauto.data.FeeCard
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import java.math.BigDecimal
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import retrofit2.HttpException

/** FEE-7: what the record of the fee in a message would look like. [time] is in whole seconds, as records are sent. */
data class WantedFee(val accountId: String, val amountMinor: Long, val time: Instant) {
    /** Exactly 10 minutes before still counts, and so does the second of the message itself. */
    val from: Instant get() = time.minus(10, ChronoUnit.MINUTES)

    /** Another account, amount or time makes another key, so an older result no longer counts. */
    val key get() = "$accountId $amountMinor $time"

    /**
     * ponytail: any record with this amount counts, because nothing in Wallet tells a fee from a purchase. The user
     * decides, so a rare wrong warning does no harm.
     */
    fun isIn(records: Collection<WalletRecord>) = records.any {
        it.accountId == accountId && it.amount.compareTo(BigDecimal.valueOf(amountMinor, 2)) == 0 && it.time in from..time
    }
}

/** Null while there is nothing to compare: no account, an amount in another currency than the account's, or money in. */
internal fun wantedFee(fee: FeeCard, items: List<WalletCacheItem>): WantedFee? {
    val (card, message) = fee
    val account = card.accountId ?: return null
    val currency = if (card.amountMinor == null) message.currency else card.currency
    val amount = card.amountMinor ?: message.amountMinor
    if (amount >= 0 || differ(currency, currencyOf(items, account))) return null
    return WantedFee(account, amount, Instant.ofEpochMilli(card.occurredAt).truncatedTo(ChronoUnit.SECONDS))
}

/** [recorded] are the cards to warn about, and [toSearch] is what Wallet was not asked about yet. */
data class FeeChecks(val recorded: Set<Long>, val toSearch: Set<String>)

/** Follows every edit, and every record that is accepted, so the warning is never older than the card. */
fun WalletDao.feeChecks(): Flow<FeeChecks> = combine(feeCards(), acceptedRecords(), walletItems()) { cards, accepted, items ->
    val records = if (cards.isEmpty()) emptyList() else accepted.map { walletRecord(JSONObject(it)) }
    val wanted = cards.mapNotNull { fee -> wantedFee(fee, items)?.let { fee.message to it } }
    FeeChecks(
        wanted.filter { (message, fee) -> message.found && message.searchedFor == fee.key || fee.isIn(records) }
            .mapTo(mutableSetOf()) { it.first.cardId },
        wanted.filter { (message, fee) -> message.searchedFor != fee.key }
            .mapTo(mutableSetOf()) { (message, fee) -> "${message.cardId} ${fee.key}" },
    )
}.flowOn(Dispatchers.Default)

/**
 * Call it in the transaction that deletes an accepted card, before that. Its records are in Wallet, with [all] every one
 * of them, but the search for a fee may have been made before they were.
 */
suspend fun WalletDao.keepFoundFees(cardId: Long, all: Boolean) {
    val cards = feeCardsNow().ifEmpty { return }
    val records = recordsOf(cardId, all).map { walletRecord(JSONObject(it)) }
    val items = walletItemsNow()
    for (card in cards) {
        val wanted = wantedFee(card, items) ?: continue
        if (wanted.isIn(records)) save(card.message.copy(searchedFor = wanted.key, found = true))
    }
}

/** Asks Wallet once about each fee message. Apart from [RecordSender], so that neither holds the other back. */
class FeeSearch @Inject constructor(
    private val api: WalletApi,
    private val tokens: TokenStore,
    private val dao: WalletDao,
    private val state: SendState,
) {
    /** Returns whether to try again later without the user. */
    suspend fun run(): Boolean = withContext(Dispatchers.IO) {
        val token = tokens.read() ?: return@withContext false
        var later = false
        for (card in dao.feeCardsNow()) {
            val wanted = wantedFee(card, dao.walletItemsNow()) ?: continue
            if (card.message.searchedFor == wanted.key) continue
            if (state.paused.value != null) return@withContext false
            if (state.waitLeft().isPositive()) return@withContext true
            val records = try {
                // Whatever its source: the user may have typed the fee into Wallet.
                api.recordsBetween(wanted.accountId, wanted.from, wanted.time, token, source = null)
            } catch (e: HttpException) {
                when (e.code()) {
                    401, 403, 409, 429 -> {
                        state.refused(e.response()!!) { tokens.read() == token }
                        return@withContext e.code() == 409 || e.code() == 429
                    }
                    400, 404 -> emptyList() // the same question would be refused again
                    else -> null
                }
            } catch (_: IOException) {
                return@withContext true
            } catch (_: JSONException) {
                null
            }
            if (records == null) later = true else save(card.card.id, wanted, wanted.isIn(records))
        }
        later
    }

    /** Not if the card was changed meanwhile, or if [keepFoundFees] found the fee after Wallet had answered. */
    private suspend fun save(cardId: Long, wanted: WantedFee, found: Boolean) = dao.inTransaction {
        val card = dao.feeCardsNow().find { it.card.id == cardId } ?: return@inTransaction
        if (wantedFee(card, dao.walletItemsNow()) != wanted || card.message.searchedFor == wanted.key) return@inTransaction
        dao.save(card.message.copy(searchedFor = wanted.key, found = found))
    }
}

class FeeSearchWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val app = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java)
        if (!app.feeSearch().run()) return Result.success()
        if (!SyncWorker.state(applicationContext).waitLeft().isPositive()) return Result.retry()
        start(applicationContext) // replaces this run by one at the time Wallet asked for
        return Result.success()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun feeSearch(): FeeSearch
    }

    companion object {
        const val NAME = "search fees"

        /** As soon as there is a connection and Wallet's waiting time is over, also after the app was closed. */
        fun start(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                NAME,
                ExistingWorkPolicy.REPLACE, // as in [SyncWorker.start]. A search that is stopped is only made again.
                OneTimeWorkRequestBuilder<FeeSearchWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInitialDelay(SyncWorker.state(context).waitLeft().inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    .build(),
            )
        }
    }
}

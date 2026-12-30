package app.walletauto

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.walletauto.data.WalletDao
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import retrofit2.HttpException

/** The local copy of Wallet's accounts, categories and labels. Read it with [WalletDao.choices]. */
class WalletLists @Inject constructor(
    private val api: WalletApi,
    private val tokens: TokenStore,
    private val dao: WalletDao,
    private val state: SendState,
) {
    /** Anything but [TokenCheck.OK] leaves the old copy unchanged. */
    suspend fun refresh(): TokenCheck = withContext(Dispatchers.IO) {
        val token = tokens.read() ?: return@withContext TokenCheck.NO_TOKEN
        try {
            dao.replaceWalletCache(api.lists(token)) // only after every page has loaded
            TokenCheck.OK
        } catch (e: HttpException) {
            state.refused(e.response()!!) { tokens.read() == token } // the queue would get the same answer
            tokenCheck(e.code())
        } catch (_: IOException) {
            TokenCheck.NO_CONNECTION
        } catch (_: JSONException) {
            TokenCheck.ERROR
        }
    }
}

class WalletListsWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val lists = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java).walletLists()
        return when (lists.refresh()) {
            TokenCheck.NO_CONNECTION, TokenCheck.SYNCING, TokenCheck.ERROR -> Result.retry()
            else -> Result.success() // the others need the user, so trying again before tomorrow is of no use
        }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun walletLists(): WalletLists
    }

    companion object {
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Once a day from the first call on. */
        fun startDaily(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "refresh lists daily",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WalletListsWorker>(1, TimeUnit.DAYS).setConstraints(online).build(),
            )
        }

        /** For a new token, which can belong to another Wallet account. */
        fun refreshNow(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "refresh lists now",
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<WalletListsWorker>().setConstraints(online).build(),
            )
        }
    }
}

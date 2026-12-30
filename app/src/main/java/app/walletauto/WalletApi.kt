package app.walletauto

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.create
import retrofit2.http.GET
import retrofit2.http.Header

/** Without the slash at the end, and with one at the start of a path, Retrofit would drop "/wallet". */
const val WALLET_URL = "https://rest.budgetbakers.com/wallet/"

interface WalletApi {
    /** [authorization] is a parameter because a token is checked before it is saved. See [bearer]. */
    @GET("v1/api/accounts")
    suspend fun accounts(@Header("Authorization") authorization: String): Response<Unit>
}

fun bearer(token: String) = "Bearer $token"

/** Never add a logging interceptor: headers hold the token and bodies hold financial records. */
fun walletApi(url: String = WALLET_URL, client: OkHttpClient = OkHttpClient()): WalletApi = Retrofit.Builder()
    .baseUrl(url)
    // A redirect could lead to another server, and only this one may be contacted (NFR-3).
    .client(client.newBuilder().followRedirects(false).callTimeout(30, TimeUnit.SECONDS).build())
    .build()
    .create()

enum class TokenCheck(val message: Int) {
    OK(R.string.token_ok),
    WRONG_TOKEN(R.string.token_wrong),
    NO_ACCESS(R.string.token_no_access),
    SYNCING(R.string.token_syncing),
    NO_CONNECTION(R.string.token_no_connection),
    ERROR(R.string.token_error),
}

suspend fun WalletApi.check(token: String): TokenCheck = try {
    when (accounts(bearer(token)).code()) {
        200 -> TokenCheck.OK
        401 -> TokenCheck.WRONG_TOKEN
        403 -> TokenCheck.NO_ACCESS
        409 -> TokenCheck.SYNCING
        else -> TokenCheck.ERROR
    }
} catch (_: IOException) {
    TokenCheck.NO_CONNECTION
}

@Module
@InstallIn(SingletonComponent::class)
object WalletApiModule {
    @Provides
    @Singleton
    fun api() = walletApi()
}

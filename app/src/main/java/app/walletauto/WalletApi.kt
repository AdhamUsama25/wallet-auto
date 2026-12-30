package app.walletauto

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import app.walletauto.data.CacheKind
import app.walletauto.data.WalletCacheItem
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONException
import org.json.JSONObject
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.create
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path
import retrofit2.http.Query

/** Without the slash at the end, and with one at the start of a path, Retrofit would drop "/wallet". */
const val WALLET_URL = "https://rest.budgetbakers.com/wallet/"

interface WalletApi {
    /** [authorization] is a parameter because a token is checked before it is saved. See [bearer]. */
    @GET("v1/api/accounts")
    suspend fun accounts(@Header("Authorization") authorization: String): Response<Unit>

    /** [list] is "accounts", "categories" or "labels". */
    @GET("v1/api/{list}")
    suspend fun page(
        @Header("Authorization") authorization: String,
        @Path("list") list: String,
        @Query("offset") offset: Int,
        @Query("limit") limit: Int = 200, // the most the API allows
    ): Response<ResponseBody>
}

fun bearer(token: String) = "Bearer $token"

/** Waiting in the queue does not count towards the call timeout. Never add a logging interceptor: headers hold the token and bodies hold financial records. */
fun walletApi(
    url: String = WALLET_URL,
    client: OkHttpClient = OkHttpClient(),
    hourlyLimit: HourlyLimit = HourlyLimit(),
): WalletApi = Retrofit.Builder()
    .baseUrl(url)
    // A redirect could lead to another server, and only this one may be contacted (NFR-3).
    .client(
        client.newBuilder()
            .followRedirects(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .dispatcher(Dispatcher().apply { maxRequests = 1 }) // the queue: one request at a time (API-4)
            .apply { interceptors().add(0, hourlyLimit) }
            .build(),
    )
    .build()
    .create()

/**
 * Answers 429 like Wallet itself, without contacting it, once [limit] requests were sent within an hour (API-4).
 * ponytail: the count is in memory, so it restarts with the app, and then Wallet's own 429 is what stops it.
 */
class HourlyLimit(private val limit: Int = 300, private val nanoTime: () -> Long = System::nanoTime) : Interceptor {
    private val sent = ArrayDeque<Long>()

    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val hour = TimeUnit.HOURS.toNanos(1)
        val wait = synchronized(sent) {
            val now = nanoTime()
            while (sent.isNotEmpty() && now - sent.first() >= hour) sent.removeFirst()
            if (sent.size < limit) {
                sent.addLast(now)
                null
            } else {
                hour - (now - sent.first())
            }
        } ?: return chain.proceed(chain.request())
        return okhttp3.Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(429)
            .message("Hourly limit")
            .header("Retry-After", (TimeUnit.NANOSECONDS.toSeconds(wait) + 1).toString())
            .body("".toResponseBody())
            .build()
    }
}

enum class TokenCheck(val message: Int) {
    OK(R.string.token_ok),
    WRONG_TOKEN(R.string.token_wrong),
    NO_ACCESS(R.string.token_no_access),
    SYNCING(R.string.token_syncing),
    NO_CONNECTION(R.string.token_no_connection),
    ERROR(R.string.token_error),
    NO_TOKEN(R.string.token_missing),
}

suspend fun WalletApi.check(token: String): TokenCheck = try {
    tokenCheck(accounts(bearer(token)).code())
} catch (_: IOException) {
    TokenCheck.NO_CONNECTION
}

fun tokenCheck(code: Int) = when (code) {
    200 -> TokenCheck.OK
    401 -> TokenCheck.WRONG_TOKEN
    403 -> TokenCheck.NO_ACCESS
    409 -> TokenCheck.SYNCING
    else -> TokenCheck.ERROR
}

/**
 * Every account, category and label, archived ones included.
 * Throws [HttpException], [IOException] or [JSONException] if any page fails, so there is never half a list.
 */
suspend fun WalletApi.lists(token: String): List<WalletCacheItem> =
    CacheKind.entries.flatMap { kind ->
        val list = when (kind) {
            CacheKind.ACCOUNT -> "accounts"
            CacheKind.CATEGORY -> "categories"
            CacheKind.LABEL -> "labels"
        }
        val items = mutableMapOf<String, WalletCacheItem>() // by ID: a change in Wallet can repeat an item on the next page
        var offset: Int? = 0
        while (offset != null) {
            val response = page(bearer(token), list, offset)
            val body = response.body()
            if (response.code() != 200 || body == null) throw HttpException(response)
            val json = JSONObject(body.string())
            val array = json.getJSONArray(list)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val id = item.getString("id")
                items[id] = WalletCacheItem(
                    kind,
                    id,
                    name = item.optString("name"),
                    currency = item.optString("currencyCode").ifEmpty { null },
                    archived = item.optBoolean("archived"),
                )
            }
            val next = if (json.isNull("nextOffset")) null else json.getInt("nextOffset")
            if (next != null && next <= offset) throw JSONException("nextOffset does not move on")
            offset = next
        }
        items.values
    }

@Module
@InstallIn(SingletonComponent::class)
object WalletApiModule {
    @Provides
    @Singleton
    fun api() = walletApi()
}

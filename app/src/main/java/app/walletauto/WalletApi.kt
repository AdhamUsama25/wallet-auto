package app.walletauto

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import app.walletauto.data.CacheKind
import app.walletauto.data.WalletCacheItem
import java.io.IOException
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import org.json.JSONException
import org.json.JSONObject
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.create
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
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

    /** [recordsBetween] reads the answer. */
    @GET("v1/api/records")
    suspend fun records(
        @Header("Authorization") authorization: String,
        @Query("accountId") accountId: String,
        @Query("recordDate") recordDate: List<String>, // up to two conditions, and both apply
        @Query("offset") offset: Int,
        @Query("limit") limit: Int = 200,
        @Query("source") source: String? = "rest",
    ): Response<ResponseBody>

    /** [recordResults] reads the answer. */
    @POST("v1/api/records")
    suspend fun createRecords(
        @Header("Authorization") authorization: String,
        @Body records: RecordsBody,
        @Query("returnData") returnData: Boolean = false, // the IDs are enough, without a copy of each record
    ): Response<ResponseBody>
}

/** Joins the [payloads] as they are: parsing them would turn the amounts into Double. */
class RecordsBody(payloads: List<String>) : RequestBody() {
    private val json = payloads.joinToString(",", "[", "]").toByteArray()

    /** While this is false, Wallet cannot have received the records. */
    @Volatile
    var started = false
        private set

    override fun contentType() = "application/json".toMediaType()
    override fun contentLength() = json.size.toLong()

    /**
     * Stops OkHttp from sending the records a second time by itself after a drop, a 408 or a 503.
     * retryOnConnectionFailure(false) would not cover the 503, and would give up on a server's other addresses.
     */
    override fun isOneShot() = true

    override fun writeTo(sink: BufferedSink) {
        started = true
        sink.write(json)
    }
}

/** [id] is null if the record was not created. With [clientError] sending it again as it is would fail again. */
data class RecordResult(val id: String?, val error: String? = null, val clientError: Boolean = false)

/** One result for each of the [count] records sent, in the order they were sent. Null if the answer leaves any doubt. */
fun recordResults(body: String, count: Int): List<RecordResult>? = try {
    val array = JSONObject(body).getJSONArray("results")
    val byIndex = (0 until array.length()).map(array::getJSONObject).associate { item ->
        val id = if (item.isNull("id")) "" else item.getString("id")
        val success = item.getBoolean("success")
        if (success == id.isEmpty()) throw JSONException("Only a created record has an ID")
        item.getInt("inputIndex") to
            if (success) RecordResult(id)
            else RecordResult(null, item.optString("error").ifEmpty { null }, item.optString("errorType") == "client_error")
    }
    if (array.length() == count && byIndex.keys == (0 until count).toSet()) List(count, byIndex::getValue) else null
} catch (_: JSONException) {
    null
}

/** The "error" of a refusal that has no results, or null. */
fun errorOf(body: String): String? = try {
    JSONObject(body).optString("error").ifEmpty { null }
} catch (_: JSONException) {
    null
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
            // A new connection each time. One kept from before can be dead, for example after a change from mobile data to
            // Wi-Fi, and records that were lost on it could not be told from records that arrived.
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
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
        everyPage(list) { offset -> page(bearer(token), list, offset) }.map { item ->
            WalletCacheItem(
                kind,
                item.getString("id"),
                name = item.optString("name"),
                currency = item.optString("currencyCode").ifEmpty { null },
                archived = item.optBoolean("archived"),
            )
        }
    }

/** The items under [key] of every page, each ID once: a change in Wallet can repeat an item on the next page. */
private suspend fun everyPage(key: String, page: suspend (offset: Int) -> Response<ResponseBody>): Collection<JSONObject> {
    val items = mutableMapOf<String, JSONObject>()
    var offset: Int? = 0
    while (offset != null) {
        val response = page(offset)
        val body = response.body()
        if (response.code() != 200 || body == null) throw HttpException(response)
        val json = JSONObject(body.string())
        val array = json.getJSONArray(key)
        for (i in 0 until array.length()) array.getJSONObject(i).let { items[it.getString("id")] = it }
        val next = if (json.isNull("nextOffset")) null else json.getInt("nextOffset")
        if (next != null && next <= offset) throw JSONException("nextOffset does not move on")
        offset = next
    }
    return items.values
}

/** A record as it was sent, without [id], or as Wallet returns it. */
data class WalletRecord(
    val id: String?, val accountId: String, val amount: BigDecimal, val time: Instant, val counterParty: String,
    val note: String,
) {
    /** All that tells two transactions apart, except their texts. */
    fun looksLike(other: WalletRecord) =
        accountId == other.accountId && amount.compareTo(other.amount) == 0 && time == other.time

    fun matches(other: WalletRecord) = looksLike(other) && counterParty == other.counterParty && note == other.note
}

/** Throws [JSONException] if anything needed to compare it is missing or unreadable. */
fun walletRecord(json: JSONObject): WalletRecord {
    fun text(key: String) = if (json.isNull(key)) "" else json.getString(key).trim()
    return try {
        WalletRecord(
            text("id").ifEmpty { null },
            json.getString("accountId"),
            // From the text. Android's JSONObject goes through Double, which keeps 15 digits exactly.
            BigDecimal(json.getJSONObject("amount").get("value").toString()),
            // Sent in whole seconds.
            OffsetDateTime.parse(json.getString("recordDate")).toInstant().truncatedTo(ChronoUnit.SECONDS),
            text("counterParty"),
            text("note"),
        )
    } catch (_: DateTimeException) {
        throw JSONException("Unreadable recordDate")
    } catch (_: NumberFormatException) {
        throw JSONException("Unreadable amount")
    }
}

/**
 * Every record in Wallet from this API in the account and the second of [record]. The amount and the texts are left for
 * [WalletRecord.matches], so that a value Wallet writes in another form is not taken for a missing record.
 * Null while Wallet is syncing, because a record may still be on its way (API-3).
 * Throws [HttpException], [IOException] or [JSONException] if any page fails, so "not found" is never a guess.
 */
suspend fun WalletApi.recordsLike(record: WalletRecord, token: String): List<WalletRecord>? =
    recordsBetween(record.accountId, record.time, record.time, token)

/**
 * [recordsLike] for every second from [first] to [last], both included. [source] is "rest" for the records of this API,
 * or null for all.
 */
suspend fun WalletApi.recordsBetween(
    accountId: String, first: Instant, last: Instant, token: String, source: String? = "rest",
): List<WalletRecord>? {
    val times = listOf("gte.$first", "lt.${last.plusSeconds(1)}")
    var syncing = false
    val found = everyPage("records") { offset ->
        records(bearer(token), accountId, times, offset, source = source).also {
            if (it.headers()["X-Sync-In-Progress"]?.trim().equals("true", ignoreCase = true)) syncing = true
        }
    }
    if (syncing) return null
    return found.map(::walletRecord).onEach { if (it.id == null) throw JSONException("A record without an ID") }
}

@Module
@InstallIn(SingletonComponent::class)
object WalletApiModule {
    @Provides
    @Singleton
    fun api() = walletApi()
}

package app.walletauto

import app.walletauto.data.CacheKind
import app.walletauto.data.WalletCacheItem
import java.io.IOException
import java.net.ServerSocket
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException

class WalletApiTest {
    @get:Rule
    val server = MockWebServer()

    private fun check(response: MockResponse, token: String = "made-up"): TokenCheck {
        server.enqueue(response)
        return runBlocking { walletApi(server.url("/wallet/").toString()).check(token) }
    }

    @Test
    fun `asks for the accounts under the wallet path with the token`() {
        assertEquals(TokenCheck.OK, check(MockResponse().setBody("""{"accounts":[]}""")))
        val request = server.takeRequest()
        assertEquals("GET /wallet/v1/api/accounts HTTP/1.1", request.requestLine)
        assertEquals("Bearer made-up", request.getHeader("Authorization"))
        assertTrue(WALLET_URL.startsWith("https://") && WALLET_URL.endsWith("/wallet/"))
    }

    @Test
    fun `tells the answers apart`() {
        assertEquals(TokenCheck.WRONG_TOKEN, check(MockResponse().setResponseCode(401)))
        assertEquals(TokenCheck.NO_ACCESS, check(MockResponse().setResponseCode(403)))
        assertEquals(TokenCheck.SYNCING, check(MockResponse().setResponseCode(409).setBody("{}")))
        assertEquals(TokenCheck.ERROR, check(MockResponse().setResponseCode(500)))
        assertEquals(TokenCheck.entries.size, TokenCheck.entries.distinctBy { it.message }.size)
    }

    @Test
    fun `reports no connection`() {
        assertEquals(TokenCheck.NO_CONNECTION, check(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)))
        val closedPort = ServerSocket(0).use { it.localPort }
        assertEquals(
            TokenCheck.NO_CONNECTION,
            runBlocking { walletApi("http://localhost:$closedPort/wallet/").check("made-up") },
        )
    }

    @Test
    fun `does not follow a redirect`() {
        val redirect = MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere"))
        assertEquals(TokenCheck.ERROR, check(redirect))
        assertEquals(1, server.requestCount)
    }

    private fun api(limit: HourlyLimit = HourlyLimit()) = walletApi(server.url("/wallet/").toString(), hourlyLimit = limit)

    private fun answer(vararg bodies: String) = bodies.forEach { server.enqueue(MockResponse().setBody(it)) }

    @Test
    fun `reads every page of the three lists`() {
        answer(
            """{"accounts":[{"id":"a1","name":"CIB","currencyCode":"EGP","archived":false}],"nextOffset":1}""",
            """{"accounts":[{"id":"a2","name":"Old","currencyCode":"USD","archived":true}],"nextOffset":2}""",
            """{"accounts":[{"id":"a2","name":"Old","currencyCode":"USD","archived":true},{"id":"a3","name":"نقد"}]}""",
            """{"categories":[{"id":"c1","name":"Food"}]}""",
            """{"labels":[]}""",
        )
        assertEquals(
            listOf(
                WalletCacheItem(CacheKind.ACCOUNT, "a1", "CIB", "EGP"),
                WalletCacheItem(CacheKind.ACCOUNT, "a2", "Old", "USD", archived = true),
                WalletCacheItem(CacheKind.ACCOUNT, "a3", "نقد"),
                WalletCacheItem(CacheKind.CATEGORY, "c1", "Food"),
            ),
            runBlocking { api().lists("made-up") },
        )
        val paths = List(5) { server.takeRequest().path!!.removePrefix("/wallet/v1/api/") }
        assertEquals(
            listOf("accounts?offset=0", "accounts?offset=1", "accounts?offset=2", "categories?offset=0", "labels?offset=0")
                .map { "$it&limit=200" },
            paths,
        )
    }

    @Test
    fun `a failed second page fails the whole load`() {
        val first = """{"accounts":[{"id":"a1","name":"CIB"}],"nextOffset":1}"""
        answer(first)
        server.enqueue(MockResponse().setResponseCode(500))
        assertThrows(HttpException::class.java) { runBlocking { api().lists("made-up") } }
        answer(first, first) // the same nextOffset again would never end
        assertThrows(org.json.JSONException::class.java) { runBlocking { api().lists("made-up") } }
    }

    @Test(timeout = 10_000)
    fun `requests started together run one after the other`() {
        repeat(2) { server.enqueue(MockResponse().setBodyDelay(500, TimeUnit.MILLISECONDS).setBody("{}")) }
        runBlocking {
            val api = api()
            val both = List(2) { async(Dispatchers.IO) { api.page(bearer("made-up"), "labels", 0).code() } }
            server.takeRequest()
            assertEquals(null, server.takeRequest(300, TimeUnit.MILLISECONDS)) // the first is still being answered
            assertEquals(listOf(200, 200), both.awaitAll())
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `stays within the hourly limit`() {
        var now = 0L
        val api = api(HourlyLimit(2) { now })
        answer("{}", "{}", "{}")
        fun code() = runBlocking { api.accounts(bearer("made-up")) }
        assertEquals(listOf(200, 200, 429), List(3) { code().code() })
        assertEquals("3601", code().headers()["Retry-After"])
        assertEquals(2, server.requestCount)
        now = TimeUnit.HOURS.toNanos(1)
        assertEquals(200, code().code())
    }

    private fun create(api: WalletApi, vararg payloads: String) =
        runBlocking { api.createRecords(bearer("made-up"), RecordsBody(payloads.toList())) }

    @Test
    fun `sends the records exactly as they were stored`() {
        answer("{}")
        create(api(), """{"amount":{"value":-1250.00},"note":"تحويل"}""", """{"amount":{"value":-1.25}}""")
        val request = server.takeRequest()
        assertEquals("POST /wallet/v1/api/records?returnData=false HTTP/1.1", request.requestLine)
        assertEquals("Bearer made-up", request.getHeader("Authorization"))
        assertEquals("application/json", request.getHeader("Content-Type"))
        assertEquals("""[{"amount":{"value":-1250.00},"note":"تحويل"},{"amount":{"value":-1.25}}]""", request.body.readUtf8())
    }

    @Test
    fun `knows whether the records may have left the phone`() {
        fun started(api: WalletApi): Boolean {
            val body = RecordsBody(listOf("{}"))
            assertThrows(IOException::class.java) { runBlocking { api.createRecords(bearer("made-up"), body) } }
            return body.started
        }
        val closedPort = ServerSocket(0).use { it.localPort }
        assertFalse("no server", started(walletApi("http://localhost:$closedPort/wallet/")))
        assertFalse("no such name", started(walletApi("http://wallet.invalid/wallet/")))
        val noTls = server.url("/wallet/").toString().replace("http:", "https:")
        assertFalse("no secure connection", started(walletApi(noTls)))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertTrue("dropped before the answer", started(api()))
    }

    @Test
    fun `every request has its own connection`() {
        val api = api()
        answer("{}", "{}")
        repeat(2) { create(api, "{}") }
        assertEquals(listOf(0, 0), List(2) { server.takeRequest().sequenceNumber })
    }

    /** OkHttp repeats a request by itself in some of these cases. */
    @Test(timeout = 20_000)
    fun `records are never sent twice by OkHttp itself`() {
        val again = MockResponse().setHeader("Retry-After", "0")
        val cases = listOf(
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_REQUEST_BODY),
            MockResponse().setBody("x".repeat(1000)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            again.clone().setResponseCode(503),
            again.clone().setResponseCode(408),
        )
        for (case in cases) {
            val api = api()
            answer("{}")
            runBlocking { api.accounts(bearer("made-up")) }
            server.enqueue(case)
            val before = server.requestCount
            // With nothing more to answer, a second request would run into the timeout of this test.
            try {
                assertTrue(create(api, "{}").code() in listOf(408, 503))
            } catch (_: IOException) {
            }
            assertEquals(case.toString(), before + 1, server.requestCount)
        }
    }

    @Test
    fun `reads one result for each record`() {
        fun read(vararg items: String, count: Int = 2) = recordResults("""{"results":[${items.joinToString(",")}]}""", count)
        val main = """{"inputIndex":0,"success":true,"id":"r1"}"""
        val fee = """{"inputIndex":1,"success":true,"id":"r2"}"""
        val failed = """{"inputIndex":1,"success":false,"error":"No such category","errorType":"client_error"}"""

        assertEquals(listOf(RecordResult("r1"), RecordResult("r2")), read(main, fee))
        assertEquals("by index, not by place", listOf(RecordResult("r1"), RecordResult("r2")), read(fee, main))
        assertEquals(listOf(RecordResult("r1"), RecordResult(null, "No such category", clientError = true)), read(failed, main))
        assertEquals(listOf(RecordResult(null)), read("""{"inputIndex":0,"success":false,"id":null}""", count = 1))

        assertNull("missing", read(main))
        assertNull("repeated", read(main, main))
        assertNull("one too many", read(main, fee, fee))
        assertNull("out of range", read(main, fee.replace("1,", "2,")))
        assertNull("no index", read(main, """{"success":true,"id":"r2"}"""))
        for (id in listOf("", ""","id":null""", ""","id":""""")) {
            assertNull("created without an ID", read(main, """{"inputIndex":1,"success":true$id}"""))
        }
        assertNull("failed, but with an ID", read(main, """{"inputIndex":1,"success":false,"id":"r2"}"""))
        assertNull(read("1", "2"))
        for (body in listOf("", "<html>", "[]", "{}", """{"results":{}}""")) assertNull(recordResults(body, 1))
    }

    @Test
    fun `only a client error is certain to fail again`() {
        for ((type, certain) in listOf("client_error" to true, "server_error" to false, "new_type" to false)) {
            val body = """{"results":[{"inputIndex":0,"success":false,"errorType":"$type"}]}"""
            assertEquals(type, certain, recordResults(body, 1)!!.single().clientError)
        }
        assertEquals("limit_exceeded", errorOf("""{"error":"limit_exceeded","message":"Maximum reached"}"""))
        for (body in listOf("", "Forbidden", "[]", "{}", """{"error":""}""")) assertNull(body, errorOf(body))
    }

    @Test
    fun `waits as long as Wallet asks, within limits`() {
        val now = Instant.parse("2026-12-30T12:00:00Z").toEpochMilli()
        fun wait(retryAfter: String? = null, body: String = "", date: String? = null) = askedWait(
            Headers.Builder().apply {
                retryAfter?.let { add("Retry-After", it) }
                date?.let { add("Date", it) }
            }.build(),
            body, now,
        )
        fun minutes(value: String) = wait(body = """{"error":"init_sync_in_progress","retry_after_minutes":$value}""")

        assertEquals(60.seconds, wait("60"))
        assertEquals(90.seconds, wait(" 90 "))
        assertEquals(7.minutes, minutes("7"))
        assertEquals(7.minutes, minutes("\"7\""))
        assertEquals(30.seconds, minutes("0.5"))
        assertEquals("the longer one", 7.minutes, wait("60", """{"retry_after_minutes":7}"""))

        assertEquals(2.minutes, wait("Wed, 30 Dec 2026 12:02:00 GMT"))
        assertEquals("by Wallet's own clock", 1.minutes, wait("Wed, 30 Dec 2026 15:02:00 GMT", date = "Wed, 30 Dec 2026 15:01:00 GMT"))

        for (useless in listOf(null, "", "soon", "0", "-5", "1.5", "99999999999999999999", "Wed, 30 Dec 2026 11:00:00 GMT")) {
            assertEquals("$useless", 5.minutes, wait(useless))
        }
        for (useless in listOf("null", "0", "-3", "\"soon\"", "\"NaN\"", "{}")) assertEquals(useless, 5.minutes, minutes(useless))
        for (body in listOf("<html>", "[]", "{}")) assertEquals(body, 5.minutes, wait(body = body))

        for (huge in listOf("9000000", "9223372036854775807", "Fri, 30 Dec 2095 12:00:00 GMT")) assertEquals(huge, 6.hours, wait(huge))
        for (huge in listOf("1e300", "99999999999999999999")) assertEquals(huge, 6.hours, minutes(huge))
        val limited = Headers.headersOf("Retry-After", "3601")
        assertEquals("what HourlyLimit answers", 3601.seconds, askedWait(limited, "", now))
    }

    private fun record(
        id: String?, value: Any = "-0.50", time: String = "2026-12-28T12:05:00Z", party: String? = "InstaPay",
        note: String? = "InstaPay fee · ref a1", account: String = "a1",
    ): String {
        fun text(key: String, text: String?) = if (text == null) "" else ""","$key":"$text""""
        return """{"accountId":"$account","amount":{"value":$value},"recordDate":"$time"""" +
            text("id", id) + text("counterParty", party) + text("note", note) + "}"
    }

    private fun read(json: String) = walletRecord(JSONObject(json))
    private fun search(api: WalletApi = api()) = runBlocking { api.recordsLike(read(record(null)), "made-up") }

    @Test
    fun `searches the account and the second of the record on every page`() {
        answer("""{"records":[${record("r1")}],"nextOffset":200}""", """{"records":[${record("r1")},${record("r2")}]}""")
        assertEquals(listOf("r1", "r2"), search()!!.map { it.id })
        for (offset in listOf("0", "200")) {
            val url = server.takeRequest().requestUrl!!
            assertEquals("/wallet/v1/api/records", url.encodedPath)
            assertEquals(setOf("accountId", "recordDate", "offset", "limit", "source"), url.queryParameterNames)
            assertEquals(listOf("a1", offset, "200", "rest"), listOf("accountId", "offset", "limit", "source").map(url::queryParameter))
            assertEquals(listOf("gte.2026-12-28T12:05:00Z", "lt.2026-12-28T12:05:01Z"), url.queryParameterValues("recordDate"))
        }
    }

    @Test
    fun `a search gives nothing while Wallet is syncing`() {
        val first = """{"records":[${record("r1")}],"nextOffset":200}"""
        for (value in listOf("true", "True", "TRUE")) {
            server.enqueue(MockResponse().setBody("""{"records":[]}""").setHeader("X-Sync-In-Progress", value))
            assertNull(search())
            server.enqueue(MockResponse().setBody(first).setHeader("x-sync-in-progress", value))
            answer("""{"records":[]}""")
            assertNull("on the first of two pages", search())
        }
        server.enqueue(MockResponse().setBody("""{"records":[]}""").setHeader("X-Sync-In-Progress", "false"))
        assertEquals(emptyList<WalletRecord>(), search())
    }

    @Test
    fun `a failed or unreadable search is never an empty one`() {
        val first = """{"records":[${record("r1")}],"nextOffset":200}"""
        for (code in listOf(204, 302, 400, 401, 404, 409, 429, 500)) {
            server.enqueue(MockResponse().setResponseCode(code))
            assertThrows("$code", HttpException::class.java) { search() }
            answer(first)
            server.enqueue(MockResponse().setResponseCode(code))
            assertThrows("$code on the second page", HttpException::class.java) { search() }
        }
        val unreadable = listOf(
            "", "<html>", "{}", """{"records":null}""", """{"records":[{"id":"r1"}]}""",
            """{"records":[${record("")}]}""", """{"records":[${record(null)}]}""",
            """{"records":[${record("r1", time = "yesterday")}]}""", """{"records":[${record("r1", value = "\"much\"")}]}""",
        )
        for (body in unreadable) {
            answer(body)
            assertThrows(body, JSONException::class.java) { search() }
        }
        server.enqueue(MockResponse().setBody(first).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertThrows(IOException::class.java) { search() }
    }

    @Test
    fun `knows a record again in the form Wallet returns it`() {
        val sent = read(record(null))
        for (value in listOf("-0.5", "-0.500", "-5e-1", "\"-0.50\"")) assertTrue(value, read(record("r1", value)).matches(sent))
        for (time in listOf("2026-12-28T12:05:00.000Z", "2026-12-28T14:05:00+02:00")) {
            assertTrue(time, read(record("r1", time = time)).matches(sent))
        }
        assertTrue(read(record("r1", note = null, party = null)).matches(read(record(null, note = "", party = ""))))
        val others = listOf(
            record("r1", "0.5"), record("r1", "-0.51"), record("r1", "-0.5000001"), record("r1", account = "a2"),
            record("r1", time = "2026-12-28T12:05:01Z"), record("r1", party = null), record("r1", note = "InstaPay fee · ref b2"),
        )
        for (other in others) assertFalse(other, read(other).matches(sent))
        assertEquals(Instant.parse("2026-12-28T12:05:00Z"), sent.time)
    }

    @Test
    fun `one record is found for one item only`() {
        val main = read(record(null, party = null, note = "ref a1"))
        val fee = read(record(null))
        val recordedMain = main.copy(id = "r1")
        val recordedFee = fee.copy(id = "r2")
        assertEquals(listOf(recordedMain, null), matchRecords(listOf(main, fee), listOf(recordedMain)))
        assertEquals(listOf(null, recordedFee), matchRecords(listOf(main, fee), listOf(recordedFee)))
        assertEquals(listOf(recordedMain, recordedFee), matchRecords(listOf(main, fee), listOf(recordedFee, recordedMain)))
        assertEquals("twins", listOf(recordedFee, null), matchRecords(listOf(fee, fee), listOf(recordedFee)))
    }

    @Test
    fun `cleans a pasted token and masks it`() {
        val pasted = " \u200Fabcdefghij\r\nklmnopqrst\u00A0\t"
        assertEquals("abcdefghijklmnopqrst", cleanToken(pasted))
        assertEquals("", cleanToken(" رمز\n"))
        assertEquals(TokenCheck.OK, check(MockResponse(), cleanToken(pasted)))
        assertEquals("••••••••qrst", maskToken(cleanToken(pasted)))
        assertEquals("••••••••", maskToken("short"))
    }
}

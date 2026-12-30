package app.walletauto

import app.walletauto.data.CacheKind
import app.walletauto.data.WalletCacheItem
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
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

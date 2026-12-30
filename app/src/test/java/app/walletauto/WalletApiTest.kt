package app.walletauto

import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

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

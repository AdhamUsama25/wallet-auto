package app.walletauto

import android.content.Context
import android.util.Base64
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.security.KeyStore
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val OLD = "madeUpOldToken000000001111"
private const val NEW = "madeUpNewToken000000002222"

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class TokenScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = TokenStore(context, "test_token")
    private val state = testSendState(context)

    /** The answer of the fake server, or null for no connection. The app allows no cleartext, so nothing is really sent. */
    private var answer: Int? = 200
    private var sent: String? = null
    private val api = walletApi(
        client = OkHttpClient.Builder().addInterceptor { chain ->
            sent = chain.request().header("Authorization")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("")
                .code(answer ?: throw IOException("offline")).body("{}".toResponseBody()).build()
        }.build(),
    )

    @Before
    @After
    fun clear() {
        store.delete()
    }

    @Test
    fun savesOnlyATokenThatWalletAccepts() {
        state.pause(PauseReason.WRONG_TOKEN) { true }
        show()
        rule.onNodeWithText(text(R.string.token_check_save)).assertIsNotEnabled()
        rule.onNode(hasSetTextAction()).performTextInput(" $OLD\n")

        for ((code, message) in listOf(
            401 to R.string.token_wrong,
            403 to R.string.token_no_access,
            409 to R.string.token_syncing,
            null to R.string.token_no_connection,
        )) {
            answer = code
            tap(R.string.token_check_save)
            waitFor(text(message))
            assertFalse(store.exists)
            assertEquals(PauseReason.WRONG_TOKEN, state.paused.value)
        }

        answer = 200
        tap(R.string.token_check_save)
        waitFor(text(R.string.token_ok))
        waitFor(maskToken(OLD))
        assertNull("sending goes on", state.paused.value)
        assertEquals("Bearer $OLD", sent)
        assertEquals(OLD, TokenStore(context, "test_token").read())
        rule.onNode(hasText(OLD, substring = true)).assertDoesNotExist()
    }

    @Test
    fun replacesTestsAndDeletes() {
        assertTrue(store.save(OLD))
        show()
        waitFor(maskToken(OLD))

        tap(R.string.token_replace)
        rule.onNode(hasSetTextAction()).performTextInput(NEW)
        answer = 401
        tap(R.string.token_check_save)
        waitFor(text(R.string.token_wrong))
        assertEquals(OLD, store.read()) // a failed replacement keeps the old one

        answer = 200
        tap(R.string.token_check_save)
        waitFor(maskToken(NEW))
        assertEquals(NEW, store.read())

        answer = null
        tap(R.string.token_test)
        waitFor(text(R.string.token_no_connection))
        assertEquals("Bearer $NEW", sent)

        state.pause(PauseReason.NO_ACCESS) { true }
        answer = 403
        tap(R.string.token_test)
        waitFor(text(R.string.token_no_access))
        assertEquals(PauseReason.NO_ACCESS, state.paused.value)
        answer = 200
        tap(R.string.token_test)
        waitFor(text(R.string.token_ok))
        assertNull(state.paused.value)

        tap(R.string.token_delete)
        rule.onNode(hasText(text(R.string.token_delete)) and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntilExactlyOneExists(hasSetTextAction(), 5_000)
        assertFalse(store.exists)
    }

    @Test
    fun asksAgainWhenTheKeyIsLost() {
        assertTrue(store.save(OLD))
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("wallet_test_token")
        assertNull(store.read())
        show()
        waitFor(text(R.string.token_lost))
        rule.onNode(hasSetTextAction()).performTextInput(NEW)
        tap(R.string.token_check_save)
        waitFor(maskToken(NEW))
        assertEquals(NEW, store.read())
    }

    @Test
    fun anotherKeyOrDamagedDataReadsAsNoToken() {
        val prefs = context.getSharedPreferences("test_token", Context.MODE_PRIVATE)
        assertTrue(store.save(OLD))
        val old = prefs.getString("token", null)
        assertTrue(store.save(NEW)) // makes a new key
        for (damaged in listOf(old, "", "AAAA", "not base64!")) {
            prefs.edit().putString("token", damaged).commit()
            assertNull(store.read())
        }
    }

    @Test
    fun keepsNoPlainTextInAppStorage() {
        assertTrue(store.save(OLD))
        val files = context.dataDir.walk().filter { it.isFile }.toList()
        assertTrue(files.any { it.name == "test_token.xml" })
        for (file in files) {
            val content = String(file.readBytes(), Charsets.ISO_8859_1)
            assertFalse(file.path, OLD in content)
            assertFalse(file.path, Base64.encodeToString(OLD.toByteArray(), Base64.NO_WRAP).take(20) in content)
        }
    }

    private fun show() {
        val viewModel = TokenViewModel(context, store, api, state)
        rule.setContent { TokenScreen(viewModel = viewModel) }
        rule.waitUntil(5_000) { viewModel.loaded }
    }

    private fun waitFor(text: String) = rule.waitUntilExactlyOneExists(hasText(text), 5_000)
    private fun tap(id: Int) = rule.onNodeWithText(text(id)).performClick()
    private fun text(id: Int) = context.getString(id)
}

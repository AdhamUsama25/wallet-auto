package app.walletauto

import android.content.Context
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.CacheKind
import app.walletauto.data.WalletDatabase
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "lists-test.db"

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class WalletListsTest {
    @get:Rule
    val rule = createComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = TokenStore(context, "test_token")
    private val db by lazy { WalletDatabase.open(context, NAME) }

    /** Answers by list and offset, or a dropped connection for anything missing. Nothing is really sent. */
    private var pages = mapOf<String, String>()
    private var code = 200
    private val state = testSendState(context)
    private val api = walletApi(
        client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = pages[url.pathSegments.last() + url.queryParameter("offset")] ?: throw IOException("offline")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody()).build()
        }.build(),
    )
    private val lists by lazy { WalletLists(api, store, db.dao(), state) }

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        assertTrue(store.save("madeUpToken0000000000003333"))
        pages = mapOf(
            "accounts0" to """{"accounts":[{"id":"a1","name":"CIB","currencyCode":"EGP"}],"nextOffset":1}""",
            "accounts1" to """{"accounts":[{"id":"a2","name":"Closed","archived":true}],"nextOffset":2}""",
            "accounts2" to """{"accounts":[{"id":"a3","name":"Cash"}]}""",
            "categories0" to """{"categories":[{"id":"c1","name":"Food"}]}""",
            "labels0" to """{"labels":[{"id":"l1","name":"Home"},{"id":"l2","name":"Work"}]}""",
        )
        assertEquals(TokenCheck.OK, runBlocking { lists.refresh() })
    }

    @After
    fun close() {
        store.delete()
        db.close()
        context.deleteDatabase(NAME)
    }

    private fun names(kind: CacheKind) = runBlocking { db.dao().choices(kind).first().map { it.name } }

    @Test
    fun failureOnPageTwoKeepsTheOldCopy() {
        assertEquals(listOf("Cash", "CIB"), names(CacheKind.ACCOUNT))
        pages = mapOf("accounts0" to """{"accounts":[{"id":"new","name":"New"}],"nextOffset":1}""")
        assertEquals(TokenCheck.NO_CONNECTION, runBlocking { lists.refresh() })
        assertEquals(listOf("Cash", "CIB"), names(CacheKind.ACCOUNT))
        assertEquals(listOf("Home", "Work"), names(CacheKind.LABEL))
        store.delete()
        assertEquals(TokenCheck.NO_TOKEN, runBlocking { lists.refresh() })
    }

    /** The queue would get the same answer. A list that loads does not end a pause. */
    @Test
    fun aRefusedRefreshAlsoStopsTheQueue() {
        fun refresh() = runBlocking { lists.refresh() }
        for ((answer, expected) in listOf(401 to PauseReason.WRONG_TOKEN, 403 to PauseReason.NO_ACCESS)) {
            code = answer
            refresh()
            assertEquals(expected, state.paused.value)
        }
        code = 200
        assertEquals(TokenCheck.OK, refresh())
        assertEquals(PauseReason.NO_ACCESS, state.paused.value)
        state.resume()

        code = 500
        refresh()
        assertEquals(Duration.ZERO, state.waitLeft())
        code = 409
        pages = mapOf("accounts0" to """{"retry_after_minutes":7}""")
        assertEquals(TokenCheck.SYNCING, refresh())
        assertTrue(state.waitLeft() in 6.minutes..7.minutes)
        assertEquals(null, state.paused.value)
        assertEquals(listOf("Cash", "CIB"), names(CacheKind.ACCOUNT))
    }

    @Test
    fun accountPickerWorksOfflineWithoutArchived() {
        pages = emptyMap()
        var picked: String? = null
        val viewModel = PickerViewModel(db.dao(), lists)
        rule.setContent { SinglePicker(CacheKind.ACCOUNT, null, { picked = it }, {}, viewModel) }
        rule.waitUntilExactlyOneExists(hasText("CIB"), 5_000)
        rule.onNodeWithText("Closed").assertDoesNotExist()
        rule.onNodeWithText("CIB").performTouchInput { swipeDown(endY = bottom + 900) }
        rule.waitUntilExactlyOneExists(hasText(context.getString(R.string.token_no_connection)), 5_000)
        rule.onNodeWithText("CIB").performClick()
        rule.runOnIdle { assertEquals("a1", picked) }
    }

    @Test
    fun labelsPickerReturnsEveryTickedLabel() {
        var picked: Set<String>? = null
        val viewModel = PickerViewModel(db.dao(), lists)
        rule.setContent { LabelsPicker(setOf("l1"), { picked = it }, {}, viewModel) }
        rule.waitUntilExactlyOneExists(hasText("Work"), 5_000)
        rule.onNodeWithText("Work").performClick()
        rule.onNodeWithText(context.getString(R.string.picker_done)).performClick()
        rule.runOnIdle { assertEquals(setOf("l1", "l2"), picked) }
    }
}

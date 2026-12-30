package app.walletauto

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.CardStatus
import app.walletauto.data.OutboxItem
import app.walletauto.data.OutboxKind
import app.walletauto.data.OutboxStatus
import app.walletauto.data.ReviewCard
import app.walletauto.data.SmsMessage
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletDatabase
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "not-recorded-test.db"
private const val SENT = 1_798_000_000_000

/** What the buttons lead to in Wallet is in [SyncWorkerTest]. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class NotRecordedScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = TokenStore(context, "test_token")
    private lateinit var db: WalletDatabase
    private lateinit var state: SendState
    private var viewModel by mutableStateOf<NotRecordedViewModel?>(null)
    private var opened: String? = null

    @Before
    fun open() {
        clearSettings()
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        state = testSendState(context)
        store.save("madeUpToken0000000000004444")
        rule.setContent { viewModel?.let { NotRecordedScreen({ route -> opened = route }, { opened = "review" }, it) } }
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(NAME)
        state.resume()
        store.delete()
        clearSettings()
    }

    private fun clearSettings() = Settings(context).run {
        resendRun = null
        notRecordedOldestFirst = false
    }

    @Test
    fun everyStateShowsItsReasonAndOnlyWhatIsAllowed() {
        val refused = SendError.REFUSED.with("No such category")
        val unclear = SendError.UNCLEAR.with("internal")
        val similar = SendError.SIMILAR_RECORD.code
        val edit = R.string.review_edit
        val delete = R.string.token_delete
        val retry = R.string.retry
        val cases = listOf(
            Case(CardStatus.FAILED, refused, null, listOf(R.string.error_refused), listOf(edit, delete, retry)),
            Case(CardStatus.FAILED, refused, unclear, listOf(R.string.error_unclear, R.string.retry_before_edit), listOf(delete, retry)),
            Case(CardStatus.FAILED, similar, null, listOf(R.string.error_similar), listOf(edit, delete, retry)),
            Case(CardStatus.PARTIAL, "", refused, listOf(R.string.part_main_sent, R.string.error_refused), listOf(edit, delete, retry)),
            Case(CardStatus.PARTIAL, refused, "", listOf(R.string.part_fee_sent, R.string.error_refused), listOf(edit, delete, retry)),
            Case(CardStatus.QUEUED, null, null, listOf(R.string.waiting_queued), listOf(edit, delete)),
            Case(CardStatus.SENDING, null, null, listOf(R.string.waiting_sending), emptyList()),
            Case(CardStatus.VERIFYING, null, null, listOf(R.string.waiting_verifying), emptyList()),
        )
        show()
        waitFor(R.string.not_recorded_empty)
        for (case in cases) {
            val id = add("SHOP", case.status, case.main, case.fee)
            waitFor("SHOP")
            for (reason in case.reasons) reach(text(reason))
            for ((label, error) in listOf(R.string.wallet_says to case.main, R.string.wallet_says_fee to case.fee)) {
                val words = error?.let { sendError(it).second }?.ifEmpty { null } ?: continue
                reach(context.getString(R.string.card_detail, text(label), words))
            }
            reach(text(R.string.review_open_message))
            for (button in listOf(edit, delete, retry)) {
                if (button in case.buttons) reach(text(button)) else node(text(button)).assertDoesNotExist()
            }
            runBlocking { db.dao().deleteCard(id, SENT) }
            waitFor(R.string.not_recorded_empty)
        }
    }

    /** An empty error means the part is in Wallet. */
    private class Case(
        val status: CardStatus, val main: String?, val fee: String?, val reasons: List<Int>, val buttons: List<Int>,
    )

    @Test
    fun deletingSaysWhatStaysInWallet() {
        val texts = listOf(
            Triple(CardStatus.FAILED, SendError.REFUSED.code to null, R.string.delete_text),
            Triple(CardStatus.FAILED, SendError.SIMILAR_RECORD.code to null, R.string.delete_text_unclear),
            Triple(CardStatus.PARTIAL, "" to SendError.REFUSED.code, R.string.delete_text_partial),
        )
        show()
        for ((status, errors, message) in texts) {
            val id = add("SHOP", status, errors.first, errors.second)
            waitFor("SHOP")
            reach(text(R.string.token_delete)).performClick()
            inDialog(text(message)).assertIsDisplayed()
            inDialog("SHOP").assertIsDisplayed()
            inDialog(text(R.string.cancel)).performClick()
            assertEquals(status, status(id))
            reach(text(R.string.token_delete)).performClick()
            inDialog(text(R.string.token_delete)).performClick()
            waitFor(R.string.not_recorded_empty)
            assertNull(status(id))
        }
    }

    @Test
    fun aDialogClosesWhenTheCardIsSentMeanwhile() {
        val id = add("SHOP", CardStatus.QUEUED)
        show()
        waitFor("SHOP")
        reach(text(R.string.token_delete)).performClick()
        inDialog(text(R.string.delete_text)).assertIsDisplayed()
        runBlocking { db.dao().setStatus(id, CardStatus.SENDING) }
        rule.waitUntilDoesNotExist(isDialog(), 5_000)
        waitFor(R.string.waiting_sending)
        // As if the tap came just before that.
        rule.runOnIdle { viewModel!!.delete(id) }
        rule.waitForIdle()
        assertEquals(CardStatus.SENDING, status(id))
    }

    @Test
    fun aSimilarRecordAsksBeforeSending() {
        val id = add("SHOP", CardStatus.FAILED, SendError.SIMILAR_RECORD.code)
        show()
        waitFor("SHOP")
        reach(text(R.string.retry)).performClick()
        inDialog(text(R.string.similar_text)).assertIsDisplayed()
        inDialog(text(R.string.cancel)).performClick()
        assertEquals(CardStatus.FAILED, status(id))
        reach(text(R.string.retry)).performClick()
        inDialog(text(R.string.similar_send)).performClick()
        waitFor(R.string.waiting_queued)
        assertEquals(CardStatus.QUEUED, status(id))
    }

    @Test
    fun resendAllShowsItsNumbersAndASummaryThatCanBeClosed() {
        add("REFUSED", CardStatus.FAILED, SendError.REFUSED.code)
        val unclear = add("UNCLEAR", CardStatus.FAILED, SendError.REFUSED.code, SendError.UNCLEAR.code)
        val waiting = add("WAITING", CardStatus.QUEUED)
        show()
        reach(text(R.string.resend_all)).performClick()
        inDialog(number(R.string.resend_count, 2)).assertIsDisplayed()
        inDialog(number(R.string.resend_skipped, 1)).assertIsDisplayed()
        inDialog(text(R.string.similar_send)).performClick()
        waitFor(R.string.resend_running)
        assertEquals(CardStatus.VERIFYING, status(unclear))
        for (label in listOf(R.string.resend_recorded to 0, R.string.resend_remaining to 2, R.string.resend_skipped to 1)) {
            waitFor(number(label.first, label.second))
        }
        node(text(R.string.resend_waiting)).assertIsDisplayed()
        state.waitFor(5.minutes)
        waitFor(number(R.string.blocked_wait, 5))

        runBlocking {
            db.dao().deleteCard(waiting, SENT) // as the worker does once it is recorded
            db.dao().setStatus(unclear, CardStatus.FAILED)
        }
        waitFor(R.string.resend_finished)
        waitFor(number(R.string.resend_recorded, 1))
        waitFor(number(R.string.resend_remaining, 1))
        node(text(R.string.close)).performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.resend_finished)), 5_000)
        assertNull(Settings(context).resendRun)
    }

    @Test
    fun resendAllSaysWhyNothingCanBeSent() {
        add("SHOP", CardStatus.QUEUED)
        show()
        state.pause(PauseReason.WRONG_TOKEN) { true }
        waitFor(R.string.paused_wrong_token)
        for (reason in listOf(R.string.blocked_paused, R.string.token_missing)) {
            reach(text(R.string.resend_all)).performClick()
            inDialog(text(reason)).assertIsDisplayed()
            node(text(R.string.similar_send)).assertDoesNotExist()
            inDialog(text(R.string.close)).performClick()
            state.resume()
            store.delete()
        }
        assertNull(Settings(context).resendRun)
    }

    @Test
    fun theFiltersTheOrderAndTheNavigationWork() {
        add("OLD", CardStatus.FAILED, SendError.REFUSED.code, at = SENT)
        add("NEW", CardStatus.QUEUED, at = SENT + 1)
        show()
        waitFor("NEW")
        assertEquals(listOf("NEW", "OLD"), listed())
        node(text(R.string.review_newest_first)).performClick()
        rule.waitForIdle()
        reach("OLD")
        assertEquals(true, Settings(context).notRecordedOldestFirst)
        rule.runOnIdle { viewModel!!.show(CardFilter(state = CardState.WAITING)) }
        rule.waitUntilDoesNotExist(hasText("OLD"), 5_000)
        reach("NEW")
        rule.onNode(hasContentDescription(number(R.string.not_recorded_count, 2))).assertIsDisplayed()
        reach(text(R.string.review_edit)).performClick()
        rule.runOnIdle { assertEquals("edit/2", opened) }
        node(text(R.string.review_title)).performClick()
        rule.runOnIdle { assertEquals("review", opened) }
    }

    private fun listed() = viewModel!!.cards.value!!.cards.map { it.card.merchant }

    private fun show() = rule.runOnIdle {
        val acceptance = Acceptance(context, db.dao(), CardEnricher(db.dao())) { SmsParser.open(context) }
        viewModel = NotRecordedViewModel(SavedStateHandle(), db.dao(), Settings(context), acceptance, state, store)
    }

    /** An empty error means the part is in Wallet. No [fee] means the card has none. */
    private fun add(merchant: String, status: CardStatus, main: String? = null, fee: String? = null, at: Long = SENT) =
        runBlocking {
            val print = "$merchant ${System.nanoTime()}"
            val message = SmsMessage(sender = "CIB", body = "text", sentAt = at, receivedAt = at, fingerprint = print)
            val id = db.dao().insertIfNew(message) {
                ReviewCard(
                    smsId = it, type = TransactionType.CC_PURCHASE, amountMinor = -125_000, currency = "EGP",
                    merchant = merchant, accountId = "a1", occurredAt = at, status = status,
                )
            }!!
            for ((kind, error) in listOfNotNull(OutboxKind.MAIN to main, fee?.let { OutboxKind.FEE to it })) {
                val state = when (error) {
                    null -> OutboxStatus.QUEUED
                    "" -> OutboxStatus.SENT
                    else -> OutboxStatus.FAILED
                }
                val item = OutboxItem(cardId = id, kind = kind, payload = "{}", status = state, lastError = error?.ifEmpty { null })
                db.dao().insert(item)
            }
            id
        }

    private fun status(id: Long) = runBlocking { db.dao().card(id)?.status }
    private fun node(text: String) = rule.onNodeWithText(text)
    private fun reach(text: String) = rule.run {
        waitUntilExactlyOneExists(hasScrollToNodeAction(), 5_000)
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
        node(text).assertIsDisplayed()
    }
    private fun inDialog(text: String) = (hasText(text) and hasAnyAncestor(isDialog())).let {
        rule.waitUntilExactlyOneExists(it, 5_000)
        rule.onNode(it)
    }
    private fun text(id: Int) = context.getString(id)
    private fun number(id: Int, number: Int) = context.getString(id, number.toString())
    private fun waitFor(id: Int) = waitFor(text(id))
    private fun waitFor(text: String) = rule.waitUntilExactlyOneExists(hasText(text), 5_000)
}

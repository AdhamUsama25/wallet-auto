package app.walletauto

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.CacheKind
import app.walletauto.data.CardStatus
import app.walletauto.data.ReviewCard
import app.walletauto.data.SmsMessage
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "review-test.db"
private const val SENT = 1_798_000_000_000

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ReviewScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: WalletDatabase
    private var viewModel by mutableStateOf<ReviewViewModel?>(null)
    private var opened: String? = null
    private var cardToShow by mutableStateOf<Long?>(null)

    @Before
    fun open() {
        Settings(context).oldestFirst = false
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        rule.setContent { viewModel?.let { ReviewScreen({ opened = it }, cardToShow, { cardToShow = null }, it) } }
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(NAME)
        Settings(context).oldestFirst = false
    }

    @Test
    fun aNewCardReplacesTheEmptyState() {
        show()
        waitFor(R.string.review_empty)
        add("SHOP")
        waitFor("SHOP")
        node("-1,250.00 EGP").assertIsDisplayed()
        node(text(R.string.type_cc_purchase)).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.review_empty)).assertDoesNotExist()
    }

    @Test
    fun aNewCardShowsAboveTheFirstOneButDoesNotMoveAScrolledList() {
        for (i in 1..30) add("SHOP $i", SENT + i)
        show()
        waitFor("SHOP 30")
        add("SHOP 31", SENT + 31)
        waitFor("SHOP 31")
        node("SHOP 31").assertIsDisplayed()

        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(15)
        val before = node("SHOP 16").assertIsDisplayed().top()
        add("SHOP 32", SENT + 32)
        rule.waitUntil(5_000) { viewModel!!.cards.value!!.size == 32 }
        rule.waitForIdle()
        assertTrue(node("SHOP 16").top() == before)
    }

    @Test
    fun aCardFromANotificationIsScrolledToAndOutlinedOnce() {
        val ids = (1..30).map { add("SHOP $it", SENT + it) }
        cardToShow = ids[9]
        show()
        waitFor("SHOP 10")
        rule.onNode(isSelected()).assertIsDisplayed().assert(hasAnyDescendant(hasText("SHOP 10")))
        assertNull(cardToShow) // so nothing repeats it

        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        node("SHOP 30").assertIsDisplayed()
        // One that is not in the list yet waits for it.
        cardToShow = ids.last() + 1
        rule.waitForIdle()
        node("SHOP 30").assertIsDisplayed()
        assertEquals(cardToShow, add("LATE", SENT))
        waitFor("LATE")
        rule.onNode(isSelected()).assertIsDisplayed().assert(hasAnyDescendant(hasText("LATE")))
    }

    /** T27. A new view model reads the saved order, as after reopening the app. */
    @Test
    fun theReversedOrderIsKept() {
        add("OLD", SENT)
        add("NEW", SENT + 1)
        add("ACCEPTED", SENT + 2, status = CardStatus.QUEUED)
        show()
        waitFor("NEW")
        assertAbove("NEW", "OLD")
        rule.onNodeWithText("ACCEPTED").assertDoesNotExist()

        node(text(R.string.review_newest_first)).performClick()
        rule.waitForIdle()
        assertAbove("OLD", "NEW")

        show()
        waitFor(R.string.review_oldest_first)
        waitFor("NEW")
        assertAbove("OLD", "NEW")
    }

    @Test
    fun theMessageOpensFromBothKindsOfCard() {
        for ((merchant, body) in listOf("SHOP" to "Paid at SHOP", null to "Something new, EGP 5.00")) {
            val id = add(merchant, body = body)
            show()
            waitFor(R.string.review_open_message)
            node(text(R.string.review_open_message)).performClick()
            rule.onNode(hasText(body) and hasAnyAncestor(isDialog())).assertIsDisplayed()
            node(text(R.string.close)).performClick()
            rule.onNode(isDialog()).assertDoesNotExist()
            if (merchant == null) {
                node(text(R.string.type_not_understood)).assertIsDisplayed()
                node(body).assertIsDisplayed() // on the card itself
            }
            runBlocking { db.dao().deleteCard(id, SENT) }
            waitFor(R.string.review_empty)
        }
    }

    @Test
    fun bothTimesShowOnlyWhenTheyDiffer() {
        val label = text(R.string.review_body_time).substringBefore("%s")
        val id = add("SHOP", bodyTime = SENT - 10.minutes.inWholeMilliseconds)
        show()
        waitFor("SHOP")
        rule.onNodeWithText(label, substring = true).assertDoesNotExist()
        runBlocking { db.dao().deleteCard(id, SENT) }
        waitFor(R.string.review_empty)

        add("OTHER", bodyTime = SENT - 3.hours.inWholeMilliseconds)
        waitFor("OTHER")
        rule.onNodeWithText(label, substring = true).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.review_message_time).substringBefore("%s"), substring = true).assertIsDisplayed()
    }

    /** CARD-1, for the fields task 014 fills in. */
    @Test
    fun theCardShowsItsDetailsByNameAndOpensForEditing() {
        val id = add("SHOP")
        show()
        waitFor(R.string.card_no_account)
        runBlocking {
            db.dao().replaceWalletCache(
                listOf(
                    WalletCacheItem(CacheKind.ACCOUNT, "a1", "Closed", archived = true),
                    WalletCacheItem(CacheKind.CATEGORY, "a1", "Food"),
                    WalletCacheItem(CacheKind.LABEL, "l1", "Home"),
                ),
            )
            db.dao().editPendingCard(id) {
                it.copy(
                    accountId = "a1", categoryId = "a1", labelIds = setOf("l1", "gone"), note = "My note",
                    occurredAt = SENT - 5.hours.inWholeMilliseconds,
                )
            }
        }
        waitFor("Account: Closed")
        rule.onNodeWithText(text(R.string.card_no_account)).assertDoesNotExist()
        node("Category: Food").assertIsDisplayed()
        node("Labels: Home and " + text(R.string.card_unknown_name)).assertIsDisplayed()
        node("Description: My note").assertIsDisplayed()
        node(text(R.string.card_time_changed)).assertIsDisplayed()
        node(text(R.string.review_edit)).performClick()
        rule.runOnIdle { assertEquals("edit/$id", opened) }
    }

    private fun show() = rule.runOnIdle { viewModel = ReviewViewModel(db.dao(), Settings(context)) }

    /** Without a merchant the card is "not understood". */
    private fun add(
        merchant: String?,
        occurredAt: Long = SENT,
        bodyTime: Long? = null,
        body: String = "text",
        status: CardStatus = CardStatus.PENDING,
    ): Long = runBlocking {
        val message = SmsMessage(
            sender = "CIB", body = body, sentAt = occurredAt, receivedAt = occurredAt, fingerprint = "$merchant $occurredAt",
        )
        db.dao().insertIfNew(message) {
            ReviewCard(
                smsId = it,
                type = if (merchant == null) TransactionType.NOT_UNDERSTOOD else TransactionType.CC_PURCHASE,
                amountMinor = if (merchant == null) null else -125_000,
                currency = "EGP",
                merchant = merchant,
                bodyTime = bodyTime,
                occurredAt = occurredAt,
                status = status,
            )
        }!!
    }

    private fun node(text: String) = rule.onNodeWithText(text)
    private fun text(id: Int) = context.getString(id)
    private fun waitFor(id: Int) = waitFor(text(id))
    private fun waitFor(text: String) = rule.waitUntilExactlyOneExists(hasText(text), 5_000)
    private fun SemanticsNodeInteraction.top() = fetchSemanticsNode().boundsInRoot.top
    private fun assertAbove(first: String, second: String) = assertTrue(node(first).top() < node(second).top())
}

@RunWith(AndroidJUnit4::class)
class MainActivityTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    /** The screen needs its Hilt-injected view model, so this also proves injection works. */
    @Test
    fun opensOnTheReviewScreen() {
        rule.onNodeWithText(rule.activity.getString(R.string.review_title)).assertIsDisplayed()
    }
}

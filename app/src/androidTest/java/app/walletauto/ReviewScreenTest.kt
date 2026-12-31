package app.walletauto

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import app.walletauto.data.CacheKind
import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.CardStatus
import app.walletauto.data.FeeMessage
import app.walletauto.data.ReviewCard
import app.walletauto.data.SmsMessage
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import java.time.LocalDate
import java.util.TimeZone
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

/** Does [action] as TalkBack does: through the accessibility tree, on the control that it would call [name]. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeTestRule.asScreenReader(
    name: String, action: Int = AccessibilityNodeInfo.ACTION_CLICK, arguments: Bundle? = null,
) {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    fun AccessibilityNodeInfo.children() = (0 until childCount).mapNotNull(::getChild)
    fun AccessibilityNodeInfo.names(): List<String> = contentDescription?.let { listOf(it.toString()) }
        ?: (listOfNotNull(text?.toString()) + children().flatMap { it.names() })
    fun AccessibilityNodeInfo.find(): AccessibilityNodeInfo? = children().firstNotNullOfOrNull { it.find() }
        ?: takeIf { isEnabled && actionList.any { it.id == action } && name in names() }
    waitUntil("a screen reader finds $name", 5_000) {
        automation.rootInActiveWindow?.find()?.performAction(action, arguments) == true
    }
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ReviewScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: WalletDatabase
    private var viewModel by mutableStateOf<ReviewViewModel?>(null)
    private var opened: String? = null
    private val savedState = SavedStateHandle()
    private val state by lazy { testSendState(context) }
    private var cardToShow by mutableStateOf<Long?>(null)

    @Before
    fun open() {
        Settings(context).oldestFirst = false
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        rule.setContent { viewModel?.let { ReviewScreen({ opened = it }, cardToShow, { cardToShow = null }, viewModel = it) } }
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(NAME)
        Settings(context).oldestFirst = false
        state.resume()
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

    /** FEE-7: it follows the queue and the card, and stops nothing. */
    @Test
    fun aFeeThatIsRecordedAlreadyHasAWarning() {
        cache("a1" to "Main", "a2" to "Other")
        val id = addTo("a1", "FEE CARD", SENT, amountMinor = -125)
        runBlocking { db.dao().save(FeeMessage(id, -125, "EGP")) }
        show()
        waitFor("FEE CARD")
        rule.onNodeWithText(text(R.string.fee_recorded_title)).assertDoesNotExist()

        val other = addTo("a1", "TRANSFER", SENT - 5.minutes.inWholeMilliseconds, amountMinor = -125)
        runBlocking {
            Acceptance(context, db.dao(), CardEnricher(db.dao())) { SmsParser.open(context) }.accept(other)
        }
        waitFor(R.string.fee_recorded_title)
        node(text(R.string.fee_recorded_text)).assertIsDisplayed()
        node(text(R.string.card_accept)).performScrollTo().assertIsEnabled()
        node(text(R.string.card_reject)).assertIsEnabled()

        val work = WorkManager.getInstance(context)
        fun search() = work.getWorkInfosForUniqueWork(FeeSearchWorker.NAME).get().single().id
        val before = search()
        runBlocking { db.dao().editPendingCard(id) { it.copy(accountId = "a2") } }
        rule.waitUntilDoesNotExist(hasText(text(R.string.fee_recorded_title)), 5_000)
        rule.waitUntil("a new search is planned", 5_000) { search() != before }
        node("FEE CARD").assertIsDisplayed()
    }

    @Test
    fun aPauseIsShownWithItsReasonUntilItEnds() {
        show()
        waitFor(R.string.review_empty)
        rule.onNodeWithText(text(R.string.paused_title)).assertDoesNotExist()
        for (reason in PauseReason.entries) {
            state.pause(reason) { true }
            waitFor(reason.message)
            node(text(R.string.paused_title)).assertIsDisplayed()
        }
        node(text(R.string.paused_open_token)).performClick()
        rule.runOnIdle { assertEquals("token", opened) }

        add("SHOP")
        waitFor("SHOP")
        node(text(R.string.paused_title)).assertIsDisplayed()
        node(text(R.string.card_accept)).assertIsDisplayed()
        state.resume()
        rule.waitUntilDoesNotExist(hasText(text(R.string.paused_title)), 5_000)
    }

    /** Whatever the filters are. */
    @Test
    fun theNavigationCountsTheCardsThatAreNotRecorded() {
        add("SHOP")
        show()
        waitFor("SHOP")
        val statuses = CardStatus.entries - CardStatus.PENDING
        val ids = statuses.mapIndexed { index, status -> add("ACCEPTED", SENT + index, status = status) }
        fun badge(count: Int) = hasContentDescription(context.getString(R.string.not_recorded_count, count.toString()))
        rule.waitUntilExactlyOneExists(badge(statuses.size), 5_000)
        rule.runOnIdle { viewModel!!.show(CardFilter(type = TransactionType.ATM)) }
        rule.waitForIdle()
        rule.onNode(badge(statuses.size)).assertIsDisplayed()
        node(text(R.string.not_recorded_title)).performClick()
        rule.runOnIdle { assertEquals("notRecorded", opened) }
        runBlocking { ids.forEach { db.dao().deleteCard(it, SENT) } }
        rule.waitUntilDoesNotExist(hasContentDescription("Cards not recorded", substring = true), 5_000)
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
        rule.waitUntil(5_000) { viewModel!!.cards.value!!.cards.size == 32 }
        rule.waitForIdle()
        assertTrue(node("SHOP 16").top() == before)
    }

    @Test
    fun aCardFromANotificationIsScrolledToAndOutlinedOnce() {
        val ids = (1..30).map { add("SHOP $it", SENT + it) }
        cardToShow = ids[9]
        show()
        waitFor("SHOP 10")
        rule.onNode(isSelected() and hasAnyAncestor(hasScrollToIndexAction())).assertIsDisplayed().assert(hasAnyDescendant(hasText("SHOP 10")))
        assertNull(cardToShow) // so nothing repeats it

        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        node("SHOP 30").assertIsDisplayed()
        // One that is not in the list yet waits for it.
        cardToShow = ids.last() + 1
        rule.waitForIdle()
        node("SHOP 30").assertIsDisplayed()
        assertEquals(cardToShow, add("LATE", SENT))
        waitFor("LATE")
        rule.onNode(isSelected() and hasAnyAncestor(hasScrollToIndexAction())).assertIsDisplayed().assert(hasAnyDescendant(hasText("LATE")))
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

    /** T3, then T4 from the card. */
    @Test
    fun aTransferShowsItsFeeAndAValueTypedOnTheCardStays() {
        val id = add("SOMEONE", type = TransactionType.IPN_OUT)
        show()
        waitFor("-1.25 EGP")
        node(text(R.string.fee_separate) + ": InstaPay").assertIsDisplayed()
        node(text(R.string.fee_edit)).performClick()
        value().assertTextContains("1.25").performTextReplacement("2.00")
        node(text(R.string.edit_save)).performClick()
        waitFor("-2.00 EGP")
        runBlocking { CardEnricher(db.dao()).edit(id) { it.copy(amountMinor = -300_000) } }
        waitFor("-3,000.00 EGP")
        node("-2.00 EGP").assertIsDisplayed()
    }

    @Test
    fun anotherFeeIsAddedToAWithdrawalFromTheCardThenTurnedOffAndOn() {
        val id = add("ATM", type = TransactionType.ATM)
        show()
        waitFor(R.string.fee_add)
        node(text(R.string.fee_add)).performClick()
        for ((typed, problem) in listOf("" to R.string.fee_missing, "0" to R.string.fee_zero, "-5" to R.string.edit_amount_wrong)) {
            value().performTextReplacement(typed)
            node(text(R.string.edit_save)).performClick()
            value().assertTextContains(text(problem))
        }
        assertNull(fee(id))
        value().performTextReplacement("5.00")
        node(text(R.string.edit_save)).performClick()
        waitFor("-5.00 EGP")
        val five = CardFee(id, 2, enabled = true, amountMinor = 500, isManual = true)
        assertEquals(five, fee(id))

        node(text(R.string.fee_edit)).performClick()
        rule.onNode(hasText(text(R.string.fee_add)) and hasAnyAncestor(isDialog())).performClick()
        node(text(R.string.edit_save)).performClick()
        waitFor(R.string.fee_add)
        rule.onNodeWithText("-5.00 EGP").assertDoesNotExist()
        assertEquals(five.copy(enabled = false), fee(id))

        node(text(R.string.fee_add)).performClick()
        node(text(R.string.edit_save)).performClick()
        waitFor("-5.00 EGP")
        assertEquals(five, fee(id))
    }

    /** T7, and ten quick taps. */
    @Test
    fun acceptIsOffWithoutAnAccountAndTakesTheCardOnce() {
        val id = add("SHOP")
        show()
        waitFor("SHOP")
        node(text(R.string.card_accept)).assertIsNotEnabled()
        node(text(R.string.card_no_account)).assertIsDisplayed()
        node(text(R.string.card_no_category)).assertIsDisplayed()
        runBlocking { CardEnricher(db.dao()).edit(id) { it.copy(accountId = "a1", editedFields = setOf(CardField.ACCOUNT)) } }
        rule.waitUntilExactlyOneExists(hasText(text(R.string.card_accept)) and isEnabled(), 5_000)
        val tap = node(text(R.string.card_accept)).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        rule.runOnUiThread { repeat(10) { tap() } }
        waitFor(R.string.review_empty)
        rule.waitForIdle()
        assertEquals(CardStatus.QUEUED, runBlocking { db.dao().card(id) }!!.status)
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM outbox_item").use {
            it.moveToFirst()
            assertEquals(1, it.getInt(0))
        }
    }

    /** MAP-6: the fee is recorded on the account, so it never shows in the currency of the message. */
    @Test
    fun aFeeShowsInTheAccountsCurrencyBeforeTheAmountDoes() {
        val id = add("SHOP")
        runBlocking {
            db.dao().replaceWalletCache(listOf(WalletCacheItem(CacheKind.ACCOUNT, "a1", "Everyday", "EGP")))
            CardEnricher(db.dao()).edit(id, FeeDraft(on = true, typeId = 2, value = "5")) {
                it.copy(currency = "USD", accountId = "a1", editedFields = setOf(CardField.ACCOUNT))
            }
        }
        show()
        waitFor("-5.00 EGP")
        node("-1,250.00 USD").assertIsDisplayed()
        node(context.getString(R.string.card_other_currency, "EGP")).assertIsDisplayed()
        node(text(R.string.card_accept)).assertIsNotEnabled()
        node(text(R.string.fee_edit)).performClick()
        waitFor(R.string.fee_title)
        value().assert(hasText("EGP"))
    }

    /** The names tell the cards apart. */
    @Test
    fun aScreenReaderCanAcceptEditAndRejectTheRightCard() {
        cache("a1" to "Everyday")
        val accepted = addTo("a1", "FIRST", SENT)
        val edited = addTo("a1", "SECOND", SENT + 1)
        show()
        waitFor("FIRST")
        fun use(button: Int, merchant: String) =
            rule.asScreenReader(context.getString(R.string.card_detail, text(button), "$merchant, -1,250.00 EGP"))
        use(R.string.card_accept, "FIRST")
        rule.waitUntilDoesNotExist(hasText("FIRST"), 5_000)
        assertEquals(CardStatus.QUEUED, runBlocking { db.dao().card(accepted) }!!.status)
        assertEquals(CardStatus.PENDING, runBlocking { db.dao().card(edited) }!!.status)

        use(R.string.review_edit, "SECOND")
        assertEquals("edit/$edited", opened)

        use(R.string.card_reject, "SECOND")
        rule.waitUntilExactlyOneExists(isDialog(), 5_000)
        rule.asScreenReader(text(R.string.card_reject))
        waitFor(R.string.review_empty)
        assertNull(runBlocking { db.dao().card(edited) })
    }

    /** T12 and T24 */
    @Test
    fun rejectAsksFirstAndCancelChangesNothing() {
        val id = add("SHOP")
        show()
        waitFor("SHOP")
        val before = runBlocking { db.dao().card(id) }
        fun inDialog(id: Int) = rule.onNode(hasText(text(id)) and hasAnyAncestor(isDialog()))
        node(text(R.string.card_reject)).performClick()
        for (shown in listOf("SHOP", "-1,250.00 EGP")) {
            rule.onNode(hasText(shown, substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        }
        inDialog(R.string.cancel).performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(before, runBlocking { db.dao().card(id) })

        node(text(R.string.card_reject)).performClick()
        inDialog(R.string.card_reject).performClick()
        waitFor(R.string.review_empty)
        assertNull(runBlocking { db.dao().message(before!!.smsId) })
        assertTrue(runBlocking { db.dao().isKnown(listOf("SHOP $SENT")) })
    }

    /** T30. A new view model has the same saved state, as when Android had closed the app. */
    @Test
    fun accountAndIncompleteTogetherShowOnlyWhatMatchesBothUntilCleared() {
        cache("a1" to "Everyday", "a2" to "Savings")
        addTo("a1", "READY ONE", SENT + 5)
        val open = addTo("a1", "OPEN ONE", SENT + 4, amountMinor = null)
        addTo("a2", "OPEN TWO", SENT + 3, amountMinor = null)
        add("NOWHERE", SENT + 2)
        show()
        waitFor("READY ONE")
        rule.onNodeWithText(count(4)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.filter_clear)).assertDoesNotExist()

        pick(R.string.card_account, "Everyday")
        waitFor(count(2))
        pick(R.string.filter_status, text(R.string.state_incomplete))
        waitFor(count(1))
        shows("OPEN ONE", but = listOf("READY ONE", "OPEN TWO", "NOWHERE"))
        chip("Account: Everyday").assertIsDisplayed()
        chip("Status: Incomplete").assertIsDisplayed()

        show()
        waitFor(count(1))
        shows("OPEN ONE", but = listOf("READY ONE", "OPEN TWO", "NOWHERE"))

        // It leaves the list once it no longer matches.
        runBlocking { db.dao().editPendingCard(open) { it.copy(amountMinor = -100) } }
        waitFor(R.string.filter_empty)
        node(text(R.string.filter_empty_hint)).assertIsDisplayed()
        node(count(0)).assertIsDisplayed()

        node(text(R.string.filter_clear)).performClick()
        rule.waitUntil(5_000) { viewModel!!.cards.value!!.cards.size == 4 }
        waitFor("READY ONE")
        rule.onNodeWithText(text(R.string.filter_clear)).assertDoesNotExist()
    }

    @Test
    fun cardsWithoutAnAccountAndOfADeletedOneCanBeFound() {
        cache("a1" to "Everyday")
        addTo("a1", "KNOWN", SENT + 3)
        addTo("deleted", "OLD", SENT + 2)
        add("NOWHERE", SENT + 1)
        show()
        waitFor("KNOWN")
        pick(R.string.card_account, text(R.string.filter_no_account))
        waitFor(count(1))
        shows("NOWHERE", but = listOf("KNOWN", "OLD"))
        pick(R.string.card_account, text(R.string.card_unknown_name), was = "Account: No account")
        rule.waitUntilExactlyOneExists(hasText("OLD"), 5_000)
        shows("OLD", but = listOf("KNOWN", "NOWHERE"))
        pick(R.string.card_account, text(R.string.filter_any), was = "Account: " + text(R.string.card_unknown_name))
        rule.waitUntil(5_000) { viewModel!!.cards.value!!.cards.size == 3 }
        rule.onNodeWithText(text(R.string.filter_clear)).assertDoesNotExist()
    }

    /** The picker counts in UTC, which is on another day than here for a part of every day. */
    @Test
    fun theDatePickerKeepsTheDaysInEveryTimeZone() {
        val before = TimeZone.getDefault()
        try {
            for (zone in listOf("Pacific/Kiritimati", "Africa/Cairo", "Pacific/Pago_Pago")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                val filter = CardFilter(dates = LocalDate.parse("2026-12-03") to LocalDate.parse("2026-12-09"))
                show()
                rule.runOnIdle { viewModel!!.show(filter) }
                chip("Date: Dec 3", substring = true).assertTextContains("9, 2026", substring = true).performClick()
                rule.onNode(hasText(text(R.string.picker_done)) and hasAnyAncestor(isDialog())).performClick()
                rule.onNode(isDialog()).assertDoesNotExist()
                rule.runOnIdle { assertEquals(zone, filter, viewModel!!.filter.value) }
            }
            chip("Date: Dec 3", substring = true).performClick()
            rule.onNode(hasText(text(R.string.filter_any)) and hasAnyAncestor(isDialog())).performClick()
            waitFor(R.string.review_empty)
            rule.runOnIdle { assertEquals(CardFilter(), viewModel!!.filter.value) }
        } finally {
            TimeZone.setDefault(before)
        }
    }

    @Test
    fun aCardFromANotificationIsReachedThroughTheFilters() {
        val hidden = add("HIDDEN", SENT)
        val accepted = add("ACCEPTED", SENT + 1, status = CardStatus.QUEUED)
        val filter = CardFilter(type = TransactionType.ATM)
        show()
        rule.runOnIdle { viewModel!!.show(filter) }
        waitFor(R.string.filter_empty)
        cardToShow = accepted // no longer in this list, so the filters are not in its way
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(filter, viewModel!!.filter.value) }
        cardToShow = hidden
        waitFor("HIDDEN")
        rule.onNode(isSelected() and hasAnyDescendant(hasText("HIDDEN"))).assertIsDisplayed()
        assertNull(cardToShow)
        rule.runOnIdle { assertEquals(CardFilter(), viewModel!!.filter.value) }
    }

    private fun count(cards: Int) = context.getString(R.string.filter_count, cards.toString())

    private fun chip(description: String, substring: Boolean = false) =
        rule.onNode(hasContentDescription(description, substring) and hasClickAction())

    private fun pick(label: Int, choice: String, was: String = text(label)) {
        chip(was).performClick()
        rule.onNode(hasText(choice) and hasAnyAncestor(isPopup())).performScrollTo().performClick()
    }

    private fun shows(merchant: String, but: List<String>) {
        node(merchant).assertIsDisplayed()
        for (other in but) rule.onNodeWithText(other).assertDoesNotExist()
    }

    private fun cache(vararg accounts: Pair<String, String>) = runBlocking {
        db.dao().replaceWalletCache(accounts.map { (id, name) -> WalletCacheItem(CacheKind.ACCOUNT, id, name, "EGP") })
    }

    private fun addTo(account: String, merchant: String, at: Long, amountMinor: Long? = -125_000) = add(merchant, at).also {
        runBlocking { db.dao().editPendingCard(it) { card -> card.copy(accountId = account, amountMinor = amountMinor) } }
    }

    private fun value() = rule.onNode(hasText(text(R.string.fee_value)) and hasSetTextAction())
    private fun fee(id: Long) = runBlocking { db.dao().fee(id) }

    private fun show() =
        rule.runOnIdle {
            val enricher = CardEnricher(db.dao())
            val acceptance = Acceptance(context, db.dao(), enricher) { SmsParser.open(context) }
            viewModel = ReviewViewModel(context, savedState, db.dao(), Settings(context), enricher, acceptance, state)
        }

    /** Without a merchant the card is "not understood". */
    private fun add(
        merchant: String?,
        occurredAt: Long = SENT,
        bodyTime: Long? = null,
        body: String = "text",
        status: CardStatus = CardStatus.PENDING,
        type: TransactionType = if (merchant == null) TransactionType.NOT_UNDERSTOOD else TransactionType.CC_PURCHASE,
    ): Long = runBlocking {
        val message = SmsMessage(
            sender = "CIB", body = body, sentAt = occurredAt, receivedAt = occurredAt, fingerprint = "$merchant $occurredAt",
        )
        db.dao().insertIfNew(message) {
            ReviewCard(
                smsId = it,
                type = type,
                amountMinor = if (merchant == null) null else -125_000,
                currency = "EGP",
                merchant = merchant,
                bodyTime = bodyTime,
                occurredAt = occurredAt,
                status = status,
            )
        }!!.also { CardEnricher(db.dao()).recalculate(it) }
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
    @get:Rule(order = 0)
    val setup = SetupIs(done = true)

    @get:Rule(order = 1)
    val rule = createAndroidComposeRule<MainActivity>()

    /** The screen needs its Hilt-injected view model, so this also proves injection works. */
    @Test
    fun opensOnTheReviewScreen() {
        rule.onAllNodesWithText(rule.activity.getString(R.string.review_title)).onFirst().assertIsDisplayed()
    }

    @Test
    fun theNotRecordedScreenOpensFromTheMainNavigationAndGoesBack() {
        val hint = hasText(rule.activity.getString(R.string.review_newest_first))
        rule.onNodeWithText(rule.activity.getString(R.string.not_recorded_title)).performClick()
        rule.onAllNodesWithText(rule.activity.getString(R.string.not_recorded_title)).assertCountEquals(2)
        rule.onNode(hint).assertIsDisplayed()
        rule.onNodeWithText(rule.activity.getString(R.string.review_title)).performClick()
        rule.onAllNodesWithText(rule.activity.getString(R.string.review_title)).assertCountEquals(2)
    }
}

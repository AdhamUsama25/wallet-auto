package app.walletauto

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.AccountMapping
import app.walletauto.data.CacheKind
import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.CardStatus
import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import app.walletauto.data.MappingKind
import app.walletauto.data.OutboxItem
import app.walletauto.data.OutboxKind
import app.walletauto.data.OutboxStatus
import app.walletauto.data.ReviewCard
import app.walletauto.data.Rule as CardRule
import app.walletauto.data.SmsMessage
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "edit-test.db"
private const val SENT = 1_798_000_000_000
private const val BODY = "Original bank text"

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class EditCardScreenTest {
    @get:Rule
    val rule = createComposeRule()
    private val restoration = StateRestorationTester(rule)

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: WalletDatabase
    private var cardId = 0L
    private var closed by mutableStateOf(true)

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        runBlocking {
            db.dao().replaceWalletCache(
                listOf(
                    WalletCacheItem(CacheKind.ACCOUNT, "a1", "Everyday", "EGP"),
                    WalletCacheItem(CacheKind.ACCOUNT, "a2", "Closed", archived = true),
                    WalletCacheItem(CacheKind.CATEGORY, "c1", "Food"),
                    WalletCacheItem(CacheKind.LABEL, "l1", "Home"),
                    WalletCacheItem(CacheKind.LABEL, "l2", "Work"),
                ),
            )
        }
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun everyFieldSavesAndIsShownAgain() {
        val before = show()
        type(R.string.edit_amount, "75.5")
        pick(R.string.type_cc_purchase, R.string.type_ipn_in)
        type(R.string.edit_sender, "Someone")
        choose(R.string.card_account, "Everyday")
        choose(R.string.card_category, "Food")
        tap(R.string.card_labels)
        inDialog("Home").performClick()
        inDialog("Work").performClick()
        inDialog(text(R.string.picker_done)).performClick()
        type(R.string.card_note, "My note")
        // The picker opens at the shown time, so accepting it as it is changes nothing.
        tap(R.string.edit_change_time)
        inDialog(text(R.string.picker_done)).performClick()
        save()
        assertEquals(
            before.copy(
                type = TransactionType.IPN_IN, amountMinor = 7_550, merchant = "Someone", accountId = "a1",
                categoryId = "c1", labelIds = setOf("l1", "l2"), note = "My note",
                editedFields = CardField.entries.toSet() - CardField.OCCURRED_AT - CardField.FEE,
            ),
            card(),
        )

        reopen()
        field(R.string.edit_amount).assertTextContains("75.50")
        field(R.string.edit_sender).assertTextContains("Someone")
        field(R.string.card_note).assertTextContains("My note")
        for (shown in listOf(text(R.string.type_ipn_in), "Everyday", "Food", "Home and Work")) {
            rule.onNodeWithText(shown, substring = true).performScrollTo().assertIsDisplayed()
        }
    }

    /** With no look at the screen. */
    @Test
    fun aScreenReaderCanChangeTheAmountAndTheAccountAndSave() {
        show()
        val amount = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "75.5")
        }
        rule.asScreenReader(text(R.string.edit_amount), AccessibilityNodeInfo.ACTION_SET_TEXT, amount)
        rule.asScreenReader(text(R.string.card_account))
        rule.asScreenReader("Everyday")
        rule.asScreenReader(text(R.string.edit_save))
        rule.waitUntil(5_000) { closed }
        assertEquals(-7_550L, card()!!.amountMinor)
        assertEquals("a1", card()!!.accountId)
    }

    /** MAP-4. The choice is saved with the card, and the link itself only on acceptance. */
    @Test
    fun anUnlinkedNumberCanBeLinkedToThePickedAccount() {
        show { it.copy(last4 = "1111") }
        node(R.string.edit_link).assertDoesNotExist()
        choose(R.string.card_account, "Everyday")
        node(R.string.edit_link).performScrollTo().assertIsOff().performClick().assertIsOn()
        restoration.emulateSavedInstanceStateRestore()
        node(R.string.edit_link).assertIsOn()
        save()
        assertEquals(true, card()?.linkNumber)
        assertEquals(emptyList<AccountMapping>(), runBlocking { db.dao().links().first() })

        reopen()
        node(R.string.edit_link).performScrollTo().assertIsOn()
        rule.onNodeWithContentDescription(context.getString(R.string.edit_remove, text(R.string.card_account)))
            .performScrollTo().performClick()
        node(R.string.edit_link).assertDoesNotExist()
        choose(R.string.card_account, "Everyday")
        node(R.string.edit_link).assertIsOff()
        save()
        assertEquals(false, card()?.linkNumber)
    }

    @Test
    fun theLinkOptionIsOnlyForAnUnlinkedNumberAndAPickedAccount() {
        show { it.copy(last4 = "1111", accountId = "a2") } // selected by the app
        rule.onNodeWithText("Closed").assertIsDisplayed()
        node(R.string.edit_link).assertDoesNotExist()
        choose(R.string.card_account, "Everyday")
        node(R.string.edit_link).assertExists()
        runBlocking {
            db.dao().insert(AccountMapping(kind = MappingKind.DEBIT_CARD, digits = "1111", accountId = "a2"))
        }
        rule.waitUntilDoesNotExist(hasText(text(R.string.edit_link)), 5_000)
    }

    @Test
    fun aCardWithoutANumberHasNoLinkOption() {
        show()
        choose(R.string.card_account, "Everyday")
        node(R.string.edit_link).assertDoesNotExist()
    }

    @Test
    fun savingWithoutAChangeMarksNothing() {
        val before = show()
        type(R.string.edit_amount, "9")
        type(R.string.edit_amount, "1250.00")
        save()
        assertEquals(before, card())
    }

    @Test
    fun cancelChangesNothing() {
        val before = show()
        type(R.string.edit_amount, "9")
        type(R.string.card_note, "dropped")
        node(R.string.cancel).performClick()
        rule.waitUntil(5_000) { closed }
        assertEquals(before, card())
    }

    @Test
    fun aRefusedSaveShowsTheProblemsNextToTheFieldsAndSavesNothing() {
        val before = show()
        type(R.string.edit_amount, "0")
        type(R.string.edit_merchant, "x".repeat(256))
        type(R.string.card_note, "y".repeat(256))
        node(R.string.edit_save).performClick()
        rule.waitForIdle()
        node(R.string.edit_amount_zero).assertIsDisplayed() // scrolled up to the first one
        field(R.string.edit_amount).assertTextContains(text(R.string.edit_amount_zero))
        field(R.string.edit_merchant).assertTextContains(text(R.string.edit_too_long))
        field(R.string.card_note).assertTextContains(text(R.string.edit_too_long))
        assertEquals(before, card())

        type(R.string.edit_amount, "٥")
        node(R.string.edit_amount_zero).assertDoesNotExist()
        type(R.string.edit_merchant, "x")
        type(R.string.card_note, "y")
        save()
        assertEquals(-500L, card()?.amountMinor)
    }

    @Test
    fun aTimeTooFarAheadIsRefusedAndTheMessageTimeComesBack() {
        val late = System.currentTimeMillis() + 25.hours.inWholeMilliseconds
        show { it.copy(occurredAt = late, editedFields = setOf(CardField.OCCURRED_AT)) }
        node(R.string.card_time_changed).performScrollTo().assertIsDisplayed()
        node(R.string.edit_save).performClick()
        rule.waitForIdle()
        node(R.string.edit_time_too_late).assertIsDisplayed()
        tap(R.string.edit_use_message_time)
        node(R.string.card_time_changed).assertDoesNotExist()
        save()
        assertEquals(SENT, card()?.occurredAt)
    }

    @Test
    fun theOriginalMessageOpens() {
        show()
        tap(R.string.review_open_message)
        inDialog(BODY).assertIsDisplayed()
        inDialog(text(R.string.close)).performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun anUnsavedEditSurvivesRestoring() {
        show()
        type(R.string.edit_amount, "0")
        pick(R.string.type_cc_purchase, R.string.type_ipn_out)
        choose(R.string.card_account, "Everyday")
        choose(R.string.card_labels, "Home", done = true)
        node(R.string.edit_save).performClick()
        restoration.emulateSavedInstanceStateRestore()
        field(R.string.edit_amount).assertTextContains("0").assertTextContains(text(R.string.edit_amount_zero))
        field(R.string.edit_recipient).assertTextContains("SHOP")
        type(R.string.edit_amount, "3")
        save()
        val card = card()!!
        assertEquals(listOf(-300L, "a1", setOf("l1")), listOf(card.amountMinor, card.accountId, card.labelIds))
        assertEquals(setOf(CardField.AMOUNT, CardField.TYPE, CardField.ACCOUNT, CardField.LABELS), card.editedFields)
    }

    @Test
    fun aCardThatWasNotUnderstoodIsCompletedByHand() {
        show { it.copy(type = TransactionType.NOT_UNDERSTOOD, amountMinor = null, merchant = null, currency = null) }
        rule.onNodeWithText(BODY).assertIsDisplayed()
        type(R.string.edit_amount, "12")
        node(R.string.edit_save).performClick()
        rule.waitForIdle()
        node(R.string.edit_type_missing).assertIsDisplayed()
        pick(R.string.type_not_understood, R.string.type_atm)
        save()
        assertEquals(TransactionType.ATM to -1_200L, card()?.let { it.type to it.amountMinor })
        assertEquals(setOf(CardField.AMOUNT, CardField.TYPE), card()?.editedFields)
    }

    @Test
    fun aChangeMadeMeanwhileIsKept() {
        show { it.copy(accountId = "a2") }
        rule.onNodeWithText("Closed").assertIsDisplayed() // archived, but still named
        type(R.string.card_note, "mine")
        runBlocking {
            CardEnricher(db.dao()).changeAndRecalculate {
                addRule(CardRule(order = 0, transactionType = TransactionType.CC_PURCHASE, categoryId = "c1"))
            }
        }
        rule.waitUntilExactlyOneExists(hasText("Food"), 5_000)
        rule.onNodeWithContentDescription(context.getString(R.string.edit_remove, text(R.string.card_category)))
            .performScrollTo().performClick()
        choose(R.string.card_category, "Food") // back to what it was
        save()
        val card = card()!!
        assertEquals(listOf("c1", null, "mine"), listOf(card.categoryId, card.accountId, card.note))
        assertEquals(setOf(CardField.NOTE), card.editedFields)
    }

    @Test
    fun savingANewAmountRecalculatesTheFee() {
        show { it.copy(type = TransactionType.IPN_OUT) }
        type(R.string.edit_amount, "3000")
        save()
        assertEquals(300L, runBlocking { db.dao().fee(cardId) }?.amountMinor)
    }

    /** T4: the fee follows the unsaved amount and type until a value is typed. */
    @Test
    fun aTypedFeeStaysWhenTheAmountChanges() {
        show()
        node(R.string.fee_add).performScrollTo().assertIsOff()
        pick(R.string.type_cc_purchase, R.string.type_ipn_out)
        node(R.string.fee_add).assertIsOn()
        field(R.string.fee_value).assertTextContains("1.25")
        type(R.string.edit_amount, "3000")
        field(R.string.fee_value).assertTextContains("3.00")
        type(R.string.fee_value, "2.00")
        type(R.string.edit_amount, "4000")
        restoration.emulateSavedInstanceStateRestore()
        field(R.string.fee_value).assertTextContains("2.00")
        save()
        assertEquals(CardFee(cardId, 1, enabled = true, amountMinor = 200, isManual = true), fee())
        assertEquals(setOf(CardField.AMOUNT, CardField.TYPE, CardField.FEE), card()?.editedFields)

        reopen()
        type(R.string.edit_amount, "5000")
        save()
        assertEquals(-500_000L to 200L, card()?.amountMinor to fee()?.amountMinor)
    }

    @Test
    fun anotherFeeCanBeAddedToAWithdrawalAndWrongValuesAreRefused() {
        show { it.copy(type = TransactionType.ATM) }
        tap(R.string.fee_add)
        rule.onNodeWithText("Other fee").performScrollTo().assertIsDisplayed()
        node(R.string.edit_save).performClick()
        rule.waitForIdle()
        node(R.string.fee_missing).assertIsDisplayed()
        for ((value, problem) in listOf("0" to R.string.fee_zero, "-5" to R.string.edit_amount_wrong, "" to R.string.fee_missing)) {
            type(R.string.fee_value, value)
            field(R.string.fee_value).assertTextContains(text(problem))
            node(R.string.edit_save).performClick()
            rule.waitForIdle()
            assertEquals(false, closed)
        }
        assertNull(fee())
        type(R.string.fee_value, "٥٫٠٠")
        save()
        assertEquals(CardFee(cardId, 2, enabled = true, amountMinor = 500, isManual = true), fee())
        assertEquals(setOf(CardField.FEE), card()?.editedFields)
    }

    @Test
    fun aFeeTurnedOffAndOnAgainKeepsItsRow() {
        show { it.copy(type = TransactionType.IPN_OUT) }
        tap(R.string.fee_add)
        tap(R.string.fee_add)
        save()
        assertEquals("off and on again is no change", emptySet<CardField>(), card()?.editedFields)
        for (on in listOf(false, true)) {
            reopen()
            tap(R.string.fee_add)
            save()
            assertEquals(on, fee()?.enabled)
        }
        assertEquals(CardFee(cardId, 1, enabled = true, amountMinor = 125), fee())
    }

    @Test
    fun aPickedTypeCalculatesAndADisabledOneIsNotOffered() {
        runBlocking {
            db.dao().insert(FeeType(name = "Disabled fee", method = FeeMethod.FIXED, fixedMinor = 1, order = 3, enabled = false))
        }
        show()
        tap(R.string.fee_add)
        rule.onNodeWithText("Other fee").performScrollTo().performClick()
        rule.onNodeWithText("Disabled fee").assertDoesNotExist()
        rule.onNodeWithText("InstaPay").performClick()
        field(R.string.fee_value).assertTextContains("1.25")
        save()
        assertEquals(CardFee(cardId, 1, enabled = true, amountMinor = 125), fee())
    }

    @Test
    fun aDeletedOrAcceptedCardIsNotBroughtBack() {
        // First, because a change just before the end would make the screen read a database that is being closed.
        val queued = add("queued") { it.copy(status = CardStatus.QUEUED) }
        assertEquals(false, runBlocking { db.dao().editPendingCard(queued) { it.copy(note = "x") } })
        assertNull(runBlocking { db.dao().card(queued) }?.note)

        show()
        type(R.string.edit_amount, "9")
        runBlocking { db.dao().deleteCard(cardId, SENT) }
        rule.waitUntilExactlyOneExists(hasText(text(R.string.edit_gone)), 5_000)
        assertEquals(false, runBlocking { db.dao().editPendingCard(cardId) { it.copy(note = "x") } })
        assertNull(card())
    }

    /** T7. The button says why it is off. */
    @Test
    fun saveAndAcceptNeedsAnAccountAndAnAmount() {
        show()
        val button = node(R.string.edit_save_accept)
        button.assertIsNotEnabled()
        node(R.string.card_no_account).assertIsDisplayed()
        node(R.string.card_no_category).performScrollTo().assertIsDisplayed()
        choose(R.string.card_account, "Everyday")
        button.assertIsEnabled()
        type(R.string.edit_amount, "")
        button.assertIsNotEnabled()
        node(R.string.edit_amount_missing).assertIsDisplayed()
        type(R.string.edit_amount, "1.234")
        button.assertIsEnabled().performClick() // there but wrong, so the tap points at it
        node(R.string.edit_amount_wrong).assertIsDisplayed()
        type(R.string.edit_amount, "80")
        button.performClick()
        rule.waitUntil(5_000) { closed }
        assertEquals(-8_000L to CardStatus.QUEUED, card()!!.let { it.amountMinor to it.status })
    }

    /** T14 */
    @Test
    fun anotherCurrencyAsksForTheAmountInTheAccounts() {
        show { it.copy(currency = "USD", amountMinor = -2_000) }
        type(R.string.edit_amount, "25")
        choose(R.string.card_account, "Everyday")
        // The 25 was in dollars, so it is not kept as pounds.
        field(R.string.edit_amount).performScrollTo().assert(hasText("EGP")).assert(hasText("20.00 USD", substring = true))
        node(R.string.edit_save_accept).assertIsNotEnabled()
        rule.onNodeWithText(context.getString(R.string.card_other_currency, "EGP")).assertIsDisplayed()
        type(R.string.edit_amount, "20")
        node(R.string.edit_save_accept).assertIsEnabled()
        save()
        assertEquals(listOf(-2_000L, "EGP"), card()!!.let { listOf(it.amountMinor, it.currency) })
        assertEquals(true, CardField.AMOUNT in card()!!.editedFields)
    }

    @Test
    fun editingAFailedCardReplacesItsQueuedCopy() {
        showAccepted(CardStatus.FAILED, OutboxKind.MAIN to "refused Bad name", OutboxKind.FEE to "refused")
        node(R.string.error_refused).assertIsDisplayed()
        rule.onNodeWithText("Bad name", substring = true).assertIsDisplayed()
        rule.onNodeWithText(text(R.string.edit_save)).assertDoesNotExist()
        type(R.string.edit_merchant, "New name")
        node(R.string.edit_save_send).performClick()
        rule.waitUntil(5_000) { closed }
        assertEquals("New name" to CardStatus.QUEUED, card()!!.let { it.merchant to it.status })
        assertEquals(listOf(OutboxKind.MAIN, OutboxKind.FEE), items().map { it.kind })
        assertEquals(listOf(OutboxStatus.QUEUED), items().map { it.status }.distinct())
        assertEquals("New name", JSONObject(items()[0].payload).getString("counterParty"))
    }

    @Test
    fun aTransactionInWalletIsLockedAndOnlyItsFeeIsEdited() {
        showAccepted(CardStatus.PARTIAL, OutboxKind.MAIN to null, OutboxKind.FEE to "refused")
        node(R.string.edit_main_locked).assertIsDisplayed()
        rule.onNodeWithText("Everyday", substring = true).assertIsDisplayed()
        for (label in listOf(R.string.edit_amount, R.string.edit_merchant, R.string.card_note)) field(label).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.edit_change_date)).assertDoesNotExist()
        tap(R.string.fee_add)
        node(R.string.edit_save_send).assertIsNotEnabled() // without a fee nothing is left to send
        tap(R.string.fee_add)
        type(R.string.fee_value, "7")
        node(R.string.edit_save_send).performClick()
        rule.waitUntil(5_000) { closed }
        assertEquals(listOf(null, -7.0), amounts())
    }

    @Test
    fun aFeeInWalletIsLockedAndOnlyItsTransactionIsEdited() {
        showAccepted(CardStatus.PARTIAL, OutboxKind.MAIN to "refused", OutboxKind.FEE to null)
        node(R.string.edit_fee_locked).assertExists()
        rule.onNodeWithText(text(R.string.fee_add)).assertDoesNotExist()
        field(R.string.fee_value).assertDoesNotExist()
        type(R.string.edit_amount, "60")
        node(R.string.edit_save_send).performClick()
        rule.waitUntil(5_000) { closed }
        assertEquals(listOf(null, -60.0), amounts())
        assertEquals(500L, fee()!!.amountMinor)
    }

    @Test
    fun aSimilarRecordAsksBeforeSending() {
        showAccepted(CardStatus.FAILED, OutboxKind.MAIN to SendError.SIMILAR_RECORD.code)
        node(R.string.edit_save_send).performClick()
        inDialog(text(R.string.cancel)).performClick()
        assertEquals(CardStatus.FAILED, card()!!.status)
        node(R.string.edit_save_send).performClick()
        inDialog(text(R.string.similar_send)).performClick()
        rule.waitUntil(5_000) { closed }
        assertEquals(CardStatus.QUEUED, card()!!.status)
    }

    /** The worker takes the card while it is being edited, and then cannot send it. */
    @Test
    fun aCardThatIsBeingSentCannotBeSavedAndKeepsWhatWasTyped() {
        showAccepted(CardStatus.QUEUED, OutboxKind.MAIN to null, sent = false)
        type(R.string.edit_merchant, "Typed")
        for (status in listOf(CardStatus.SENDING, CardStatus.VERIFYING)) {
            runBlocking { db.dao().setStatus(cardId, status) }
            rule.waitUntilExactlyOneExists(hasText(text(R.string.edit_gone)), 5_000)
            rule.runOnIdle { viewModel!!.resend(CardDraft(merchant = "Late"), confirmed = true) }
            rule.waitForIdle()
            assertEquals("SHOP", card()!!.merchant)
        }
        runBlocking { db.dao().setStatus(cardId, CardStatus.QUEUED) }
        rule.waitUntilExactlyOneExists(hasText(text(R.string.edit_save_send)), 5_000)
        field(R.string.edit_merchant).performScrollTo().assertTextContains("Typed")
    }

    /** What was typed for the transaction must not stop its fee, or change it. */
    @Test
    fun aTransactionRecordedWhileItIsEditedBecomesLocked() {
        showAccepted(CardStatus.QUEUED, OutboxKind.MAIN to null, OutboxKind.FEE to null, sent = false)
        type(R.string.edit_amount, "")
        node(R.string.edit_save_send).assertIsNotEnabled()
        runBlocking {
            val (main, fee) = items()
            db.dao().inTransaction {
                db.dao().update(main.copy(status = OutboxStatus.SENT, walletRecordId = "r1"))
                db.dao().update(fee.copy(status = OutboxStatus.FAILED, lastError = "refused"))
                db.dao().leaveToUser(cardId)
            }
        }
        rule.waitUntilExactlyOneExists(hasText(text(R.string.edit_main_locked)), 5_000)
        node(R.string.edit_save_send).assertIsEnabled().performClick()
        rule.waitUntil(5_000) { closed }
        assertEquals(listOf(null, -5.0), amounts())
        assertEquals(-125_000L, card()!!.amountMinor)
    }

    private fun items() = runBlocking { db.dao().cardWithItems(cardId).first().single().items.sortedBy { it.id } }

    /** Null for the part that was in Wallet before. */
    private fun amounts() = items().map { JSONObject(it.payload).optJSONObject("amount")?.getDouble("value") }

    /** A card in Everyday with a fee of 5 pounds if it has a fee item. Null for an item that is in Wallet, or just [sent] false. */
    private fun showAccepted(status: CardStatus, vararg items: Pair<OutboxKind, String?>, sent: Boolean = true) {
        opens = R.string.edit_save_send
        show(items.toMap(), sent) { it.copy(status = status, accountId = "a1", editedFields = setOf(CardField.ACCOUNT)) }
    }

    /** The button that says the screen is loaded. */
    private var opens = R.string.edit_save

    private fun fee() = runBlocking { db.dao().fee(cardId) }
    private fun card() = runBlocking { db.dao().card(cardId) }

    private fun add(fingerprint: String, change: (ReviewCard) -> ReviewCard): Long = runBlocking {
        val message = SmsMessage(sender = "CIB", body = BODY, sentAt = SENT, receivedAt = SENT, fingerprint = fingerprint)
        db.dao().insertIfNew(message) {
            change(
                ReviewCard(
                    smsId = it, type = TransactionType.CC_PURCHASE, amountMinor = -125_000, currency = "EGP",
                    merchant = "SHOP", occurredAt = SENT,
                ),
            )
        }!!
    }

    /** Opens the screen on a new card and returns the card. */
    private fun show(change: (ReviewCard) -> ReviewCard = { it }) = show(emptyMap(), false, change)

    private fun show(items: Map<OutboxKind, String?>, sent: Boolean, change: (ReviewCard) -> ReviewCard): ReviewCard {
        cardId = add("a", change)
        runBlocking {
            for ((kind, error) in items) {
                val state = if (error != null) OutboxStatus.FAILED else if (sent) OutboxStatus.SENT else OutboxStatus.QUEUED
                db.dao().insert(OutboxItem(cardId = cardId, kind = kind, payload = "{}", status = state, lastError = error))
            }
            if (OutboxKind.FEE in items) db.dao().save(CardFee(cardId, 2, enabled = true, amountMinor = 500, isManual = true))
        }
        restoration.setContent {
            if (!closed) {
                EditCardScreen({ closed = true }, viewModel = viewModel!!, pickers = pickers)
            }
        }
        reopen()
        return card()!!
    }

    private var viewModel by mutableStateOf<EditCardViewModel?>(null)
    private val pickers by lazy {
        val store = TokenStore(context, "test_token")
        PickerViewModel(db.dao(), WalletLists(walletApi(), store, db.dao(), testSendState(context))) // never refreshed here
    }

    private fun reopen() {
        rule.runOnUiThread {
            val enricher = CardEnricher(db.dao())
            val acceptance = Acceptance(context, db.dao(), enricher) { SmsParser.open(context) }
            viewModel = EditCardViewModel(SavedStateHandle(mapOf("cardId" to cardId)), db.dao(), enricher, acceptance)
            closed = false
        }
        rule.waitUntilExactlyOneExists(hasText(text(opens)), 5_000)
    }

    private fun save() {
        node(R.string.edit_save).performClick()
        rule.waitUntil(5_000) { closed }
        rule.waitForIdle() // the screen is gone, so a second opening starts fresh
    }

    private fun text(id: Int) = context.getString(id)
    private fun node(id: Int) = rule.onNodeWithText(text(id))
    private fun field(label: Int) = rule.onNode(hasText(text(label)) and hasSetTextAction())
    private fun type(label: Int, value: String) = field(label).run {
        performScrollTo()
        performTextReplacement(value)
    }
    private fun tap(id: Int) = node(id).performScrollTo().performClick()

    private fun inDialog(text: String) = (hasText(text) and hasAnyAncestor(isDialog())).let {
        rule.waitUntilExactlyOneExists(it, 5_000)
        rule.onNode(it)
    }

    private fun choose(label: Int, name: String, done: Boolean = false) {
        tap(label)
        inDialog(name).performClick()
        if (done) inDialog(text(R.string.picker_done)).performClick()
        rule.waitForIdle()
    }

    private fun pick(from: Int, to: Int) {
        tap(from)
        node(to).performClick()
        rule.waitForIdle()
    }
}

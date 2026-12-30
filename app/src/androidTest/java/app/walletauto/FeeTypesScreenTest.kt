package app.walletauto

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.CacheKind
import app.walletauto.data.CardStatus
import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import app.walletauto.data.Sender
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "fee-types-test.db"

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class FeeTypesScreenTest {
    @get:Rule
    val rule = createComposeRule()
    private val restoration = StateRestorationTester(rule)

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: WalletDatabase
    private var sent = 1_798_000_000_000
    private val parser by lazy { SmsParser.open(context) }

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        wallet("Charges, Fees", "Bank")
        runBlocking { db.dao().insert(Sender("CIB")) }
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(NAME)
    }

    /** T23 */
    @Test
    fun aNewFixedFeeForWithdrawalsIsOnForTheNextOneWithItsValue() {
        val accepted = ingest(withdrawal)
        runBlocking { db.dao().editPendingCard(accepted) { it.copy(status = CardStatus.QUEUED) } }
        val pending = ingest(withdrawal)
        show()
        tapText(R.string.fee_type_add)
        inDialog("Charges, Fees").assertExists()
        type(R.string.fee_type_name, " ATM fee ")
        type(R.string.fee_type_rate, "7") // must not be saved with a fixed fee
        choose(R.string.fee_type_method, R.string.fee_type_fixed)
        type(R.string.fee_value, "٥")
        inDialog(text(R.string.card_category)).performScrollTo().performClick()
        inDialog("Bank").performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.pick_category)), 5_000)
        inDialog(text(R.string.card_labels)).performScrollTo().performClick()
        inDialog("Cash").performClick()
        inDialog(text(R.string.picker_done)).performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.pick_labels)), 5_000)
        rule.onNode(hasText(text(R.string.type_not_understood))).assertDoesNotExist()
        inDialog(text(R.string.type_atm)).performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        assertEquals("nothing is saved before Save", 2, types().size)
        save()

        val saved = types().last()
        assertEquals(
            FeeType(
                saved.id, "ATM fee", FeeMethod.FIXED, fixedMinor = 500, autoForTypes = setOf(TransactionType.ATM),
                categoryId = "Bank", labelIds = setOf("l0"), order = 3,
            ),
            saved,
        )
        val next = fee(ingest(withdrawal))!!
        assertEquals(listOf(saved.id, true, 500L), listOf(next.feeTypeId, next.enabled, next.amountMinor))
        assertEquals("a pending card follows", 500L, fee(pending)?.amountMinor)
        assertEquals("an accepted card never changes", null, fee(accepted))
    }

    @Test
    fun aNewMaximumChangesTheFeeOfPendingAndNewCardsOnly() {
        val (pending, typed, accepted) = List(3) { ingest(transfer) }
        runBlocking {
            CardEnricher(db.dao()).edit(typed, FeeDraft(on = true, typeId = types()[0].id, value = "3")) { it }
            db.dao().editPendingCard(accepted) { it.copy(status = CardStatus.QUEUED) }
        }
        show()
        tapAction(R.string.review_edit, "InstaPay")
        type(R.string.fee_type_max, "1")
        save()
        assertEquals(100L, types()[0].maxMinor)
        assertEquals(listOf(100L, 300L, 125L, 100L), listOf(pending, typed, accepted, ingest(transfer)).map { fee(it)?.amountMinor })
        tapAction(R.string.review_edit, "InstaPay")
        type(R.string.fee_type_rate, "٠٫٠٦")
        save()
        assertEquals(BigDecimal("0.06"), types()[0].rate)
        assertEquals(listOf(75L, 300L, 125L, 75L), listOf(pending, typed, accepted, ingest(transfer)).map { fee(it)?.amountMinor })
    }

    @Test
    fun wrongValuesAreRefusedNextToTheirField() {
        val before = types()
        show()
        tapAction(R.string.review_edit, "InstaPay")
        type(R.string.fee_type_min, "20.01")
        inDialog(text(R.string.type_atm)).performScrollTo()
        trySave()
        field(R.string.fee_type_min).assertTextContains(text(R.string.fee_type_min_above_max))
        type(R.string.fee_type_min, "0.50")
        type(R.string.fee_type_rate, "-0.1")
        trySave()
        field(R.string.fee_type_rate).assertTextContains(text(R.string.fee_type_rate_wrong))
        choose(R.string.fee_type_method, R.string.fee_type_fixed)
        type(R.string.fee_value, "0")
        trySave()
        field(R.string.fee_value).assertTextContains(text(R.string.fee_zero))
        inDialog(text(R.string.cancel)).performClick()
        rule.waitUntilDoesNotExist(isDialog(), 5_000)
        assertEquals(before, types())
    }

    /** All with the same `order`, which nothing forbids. */
    @Test
    fun theFirstInTheListIsUsedAndADisabledOneIsNot() {
        runBlocking {
            for ((name, value) in listOf("A" to 100L, "B" to 200L)) {
                db.dao().insert(
                    FeeType(
                        name = name, method = FeeMethod.FIXED, fixedMinor = value,
                        autoForTypes = setOf(TransactionType.ATM), order = 2,
                    ),
                )
            }
        }
        val accepted = ingest(withdrawal)
        runBlocking { db.dao().editPendingCard(accepted) { it.copy(status = CardStatus.QUEUED) } }
        val card = ingest(withdrawal)
        fun fees() = listOf(card, accepted, ingest(withdrawal)).map { fee(it)?.amountMinor }
        fun order() = types().joinToString { it.name }
        assertEquals(listOf(100L, 100L, 100L), fees())
        show()
        action(R.string.rule_move_up, "InstaPay").assertIsNotEnabled()
        action(R.string.rule_move_down, "B").assertIsNotEnabled()
        action(R.string.rule_move_up, "B").performClick()
        rule.waitUntil(5_000) { order() == "InstaPay, Other fee, B, A" }
        assertEquals(listOf(200L, 100L, 200L), fees())
        rule.waitForIdle()
        tapAction(R.string.rule_move_down, "InstaPay")
        rule.waitUntil(5_000) { order() == "Other fee, InstaPay, B, A" }
        assertEquals(listOf(1, 2, 3, 4), types().map { it.order })

        tap(hasContentDescription(context.getString(R.string.fee_type_enable, "B")))
        rule.waitUntil(5_000) { types().any { !it.enabled } }
        assertEquals(listOf(100L, 100L, 100L), fees())
        tap(hasContentDescription(context.getString(R.string.fee_type_enable, "B")))
        rule.waitUntil(5_000) { types().all { it.enabled } }
        assertEquals(listOf(200L, 100L, 200L), fees())
    }

    @Test
    fun aMissingOrDeletedCategoryIsShownButNotBeforeTheListsWereLoaded() {
        val missing = hasText(text(R.string.fee_type_category_missing))
        val gone = hasText(text(R.string.fee_type_category_gone))
        show()
        rule.onNode(missing).assertDoesNotExist()
        rule.onNode(gone).assertDoesNotExist()

        wallet("Bank") // the other one is gone
        rule.waitUntilAtLeastOneExists(gone, 5_000)
        tapAction(R.string.review_edit, "InstaPay")
        inDialog(text(R.string.fee_type_category_gone)).performScrollTo().performClick()
        inDialog("Bank").performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.pick_category)), 5_000)
        save()
        assertEquals("Bank", types()[0].categoryId)
        rule.waitUntilExactlyOneExists(gone, 5_000) // of "Other fee"

        runBlocking { db.dao().replaceWalletCache(emptyList()) }
        rule.waitUntilDoesNotExist(gone, 5_000)

        runBlocking { db.dao().update(types()[0].copy(categoryId = null)) }
        rule.waitUntilExactlyOneExists(missing, 5_000)
        tapAction(R.string.review_edit, "InstaPay")
        inDialog(text(R.string.fee_type_category_missing)).assertTextContains(text(R.string.edit_not_set))
    }

    private fun show() {
        val dao = db.dao()
        val lists = WalletLists(walletApi(), TokenStore(context, "test_token"), dao, testSendState(context))
        val pickers = PickerViewModel(dao, lists) // never refreshed
        val viewModel = FeeTypesViewModel(dao, CardEnricher(dao))
        restoration.setContent { FeeTypesScreen(viewModel = viewModel, pickers = pickers) }
        rule.waitUntilExactlyOneExists(hasText(text(R.string.fee_type_add)), 5_000)
    }

    /** The ID of each category is its name. */
    private fun wallet(vararg categories: String) = runBlocking {
        db.dao().replaceWalletCache(
            categories.map { WalletCacheItem(CacheKind.CATEGORY, it, it) } +
                WalletCacheItem(CacheKind.LABEL, "l0", "Cash"),
        )
    }

    private val withdrawal = "تم سحب مبلغ  EGP 1000.00  من بطاقة الخصم المباشر المنتهية بـ **3333 من SAMPLE ATM CAIRO " +
        "في 27/12/26 23:53 ، الرصيد المتاح EGP 400.00"

    private val transfer = "يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 1250.00 جم من حسابك المنتهي بـ ********1111 " +
        "برقم مرجعي REFERENCE بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666"

    private fun ingest(text: String): Long = runBlocking {
        sent += 60_000
        MessageIngest(db.dao(), CardEnricher(db.dao())) { parser }
            .ingest("CIB", text.replace("REFERENCE", "a$sent"), sent, sent)!!
    }

    private fun types() = runBlocking { db.dao().feeTypesNow() }
    private fun fee(id: Long) = runBlocking { db.dao().fee(id) }

    private fun text(id: Int) = context.getString(id)
    private fun tapText(id: Int) = tap(hasText(text(id)))
    private fun tap(matcher: SemanticsMatcher) = scrollTo(matcher).performClick()

    private fun scrollTo(matcher: SemanticsMatcher) = rule.run {
        onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(matcher)
        onNode(matcher)
    }

    private fun action(name: Int, type: String) = scrollTo(hasContentDescription("${text(name)}: $type"))
    private fun tapAction(name: Int, type: String) = action(name, type).performClick()

    private fun field(label: Int) = rule.onNode(hasText(text(label)) and hasSetTextAction())
    private fun type(label: Int, value: String) {
        rule.waitUntilExactlyOneExists(hasText(text(label)) and hasSetTextAction(), 5_000)
        field(label).performScrollTo()
        field(label).performTextReplacement(value)
    }

    private fun inDialog(text: String) = (hasText(text) and hasAnyAncestor(isDialog())).let {
        rule.waitUntilExactlyOneExists(it, 5_000)
        rule.onNode(it)
    }

    private fun choose(label: Int, choice: Int) {
        inDialog(text(label)).performScrollTo().performClick()
        val item = hasText(text(choice)) and hasAnyAncestor(isPopup())
        rule.waitUntilExactlyOneExists(item, 5_000)
        rule.onNode(item).performClick()
        rule.waitForIdle()
    }

    private fun trySave() {
        inDialog(text(R.string.edit_save)).performClick()
        rule.waitForIdle()
    }

    private fun save() {
        trySave()
        rule.waitUntilDoesNotExist(isDialog(), 5_000)
    }
}

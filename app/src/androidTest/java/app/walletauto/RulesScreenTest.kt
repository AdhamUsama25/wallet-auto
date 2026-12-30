package app.walletauto

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.provider.Telephony.Sms
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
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
import app.walletauto.data.Rule as CardRule
import app.walletauto.data.RuleOperator
import app.walletauto.data.Sender
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "rules-test.db"
private const val BANK = "TestBank7"
private const val STRANGER = "TestBank9"
private const val SENT = 1_798_000_000_000

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class RulesScreenTest {
    @get:Rule
    val rule = createComposeRule()
    private val restoration = StateRestorationTester(rule)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private lateinit var db: WalletDatabase
    private var sent = SENT

    /** CIB's templates under test names, so that the installed app never makes cards from this inbox. */
    private val parser = SmsParser(
        context.assets.open("templates.json").bufferedReader().use { it.readText() }.let { json ->
            val templates = JSONObject(json)
            val senders = templates.getJSONObject("templates")
            for (name in listOf(BANK, STRANGER)) senders.put(name, senders.getJSONArray("CIB"))
            templates.toString()
        },
    )

    @Before
    fun open() {
        for (permission in listOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS)) {
            shell("pm grant ${context.packageName} $permission")
        }
        shell("appops set ${context.packageName} WRITE_SMS allow") // otherwise only the default SMS app may write
        clearInbox()
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        runBlocking {
            db.dao().replaceWalletCache(
                listOf(
                    WalletCacheItem(CacheKind.CATEGORY, "c1", "Food"),
                    WalletCacheItem(CacheKind.CATEGORY, "c2", "Shopping"),
                    WalletCacheItem(CacheKind.LABEL, "l1", "Online"),
                    WalletCacheItem(CacheKind.LABEL, "l2", "Family"),
                ),
            )
            db.dao().insert(Sender(BANK))
        }
    }

    @After
    fun close() {
        clearInbox()
        shell("appops set ${context.packageName} WRITE_SMS default")
        db.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun addingEditingTurningOffAndDeletingUpdatePendingCards() {
        val card = pending("PAYMOBS Sample Store")
        show()
        tapText(R.string.rule_add)
        type(R.string.rule_text, " sample store ")
        pickCategory("Food")
        inDialog(text(R.string.card_labels)).performScrollTo().performClick()
        inDialog("Online").performClick()
        inDialog("Family").performClick()
        inDialog(text(R.string.picker_done)).performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.pick_labels)), 5_000)
        type(R.string.card_note, " {merchant}, {amount} ")
        assertEquals("nothing is saved before Save", emptyList<CardRule>() to null, rules() to card(card).categoryId)
        save()
        val saved = rules().single()
        assertEquals(
            CardRule(
                saved.id, 1, RuleOperator.CONTAINS, "sample store", null, "c1", setOf("l1", "l2"), "{merchant}, {amount}",
            ),
            saved,
        )
        assertEquals(
            listOf("c1", setOf("l1", "l2"), "PAYMOBS Sample Store, 199.00"),
            card(card).run { listOf(categoryId, labelIds, note) },
        )

        // Into a rule on the type alone.
        tapAction(R.string.review_edit, "sample store")
        choose(R.string.rule_name, R.string.rule_any_name)
        choose(R.string.rule_type, R.string.type_ipn_out)
        save()
        val edited = saved.copy(operator = null, pattern = null, transactionType = TransactionType.IPN_OUT)
        assertEquals(listOf(edited), rules())
        assertEquals(null, card(card).categoryId)

        tapAction(R.string.review_edit, R.string.type_ipn_out)
        choose(R.string.rule_type, R.string.type_cc_purchase)
        save()
        assertEquals("c1", card(card).categoryId)

        val name = text(R.string.type_cc_purchase)
        tap(hasContentDescription(context.getString(R.string.rule_enable, name)))
        rule.waitUntil(5_000) { !rules().single().enabled }
        assertEquals(null, card(card).categoryId)
        tap(hasContentDescription(context.getString(R.string.rule_enable, name)))
        rule.waitUntil(5_000) { card(card).categoryId == "c1" }

        tapAction(R.string.token_delete, R.string.type_cc_purchase)
        inDialog(text(R.string.cancel)).performClick()
        assertEquals(1, rules().size)
        tapAction(R.string.token_delete, R.string.type_cc_purchase)
        inDialog(text(R.string.token_delete)).performClick()
        rule.waitUntil(5_000) { rules().isEmpty() }
        assertEquals(null, card(card).categoryId)
    }

    @Test
    fun movingARuleChangesWhichOneWins() {
        val card = pending("Sample Store")
        insert(CardRule(order = 0, operator = RuleOperator.CONTAINS, pattern = "sample", categoryId = "c1"))
        insert(CardRule(order = 0, operator = RuleOperator.CONTAINS, pattern = "store", categoryId = "c2"))
        assertEquals("c1", card(card).categoryId)
        show()
        action(R.string.rule_move_up, "sample").assertIsNotEnabled()
        action(R.string.rule_move_down, "store").assertIsNotEnabled()
        action(R.string.rule_move_up, "store").performClick()
        rule.waitUntil(5_000) { rules().map { it.pattern } == listOf("store", "sample") }
        assertEquals("c2", card(card).categoryId)
        rule.waitForIdle()
        action(R.string.rule_move_up, "store").assertIsNotEnabled()
        action(R.string.rule_move_down, "store").assertIsEnabled().performClick()
        rule.waitUntil(5_000) { rules().map { it.pattern } == listOf("sample", "store") }
        assertEquals("c1", card(card).categoryId)
    }

    @Test
    fun anIncompleteRuleOrAnInvalidRegexCannotBeSaved() {
        show()
        tapText(R.string.rule_add)
        trySave()
        field(R.string.rule_text).assertTextContains(text(R.string.rule_text_missing))
        inDialog(text(R.string.rule_result_missing)).assertExists()
        choose(R.string.rule_name, R.string.rule_any_name)
        inDialog(text(R.string.rule_condition_missing)).assertExists()
        choose(R.string.rule_name, R.string.rule_regex)
        pickCategory("Food")
        for (wrong in listOf("(", "[a", "*", "a(?=b)", "((a{1000}){1000}){1000}")) {
            type(R.string.rule_text, wrong)
            field(R.string.rule_text).assertTextContains(text(R.string.rule_regex_wrong))
            trySave()
            assertEquals(emptyList<CardRule>(), rules())
        }
        type(R.string.rule_text, "a".repeat(256))
        field(R.string.rule_text).assertTextContains(text(R.string.edit_too_long))
        type(R.string.rule_text, "^sample (cafe|store)")
        type(R.string.card_note, "a".repeat(256))
        trySave()
        field(R.string.card_note).assertTextContains(text(R.string.edit_too_long))
        assertEquals(emptyList<CardRule>(), rules())
        type(R.string.card_note, "")
        save()
        assertEquals(listOf(RuleOperator.REGEX to "^sample (cafe|store)"), rules().map { it.operator to it.pattern })
    }

    @Test
    fun thePreviewReadsTheLast50MessagesOfChosenSendersAndStoresNothing() {
        receive(purchase("Old Store")) // the 51st
        repeat(46) { receive("Your code is $it") }
        receive(purchase("PAYMOBS Sample Store"))
        receive(purchase("SAMPLE CAFE"))
        receive(purchase("Sample Stranger"), STRANGER)
        receive(transfer)
        receive("Unknown message, EGP 500.00")
        insert(CardRule(order = 0, operator = RuleOperator.CONTAINS, pattern = "cafe", categoryId = "c1"))
        show()
        tapText(R.string.rule_add)
        type(R.string.rule_text, "sample")
        pickCategory("Shopping")
        type(R.string.card_note, "At {merchant}")
        val count = context.getString(R.string.rule_preview_count, "2", "50")
        inDialog(count).performScrollTo().assertIsDisplayed()
        inDialog("PAYMOBS Sample Store").assertExists()
        // The rule above it already chose the category of this one.
        inDialog("Category: Food").assertExists()
        inDialog("Category: Shopping").assertExists()
        inDialog("Description: At SAMPLE CAFE").assertExists()

        type(R.string.rule_text, "old store")
        inDialog(context.getString(R.string.rule_preview_no_match, "50")).assertExists()
        choose(R.string.rule_name, R.string.rule_any_name)
        choose(R.string.rule_type, R.string.type_ipn_out)
        inDialog(context.getString(R.string.rule_preview_count, "1", "50")).assertExists()
        for (table in listOf("sms_message", "review_card", "processed_fingerprint")) assertEquals(0, count(table))
        assertEquals(1, rules().size)
    }

    @Test
    fun withoutThePermissionTheInboxIsNotRead() {
        val refused = object : ContextWrapper(context) {
            override fun checkPermission(permission: String, pid: Int, uid: Int) = PackageManager.PERMISSION_DENIED
            override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_DENIED
            override fun getContentResolver() = error("read the inbox")
        }
        show(refused)
        tapText(R.string.rule_add)
        inDialog(text(R.string.rule_preview_permission)).assertExists()
    }

    @Test
    fun aDeletedCategoryOrLabelShowsAWarningAndCanBeReplaced() {
        insert(
            CardRule(
                order = 0, operator = RuleOperator.EQUALS, pattern = "x", categoryId = "gone", labelIds = setOf("l1", "gone"),
            ),
        )
        show()
        scrollTo(hasText(text(R.string.rule_category_gone))).assertExists()
        scrollTo(hasText(text(R.string.rule_labels_gone))).assertExists()
        tapAction(R.string.review_edit, "x", R.string.rule_name_equals)
        inDialog(text(R.string.rule_category_gone)).assertExists()
        pickCategory("Food")
        inDialog(text(R.string.card_labels)).performScrollTo().performClick()
        inDialog(text(R.string.picker_done)).performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.pick_labels)), 5_000)
        save()
        assertEquals("c1" to setOf("l1"), rules().single().run { categoryId to labelIds })
        rule.waitUntilDoesNotExist(hasText(text(R.string.rule_category_gone)), 5_000)
        rule.onNode(hasText(text(R.string.rule_labels_gone))).assertDoesNotExist()

        // Without a copy nothing is known about any of them.
        runBlocking { db.dao().replaceWalletCache(emptyList()) }
        rule.waitForIdle()
        rule.onNode(hasText(text(R.string.rule_category_gone))).assertDoesNotExist()
    }

    @Test
    fun anUnsavedRuleSurvivesRestoring() {
        show()
        tapText(R.string.rule_add)
        choose(R.string.rule_name, R.string.rule_starts)
        type(R.string.rule_text, "sam")
        pickCategory("Shopping")
        restoration.emulateSavedInstanceStateRestore()
        field(R.string.rule_text).assertTextContains("sam")
        save()
        assertEquals(listOf(Triple(RuleOperator.STARTS_WITH, "sam", "c2")), rules().map { Triple(it.operator, it.pattern, it.categoryId) })
    }

    private fun show(context: Context = this.context) {
        val dao = db.dao()
        val viewModel = RulesViewModel(context, dao, CardEnricher(dao)) { parser }
        val lists = WalletLists(walletApi(), TokenStore(this.context, "test_token"), dao, testSendState(this.context))
        val pickers = PickerViewModel(dao, lists) // never refreshed here
        restoration.setContent { RulesScreen(viewModel = viewModel, pickers = pickers) }
        rule.waitUntilExactlyOneExists(hasText(text(R.string.rule_add)), 5_000)
    }

    private fun purchase(merchant: String) =
        "Your credit card ending with#2222 was charged for EGP 199.00 at $merchant on 26/12/26  at 21:30. " +
            "Card available limit is EGP  10000.00. For more details, please visit https://cib.eg/mb"

    private val transfer = "يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 1250.00 جم من حسابك المنتهي بـ ********1111 " +
        "برقم مرجعي a1b2c3d4 بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666"

    private fun pending(merchant: String): Long = runBlocking {
        sent++
        MessageIngest(db.dao(), CardEnricher(db.dao())) { parser }.ingest(BANK, purchase(merchant), sent, sent)!!
    }

    private fun receive(text: String, sender: String = BANK) {
        context.contentResolver.insert(
            Sms.Inbox.CONTENT_URI,
            ContentValues().apply {
                put(Sms.ADDRESS, sender)
                put(Sms.BODY, text)
                put(Sms.DATE, ++sent)
            },
        )
    }

    private fun clearInbox() =
        context.contentResolver.delete(Sms.CONTENT_URI, "${Sms.ADDRESS} IN (?, ?)", arrayOf(BANK, STRANGER))

    private fun insert(new: CardRule) = runBlocking { CardEnricher(db.dao()).changeAndRecalculate { addRule(new) } }
    private fun rules() = runBlocking { db.dao().rulesNow() }
    private fun card(id: Long) = runBlocking { db.dao().card(id)!! }

    private fun count(table: String) = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use {
        it.moveToFirst()
        it.getInt(0)
    }

    private fun text(id: Int) = context.getString(id)
    private fun tapText(id: Int) = tap(hasText(text(id)))
    private fun tap(matcher: SemanticsMatcher) = scrollTo(matcher).performClick()

    private fun scrollTo(matcher: SemanticsMatcher) = rule.run {
        onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(matcher)
        onNode(matcher)
    }

    /** The button [name] of the rule for the merchant text [pattern]. */
    private fun action(name: Int, pattern: String, condition: Int = R.string.rule_name_contains) =
        scrollTo(hasContentDescription("${text(name)}: ${context.getString(condition, pattern)}"))

    private fun tapAction(name: Int, pattern: String, condition: Int = R.string.rule_name_contains) =
        action(name, pattern, condition).performClick()

    private fun tapAction(name: Int, type: Int) = tap(hasContentDescription("${text(name)}: ${text(type)}"))

    private fun field(label: Int) = rule.onNode(hasText(text(label)) and hasSetTextAction())
    private fun type(label: Int, value: String) = field(label).run {
        performScrollTo()
        performTextReplacement(value)
    }

    private fun inDialog(text: String) = (hasText(text) and hasAnyAncestor(isDialog())).let {
        rule.waitUntilExactlyOneExists(it, 5_000)
        rule.onNode(it)
    }

    private fun pickCategory(name: String) {
        inDialog(text(R.string.card_category)).performScrollTo().performClick()
        rule.waitUntilExactlyOneExists(hasText(text(R.string.pick_category)), 5_000)
        inDialog(name).performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.pick_category)), 5_000)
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
        inDialog(text(R.string.edit_save)).performClick()
        rule.waitUntilDoesNotExist(isDialog(), 5_000)
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
}

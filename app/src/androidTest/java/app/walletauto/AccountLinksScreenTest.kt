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
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.AccountMapping
import app.walletauto.data.CacheKind
import app.walletauto.data.MappingKind
import app.walletauto.data.Sender
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "links-test.db"
private const val BANK = "TestBank7"
private const val OFF = "TestBank8"
private const val STRANGER = "TestBank9"
private const val SENT = 1_798_000_000_000

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AccountLinksScreenTest {
    @get:Rule
    val rule = createComposeRule()
    private val restoration = StateRestorationTester(rule)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private lateinit var db: WalletDatabase

    /** CIB's templates under test names, so that the installed app never makes cards from this inbox. */
    private val parser = SmsParser(
        context.assets.open("templates.json").bufferedReader().use { it.readText() }.let { json ->
            val templates = JSONObject(json)
            val senders = templates.getJSONObject("templates")
            for (name in listOf(BANK, OFF, STRANGER)) senders.put(name, senders.getJSONArray("CIB"))
            templates.toString()
        },
    )
    private var sent = SENT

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
                    WalletCacheItem(CacheKind.ACCOUNT, "a1", "Everyday", "EGP"),
                    WalletCacheItem(CacheKind.ACCOUNT, "a2", "Savings", "EGP"),
                    WalletCacheItem(CacheKind.ACCOUNT, "a3", "Closed", "EGP", archived = true),
                ),
            )
            db.dao().insert(Sender(BANK))
            db.dao().insert(Sender(OFF, enabled = false))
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
    fun addingEditingMovingAndDeletingUpdatePendingCardsAtOnce() {
        val card = pending("3333")
        val other = pending("4444")
        show()

        tap(R.string.links_add)
        type(R.string.link_digits, " ٣٣٣٣ ")
        type(R.string.link_name, "  My card ")
        pickAccount("Everyday")
        choose(R.string.link_kind, R.string.link_credit_card)
        waitForCount(1)
        assertEquals("nothing is saved before Save", emptyList<AccountMapping>() to null, links() to account(card))
        save()
        val link = links().single()
        assertEquals(
            AccountMapping(link.id, "", MappingKind.CREDIT_CARD, "3333", "My card", "a1"), link,
        )
        assertEquals("a1" to null, account(card) to account(other))

        // Moved to another account.
        tapDescribed(context.getString(R.string.link_edit_number, "3333"))
        pickAccount("Savings")
        waitForCount(1)
        save()
        assertEquals(listOf(link.copy(accountId = "a2")), links())
        assertEquals("a2" to null, account(card) to account(other))

        // Edited: one card loses the account and the other gets it.
        tapDescribed(context.getString(R.string.link_edit_number, "3333"))
        type(R.string.link_digits, "4444")
        type(R.string.link_name, " ")
        choose(R.string.link_sender, BANK)
        waitForCount(2)
        save()
        assertEquals(listOf(link.copy(accountId = "a2", digits = "4444", label = null, sender = BANK)), links())
        assertEquals(null to "a2", account(card) to account(other))

        tapDescribed(context.getString(R.string.link_delete_number, "4444"))
        waitForCount(1)
        inDialog(text(R.string.cancel)).performClick()
        assertEquals(1, links().size)
        tapDescribed(context.getString(R.string.link_delete_number, "4444"))
        waitForCount(1)
        inDialog(text(R.string.token_delete)).performClick()
        rule.waitUntilDoesNotExist(isDialog(), 5_000)
        assertEquals(emptyList<AccountMapping>(), links())
        assertEquals(null, account(other))
    }

    @Test
    fun theCountFollowsACardThatArrivesWhileTheFormIsOpen() {
        show()
        tap(R.string.links_add)
        type(R.string.link_digits, "3333")
        pickAccount("Everyday")
        waitForCount(0)
        val card = pending("3333")
        waitForCount(1)
        save()
        assertEquals("a1", account(card))
    }

    @Test
    fun wrongOrDuplicateNumbersAreRefusedWithAClearError() {
        insert(AccountMapping(kind = MappingKind.DEBIT_CARD, digits = "1111", accountId = "a2"))
        show()
        tap(R.string.links_add)
        inDialog(text(R.string.edit_save)).performClick()
        inDialog(text(R.string.link_account_missing)).assertExists()
        for (wrong in listOf("", "111", "11111", "11a1", "-111", "1 11")) {
            type(R.string.link_digits, wrong)
            field(R.string.link_digits).assertTextContains(text(R.string.link_digits_wrong))
        }
        pickAccount("Everyday")
        type(R.string.link_digits, "١١١١")
        val duplicate = context.getString(R.string.link_duplicate, "Savings")
        field(R.string.link_digits).assertTextContains(duplicate)
        inDialog(text(R.string.edit_save)).performClick()
        rule.waitForIdle()
        assertEquals(listOf("a2"), links().map { it.accountId })

        // The same number from a named sender is another link.
        choose(R.string.link_sender, BANK)
        rule.onNodeWithText(duplicate).assertDoesNotExist()
        waitForCount(0)
        save()
        assertEquals(setOf("" to "a2", BANK to "a1"), links().map { it.sender to it.accountId }.toSet())

        // Editing one into the other is refused too, but saving a link as it is works.
        tapDescribed(context.getString(R.string.link_edit_number, "1111"), first = true)
        inDialog(text(R.string.link_edit)).assertIsDisplayed()
        choose(R.string.link_sender, R.string.link_any_sender)
        inDialog(text(R.string.edit_save)).performClick()
        field(R.string.link_digits).assertTextContains(duplicate)
        choose(R.string.link_sender, BANK)
        waitForCount(0)
        save()
        assertEquals(2, links().size)
    }

    @Test
    fun suggestionsComeFromChosenSendersOnlyAndStoreNothing() {
        val samples = checkNotNull(javaClass.classLoader!!.getResource("cib-messages.txt")).readText()
        for (block in samples.replace("\r\n", "\n").trim().split("\n\n")) receive(block.substringAfter("\n"))
        receive(atm("5555"), OFF)
        receive(atm("6666"), STRANGER)
        receive("Your code is 7777")
        insert(AccountMapping(kind = MappingKind.DEBIT_CARD, digits = "3333", accountId = "a1"))
        show()

        for (digits in listOf("1111", "2222")) {
            rule.waitUntilExactlyOneExists(hasContentDescription(context.getString(R.string.link_number, digits)), 5_000)
        }
        // Linked, from a sender that is off, from one not chosen, and not a transaction.
        for (digits in listOf("3333", "5555", "6666", "7777")) {
            rule.onNode(hasContentDescription(context.getString(R.string.link_number, digits))).assertDoesNotExist()
        }
        for (table in listOf("sms_message", "review_card", "processed_fingerprint")) assertEquals(0, count(table))
        assertEquals(1, links().size)

        tapDescribed(context.getString(R.string.link_number, "2222"))
        field(R.string.link_digits).assertTextContains("2222")
        pickAccount("Everyday")
        waitForCount(0)
        save()
        rule.waitUntilDoesNotExist(hasContentDescription(context.getString(R.string.link_number, "2222")), 5_000)
        val link = links().last()
        assertEquals(listOf(BANK, MappingKind.CREDIT_CARD, "2222"), listOf(link.sender, link.kind, link.digits))
    }

    @Test
    fun withoutThePermissionTheInboxIsNotRead() {
        val refused = object : ContextWrapper(context) {
            override fun checkPermission(permission: String, pid: Int, uid: Int) = PackageManager.PERMISSION_DENIED
            override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_DENIED
            override fun getContentResolver() = error("read the inbox")
        }
        show(refused)
        scrollTo(hasText(text(R.string.links_need_permission))).assertIsDisplayed()
    }

    @Test
    fun aLinkToAnArchivedOrMissingAccountShowsAWarning() {
        val warning = hasText(text(R.string.links_account_gone))
        val link = insert(AccountMapping(kind = MappingKind.DEBIT_CARD, digits = "1111", accountId = "a1"))
        show()
        rule.onNode(warning).assertDoesNotExist()
        for ((account, name) in listOf("a3" to "Closed", "deleted" to text(R.string.card_unknown_name))) {
            runBlocking { db.dao().update(link.copy(accountId = account)) }
            rule.waitUntilExactlyOneExists(warning, 5_000)
            rule.onNode(warning and hasText(name)).assertExists()
        }

        // Without a copy nothing is known about any account.
        runBlocking { db.dao().replaceWalletCache(emptyList()) }
        rule.waitUntilDoesNotExist(warning, 5_000)
        rule.onNode(hasContentDescription(context.getString(R.string.link_edit_number, "1111"))).assertExists()

        // A copy without this account, as after deleting the last one in Wallet.
        runBlocking { db.dao().insert(WalletCacheItem(CacheKind.CATEGORY, "c1", "Food")) }
        rule.waitUntilExactlyOneExists(warning, 5_000)
    }

    @Test
    fun theDefaultAccountOfASenderIsSetAndRemoved() {
        val card = pending("3333")
        show()
        scrollTo(hasText(BANK) and hasClickAction()).performClick()
        inDialog("Savings").performClick()
        waitForCount(1)
        assertEquals(null, account(card))
        inDialog(text(R.string.edit_save)).performClick()
        rule.waitUntilDoesNotExist(isDialog(), 5_000)
        assertEquals("a2", account(card))
        assertEquals("a2", runBlocking { db.dao().defaultAccount(BANK) })
        assertEquals(null, runBlocking { db.dao().defaultAccount(OFF) })

        runBlocking { db.dao().replaceWalletCache(listOf(WalletCacheItem(CacheKind.ACCOUNT, "a1", "Everyday"))) }
        rule.waitUntilExactlyOneExists(hasText(text(R.string.links_account_gone)), 5_000)

        tapDescribed(context.getString(R.string.edit_remove, BANK))
        waitForCount(1)
        inDialog(text(R.string.sender_remove)).performClick()
        rule.waitUntilDoesNotExist(isDialog(), 5_000)
        assertEquals(null, account(card))
        assertEquals(null, runBlocking { db.dao().defaultAccount(BANK) })
    }

    @Test
    fun anUnsavedLinkSurvivesRestoring() {
        show()
        tap(R.string.links_add)
        type(R.string.link_digits, "12")
        pickAccount("Savings")
        inDialog(text(R.string.edit_save)).performClick()
        restoration.emulateSavedInstanceStateRestore()
        field(R.string.link_digits).assertTextContains("12").assertTextContains(text(R.string.link_digits_wrong))
        type(R.string.link_digits, "1234")
        waitForCount(0)
        save()
        assertEquals(listOf("1234" to "a2"), links().map { it.digits to it.accountId })
    }

    private fun show(context: Context = this.context) {
        val dao = db.dao()
        val viewModel = AccountLinksViewModel(context, dao, CardEnricher(dao)) { parser }
        val lists = WalletLists(walletApi(), TokenStore(this.context, "test_token"), dao, testSendState(this.context))
        val pickers = PickerViewModel(dao, lists) // never refreshed here
        restoration.setContent { AccountLinksScreen(viewModel = viewModel, pickers = pickers) }
        rule.waitUntilExactlyOneExists(hasText(text(R.string.links_add)), 5_000)
    }

    private fun atm(digits: String) =
        "تم سحب مبلغ  EGP 1000.00  من بطاقة الخصم المباشر المنتهية بـ **$digits من SAMPLE ATM CAIRO " +
            "في 27/12/26 23:53 ، الرصيد المتاح EGP 400.00"

    private fun pending(digits: String): Long = runBlocking {
        sent++
        MessageIngest(db.dao(), CardEnricher(db.dao())) { parser }.ingest(BANK, atm(digits), sent, sent)!!
    }

    private fun receive(text: String, sender: String = BANK) {
        context.contentResolver.insert(
            Sms.Inbox.CONTENT_URI,
            ContentValues().apply {
                put(Sms.ADDRESS, sender)
                put(Sms.BODY, text)
            },
        )
    }

    private fun clearInbox() = context.contentResolver.delete(
        Sms.CONTENT_URI, "${Sms.ADDRESS} IN (?, ?, ?)", arrayOf(BANK, OFF, STRANGER),
    )

    private fun insert(link: AccountMapping) = link.copy(id = runBlocking { db.dao().insert(link) })
    private fun links() = runBlocking { db.dao().links().first() }
    private fun account(card: Long) = runBlocking { db.dao().card(card)!!.accountId }

    private fun count(table: String) = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use {
        it.moveToFirst()
        it.getInt(0)
    }

    private fun text(id: Int) = context.getString(id)
    private fun tap(id: Int) = rule.onNodeWithText(text(id)).performClick()
    private fun field(label: Int) = rule.onNode(hasText(text(label)) and hasSetTextAction())
    private fun type(label: Int, value: String) = field(label).run {
        performScrollTo()
        performTextReplacement(value)
    }

    private fun scrollTo(matcher: SemanticsMatcher) = rule.run {
        onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(matcher)
        onNode(matcher)
    }

    private fun tapDescribed(description: String, first: Boolean = false) {
        val matcher = hasContentDescription(description)
        rule.waitUntilAtLeastOneExists(matcher, 5_000)
        if (first) rule.onAllNodes(matcher)[0].performClick() else scrollTo(matcher).performClick()
    }

    private fun inDialog(text: String) = (hasText(text) and hasAnyAncestor(isDialog())).let {
        rule.waitUntilExactlyOneExists(it, 5_000)
        rule.onNode(it)
    }

    private fun pickAccount(name: String) {
        inDialog(text(R.string.card_account)).performScrollTo().performClick()
        rule.waitUntilExactlyOneExists(hasText(text(R.string.pick_account)), 5_000)
        inDialog(name).performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.pick_account)), 5_000)
    }

    private fun choose(label: Int, choice: Int) = choose(label, text(choice))
    private fun choose(label: Int, choice: String) {
        inDialog(text(label)).performScrollTo().performClick()
        val item = hasText(choice) and hasAnyAncestor(isPopup())
        rule.waitUntilExactlyOneExists(item, 5_000)
        rule.onNode(item).performClick()
        rule.waitForIdle()
    }

    private fun waitForCount(count: Int) =
        rule.waitUntilExactlyOneExists(hasText(context.getString(R.string.links_affected, count.toString())), 5_000)

    private fun save() {
        inDialog(text(R.string.edit_save)).performClick()
        rule.waitUntilDoesNotExist(isDialog(), 5_000)
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
}

package app.walletauto

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import android.provider.Telephony.Sms
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.content.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.Sender
import app.walletauto.data.WalletDatabase
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith

private const val NAME = "setup-test"
private const val BANK = "TestBank8"
private const val TOKEN = "madeUpToken0000000000008888"

/** With its own settings, token and database. An interceptor answers for Wallet, so nothing is really sent. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SetupScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val store = TokenStore(context, "test_token")
    private val state = testSendState(context)
    private val settings = Settings(object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(NAME, mode)
    })
    private lateinit var db: WalletDatabase

    /** Null for no connection. */
    private var categories: String? = "Charges, Fees"
    private val api = walletApi(
        client = OkHttpClient.Builder().addInterceptor { chain ->
            val category = categories ?: throw IOException("offline")
            val body = when (chain.request().url.pathSegments.last()) {
                "accounts" -> """{"accounts":[{"id":"a1","name":"My CIB","currencyCode":"EGP"}]}"""
                "categories" -> """{"categories":[{"id":"c1","name":"$category"}]}"""
                else -> """{"labels":[]}"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(body.toResponseBody()).build()
        }.build(),
    )

    /** What an app that was just opened has. */
    private inner class Opened {
        val enricher = CardEnricher(db.dao())
        val setup = SetupViewModel(context, settings, db.dao(), enricher, state)
        val token = TokenViewModel(context, store, api, state)
        val senders = SendersViewModel(context, db.dao(), enricher)
        val links = AccountLinksViewModel(context, db.dao(), enricher) { SmsParser.open(context) }
        val importStart = ImportStartViewModel(
            context, settings,
            InboxScan(
                context, db.dao(), MessageIngest(db.dao(), enricher) { SmsParser.open(context) }, settings,
                CardNotifications(context, db),
            ),
        )
        val pickers = PickerViewModel(db.dao(), WalletLists(api, store, db.dao(), state))
    }

    private var opened by mutableStateOf<Opened?>(null)

    @Before
    fun open() {
        for (permission in listOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS)) {
            shell("pm grant ${context.packageName} $permission")
        }
        shell("appops set ${context.packageName} WRITE_SMS allow") // otherwise only the default SMS app may write
        clear()
        val row = ContentValues().apply {
            put(Sms.ADDRESS, BANK)
            put(Sms.BODY, "EGP 5")
        }
        context.contentResolver.insert(Sms.Inbox.CONTENT_URI, row)
        db = WalletDatabase.open(context, "$NAME.db")
    }

    @After
    fun close() {
        db.close()
        clear()
        shell("appops set ${context.packageName} WRITE_SMS default")
    }

    private fun clear() {
        store.delete()
        context.contentResolver.delete(Sms.CONTENT_URI, "${Sms.ADDRESS} = ?", arrayOf(BANK))
        context.deleteDatabase("$NAME.db")
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit(commit = true) { clear() }
    }

    @Test
    fun leadsThroughEveryStepAndReturnsToItWhenReopened() {
        reopen(1)
        rule.onNodeWithText(text(R.string.setup_need_token)).assertIsDisplayed()
        next().assertIsNotEnabled()
        rule.onNode(hasSetTextAction()).performTextInput(TOKEN)
        categories = null
        tap(R.string.token_check_save)
        waitFor(R.string.token_no_connection)
        next().assertIsNotEnabled()
        categories = "Charges, Fees"
        tap(R.string.token_check_save)
        waitFor(R.string.token_ok)

        reopen(1)
        next().performClick()
        reopen(2)
        next().performClick()

        reopen(3)
        rule.onNodeWithText(text(R.string.setup_need_sender)).assertIsDisplayed()
        next().assertIsNotEnabled()
        rule.waitUntilExactlyOneExists(hasText(BANK), 5_000)
        rule.onNode(hasText(text(R.string.sender_choose)) and hasAnyAncestor(hasText(BANK))).performClick()
        rule.waitUntilExactlyOneExists(isEnabled() and hasText(text(R.string.setup_next)), 5_000)
        next().performClick()

        reopen(4)
        rule.waitUntilExactlyOneExists(hasText("My CIB"), 5_000)
        tap(R.string.back)
        waitForStep(3)
        next().performClick()
        waitForStep(4)
        Espresso.pressBack()
        waitForStep(3)
        next().performClick()
        waitForStep(4)
        tap(R.string.setup_skip)

        reopen(5)
        rule.onNodeWithText("Charges, Fees").assertIsDisplayed()
        next().performClick()

        reopen(6)
        assertFalse(opened!!.setup.done!!)
        assertEquals(false, settings.setupDone)
        tap(R.string.setup_finish)
        rule.runOnIdle { assertTrue(opened!!.setup.done!!) }
        assertEquals(true, settings.setupDone)
    }

    @Test
    fun goesBackToAStepThatIsNoLongerDone() {
        ready(SetupStep.IMPORT_START)
        reopen(6)
        runBlocking { db.dao().enableSender(BANK, false) }
        waitForStep(3)
        next().assertIsNotEnabled()
        state.pause(PauseReason.WRONG_TOKEN) { true }
        waitForStep(1)
        rule.onNodeWithText(text(R.string.setup_token_refused)).assertIsDisplayed()
        next().assertIsNotEnabled()
        tap(R.string.token_test)
        rule.waitUntilExactlyOneExists(isEnabled() and hasText(text(R.string.setup_next)), 5_000)
        waitForStep(1)
        store.delete()
        reopen(1)
        rule.onNodeWithText(text(R.string.setup_need_token)).assertIsDisplayed()
    }

    @Test
    fun saysWhyTheListsDidNotLoadAndTriesAgain() {
        ready(SetupStep.LINKS)
        categories = null
        reopen(4)
        waitFor(R.string.token_no_connection)
        rule.onNodeWithText(text(R.string.setup_skip)).assertIsEnabled()
        categories = "Food"
        tap(R.string.setup_try_again)
        rule.waitUntilExactlyOneExists(hasText("My CIB"), 5_000)
    }

    @Test
    fun asksForAFeeCategoryOnlyWhenWalletHasNoneByThatName() {
        ready(SetupStep.FEE_CATEGORY)
        categories = "Bank"
        reopen(5)
        waitFor(R.string.fee_type_category_missing)
        tap(R.string.card_category)
        rule.onNode(hasText("Bank") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntilDoesNotExist(hasText(text(R.string.fee_type_category_missing)), 5_000)
        rule.onNodeWithText("Bank").assertIsDisplayed()
        val used = runBlocking { db.dao().feeTypes().first() }.map { it.categoryId }
        assertEquals(listOf("c1", "c1"), used)
    }

    /** The picker counts in UTC, which is on another day than here for a part of every day. */
    @Test
    fun theImportStartIsTheStartOfTheChosenDayHere() {
        ready(SetupStep.IMPORT_START)
        val before = TimeZone.getDefault()
        try {
            for (zone in listOf("Pacific/Kiritimati", "Africa/Cairo", "Pacific/Pago_Pago")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                reopen(6)
                tap(R.string.import_choose)
                val done = hasText(text(R.string.picker_done)) and hasAnyAncestor(isDialog())
                rule.onNode(done).assertIsNotEnabled()
                // Only today has this in its name.
                rule.onAllNodes(hasText("Today", substring = true) and hasClickAction()).onFirst().performClick()
                rule.onNode(done).performClick()
                val today = LocalDate.now().atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
                rule.waitUntil(5_000) { settings.importStart == today }
            }
            tap(R.string.import_now)
            rule.waitUntil(5_000) { System.currentTimeMillis() - settings.importStart in 0..5_000 }
        } finally {
            TimeZone.setDefault(before)
        }
    }

    /** Everything before [step] is done. */
    private fun ready(step: SetupStep) {
        settings.startSetup()
        settings.setupStep = step
        assertTrue(store.save(TOKEN))
        runBlocking { db.dao().chooseSender(Sender(BANK)) }
    }

    /** As after the app was closed: only what is on disk is left. */
    private fun reopen(step: Int) {
        val first = opened == null
        rule.runOnUiThread { opened = Opened() }
        if (first) rule.setContent {
            val now = opened!!
            key(now) {
                if (now.setup.done == false) {
                    SetupScreen(now.setup, now.token, now.senders, now.links, now.importStart, now.pickers)
                }
            }
        }
        waitForStep(step)
    }

    private fun waitForStep(step: Int) =
        rule.waitUntilExactlyOneExists(hasText(context.getString(R.string.setup_step, "$step", "6")), 5_000)

    private fun next() = rule.onNodeWithText(text(R.string.setup_next))
    private fun waitFor(id: Int) = rule.waitUntilExactlyOneExists(hasText(text(id)), 5_000)
    private fun tap(id: Int) = rule.onNodeWithText(text(id)).performClick()
    private fun text(id: Int) = context.getString(id)

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
}

/** For a test that opens the real [MainActivity], whatever was done on this phone before. */
class SetupIs(private val done: Boolean) : ExternalResource() {
    private val prefs = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var before: Boolean? = null
    private var step: String? = null

    override fun before() {
        before = if ("setup_done" in prefs) prefs.getBoolean("setup_done", false) else null
        step = prefs.getString("setup_step", null)
        prefs.edit(commit = true) { putBoolean("setup_done", done).remove("setup_step") }
    }

    override fun after() = prefs.edit(commit = true) {
        before?.let { putBoolean("setup_done", it) } ?: remove("setup_done")
        putString("setup_step", step)
    }
}

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SetupInMainActivityTest {
    @get:Rule(order = 0)
    val setup = SetupIs(done = false)

    @get:Rule(order = 1)
    val rule = createEmptyComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun aNotificationDoesNotLeadAroundTheSetup() {
        for (intent in listOf(openCardIntent(context, 1), openTokenIntent(context))) {
            ActivityScenario.launch<MainActivity>(intent).use {
                val step = hasText(context.getString(R.string.setup_step, "1", "6"))
                rule.waitUntilExactlyOneExists(step, 10_000)
                rule.onNodeWithText(context.getString(R.string.review_title)).assertDoesNotExist()
            }
        }
    }
}

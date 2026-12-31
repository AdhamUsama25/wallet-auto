package app.walletauto

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.CacheKind
import app.walletauto.data.Rule
import app.walletauto.data.RuleOperator
import app.walletauto.data.Sender
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "settings-screen-test"
private const val SENT = 1_798_000_000_000

/** With its own settings, token, database and state of sending. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SettingsScreenTest {
    @get:org.junit.Rule
    val rule = createComposeRule()

    private var smsAllowed = true
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Taking a real permission away would end this process. */
    private val context = object : ContextWrapper(app) {
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(NAME, mode)
        override fun checkSelfPermission(permission: String) =
            if (smsAllowed) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
    }
    private val settings = Settings(context)
    private val store = TokenStore(app, "test_token")
    private val state = testSendState(app)
    private lateinit var db: WalletDatabase
    private val opened = mutableListOf<String>()

    @Before
    fun open() {
        clear()
        db = WalletDatabase.open(app, NAME)
    }

    @After
    fun close() {
        db.close()
        state.resume()
        clear()
    }

    private fun clear() {
        store.delete()
        app.deleteDatabase(NAME)
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun show(): SettingsViewModel {
        val viewModel = SettingsViewModel(context, db.dao(), store, state)
        viewModel.check()
        rule.setContent { SettingsScreen({ opened += it }, false, { true }, {}, viewModel) }
        return viewModel
    }

    @Test
    fun everySettingOpensItsScreen() {
        show()
        val routes = mapOf(
            R.string.token_title to "token", R.string.permissions_title to "permissions", R.string.senders_title to "senders",
            R.string.links_title to "links", R.string.rules_title to "rules", R.string.fee_types_title to "fees",
            R.string.instapay_title to "instaPay", R.string.import_title to "importStart",
        )
        for (title in routes.keys) rule.onNode(hasText(text(title)) and hasClickAction()).performScrollTo().performClick()
        assertEquals(routes.values.toList(), opened)
    }

    @Test
    fun warningsAppearAndGoWithTheirCause() {
        val categories = listOf(WalletCacheItem(CacheKind.CATEGORY, "c1", "Food"))
        assertTrue(store.save("madeUpToken0000000000005555"))
        runBlocking {
            db.dao().chooseSender(Sender("CIB"))
            db.dao().replaceWalletCache(categories)
            db.dao().setFeeCategory("c1")
            db.dao().addRule(Rule(order = 0, operator = RuleOperator.CONTAINS, pattern = "a", categoryId = "c1"))
        }
        val viewModel = show()
        rule.waitForIdle()
        val badge = hasContentDescription(text(R.string.settings_warning))
        rule.onNode(badge).assertDoesNotExist()

        fun warns(title: Int, warning: Int, cause: () -> Unit, fix: () -> Unit) {
            cause()
            viewModel.check()
            rule.waitUntilExactlyOneExists(hasText(text(warning), substring = true), 5_000)
            rule.onNode(badge, useUnmergedTree = true).assertExists()
            opened.clear()
            rule.onNode(hasText(text(warning), substring = true) and hasText(text(title)) and hasClickAction())
                .performScrollTo().performClick()
            assertEquals(1, opened.size)
            fix()
            viewModel.check()
            rule.waitUntilDoesNotExist(hasText(text(warning), substring = true), 5_000)
        }
        warns(R.string.permissions_title, R.string.permission_sms_refused, { smsAllowed = false }) { smsAllowed = true }
        warns(R.string.token_title, R.string.token_missing, store::delete) { store.save("madeUpToken0000000000005555") }
        for (reason in PauseReason.entries) {
            warns(R.string.token_title, reason.message, { state.pause(reason) { true } }, state::resume)
        }
        warns(
            R.string.senders_title, R.string.senders_none_enabled,
            { runBlocking { db.dao().enableSender("CIB", false) } }, { runBlocking { db.dao().enableSender("CIB", true) } },
        )
        val other = listOf(WalletCacheItem(CacheKind.CATEGORY, "c2", "Other"))
        for ((title, warning) in listOf(
            R.string.fee_types_title to R.string.fee_type_category_gone, R.string.rules_title to R.string.rule_category_gone,
        )) {
            warns(
                title, warning, { runBlocking { db.dao().replaceWalletCache(other) } },
                { runBlocking { db.dao().replaceWalletCache(categories) } },
            )
        }
        rule.waitUntilDoesNotExist(badge, 5_000)
    }

    @Test
    fun theLockSaysWhyItIsNotAvailable() {
        var possible by mutableStateOf(false)
        var on by mutableStateOf(false)
        val viewModel = SettingsViewModel(context, db.dao(), store, state)
        rule.setContent {
            // A new key, as after a return from Android's settings.
            key(possible) { SettingsScreen({}, on, { possible }, { on = it }, viewModel) }
        }
        val row = hasText(text(R.string.lock_title)) and isToggleable()
        rule.onNode(row).performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText(text(R.string.lock_unavailable), useUnmergedTree = true).assertExists()
        rule.onNodeWithText(text(R.string.lock_set_up)).performScrollTo().assertIsDisplayed()

        possible = true
        rule.onNode(row).performScrollTo().assertIsEnabled().performClick()
        assertTrue(on)
        rule.onNodeWithText(text(R.string.lock_set_up)).assertDoesNotExist()

        possible = false
        rule.onNodeWithText(text(R.string.lock_not_working), useUnmergedTree = true).assertExists()
        rule.onNode(row).performScrollTo().assertIsEnabled()
    }

    @Test
    fun editsTheInstaPayMarkers() {
        val markers = InstaPayMarkersViewModel(settings)
        rule.setContent { InstaPayMarkersScreen(viewModel = markers) }
        rule.onNodeWithText(text(R.string.instapay_restore)).performScrollTo().assertIsNotEnabled()
        for (blank in listOf("", "  ", "\u200F")) {
            add(blank)
            rule.onNodeWithText(text(R.string.instapay_blank)).assertExists()
        }
        // The parser sees no difference between these and a default one.
        for (same in listOf("instapay", " IPN ", "انستاباي", "تحويل  لحظي")) {
            add(same)
            rule.onNodeWithText(text(R.string.instapay_duplicate)).assertExists()
        }
        assertEquals(DEFAULT_INSTAPAY_MARKERS, settings.instaPayMarkers)

        add(" NewPay ")
        rule.onNodeWithText(text(R.string.instapay_duplicate)).assertDoesNotExist()
        assertEquals(DEFAULT_INSTAPAY_MARKERS + "NewPay", settings.instaPayMarkers)

        for (marker in settings.instaPayMarkers) {
            rule.onNode(hasContentDescription(context.getString(R.string.edit_remove, marker))).performScrollTo().performClick()
        }
        rule.onNodeWithText(text(R.string.instapay_none)).assertExists()
        assertEquals(emptySet<String>(), settings.instaPayMarkers)
        assertFalse(isInstaPay("via InstaPay EGP 5", settings.instaPayMarkers))

        rule.onNodeWithText(text(R.string.instapay_restore)).performScrollTo().performClick()
        assertEquals(DEFAULT_INSTAPAY_MARKERS, settings.instaPayMarkers)
    }

    /** One app, never closed: the marker is added between two messages. */
    @Test
    fun aNewMarkerCountsForTheNextMessage() {
        val enricher = CardEnricher(db.dao())
        val messages = MessageIngest(db.dao(), enricher) { SmsParser.open(context) }
        val acceptance = Acceptance(context, db.dao(), enricher) { SmsParser.open(context) }
        val review = ReviewViewModel(context, SavedStateHandle(), db.dao(), settings, enricher, acceptance, state)
        val markers = InstaPayMarkersViewModel(settings)
        runBlocking { db.dao().chooseSender(Sender("CIB")) }
        fun arrives(text: String, at: Long) = runBlocking { messages.ingest("CIB", text, at, at) }!!
        rule.setContent { ReviewScreen({}, viewModel = review) }

        val first = arrives("Money moved with NewPay: EGP 500.00", SENT)
        rule.waitUntilExactlyOneExists(hasText("EGP 500.00", substring = true), 5_000)
        rule.onNodeWithText(text(R.string.instapay_mentioned)).assertDoesNotExist()
        runBlocking { db.dao().deleteCard(first, SENT) }

        assertNull(markers.add("newpay"))
        arrives("Money moved with NewPay: EGP 700.00", SENT + 60_000)
        rule.waitUntilExactlyOneExists(hasText("EGP 700.00", substring = true), 5_000)
        rule.onNodeWithText(text(R.string.instapay_mentioned)).assertIsDisplayed()
        assertEquals(1, runBlocking { db.dao().cards(CardFilter(), REVIEW_STATES).first() }.cards.size)
    }

    private fun add(marker: String) {
        rule.onNode(hasSetTextAction()).performScrollTo().performTextReplacement(marker)
        rule.onNode(hasText(text(R.string.instapay_add)) and hasClickAction()).performClick()
    }

    private fun text(id: Int) = context.getString(id)
}

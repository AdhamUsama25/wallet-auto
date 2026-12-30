package app.walletauto

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.os.ParcelFileDescriptor
import android.provider.Telephony.Sms
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.ReviewCard
import app.walletauto.data.Sender
import app.walletauto.data.SmsMessage
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "senders-test.db"
private const val BANK = "TestBank7"
private const val PERSON = "+20100000007"

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SendersScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private lateinit var db: WalletDatabase

    @Before
    fun open() {
        for (permission in listOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS)) {
            shell("pm grant ${context.packageName} $permission")
        }
        shell("appops set ${context.packageName} WRITE_SMS allow") // otherwise only the default SMS app may write
        for (address in listOf(BANK, BANK, PERSON)) {
            context.contentResolver.insert(
                Sms.Inbox.CONTENT_URI,
                ContentValues().apply {
                    put(Sms.ADDRESS, address)
                    put(Sms.BODY, "EGP 5")
                },
            )
        }
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
    }

    @After
    fun close() {
        context.contentResolver.delete(Sms.CONTENT_URI, "${Sms.ADDRESS} IN (?, ?)", arrayOf(BANK, PERSON))
        shell("appops set ${context.packageName} WRITE_SMS default")
        db.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun choosesDisablesAndRemovesASenderAndStoresNothingElse() {
        val viewModel = SendersViewModel(context, db.dao(), CardEnricher(db.dao()))
        rule.setContent { SendersScreen(viewModel = viewModel) }

        rule.waitUntilExactlyOneExists(hasText(BANK), 5_000) // once, although it sent two messages
        rule.onNodeWithText(PERSON).assertIsDisplayed()
        assertEquals(emptyList<Sender>(), saved())

        rule.onNode(hasText(text(R.string.sender_choose)) and hasAnyAncestor(hasText(BANK))).performClick()
        rule.waitUntilExactlyOneExists(isToggleable(), 5_000)
        assertEquals(listOf(Sender(BANK)), saved())

        rule.onNode(isToggleable()).performClick()
        rule.waitUntilExactlyOneExists(hasText(text(R.string.sender_disabled)), 5_000)
        rule.onNode(isToggleable()).assertIsOff()
        assertEquals(listOf(Sender(BANK, enabled = false)), saved())

        runBlocking { viewModel.choose(BANK).join() } // a second tap changes nothing
        assertEquals(listOf(Sender(BANK, enabled = false)), saved())

        rule.onNodeWithText(text(R.string.sender_remove)).performClick()
        rule.waitUntilDoesNotExist(isToggleable(), 5_000)
        assertEquals(emptyList<Sender>(), saved())
        rule.onNodeWithText(BANK).assertIsDisplayed() // offered again
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM sms_message").use {
            it.moveToFirst()
            assertEquals(0, it.getInt(0))
        }
    }

    @Test
    fun removingASenderTakesItsDefaultAccountFromPendingCards() {
        val dao = db.dao()
        val card = runBlocking {
            dao.insert(Sender(BANK, defaultAccountId = "a1"))
            val message = SmsMessage(sender = BANK, body = "EGP 5", sentAt = 1, receivedAt = 1, fingerprint = "a")
            dao.insertIfNew(message) {
                ReviewCard(smsId = it, type = TransactionType.NOT_UNDERSTOOD, accountId = "a1", occurredAt = 1)
            }!!
        }
        runBlocking { SendersViewModel(context, dao, CardEnricher(dao)).remove(BANK).join() }
        assertEquals(emptyList<Sender>(), saved())
        assertEquals(null, runBlocking { dao.card(card)!!.accountId })
    }

    private fun saved() = runBlocking { db.dao().senders().first() }
    private fun text(id: Int) = context.getString(id)

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
}

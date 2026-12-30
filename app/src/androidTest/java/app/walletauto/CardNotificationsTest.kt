package app.walletauto

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.ReviewCard
import app.walletauto.data.SmsMessage
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "notifications-test.db"
private const val SENT = 1_798_000_000_000

/** The real notifications of the phone, for cards in a database of their own. */
@RunWith(AndroidJUnit4::class)
class CardNotificationsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val background = CoroutineScope(Dispatchers.IO)
    private lateinit var db: WalletDatabase
    private lateinit var notifications: CardNotifications

    @Before
    fun open() {
        if (Build.VERSION.SDK_INT >= 33) {
            val command = "pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .use { it.readBytes() }
        }
        manager.cancelAll()
        waitUntil { manager.activeNotifications.isEmpty() }
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        notifications = CardNotifications(context, db)
    }

    @After
    fun close() {
        background.cancel()
        manager.cancelAll()
        db.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun showsTheDetailsButNotOnALockedPhone() {
        val id = add("SHOP")
        show(id)
        val card = shown(id)
        assertEquals("-1,250.00 EGP", card.text(Notification.EXTRA_TITLE))
        assertEquals("SHOP", card.text(Notification.EXTRA_TEXT))
        for (notification in listOf(card, summary())) {
            assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
            val locked = notification.publicVersion.extras
            val texts = locked.keySet().mapNotNull { @Suppress("DEPRECATION") (locked.get(it) as? CharSequence)?.toString() }
            assertTrue(texts.isNotEmpty())
            for (detail in listOf("SHOP", "1,250", "bank text")) assertFalse(texts.any { detail in it })
        }
    }

    @Test
    fun aCardThatIsNotUnderstoodAsksToBeCompleted() {
        val id = add(null)
        show(id)
        assertEquals(context.getString(R.string.type_not_understood), shown(id).text(Notification.EXTRA_TITLE))
        assertEquals(context.getString(R.string.notification_incomplete), shown(id).text(Notification.EXTRA_TEXT))
    }

    @Test
    fun manyCardsAlertOnceAndOneCardAlertsByItself() {
        val ids = (1..10).map { add("SHOP $it") }
        show(*ids.toLongArray())
        waitUntil { cards().size == 10 }
        assertTrue((cards().map { it.notification } + summary()).all { it.groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY })

        Thread.sleep(2_000) // Android drops updates, here of the summary, from an app that notifies too fast
        val next = add("NEXT")
        show(next)
        assertEquals(Notification.GROUP_ALERT_CHILDREN, shown(next).groupAlertBehavior)
        waitUntil { summary().groupAlertBehavior == Notification.GROUP_ALERT_CHILDREN }
    }

    /** Over its limit Android drops new notifications, so old ones make room. */
    @Test
    fun theNewestCardsAreShownWhenThereAreTooMany() {
        val ids = (1..40).map { add("SHOP $it") }
        show(*ids.take(39).toLongArray())
        waitUntil { cards().map { it.id.toLong() }.sorted() == ids.subList(27, 39) }
        show(ids.last())
        waitUntil { cards().map { it.id.toLong() }.sorted() == ids.takeLast(12) }
    }

    @Test
    fun anAnsweredCardLosesItsNotification() {
        background.launch { notifications.removeAnswered() }
        val (deleted, accepted, other) = (1..3).map { add("SHOP $it") }
        show(deleted, accepted, other)
        waitUntil { cards().size == 3 }
        runBlocking { db.dao().deleteCard(deleted, SENT) }
        waitUntil { cards().map { it.id.toLong() }.sorted() == listOf(accepted, other) }
        db.openHelper.writableDatabase.execSQL("UPDATE review_card SET status = 'QUEUED' WHERE id = $accepted")
        db.invalidationTracker.refreshAsync() // Room does this itself after a DAO call
        waitUntil { cards().map { it.id.toLong() } == listOf(other) }
        summary()
        runBlocking { db.dao().deleteCard(other, SENT) }
        waitUntil { manager.activeNotifications.isEmpty() }

        show(deleted, accepted) // answered before the notification was made
        Thread.sleep(500)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun theIntentCarriesTheCardUnlessItComesFromTheRecentApps() {
        val intent = openCardIntent(context, 7)
        assertEquals(7L, cardToShow(intent))
        assertNull(cardToShow(intent.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
        assertNull(cardToShow(openCardIntent(context, null)))
    }

    private fun show(vararg ids: Long) = runBlocking { notifications.show(ids.toList()) }

    private fun cards(): List<StatusBarNotification> =
        manager.activeNotifications.filter { it.id != 0 && it.notification.group == "new cards" }

    private fun shown(id: Long): Notification {
        waitUntil { cards().any { it.id.toLong() == id } }
        return cards().single { it.id.toLong() == id }.notification
    }

    private fun summary(): Notification {
        fun find() = manager.activeNotifications.find { it.id == 0 && it.notification.group == "new cards" }
        waitUntil { find() != null }
        return find()!!.notification
    }

    private fun Notification.text(key: String) = extras.getCharSequence(key).toString()

    /** Android shows and removes notifications a moment after the call. */
    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            assertTrue("Timed out", System.currentTimeMillis() < deadline)
            Thread.sleep(20)
        }
    }

    /** Without a merchant the card is "not understood". */
    private fun add(merchant: String?): Long = runBlocking {
        val message = SmsMessage(
            sender = "CIB", body = "bank text", sentAt = SENT, receivedAt = SENT, fingerprint = "$merchant",
        )
        db.dao().insertIfNew(message) {
            ReviewCard(
                smsId = it,
                type = if (merchant == null) TransactionType.NOT_UNDERSTOOD else TransactionType.CC_PURCHASE,
                amountMinor = if (merchant == null) null else -125_000,
                currency = "EGP",
                merchant = merchant,
                occurredAt = SENT,
            )
        }!!
    }
}

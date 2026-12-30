package app.walletauto

import android.Manifest
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.provider.Telephony.Sms
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.walletauto.data.ProcessedFingerprint
import app.walletauto.data.Sender
import app.walletauto.data.WalletDatabase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "catch-up-test"
private const val BANK = "TestBank9"
private const val OFF = "TestBank9Off"
private val DAY = 1.days.inWholeMilliseconds
private val HOUR = 1.hours.inWholeMilliseconds

/** Scans the real inbox of the phone, with its own senders, database and settings. */
@RunWith(AndroidJUnit4::class)
class CatchUpWorkerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val parser = SmsParser.open(context)
    private lateinit var db: WalletDatabase
    private lateinit var settings: Settings
    private val now = System.currentTimeMillis()

    @Before
    fun open() {
        for (permission in listOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS)) {
            shell("pm grant ${context.packageName} $permission")
        }
        shell("appops set ${context.packageName} WRITE_SMS allow") // otherwise only the default SMS app may write
        clear()
        db = WalletDatabase.open(context, NAME)
        // The scan that MainActivity starts uses the app's real settings, so stay out of its way.
        settings = openSettings()
        settings.finishSetup()
        settings.importStart = now - 60 * DAY
        runBlocking {
            db.dao().insert(Sender(BANK))
            db.dao().insert(Sender(OFF, enabled = false))
        }
    }

    @After
    fun close() {
        db.close()
        clear()
        shell("appops set ${context.packageName} WRITE_SMS default")
    }

    private fun openSettings() = Settings(object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(NAME, mode)
    })

    private fun clear() {
        context.contentResolver.delete(Sms.CONTENT_URI, "${Sms.ADDRESS} IN (?, ?)", arrayOf(BANK, OFF))
        context.deleteDatabase(NAME)
        context.deleteSharedPreferences(NAME)
    }

    @Test
    fun findsAMissedMessageOnceWithBothTimes() {
        receive("EGP 1", receivedAt = now - HOUR, sentAt = now - 2 * HOUR)
        receive("EGP 2", receivedAt = now - HOUR, sender = OFF)
        scan()
        scan()
        assertEquals(listOf("EGP 1"), saved())
        assertEquals(1, count("sms_message WHERE sentAt = ${now - 2 * HOUR} AND receivedAt = ${now - HOUR}"))
        assertEquals(1, count("review_card WHERE occurredAt = ${now - 2 * HOUR}"))
    }

    @Test
    fun aMessageReceivedLiveIsNotSavedAgain() {
        receive("EGP 1", receivedAt = now - HOUR, sentAt = now - 2 * HOUR)
        // The receiver's own time of receipt is a little later than the inbox's.
        runBlocking { ingest().ingest(BANK, "EGP 1", now - 2 * HOUR, now - HOUR + 1_400) }
        scan()
        assertEquals(1, count("review_card"))
    }

    @Test
    fun startsADayBeforeTheLastScan() {
        settings.lastScan = now - 5 * DAY
        receive("EGP 1", receivedAt = now - 6 * DAY - HOUR)
        // Sent before the window but received inside it, as after a delay on the network.
        receive("EGP 2", receivedAt = now - 6 * DAY + HOUR, sentAt = now - 8 * DAY)
        scan()
        assertEquals(listOf("EGP 2"), saved())
        assertTrue(settings.lastScan in now..System.currentTimeMillis())
    }

    @Test
    fun neverStartsBeforeTheImportStartDate() {
        settings.importStart = now - HOUR
        receive("EGP 1", receivedAt = now - HOUR - 1)
        receive("EGP 2", receivedAt = now - HOUR)
        scan()
        settings.lastScan = now - 5 * DAY // a day before this is before the import start date too
        scan()
        assertEquals(listOf("EGP 2"), saved())
    }

    @Test
    fun importStartsAtTheFirstLaunch() {
        context.deleteSharedPreferences(NAME)
        settings = openSettings()
        val first = settings.importStart
        assertTrue(first in now..System.currentTimeMillis())
        Thread.sleep(5)
        assertEquals(first, openSettings().importStart)
    }

    /** SMS-3, with the default date. */
    @Test
    fun duringTheSetupNothingIsProcessedAndNothingIsLost() {
        context.deleteSharedPreferences(NAME)
        settings = openSettings()
        settings.importStart = now - 9 * DAY // from an earlier version that was opened, but never set up
        runBlocking { listOf(BANK, OFF).forEach { db.dao().removeSender(it) } }
        receive("EGP 1", receivedAt = now - HOUR)
        scan() // as on the first opening, which starts the setup
        assertEquals(false, settings.setupDone)
        runBlocking { db.dao().chooseSender(Sender(BANK)) }
        receive("EGP 2", receivedAt = System.currentTimeMillis())
        scan()
        assertEquals(emptyList<String>(), saved())
        assertEquals(0, settings.lastScan)
        settings.finishSetup()
        scan()
        scan()
        assertEquals(listOf("EGP 2"), saved())
    }

    @Test
    fun anInstallationThatWasInUseGoesOnAsItWas() {
        fun isSetUp() = runBlocking { isSetUp(settings, db.dao()) }
        for (scanned in listOf(0L, now - 2 * DAY)) { // 0: with a sender, but closed before its first scan
            context.deleteSharedPreferences(NAME)
            settings = openSettings()
            settings.importStart = now - 40 * DAY
            settings.lastScan = scanned
            assertTrue(isSetUp())
            assertEquals(now - 40 * DAY, settings.importStart)
            assertEquals(scanned, settings.lastScan)
            runBlocking { db.dao().removeSender(BANK) }
            assertTrue("decided once", isSetUp())
            runBlocking { db.dao().removeSender(OFF) }
        }
        settings.lastScan = now - 2 * DAY
        runBlocking { db.dao().chooseSender(Sender(BANK)) }
        receive("EGP 1", receivedAt = now - 4 * DAY)
        receive("EGP 2", receivedAt = now - HOUR) // while the app was being updated
        scan()
        assertEquals(listOf("EGP 2"), saved())
    }

    @Test
    fun anEarlierDateImportsOnceAndBringsNoAnsweredCardBack() {
        settings.importStart = now - 2 * HOUR
        receive("OLD EGP 1", receivedAt = now - 20 * DAY)
        receive("ANSWERED EGP 2", receivedAt = now - HOUR)
        receive("WAITING EGP 3", receivedAt = now - HOUR)
        receive("ANSWERED LONG AGO EGP 4", receivedAt = now - 28 * DAY)
        val longAgo = fingerprint(BANK, now - 28 * DAY, normalize("ANSWERED LONG AGO EGP 4"))
        runBlocking { db.dao().insert(ProcessedFingerprint(longAgo, now - 28 * DAY)) }
        scan()
        assertEquals(listOf("ANSWERED EGP 2", "WAITING EGP 3"), saved())
        runBlocking { db.dao().deleteCard(1, now) }

        runBlocking { inbox().importFrom(now - 29 * DAY) }
        scan()
        scan()
        assertEquals(listOf("WAITING EGP 3", "OLD EGP 1"), saved())

        runBlocking { inbox().importFrom(now) }
        scan()
        assertEquals("a later date removes no card", listOf("WAITING EGP 3", "OLD EGP 1"), saved())
    }

    /** Hashes are kept for 30 days, so before that nothing stops an answered card. */
    @Test
    fun theImportStartIsNeverInTheFutureNorOver30DaysAgo() {
        runBlocking { inbox().importFrom(now - 60 * DAY) }
        assertTrue(settings.importStart in now - 30 * DAY..System.currentTimeMillis() - 30 * DAY)
        runBlocking { inbox().importFrom(now + DAY) }
        assertTrue(settings.importStart in now..System.currentTimeMillis())
        settings.importStart = now + DAY // saved while the clock was ahead
        settings.finishSetup()
        assertTrue(settings.importStart in now..System.currentTimeMillis())
    }

    @Test
    fun anInterruptedScanMissesNothingOnTheNextRun() {
        settings.lastScan = now - 10 * DAY
        receive("EGP 1", receivedAt = now - 9 * DAY)
        receive("EGP 2", receivedAt = now - 8 * DAY)
        var calls = 0
        val interrupted = runCatching { scan { if (++calls == 2) error("stopped") } }
        assertTrue(interrupted.isFailure)
        assertEquals(listOf("EGP 1"), saved())
        assertEquals(now - 10 * DAY, settings.lastScan)
        scan()
        assertEquals(listOf("EGP 1", "EGP 2"), saved())
    }

    @Test
    fun withoutASenderTheScanTimeStays() {
        runBlocking { db.dao().removeSender(BANK) }
        receive("EGP 1", receivedAt = now - 5 * DAY)
        scan()
        assertEquals(0, settings.lastScan)
        runBlocking { db.dao().chooseSender(Sender(BANK)) }
        scan()
        assertEquals(listOf("EGP 1"), saved())
    }

    @Test
    fun aScanMadeWhileTheClockWasAheadDoesNotStopLaterOnes() {
        settings.lastScan = now + 300 * DAY
        receive("EGP 1", receivedAt = now - HOUR)
        scan()
        assertEquals(listOf("EGP 1"), saved())
        assertTrue(settings.lastScan <= System.currentTimeMillis())
    }

    @Test
    fun twoScansNeverRunTogether() = runBlocking {
        receive("EGP 1", receivedAt = now - HOUR)
        val firstIsInside = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        var secondIsInside = false
        val first = async(Dispatchers.IO) {
            scan { firstIsInside.countDown(); letGo.await(10, TimeUnit.SECONDS) }
        }
        assertTrue(firstIsInside.await(10, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { scan { secondIsInside = true } }
        delay(1_000)
        assertFalse(secondIsInside)
        letGo.countDown()
        first.await()
        second.await()
        assertTrue(secondIsInside)
        assertEquals(1, count("review_card"))
    }

    /** The hash is 40 days old, but it goes only when the next scan cannot reach its message. */
    @Test
    fun deletesOldHashesAfterTheScanThatNeededThem() {
        settings.lastScan = now - 45 * DAY
        receive("EGP 1", receivedAt = now - 41 * DAY)
        runBlocking {
            db.dao().insert(ProcessedFingerprint(fingerprint(BANK, now - 41 * DAY, normalize("EGP 1")), now - 40 * DAY))
        }
        scan()
        assertEquals(0, count("review_card"))
        assertEquals(0, count("processed_fingerprint"))
        scan()
        assertEquals(0, count("review_card"))
    }

    @Test
    fun startScansNowAndEvery6Hours() {
        val work = WorkManager.getInstance(context)
        // An interrupted scan that waits to retry must not hold back the new one.
        val waiting = OneTimeWorkRequestBuilder<CatchUpWorker>().setInitialDelay(1, TimeUnit.HOURS).build()
        work.enqueueUniqueWork("scan now", ExistingWorkPolicy.REPLACE, waiting).result.get()
        CatchUpWorker.start(context)
        CatchUpWorker.start(context) // does not add a second schedule
        val every6Hours = work.getWorkInfosForUniqueWork("scan every 6 hours").get().single()
        assertEquals(6 * HOUR, every6Hours.periodicityInfo?.repeatIntervalMillis)
        assertEquals(WorkInfo.State.ENQUEUED, every6Hours.state)

        val deadline = System.currentTimeMillis() + 10_000
        fun now() = work.getWorkInfosForUniqueWork("scan now").get().single()
        while (!now().state.isFinished && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(WorkInfo.State.SUCCEEDED, now().state)
        assertNull(now().periodicityInfo)
    }

    @Test
    fun receivesTheRestartOfThePhone() {
        val found = context.packageManager.queryBroadcastReceivers(
            Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(context.packageName), 0,
        )
        assertNotNull(found.find { it.activityInfo.name == BootReceiver::class.java.name })
        val permission = context.checkSelfPermission(Manifest.permission.RECEIVE_BOOT_COMPLETED)
        assertEquals(PackageManager.PERMISSION_GRANTED, permission)
        assertFalse(context.packageManager.getReceiverInfo(ComponentName(context, BootReceiver::class.java), 0).exported)
    }

    /** [onMessage] runs when a message is about to be parsed. */
    private fun scan(onMessage: () -> Unit = {}) =
        runBlocking { inbox(onMessage).run() }

    private fun inbox(onMessage: () -> Unit = {}) =
        InboxScan(context, db.dao(), ingest(onMessage), settings, CardNotifications(context, db))

    private fun ingest(onMessage: () -> Unit = {}) = MessageIngest(db.dao(), CardEnricher(db.dao())) {
        onMessage()
        parser
    }

    private fun receive(text: String, receivedAt: Long, sentAt: Long = receivedAt, sender: String = BANK) {
        val row = ContentValues().apply {
            put(Sms.ADDRESS, sender)
            put(Sms.BODY, text)
            put(Sms.DATE, receivedAt)
            put(Sms.DATE_SENT, sentAt)
        }
        assertNotNull(context.contentResolver.insert(Sms.Inbox.CONTENT_URI, row))
    }

    private fun saved(): List<String> =
        db.openHelper.readableDatabase.query("SELECT body FROM sms_message ORDER BY id")
            .use { rows -> generateSequence { if (rows.moveToNext()) rows.getString(0) else null }.toList() }

    private fun count(from: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $from").use { it.moveToFirst(); it.getInt(0) }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
}

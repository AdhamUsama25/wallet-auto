package app.walletauto

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.NetworkType
import androidx.work.WorkManager
import app.walletauto.data.AccountMapping
import app.walletauto.data.CacheKind
import app.walletauto.data.CardField
import app.walletauto.data.CardStatus
import app.walletauto.data.MappingKind
import app.walletauto.data.OutboxStatus
import app.walletauto.data.ReviewCard
import app.walletauto.data.Sender
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import java.io.IOException
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "fee-search-test.db"
private const val AT = 1_798_000_000_000
private const val FEE_TEXT = "تم خصم رسوم تحويل بمبلغ 1.25 جم من حسابك المنتهي بـ ****1111"

/** Wallet is an interceptor here, as in [SyncWorkerTest]. Nothing is really sent. */
@RunWith(AndroidJUnit4::class)
class FeeSearchTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = TokenStore(context, "test_token")
    private lateinit var db: WalletDatabase
    private lateinit var enricher: CardEnricher
    private lateinit var acceptance: Acceptance
    private lateinit var messages: MessageIngest
    private lateinit var state: SendState
    private lateinit var api: WalletApi

    private val searches = Collections.synchronizedList(mutableListOf<Request>())
    /** What Wallet has: account, value and time. */
    private val recorded = Collections.synchronizedList(mutableListOf<Triple<String, String, Long>>())
    private var code = 200
    private var syncing = false
    private var reachable = true
    private var beforeAnswer: () -> Unit = {}

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        assertTrue(store.save("madeUpToken0000000000004444"))
        state = testSendState(context)
        enricher = CardEnricher(db.dao())
        val parser = SmsParser.open(context)
        messages = MessageIngest(db.dao(), enricher) { parser }
        acceptance = Acceptance(context, db.dao(), enricher) { parser }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (!reachable) throw IOException("no connection")
            val body = if (request.method == "GET") {
                searches.add(request)
                beforeAnswer()
                find(request)
            } else {
                create(JSONArray(Buffer().also { request.body!!.writeTo(it) }.readUtf8()))
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
                .apply { if (syncing) header("X-Sync-In-Progress", "true") }
                .body(body.toResponseBody()).build()
        }.build()
        api = walletApi(client = client)
        runBlocking {
            db.dao().insert(Sender("CIB", defaultAccountId = "a1"))
            for (id in listOf("a1", "a2")) db.dao().insert(WalletCacheItem(CacheKind.ACCOUNT, id, id, "EGP"))
            db.dao().insert(WalletCacheItem(CacheKind.ACCOUNT, "usd", "usd", "USD"))
        }
    }

    @After
    fun close() {
        state.resume()
        store.delete()
        db.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun aFeeRecordedFiveMinutesBeforeIsFoundWithOneSearch() {
        recorded += Triple("a1", "-1.25", AT - 5.minutes.inWholeMilliseconds)
        val id = feeCard()
        assertFalse("nothing is known yet", warns(id))
        assertFalse(search())
        assertTrue(warns(id))
        search()
        assertEquals("not asked again", 1, searches.size)
        // It only informs.
        edit(id) { it.copy(type = TransactionType.ATM, amountMinor = -125) }
        assertTrue(warns(id))
        assertTrue(runBlocking { acceptance.accept(id) })
    }

    @Test
    fun theFeeMustBeFromTheTenMinutesBeforeTheMessage() {
        for ((before, expected) in listOf(
            0.seconds to true, 5.minutes to true, 10.minutes to true, 10.minutes + 1.seconds to false,
            11.minutes to false, (-1).seconds to false,
        )) {
            recorded.clear()
            val at = AT + searches.size * 3_600_000
            recorded += Triple("a1", "-1.25", at - before.inWholeMilliseconds)
            val id = feeCard(at)
            search()
            assertEquals("$before", expected, warns(id))
        }
        // The same without the filter of Wallet, on which the limits must not depend.
        val fee = WantedFee("a1", -125, Instant.ofEpochMilli(AT))
        fun at(before: Long) = fee.isIn(
            listOf(walletRecord(JSONObject(record("a1", "-1.25", AT - before * 1000)))),
        )
        assertEquals(listOf(true, true, false, false, false), listOf(0L, 600L, 601L, 660L, -1L).map(::at))
    }

    @Test
    fun anotherValueSignOrAccountIsNotTheFee() {
        val time = AT - 5.minutes.inWholeMilliseconds
        recorded += listOf(
            Triple("a1", "-1.26", time), Triple("a1", "-1.2", time), Triple("a1", "1.25", time), Triple("a2", "-1.25", time),
        )
        val id = feeCard()
        search()
        assertFalse(warns(id))
        assertEquals(1, searches.size)
    }

    /** Point by point what leaves the phone: the account and the times. Not even the value, which the app compares itself. */
    @Test
    fun theMessageIsNotInTheRequest() {
        feeCard()
        search()
        val request = searches.single()
        val url = request.url
        assertEquals("GET /wallet/v1/api/records", "${request.method} ${url.encodedPath}")
        assertNull(request.body)
        assertEquals(setOf("accountId", "recordDate", "offset", "limit"), url.queryParameterNames)
        assertEquals("a1", url.queryParameter("accountId"))
        val from = Instant.ofEpochMilli(AT).minusSeconds(600)
        assertEquals(listOf("gte.$from", "lt.${from.plusSeconds(601)}"), url.queryParameterValues("recordDate"))
        assertEquals(setOf("Authorization"), request.headers.names())
    }

    @Test
    fun anAcceptedFeeCountsBeforeItIsInWalletAndAfterItsCardIsGone() {
        val transfer = transfer(AT - 5.minutes.inWholeMilliseconds)
        val id = feeCard()
        search()
        assertFalse("not accepted yet", warns(id))
        assertTrue(runBlocking { acceptance.accept(transfer) })
        for (status in CardStatus.entries - CardStatus.PENDING) {
            runBlocking { db.dao().setStatus(transfer, status) }
            assertTrue("$status", warns(id))
        }
        runBlocking { db.dao().setStatus(transfer, CardStatus.QUEUED) }

        assertFalse(runBlocking { RecordSender(api, store, db.dao(), state) {}.sendAll() })
        assertNull("sent and deleted", runBlocking { db.dao().card(transfer) })
        assertTrue(warns(id))
        search()
        assertEquals("without another search", 1, searches.size)
        assertTrue(warns(id))
    }

    /** A search that began before the fee was recorded must not hide it. */
    @Test
    fun aLateAnswerDoesNotReplaceAFeeThatWasFoundMeanwhile() {
        val transfer = transfer(AT - 5.minutes.inWholeMilliseconds)
        val id = feeCard()
        assertTrue(runBlocking { acceptance.accept(transfer) })
        beforeAnswer = {
            beforeAnswer = {}
            runBlocking {
                db.dao().inTransaction {
                    db.dao().keepFoundFees(transfer, all = true)
                    db.dao().deleteCard(transfer, AT)
                }
            }
        }
        search()
        assertEquals(1, searches.size)
        assertTrue(warns(id))
    }

    @Test
    fun aDeletedCardOnlyCountsForWhatIsInWallet() {
        val time = AT - 5.minutes.inWholeMilliseconds
        val refused = transfer(time)
        val id = feeCard()
        search()
        assertTrue(runBlocking { acceptance.accept(refused) })
        assertTrue(warns(id))
        assertTrue(runBlocking { acceptance.delete(refused) })
        assertFalse(warns(id))

        val partial = transfer(time + 1_000)
        runBlocking {
            assertTrue(acceptance.accept(partial))
            db.dao().itemsToSend(partial).forEach { db.dao().update(it.copy(status = OutboxStatus.SENT, walletRecordId = "r")) }
            db.dao().setStatus(partial, CardStatus.PARTIAL)
            assertTrue(acceptance.delete(partial))
        }
        assertTrue(warns(id))
    }

    @Test
    fun anEditOrALinkMakesTheOldResultWorthless() {
        recorded += Triple("a1", "-1.25", AT)
        val id = feeCard()
        search()
        assertTrue(warns(id))

        edit(id) { it.copy(accountId = "a2") }
        assertFalse(warns(id))
        assertEquals(1, toSearch())
        recorded += Triple("a2", "-1.25", AT)
        search()
        assertTrue(warns(id))
        assertEquals("a2", searches.last().url.queryParameter("accountId"))

        edit(id) { it.copy(type = TransactionType.ATM, amountMinor = -200) }
        assertFalse(warns(id))
        search()
        assertFalse(warns(id))
        edit(id) { it.copy(amountMinor = -125, occurredAt = AT + 11.minutes.inWholeMilliseconds) }
        assertFalse(warns(id))
        search()
        assertFalse(warns(id))
        assertEquals(4, searches.size)

        // Another default account, as a change to a link does it.
        val other = feeCard(AT + 1_000)
        search()
        assertTrue(warns(other))
        runBlocking { enricher.changeAndRecalculate { setDefaultAccount("CIB", null) } }
        assertFalse(warns(other))
        search()
        assertEquals("no account, so nothing to ask", 5, searches.size)
    }

    @Test
    fun aCardChangedDuringTheSearchIsSearchedForAgain() {
        recorded += Triple("a1", "-1.25", AT)
        val id = feeCard()
        beforeAnswer = {
            beforeAnswer = {}
            edit(id) { it.copy(accountId = "a2") }
        }
        search()
        assertFalse(warns(id))
        assertEquals(1, toSearch())
        search()
        assertEquals(2, searches.size)
        assertEquals(0, toSearch())
    }

    @Test
    fun withoutAConnectionTheCardIsThereAndIsCheckedLater() {
        recorded += Triple("a1", "-1.25", AT)
        reachable = false
        val id = feeCard()
        assertTrue("again later", search())
        assertEquals(CardStatus.PENDING, runBlocking { db.dao().card(id) }?.status)
        assertFalse(warns(id))
        reachable = true
        assertFalse(search())
        assertTrue(warns(id))
    }

    @Test
    fun aSlowSearchHoldsNoCardBack() = runBlocking {
        val started = CountDownLatch(1)
        val answer = CountDownLatch(1)
        beforeAnswer = {
            started.countDown()
            answer.await(20, TimeUnit.SECONDS)
        }
        feeCard()
        val running = async(Dispatchers.IO) { search() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val transfer = transfer(AT + 60_000)
        assertTrue(acceptance.accept(transfer))
        assertTrue("still waiting for Wallet", running.isActive)
        answer.countDown()
        running.await()
        assertEquals(1, searches.size)
    }

    @Test
    fun aPauseOrAWaitStopsTheSearch() {
        val id = feeCard()
        state.pause(PauseReason.LIMIT_REACHED) { true }
        assertFalse(search())
        state.resume()
        state.waitFor(5.minutes)
        assertTrue(search())
        assertEquals(0, searches.size)
        assertFalse(warns(id))
        assertEquals(1, toSearch())
    }

    @Test
    fun whatWalletRefusesReachesTheQueueToo() {
        feeCard()
        for ((answer, reason) in listOf(401 to PauseReason.WRONG_TOKEN, 403 to PauseReason.NO_ACCESS)) {
            code = answer
            assertFalse(search())
            assertEquals(reason, state.paused.value)
            state.resume()
        }
        for (answer in listOf(409, 429)) {
            state = testSendState(context)
            code = answer
            assertTrue(search())
            assertTrue(state.waitLeft().isPositive())
        }
        assertEquals(4, searches.size)
        assertEquals(1, toSearch())
    }

    @Test
    fun anUnclearAnswerIsAskedAgainAndARefusedOneIsNot() {
        recorded += Triple("a1", "-1.25", AT)
        val id = feeCard()
        syncing = true
        assertTrue(search())
        syncing = false
        code = 500
        assertTrue(search())
        assertFalse(warns(id))
        assertEquals(1, toSearch())
        code = 400
        assertFalse(search())
        search()
        assertEquals(3, searches.size)
        assertFalse(warns(id))
    }

    @Test
    fun nothingIsSearchedForWithoutAFeeAnAccountOrTheSameCurrency() {
        transfer(AT)
        ingest("تم خصم 500 جم من حسابك", AT)
        ingest("Instant purchase of EGP 1.25 at SAMPLE STORE. Fees may apply", AT)
        assertEquals(0, toSearch())
        val foreign = feeCard()
        edit(foreign) { it.copy(accountId = "usd") }
        val incoming = feeCard(AT + 1_000)
        edit(incoming) { it.copy(type = TransactionType.IPN_IN, amountMinor = 125) }
        search()
        assertEquals(0, searches.size)
        // The number of the account in the message is not read, but a link for any other card changes nothing here.
        runBlocking {
            enricher.changeAndRecalculate { insert(AccountMapping(kind = MappingKind.ACCOUNT_NUMBER, digits = "1111", accountId = "a2")) }
        }
        assertEquals(0, toSearch())
    }

    /** The app itself has no token in these tests, so its own worker asks nothing. */
    @Test
    fun theWorkerWaitsForAConnection() {
        FeeSearchWorker.start(context)
        val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork(FeeSearchWorker.NAME).get().single()
        assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
        assertEquals(0L, work.initialDelayMillis)
    }

    private fun search() = runBlocking { FeeSearch(api, store, db.dao(), state).run() }
    private fun checks() = runBlocking { db.dao().feeChecks().first() }
    private fun warns(id: Long) = id in checks().recorded
    private fun toSearch() = checks().toSearch.size

    private fun edit(id: Long, edit: (ReviewCard) -> ReviewCard) = assertTrue(
        runBlocking {
            enricher.edit(id) { card ->
                edit(card).let { it.copy(editedFields = it.editedFields + CardField.ACCOUNT) }
            }
        },
    )

    private fun ingest(text: String, at: Long) = runBlocking { messages.ingest("CIB", text, at, at) }!!

    private fun feeCard(at: Long = AT): Long = ingest(FEE_TEXT, at).also {
        val card = runBlocking { db.dao().card(it) }!!
        assertEquals(TransactionType.NOT_UNDERSTOOD, card.type)
        assertEquals("a1", card.accountId)
    }

    /** Its fee is 1.25. */
    private fun transfer(at: Long) = ingest(
        "يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 1250.00 جم من حسابك المنتهي بـ ********1111 " +
            "برقم مرجعي ref$at بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666",
        at,
    )

    private fun record(account: String, value: String, time: Long, id: String = "w") =
        """{"id":"$id","accountId":"$account","amount":{"value":$value},"recordDate":"${Instant.ofEpochMilli(time)}"}"""

    /** Filters by account and time, like Wallet. */
    private fun find(request: Request): String {
        val (from, to) = request.url.queryParameterValues("recordDate").map { Instant.parse(it!!.substringAfter('.')) }
        val found = recorded.filter { (account, _, time) ->
            val at = Instant.ofEpochMilli(time)
            account == request.url.queryParameter("accountId") && at >= from && at < to
        }
        return found.withIndex().joinToString(",", """{"records":[""", "]}") { (index, it) ->
            record(it.first, it.second, it.third, "w$index")
        }
    }

    private fun create(records: JSONArray) = (0 until records.length()).joinToString(",", """{"results":[""", "]}") {
        """{"inputIndex":$it,"success":true,"id":"r$it"}"""
    }
}

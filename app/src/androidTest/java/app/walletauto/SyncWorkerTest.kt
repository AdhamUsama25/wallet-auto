package app.walletauto

import android.content.Context
import android.os.Process
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.NetworkType
import androidx.work.WorkManager
import app.walletauto.data.CacheKind
import app.walletauto.data.CardStatus
import app.walletauto.data.Rule
import app.walletauto.data.RuleOperator
import app.walletauto.data.Sender
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDatabase
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "sync-test.db"
private const val MAIN = """{"inputIndex":0,"success":true,"id":"r1"}"""
private const val FEE = """{"inputIndex":1,"success":true,"id":"r2"}"""
private const val FEE_FAILED = """{"inputIndex":1,"success":false,"error":"internal","errorType":"server_error"}"""

/** Wallet is an interceptor here, with its own database and token. Nothing is really sent. */
@RunWith(AndroidJUnit4::class)
class SyncWorkerTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = TokenStore(context, "test_token")
    private lateinit var db: WalletDatabase
    private lateinit var acceptance: Acceptance
    private lateinit var messages: MessageIngest
    private lateinit var sender: RecordSender
    private lateinit var client: OkHttpClient
    private lateinit var state: SendState

    /** The body of every request. */
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val tokens = Collections.synchronizedList(mutableListOf<String?>())
    private var retryAfter: String? = null
    /** How many requests failed before the connection was made. */
    private var unreachable = 0
    private var reachable = true
    private var wallet: (JSONArray) -> Pair<Int, String> = ::createAll

    /** What Wallet has recorded, for [searches]. */
    private val recorded = Collections.synchronizedList(mutableListOf<JSONObject>())
    private var lastId = 0
    private var search: () -> Response.Builder = ::findAll
    private val searches = Collections.synchronizedList(mutableListOf<Long>())
    /** Seconds on a clock that only [RecordSender] moves, by waiting, or a test. */
    @Volatile private var clock = 0L
    private val sentAt = Collections.synchronizedList(mutableListOf<Long>())

    private val twoDaysAgo = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)
    private var sent = twoDaysAgo

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        assertTrue(store.save("madeUpToken0000000000004444"))
        val enricher = CardEnricher(db.dao())
        val parser = SmsParser.open(context)
        messages = MessageIngest(db.dao(), enricher) { parser }
        acceptance = Acceptance(context, db.dao(), enricher) { parser }
        client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/wallet/v1/api/records", request.url.encodedPath)
            if (!reachable) {
                unreachable++
                throw IOException("no connection")
            }
            if (request.method == "GET") {
                searches.add(clock)
                assertEquals("a1", request.url.queryParameter("accountId"))
                return@addInterceptor search().request(request).protocol(Protocol.HTTP_1_1).message("").build()
            }
            assertEquals("POST", request.method)
            sentAt.add(clock)
            tokens.add(request.header("Authorization"))
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests.add(body)
            val (code, answer) = wallet(JSONArray(body))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
                .apply { retryAfter?.let { header("Retry-After", it) } }
                .body(answer.toResponseBody()).build()
        }.build()
        state = testSendState(context, ::now)
        sender = sender()
        runBlocking { db.dao().insert(Sender("CIB", defaultAccountId = "a1")) }
    }

    private fun now() = twoDaysAgo + clock * 1000

    /** With what is on disk, as after a restart of the app. */
    private fun sender(): RecordSender {
        state = SendState(context, TEST_STATE, ::now)
        return RecordSender(walletApi(client = client), store, db.dao(), state) { clock += it.inWholeSeconds }
    }

    @After
    fun close() {
        state.resume()
        store.delete()
        Settings(context).resendRun = null
        db.close()
        context.deleteDatabase(NAME)
    }

    /** T2, T3, CARD-8, and T25 for a message that arrives again. The scan itself has its own tests. */
    @Test
    fun aTransferTwoDaysOldBecomesTwoRecordsAndLeavesNothingBehind() {
        val id = accepted()
        wallet = {
            assertEquals("saved before the request leaves", CardStatus.SENDING, status(id))
            createAll(it)
        }
        assertEquals(false, send())

        val records = JSONArray(requests.single())
        assertEquals(listOf(-1250.0, -1.25), records.objects().map { it.getJSONObject("amount").getDouble("value") })
        val time = Instant.ofEpochMilli(twoDaysAgo).truncatedTo(ChronoUnit.SECONDS).toString()
        assertEquals(listOf(time, time), records.objects().map { it.getString("recordDate") })

        for (table in listOf("sms_message", "review_card", "card_fee", "outbox_item")) assertEquals(table, 0, count(table))
        assertEquals("only the fingerprint and the hash of the reference", 2, count("processed_fingerprint"))
        assertEquals("nothing of it in any table", emptyList<String>(), textsWith("ref0", "1111", "تحويل"))
        assertNull(ingest(transfer(0), twoDaysAgo))
        assertEquals(false, send())
        assertEquals(1, requests.size)
    }

    /** NFR-2 and NFR-3, for each kind of answer. */
    @Test
    fun theTokenAndTheMessageAreNeverLoggedAndTheTextIsNeverSent() {
        val answers = listOf<(JSONArray) -> Pair<Int, String>>(
            ::createAll, ::refuse, { 500 to "" }, { 200 to "no JSON" }, { throw SocketTimeoutException("timeout") }, { 401 to "" },
        )
        for (answer in answers) {
            wallet = answer
            accepted()
            send()
        }
        assertTrue(tokens.all { it == "Bearer madeUpToken0000000000004444" })
        assertTrue(requests.none { "تحويل" in it || "1111" in it })

        val end = "end of the log ${System.nanoTime()}"
        Log.i("SyncWorkerTest", end)
        val log = ProcessBuilder("logcat", "-d", "--pid=${Process.myPid()}").redirectErrorStream(true).start()
            .inputStream.bufferedReader().use { it.readText() }
        assertTrue("the log can be read", end in log)
        for (secret in listOf("madeUpToken", "تحويل", "برقم مرجعي")) assertTrue(secret, secret !in log)
    }

    /** T6, T12, T15 to T20 and T22: from the bank's text to the record in Wallet. */
    @Test
    fun everyKindOfMessageIsRecordedWithItsOwnAmountAtTheTimeOfTheMessage() {
        val bank = javaClass.classLoader!!.getResource("cib-messages.txt")!!.readText().lines().filter { it.isNotBlank() }
            .chunked(2).associate { (id, text) -> id to text }
        runBlocking {
            db.dao().replaceWalletCache(
                listOf(
                    WalletCacheItem(CacheKind.ACCOUNT, "a1", "Everyday", "EGP"),
                    WalletCacheItem(CacheKind.CATEGORY, "fees", "Charges, Fees"),
                    WalletCacheItem(CacheKind.CATEGORY, "rides", "Rides"),
                ),
            )
            db.dao().addRule(Rule(order = 0, operator = RuleOperator.CONTAINS, pattern = "sample rides", categoryId = "rides"))
        }
        val otherFee = FeeDraft(true, runBlocking { db.dao().feeTypesNow() }.single { it.name == "Other fee" }.id, "5.00")
        var time = twoDaysAgo
        /** What Wallet is sent for the message: amount, name, description and category of each record. */
        fun record(text: String, fee: FeeDraft? = null): List<String> {
            time += 60_000
            val id = ingest(text, time)!!
            assertTrue(runBlocking { acceptance.saveAndAccept(id, fee) { it } })
            requests.clear()
            assertEquals(false, send())
            assertNull(status(id))
            return JSONArray(requests.single()).objects().map {
                assertEquals(Instant.ofEpochMilli(time).truncatedTo(ChronoUnit.SECONDS).toString(), it.getString("recordDate"))
                listOf(amount(it), it.optString("counterParty"), it.optString("note"), it.optString("categoryId")).joinToString("|")
            }
        }

        val transfer = bank.getValue("CIB_IPN_OUT").replace("1250.00", "20")
        assertEquals("T15", listOf("-20.0||ref a1b2c3d4|", "-0.5|InstaPay|InstaPay fee · ref a1b2c3d4|fees"), record(transfer))
        assertEquals("T6", listOf("3000.0|TEST SENDER NAME|ref e5f6a7b8|"), record(bank.getValue("CIB_IPN_IN")))
        assertEquals("T16", listOf("-199.0|PAYMOBS Sample Store||"), record(bank.getValue("CIB_CC_PURCHASE")))
        assertEquals("T17", listOf("-1000.0|SAMPLE ATM CAIRO||"), record(bank.getValue("CIB_ATM")))
        assertEquals("T18", listOf("-60.0|SAMPLE GROCERY||"), record(bank.getValue("CIB_DEBIT_PURCHASE")))
        assertEquals("T19", listOf("80.0|SAMPLE CAFE||"), record(bank.getValue("CIB_CC_REFUND")))
        assertEquals("T20", listOf("15.0|Sample Rides||rides"), record(bank.getValue("CIB_DEBIT_REFUND")))
        assertEquals(
            "T22", listOf("-1000.0|SAMPLE ATM CAIRO||", "-5.0|Other fee|Other fee · SAMPLE ATM CAIRO|fees"),
            record(bank.getValue("CIB_ATM"), otherFee),
        )

        requests.clear()
        val rejected = ingest(bank.getValue("CIB_ATM"), time + 60_000)!!
        runBlocking { acceptance.reject(rejected) }
        assertEquals(false, send())
        assertEquals("T12", emptyList<String>(), requests)
        assertEquals("T12", 0, count("sms_message"))
    }

    /** T5 */
    @Test
    fun withoutTheFeeThereIsOneRecord() {
        accepted(fee = false)
        send()
        assertEquals(1, JSONArray(requests.single()).length())
        assertEquals(0, count("review_card"))
    }

    /** T9, with the results in another order than the records. */
    @Test
    fun afterAFailedFeeOnlyTheFeeIsSentAgain() {
        val id = accepted()
        val confirmed = listOf("MAIN SENT r1 null", "FEE QUEUED null unclear internal")
        wallet = {
            if (requests.size == 1) {
                207 to """{"results":[$FEE_FAILED,$MAIN]}"""
            } else {
                assertEquals(confirmed, items(id))
                429 to ""
            }
        }
        assertEquals(true, send())
        assertEquals("looked for first, because Wallet failed", listOf(5L, 15L), searches)
        // A refusal must not make it forget what is already recorded.
        assertEquals(CardStatus.VERIFYING, status(id))
        assertEquals(confirmed, items(id))
        assertEquals(1, count("sms_message"))

        unblock()
        wallet = ::createAll
        assertEquals(false, send())
        assertEquals("again before the third request", 4, searches.size)
        val fee = JSONArray(requests[0]).getJSONObject(1).toString()
        assertEquals(listOf(fee), JSONArray(requests[2]).objects().map { it.toString() })
        assertEquals(3, requests.size)
        assertEquals(0, count("sms_message"))
    }

    @Test
    fun afterAFailedTransactionOnlyTheTransactionIsSentAgain() {
        accepted()
        // Without a type, or with an unknown one, it is as unclear as a server_error.
        wallet = {
            if (requests.size == 1) 207 to """{"results":[{"inputIndex":0,"success":false,"errorType":"new"},$FEE]}"""
            else createAll(it)
        }
        assertEquals(false, send())
        assertEquals(2, searches.size)
        val main = JSONArray(requests[0]).getJSONObject(0).toString()
        assertEquals(listOf(main), JSONArray(requests[1]).objects().map { it.toString() })
        assertEquals(0, count("review_card"))
    }

    /** T8. With the second search it is found only after 10 more seconds. */
    @Test
    fun aDropAfterWalletRecordedItLeavesOneRecord() {
        val unclear: List<() -> Pair<Int, String>> = listOf(
            { throw IOException("dropped") },
            { throw SocketTimeoutException("timeout") },
            { 500 to """{"results":[$MAIN,$FEE_FAILED]}""" },
            { 503 to "" },
            { 302 to "" },
            { 200 to "<html>" },
            { 200 to """{"results":[$MAIN]}""" },
            { 207 to """{"results":[$MAIN,$MAIN]}""" },
            { 200 to """{"results":[$MAIN,{"inputIndex":1,"success":true}]}""" },
        )
        for ((index, case) in unclear.withIndex()) for (late in listOf(false, true)) {
            reset()
            val id = accepted()
            wallet = {
                record(it)
                case()
            }
            search = {
                assertEquals(CardStatus.VERIFYING, status(id))
                if (late && searches.size == 1) found() else findAll()
            }
            assertEquals("case $index", false, send())
            assertEquals("case $index", 2, recorded.size)
            assertEquals("case $index", 1, requests.size)
            assertEquals("case $index", if (late) listOf(5L, 15L) else listOf(5L), searches)
            assertEquals("the card, its text and its queue are gone", 0, count("sms_message") + count("outbox_item"))
        }
    }

    @Test
    fun aDropBeforeWalletReceivedItAlsoEndsWithOneRecord() {
        val id = accepted()
        wallet = {
            assertEquals(CardStatus.SENDING, status(id))
            if (requests.size == 1) throw IOException("dropped")
            recordAll(it)
        }
        assertEquals(false, send())
        assertEquals("5 seconds, then 10 more, then at once", listOf(listOf(5L, 15L), listOf(0L, 15L)), listOf(searches, sentAt))
        assertEquals(requests[0], requests[1])
        assertEquals(2, recorded.size)
        assertEquals(0, count("review_card"))
    }

    /** Still 500 after the search: no third try in this run, and the next run searches before it. */
    @Test
    fun everyResendNeedsItsOwnTwoSearches() {
        val id = accepted()
        val next = accepted()
        wallet = { 500 to "" }
        assertEquals(true, send())
        assertEquals("the next card waits", listOf(CardStatus.VERIFYING, CardStatus.QUEUED), listOf(id, next).map(::status))
        assertEquals(listOf(2, 2), listOf(requests.size, searches.size))
        wallet = ::recordAll
        assertEquals(false, send())
        assertEquals(listOf(4, 4), listOf(requests.size, searches.size))
        assertEquals(4, recorded.size)
        assertEquals(0, count("review_card"))
    }

    /** The app was closed while it waited for the answer. The emulator test in the task really kills it. */
    @Test
    fun aCardLeftSendingIsVerifiedOnTheNextStart() {
        for (arrived in listOf(true, false)) {
            reset()
            val id = accepted()
            val card = runBlocking { db.dao().takeCardToSend(0) }!!
            assertEquals(id, card.id)
            if (arrived) record(payloads(id))
            wallet = ::recordAll
            assertEquals(false, send())
            assertEquals(2, recorded.size)
            assertEquals(if (arrived) 0 else 1, requests.size)
            assertEquals(if (arrived) listOf(5L) else listOf(5L, 15L), searches)
            assertEquals(0, count("review_card"))
        }
    }

    /** As when the worker is replaced: the wait ends at once, and the next run starts over with the first search. */
    @Test
    fun aVerificationThatIsStoppedStartsOver() = runBlocking {
        val id = accepted()
        wallet = { throw IOException("dropped") }
        val secondWait = CompletableDeferred<Unit>()
        val api = walletApi(client = client)
        val stopped = RecordSender(api, store, db.dao(), state) {
            clock += it.inWholeSeconds
            if (searches.size == 1) {
                secondWait.complete(Unit)
                delay(1.minutes)
            }
        }
        val worker = launch(Dispatchers.Default) { stopped.sendAll() }
        secondWait.await()
        worker.cancel()
        worker.join()
        assertEquals(CardStatus.VERIFYING, status(id))
        assertEquals(1, requests.size)

        clock = 0
        searches.clear()
        wallet = ::createAll
        assertEquals(false, sender.sendAll())
        assertEquals(listOf(5L, 15L), searches)
        assertEquals(2, requests.size)
    }

    @Test
    fun ofATransferAndAFeeOfTheSameAmountOnlyTheMissingOneIsSent() {
        for (arrived in 0..1) {
            reset()
            val id = accepted(amount = "0.50")
            wallet = {
                if (requests.size == 1) {
                    record(JSONArray().put(it.getJSONObject(arrived)))
                    throw IOException("dropped")
                }
                assertEquals(1, items(id).count { item -> " SENT ${recorded[0].getString("id")} " in item })
                recordAll(it)
            }
            assertEquals(false, send())
            val both = JSONArray(requests[0]).objects()
            assertEquals(listOf(-0.5, -0.5), both.map { it.getJSONObject("amount").getDouble("value") })
            assertEquals(both[1 - arrived].toString(), JSONArray(requests[1]).objects().single().toString())
            assertEquals(2, requests.size)
            assertEquals(2, recorded.size)
            assertEquals(0, count("review_card"))
        }
    }

    /** The answer to the fee is lost after an earlier 207 confirmed the transaction as r1. */
    @Test
    fun aRecordThatBelongsToAnotherItemIsNotFoundAgain() {
        val id = accepted(amount = "0.50")
        wallet = {
            when (requests.size) {
                1 -> {
                    record(JSONArray().put(it.getJSONObject(0)), "r1")
                    207 to """{"results":[$MAIN,$FEE_FAILED]}"""
                }
                2 -> throw IOException("dropped")
                else -> recordAll(it)
            }
        }
        assertEquals(true, send())
        assertEquals(CardStatus.VERIFYING, status(id))
        assertEquals(false, send())
        assertEquals(3, requests.size)
        assertEquals(requests[1], requests[2])
        assertEquals(2, recorded.size)
    }

    @Test
    fun nothingIsSentWhileWalletIsSyncingOrTheSearchFails() {
        val id = accepted()
        wallet = { throw IOException("dropped") }
        // On the first search, then on the second.
        val failures: List<Pair<Boolean, () -> Response.Builder>> = listOf(
            true to { found().header("X-Sync-In-Progress", "true") },
            true to { findAll().header("x-sync-in-progress", "TRUE") },
            true to { throw IOException("dropped") },
            true to { answer(200, "<html>") },
            true to { answer(200, "{}") },
            true to { answer(400, "") },
            false to { answer(401, "") },
            false to { answer(403, "Forbidden") },
            true to { answer(409, "{}") },
            true to { answer(429, "") },
            true to { answer(500, "") },
        )
        for ((index, case) in failures.withIndex()) for (failing in 1..2) {
            val (retry, failure) = case
            searches.clear()
            search = { if (searches.size == failing) failure() else found() }
            assertEquals("case $index", retry, send())
            assertEquals("case $index", failing, searches.size)
            assertEquals("case $index", CardStatus.VERIFYING, status(id))
            assertEquals("case $index", listOf("MAIN QUEUED null null", "FEE QUEUED null null"), items(id))
            unblock()
        }
        assertEquals("only the first try", 1, requests.size)

        store.delete()
        assertEquals(false, send())
        assertEquals(CardStatus.VERIFYING, status(id))
    }

    @Test
    fun aCardThatCannotBeVerifiedDoesNotHoldBackTheOthers() {
        val stuck = accepted()
        wallet = { throw IOException("dropped") }
        search = { answer(500, "") }
        assertEquals(true, send())
        val next = accepted()
        wallet = ::createAll
        assertEquals(true, send())
        assertEquals(listOf(CardStatus.VERIFYING, null), listOf(stuck, next).map(::status))
        assertEquals(2, requests.size)
    }

    /** It can be this one, changed in Wallet meanwhile, or another one. Only the user can tell. */
    @Test
    fun aRecordThatDiffersOnlyInItsTextIsLeftToTheUser() {
        val id = accepted()
        wallet = {
            record(it)
            recorded[1].put("note", "changed by hand")
            throw IOException("dropped")
        }
        assertEquals(false, send())
        assertEquals(CardStatus.PARTIAL, status(id))
        assertEquals(listOf("MAIN SENT w1 null", "FEE FAILED null similar_record_in_wallet"), items(id))
        assertEquals(false, send())
        assertEquals(1, requests.size)
    }

    /** Two cards that make the same records, after the answer to the second was lost. */
    @Test
    fun aTwinRecordedInTheSameRunIsNotTakenForThisCard() {
        accepted()
        accepted()
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox_item SET payload = (SELECT payload FROM outbox_item o WHERE o.kind = outbox_item.kind ORDER BY id LIMIT 1)",
        )
        wallet = {
            if (requests.size == 2) throw IOException("dropped")
            recordAll(it)
        }
        assertEquals(false, send())
        assertEquals(3, requests.size)
        assertEquals(4, recorded.size)
        assertEquals(0, count("review_card"))
    }

    @Test
    fun whatWasSurelyNotRecordedGoesBackInTheQueue() {
        val id = accepted()
        val next = accepted()
        val refused: List<Pair<Boolean, () -> Pair<Int, String>>> = listOf(
            false to { 401 to "" },
            false to { 403 to "Forbidden" },
            true to { 409 to "{}" },
            true to { 429 to "" },
        )
        for ((index, case) in refused.withIndex()) {
            val (retry, answer) = case
            requests.clear()
            wallet = { answer() }
            assertEquals("case $index", retry, send())
            assertEquals("one request, not one for each card, case $index", 1, requests.size)
            assertEquals("case $index", listOf(CardStatus.QUEUED, CardStatus.QUEUED), listOf(id, next).map(::status))
            unblock()
        }
        requests.clear()
        reachable = false
        assertEquals(true, send())
        assertEquals(1, unreachable)
        assertEquals(listOf(CardStatus.QUEUED, CardStatus.QUEUED), listOf(id, next).map(::status))

        reachable = true
        store.delete()
        assertEquals(false, send())
        assertEquals(CardStatus.QUEUED, status(id))
        assertEquals(0, requests.size)
    }

    @Test
    fun aCardThatWalletRefusesIsKeptAndDoesNotStopTheNext() {
        val id = accepted()
        val unreadable = accepted()
        val next = accepted()
        wallet = {
            when (requests.size) {
                1 -> 400 to """{"results":[{"inputIndex":0,"success":false,"error":"Bad account"},$FEE_FAILED]}"""
                2 -> 400 to "Bad request"
                else -> createAll(it)
            }
        }
        assertEquals(false, send())
        send()
        assertEquals(3, requests.size)
        assertEquals(listOf(CardStatus.FAILED, CardStatus.FAILED, null), listOf(id, unreadable, next).map(::status))
        assertEquals(listOf("MAIN FAILED null refused Bad account", "FEE FAILED null refused internal"), items(id))
        assertEquals(listOf("MAIN FAILED null refused", "FEE FAILED null refused"), items(unreadable))
    }

    /** 207: with a client_error the same would only fail again, so the user has to edit it. */
    @Test
    fun aPartThatWalletRefusesIsNotSentAgainByItself() {
        val id = accepted()
        val both = accepted()
        val next = accepted()
        val refused = """{"inputIndex":%d,"success":false,"error":"No such category","errorType":"client_error"}"""
        wallet = {
            when (requests.size) {
                1 -> 207 to """{"results":[$MAIN,${refused.format(1)}]}"""
                2 -> 207 to """{"results":[${refused.format(0)},$FEE_FAILED]}"""
                else -> createAll(it)
            }
        }
        repeat(2) { assertEquals(false, send()) }
        assertEquals(listOf(CardStatus.PARTIAL, CardStatus.FAILED, null), listOf(id, both, next).map(::status))
        assertEquals(listOf("MAIN SENT r1 null", "FEE FAILED null refused No such category"), items(id))
        // Its fee may be recorded, but is not sent while the transaction still has to change.
        assertEquals(listOf("MAIN FAILED null refused No such category", "FEE FAILED null unclear internal"), items(both))
        assertEquals(listOf(3, 0), listOf(requests.size, searches.size))
        assertEquals(2, count("sms_message"))
    }

    /** 400 with limit_exceeded, which is about the account and not the card. */
    @Test
    fun aFullAccountStopsTheQueueAndFailsNoCard() {
        val ids = List(3) { accepted() }
        wallet = { 400 to """{"error":"limit_exceeded","message":"Maximum of 60000 records reached"}""" }
        repeat(2) { assertEquals(false, send()) }
        assertEquals(1, requests.size)
        assertEquals(PauseReason.LIMIT_REACHED, state.paused.value)
        assertEquals(List(3) { CardStatus.QUEUED }, ids.map(::status))
        assertEquals(listOf("MAIN QUEUED null null", "FEE QUEUED null null"), items(ids[0]))
        state.resume()
        wallet = ::createAll
        assertEquals(false, send())
        assertEquals(0, count("review_card"))
    }

    /** 401 and 403 */
    @Test
    fun aRefusedTokenStopsEverythingUntilItIsReplaced() {
        for ((code, reason) in listOf(401 to PauseReason.WRONG_TOKEN, 403 to PauseReason.NO_ACCESS)) {
            reset()
            tokens.clear()
            assertTrue(store.save("madeUpToken0000000000004444"))
            val ids = List(5) { accepted() }
            wallet = { code to "Forbidden" }
            assertEquals(false, send())
            assertEquals(reason, state.paused.value)
            // Another run, a restart of the app and time change nothing.
            sender = sender()
            assertEquals(reason, state.paused.value)
            clock += 48 * 3600
            assertEquals(false, send())
            assertEquals(1, requests.size)
            assertEquals(0, searches.size)
            assertEquals(List(5) { CardStatus.QUEUED }, ids.map(::status))

            assertTrue(store.save("madeUpToken0000000000005555"))
            state.resume()
            wallet = ::createAll
            assertEquals(false, send())
            assertEquals(listOf("Bearer madeUpToken0000000000005555"), tokens.drop(1).distinct())
            assertEquals(6, requests.size)
            assertEquals("each once", 5, requests.drop(1).distinct().size)
            assertEquals(0, count("review_card"))
        }
    }

    @Test
    fun aRefusalOfATokenThatWasJustReplacedDoesNotStopTheNewOne() {
        accepted()
        wallet = {
            assertTrue(store.save("madeUpToken0000000000005555"))
            state.resume()
            401 to ""
        }
        assertEquals(false, send())
        assertNull(state.paused.value)
    }

    /** 409 and 429, for new cards and for searches. */
    @Test
    fun nothingIsSentBeforeTheTimeWalletAskedFor() {
        for (searching in listOf(false, true)) for ((code, seconds) in listOf(409 to 420L, 429 to 90L)) {
            reset()
            val id = accepted()
            val body = if (code == 409) """{"error":"init_sync_in_progress","retry_after_minutes":7}""" else "{}"
            val header = if (code == 429) "90" else null
            retryAfter = header
            wallet = { if (searching) throw IOException("dropped") else code to body }
            search = { answer(code, body).apply { header?.let { header("Retry-After", it) } } }
            assertEquals(true, send())
            val asked = clock
            val before = requests.size + searches.size
            assertEquals(if (searching) CardStatus.VERIFYING else CardStatus.QUEUED, status(id))
            assertEquals(seconds, state.waitLeft().inWholeSeconds)
            assertNull("no alert for a short wait", state.paused.value)

            accepted()
            sender = sender()
            clock = asked + seconds - 1
            assertEquals(true, send())
            assertEquals("a new card and a restart change nothing", before, requests.size + searches.size)

            clock = asked + seconds
            wallet = ::createAll
            search = ::findAll
            assertEquals(false, send())
            assertEquals(0, count("review_card"))
        }
    }

    /** As when a list refresh is refused while a card waits to be looked for. */
    @Test
    fun aSearchDoesNotStartAfterThePause() {
        val id = accepted()
        wallet = {
            state.pause(PauseReason.WRONG_TOKEN) { true }
            throw IOException("dropped")
        }
        assertEquals(false, send())
        assertEquals(CardStatus.VERIFYING, status(id))
        assertEquals(0, searches.size)
    }

    @Test
    fun theWorkerIsPlannedForTheEndOfTheWait() {
        val prefs = context.getSharedPreferences("sending", Context.MODE_PRIVATE)
        val work = WorkManager.getInstance(context)
        fun delay() = work.getWorkInfosForUniqueWork(SyncWorker.NAME).get().single().initialDelayMillis
        try {
            SyncWorker.state(context).waitFor(60.minutes)
            SyncWorker.start(context)
            assertTrue("${delay()}", delay() in 3_500_000..3_600_000)
        } finally {
            prefs.edit().clear().commit()
        }
        SyncWorker.start(context)
        assertEquals(0L, delay())
    }

    @Test
    fun twoWorkersNeverSendTheSameCard() = runBlocking {
        repeat(10) { accepted() }
        List(3) { async(Dispatchers.Default) { sender.sendAll() } }.awaitAll()
        assertEquals(10, requests.size)
        assertEquals(10, requests.distinct().size)
        assertEquals(0, count("review_card"))
    }

    /** As when WorkManager replaces the worker, or its time is up. */
    @Test
    fun aStoppedWorkerStillSavesTheAnswerThatIsOnItsWay() = runBlocking {
        val id = accepted()
        val next = accepted()
        val started = CountDownLatch(1)
        val answer = CountDownLatch(1)
        wallet = {
            started.countDown()
            answer.await(10, TimeUnit.SECONDS)
            createAll(it)
        }
        val worker = launch(Dispatchers.Default) { sender.sendAll() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        worker.cancel()
        answer.countDown()
        worker.join()
        assertEquals(listOf(null, CardStatus.QUEUED), listOf(id, next).map(::status))
        assertEquals(1, requests.size)
    }

    /** T26 */
    @Test
    fun aRefusedCardIsEditedThenRecordedAndDeleted() {
        val id = accepted()
        wallet = { if (requests.size == 1) refuse(it) else recordAll(it) }
        assertEquals(false, send())
        assertEquals(CardStatus.FAILED, status(id))
        assertEquals(listOf("MAIN FAILED null refused Bad", "FEE FAILED null refused Bad"), items(id))

        assertTrue(resend(id, CardDraft(note = "Fixed", amount = "2000")))
        assertEquals(CardStatus.QUEUED, status(id))
        assertEquals("instead of the old copy", listOf("MAIN QUEUED null null", "FEE QUEUED null null"), items(id))
        assertEquals(false, send())
        assertEquals(listOf(-2000.0, -2.0), amounts(requests[1]))
        assertTrue(requests[1], "Fixed" in requests[1])
        assertEquals(listOf(2, 0), listOf(recorded.size, count("sms_message") + count("outbox_item")))
        assertEquals("known by its hashes", 2, count("processed_fingerprint"))
        assertEquals(false, send())
        assertEquals(2, requests.size)
    }

    @Test
    fun aRetryWithoutAnEditSendsTheSameAgain() {
        val id = accepted()
        wallet = { if (requests.size == 1) refuse(it) else recordAll(it) }
        send()
        repeat(2) { retry(id) }
        assertEquals(listOf("MAIN QUEUED null null", "FEE QUEUED null null"), items(id))
        assertEquals(false, send())
        assertEquals(requests[0], requests[1])
        assertEquals(listOf(2, 2, 0), listOf(requests.size, recorded.size, count("review_card")))
    }

    /** Whatever the edit tries to change, the recorded transaction stays as it is. */
    @Test
    fun ofAPartialCardOnlyTheMissingFeeCanChangeAndBeSent() {
        val id = accepted()
        wallet = { 207 to """{"results":[$MAIN,${refusedPart(1)}]}""" }
        send()
        assertEquals(CardStatus.PARTIAL, status(id))
        val before = runBlocking { db.dao().card(id) }!!
        assertEquals("nothing would be left to send", false, resend(id, CardDraft(fee = FeeDraft(on = false))))
        assertEquals(listOf("MAIN SENT r1 null", "FEE FAILED null refused Bad"), items(id))
        assertEquals(125L, runBlocking { db.dao().fee(id) }!!.amountMinor)

        assertTrue(resend(id, CardDraft(account = "a2", amount = "9", occurredAt = 5, fee = FeeDraft(true, 1, "3.00"))))
        assertEquals(listOf("MAIN SENT r1 null", "FEE QUEUED null null"), items(id))
        val after = runBlocking { db.dao().card(id) }!!
        assertEquals(
            before.copy(status = CardStatus.QUEUED, editedFields = after.editedFields), after,
        )
        wallet = ::createAll
        assertEquals(false, send())
        val (main, fee) = listOf(JSONArray(requests[0]).getJSONObject(0), JSONArray(requests[1]).objects().single())
        assertEquals(listOf(-3.0), amounts(requests[1]))
        for (key in listOf("accountId", "recordDate")) assertEquals(main.getString(key), fee.getString(key))
        assertEquals(0, count("review_card"))
    }

    @Test
    fun ofAPartialCardOnlyTheMissingTransactionCanChangeAndBeSent() {
        val id = accepted()
        wallet = { 207 to """{"results":[${refusedPart(0)},$FEE]}""" }
        send()
        assertEquals(CardStatus.PARTIAL, status(id))
        assertTrue(resend(id, CardDraft(amount = "5000", fee = FeeDraft(true, 1, "3.00"))))
        assertEquals(listOf("FEE SENT r2 null", "MAIN QUEUED null null"), items(id))
        assertEquals("the recorded fee", 125L, runBlocking { db.dao().fee(id) }!!.amountMinor)
        // Refused once more, it is still a card with a part in Wallet.
        wallet = ::refuse
        send()
        assertEquals(CardStatus.PARTIAL, status(id))
        retry(id)
        wallet = ::createAll
        assertEquals(false, send())
        for (body in requests.drop(1)) assertEquals(listOf(-5000.0), amounts(body))
        assertEquals(listOf(3, 0), listOf(requests.size, count("review_card")))
    }

    /** The fee may be recorded with the old account and time, and an edit would make the search miss it. */
    @Test
    fun anUnclearCardIsLookedForBeforeItCanChangeOrBeSentAgain() {
        for (arrived in listOf(true, false)) {
            reset()
            val id = unclear(arrived)
            val before = items(id)
            assertEquals(false, resend(id, CardDraft(account = "a2", occurredAt = 5)))
            assertEquals(CardStatus.FAILED to before, status(id) to items(id))

            retry(id)
            assertEquals(CardStatus.VERIFYING, status(id))
            assertEquals(false, resend(id, CardDraft(account = "a2")))
            wallet = {
                assertEquals(if (arrived) 1 else 2, it.length())
                assertEquals(listOf(5L, 15L), searches)
                recordAll(it)
            }
            assertEquals(false, send())
            assertEquals("the transaction and one fee", listOf(-1250.0, -1.25), recorded.map { amount(it) }.sorted())
            assertEquals(0, count("review_card"))
        }
    }

    @Test
    fun aCardWithASimilarRecordIsSentOnlyIfTheUserConfirms() {
        for (edited in listOf(false, true)) {
            reset()
            val id = similar()
            val before = items(id)
            retry(id)
            assertEquals(false, resend(id, CardDraft(note = "Mine")))
            assertEquals(CardStatus.PARTIAL to before, status(id) to items(id))
            searches.clear()

            if (edited) assertTrue(resend(id, CardDraft(), confirmed = true)) else retry(id, confirmed = true)
            wallet = ::recordAll
            assertEquals(false, send())
            assertEquals(emptyList<Long>(), searches)
            assertEquals("only the fee", 1, JSONArray(requests.last()).length())
            assertEquals(listOf(3, 0), listOf(recorded.size, count("review_card")))
        }
    }

    /** The worker can take the card while a dialog about it is open. */
    @Test
    fun aCardThatIsBeingSentOrLookedForCannotChange() {
        val id = accepted()
        fun tryAll(status: CardStatus) {
            val before = items(id)
            assertEquals(status, status(id))
            retry(id, confirmed = true)
            assertEquals(false, resend(id, CardDraft(note = "Late"), confirmed = true))
            assertEquals(false, runBlocking { acceptance.delete(id) })
            assertEquals(status to before, status(id) to items(id))
        }
        wallet = {
            tryAll(CardStatus.SENDING)
            record(it)
            throw IOException("dropped")
        }
        search = {
            tryAll(CardStatus.VERIFYING)
            findAll()
        }
        assertEquals(false, send())
        assertEquals(listOf(2, 0), listOf(recorded.size, count("review_card")))
        assertEquals("already recorded", false, resend(id, CardDraft()))
    }

    @Test
    fun aWaitingCardCanBeEditedOrDeleted() {
        val id = accepted()
        assertTrue(resend(id, CardDraft(amount = "70")))
        assertEquals(listOf("MAIN QUEUED null null", "FEE QUEUED null null"), items(id))
        val deleted = accepted()
        assertTrue(runBlocking { acceptance.delete(deleted) })
        assertEquals(false, runBlocking { acceptance.delete(deleted) })
        assertNull("it does not come back", ingest(transfer(sent - 1 - twoDaysAgo), sent - 1))
        assertEquals(false, send())
        assertEquals(listOf(-70.0, -0.5), amounts(requests.single()))
    }

    /** T28. A search for another account than a1 fails the test. */
    @Test
    fun resendAllSendsOnlyTheFilteredAccountAndSkipsWhatNeedsTheUser() {
        // All in the same second, so with other amounts, or the search would find them similar.
        val unclear = unclear(arrived = true, amount = "2000")
        val other = unclear(arrived = false, amount = "3000", account = "a2")
        val refused = accepted()
        wallet = ::refuse
        send()
        val similar = similar(amount = "4000")
        val waiting = accepted(amount = "5000")
        val untouched = listOf(other, refused, similar).associateWith { status(it) to items(it) }
        for (list in listOf(requests, searches)) list.clear()
        val before = recorded.size

        val viewModel = viewModel()
        viewModel.show(CardFilter(account = "a1"))
        runBlocking { viewModel.resendAll().join() }
        assertEquals(ResendSummary(0, 2, waiting = true, skipped = 2), summary(viewModel))
        wallet = ::recordAll
        assertEquals(false, send())
        assertEquals(listOf(null, null), listOf(unclear, waiting).map(::status))
        assertEquals("not the fee that was there", 3, recorded.size - before)
        assertEquals(setOf("a1"), requests.flatMap { JSONArray(it).objects() }.map { it.getString("accountId") }.toSet())
        assertEquals(untouched, untouched.keys.associateWith { status(it) to items(it) })
        assertEquals(ResendSummary(2, 0, waiting = false, skipped = 2), summary(viewModel))
    }

    /** A new view model reads what is on disk, as after the app was closed. */
    @Test
    fun theSummaryStaysTrueWhateverHappensMeanwhile() {
        val ids = List(5) { accepted() }
        val first = viewModel()
        runBlocking { first.resendAll().join() }
        accepted() // not a part of it
        wallet = {
            if (requests.size == 1) reachable = false
            createAll(it)
        }
        assertEquals(true, send())
        assertEquals(ResendSummary(1, 4, waiting = true, skipped = 0), summary(first))

        val reopened = viewModel()
        assertEquals(ResendSummary(1, 4, waiting = true, skipped = 0), summary(reopened))
        runBlocking { reopened.delete(ids[1]).join() }
        assertEquals("deleted, not recorded", ResendSummary(1, 3, waiting = true, skipped = 0), summary(reopened))

        state.pause(PauseReason.WRONG_TOKEN) { true }
        reachable = true
        send()
        assertEquals("nothing while it is paused", ResendSummary(1, 3, waiting = true, skipped = 0), summary(reopened))
        assertEquals(1, requests.size)
        state.resume()
        wallet = { if (requests.size == 2) refuse(it) else createAll(it) }
        assertEquals(false, send())
        assertEquals(ResendSummary(3, 1, waiting = false, skipped = 0), summary(viewModel()))
        // A delete that comes too late leaves it counted.
        runBlocking {
            db.dao().setStatus(ids[2], CardStatus.SENDING)
            reopened.delete(ids[2]).join()
        }
        assertEquals(ResendSummary(3, 1, waiting = true, skipped = 0), summary(viewModel()))
    }

    private fun viewModel() =
        NotRecordedViewModel(SavedStateHandle(), db.dao(), Settings(context), acceptance, state, store)

    /** Once it is the same as after a restart. */
    private fun summary(viewModel: NotRecordedViewModel) = runBlocking {
        withTimeout(5_000) {
            val now = viewModel()
            viewModel.summary.first { it == now.summary.first { new -> new != null } }
        }
    }

    private fun retry(id: Long, confirmed: Boolean = false) = runBlocking { acceptance.retry(id, confirmed) }

    private fun resend(id: Long, draft: CardDraft, confirmed: Boolean = false) =
        runBlocking { acceptance.saveAndResend(id, draft.fee, confirmed, draft::applyTo) }

    private fun refusedPart(index: Int) = """{"inputIndex":$index,"success":false,"error":"Bad","errorType":"client_error"}"""
    private fun refuse(records: JSONArray) =
        400 to (0 until records.length()).joinToString(",", """{"results":[""", "]}", transform = ::refusedPart)

    /** A card whose transaction was refused and whose fee may have [arrived]. */
    private fun unclear(arrived: Boolean, amount: String = "1250.00", account: String = "a1"): Long {
        val id = accepted(amount = amount)
        assertTrue(resend(id, CardDraft(account = account)))
        wallet = {
            if (arrived) record(JSONArray().put(it.getJSONObject(1)))
            207 to """{"results":[${refusedPart(0)},$FEE_FAILED]}"""
        }
        assertEquals(false, send())
        assertEquals(CardStatus.FAILED, status(id))
        return id
    }

    /** A card whose transaction is in Wallet, and a record that may be its fee. */
    private fun similar(amount: String = "1250.00"): Long {
        val id = accepted(amount = amount)
        wallet = {
            record(it)
            recorded.last().put("note", "changed by hand")
            throw IOException("dropped")
        }
        assertEquals(false, send())
        assertEquals(CardStatus.PARTIAL, status(id))
        return id
    }

    private fun amount(record: JSONObject) = record.getJSONObject("amount").getDouble("value")
    private fun amounts(body: String) = JSONArray(body).objects().map(::amount)

    /** The app itself has no token in these tests, so its own worker sends nothing. */
    @Test
    fun acceptingStartsTheWorkerOnceThereIsAConnection() {
        val work = WorkManager.getInstance(context)
        fun current() = work.getWorkInfosForUniqueWork(SyncWorker.NAME).get().singleOrNull()
        val before = current()?.id
        val id = ingest(transfer(9), twoDaysAgo)!!
        assertEquals(before, current()?.id)
        runBlocking { acceptance.accept(id) }
        val first = current()!!
        assertNotEquals(before, first.id)
        assertEquals(NetworkType.CONNECTED, first.constraints.requiredNetworkType)

        val second = ingest(transfer(8), twoDaysAgo)!!
        runBlocking { acceptance.saveAndAccept(second, null) { it } }
        assertNotEquals(first.id, current()!!.id)
    }

    private fun send() = runBlocking { sender.sendAll() }

    private fun createAll(records: JSONArray) =
        200 to (0 until records.length()).joinToString(",", """{"results":[""", "]}") {
            """{"inputIndex":$it,"success":true,"id":"r$it"}"""
        }

    /** Ends any pause and any wait. */
    private fun unblock() {
        state.resume()
        clock += 6 * 3600
    }

    private fun reset() {
        for (list in listOf(requests, recorded, searches, sentAt)) list.clear()
        clock = 0
        search = ::findAll
        retryAfter = null
        context.getSharedPreferences(TEST_STATE, Context.MODE_PRIVATE).edit().clear().commit()
        sender = sender()
    }

    /** Keeps [records] the way Wallet returns them: with an ID, and the time with milliseconds. */
    private fun record(records: JSONArray, id: String? = null) = records.objects().forEach {
        val copy = JSONObject(it.toString()).put("id", id ?: "w${++lastId}")
        recorded.add(copy.put("recordDate", copy.getString("recordDate").replace("Z", ".000Z")))
    }

    private fun recordAll(records: JSONArray): Pair<Int, String> {
        record(records)
        val results = recorded.takeLast(records.length()).mapIndexed { index, record ->
            JSONObject().put("inputIndex", index).put("success", true).put("id", record.getString("id"))
        }
        return 200 to JSONObject().put("results", JSONArray(results)).toString()
    }

    private fun findAll() = found(*recorded.toTypedArray())
    private fun found(vararg records: JSONObject) = answer(200, """{"records":${JSONArray(records.toList())}}""")
    private fun answer(code: Int, body: String) = Response.Builder().code(code).body(body.toResponseBody())

    private fun payloads(id: Long) = JSONArray(runBlocking { db.dao().itemsToSend(id) }.map { JSONObject(it.payload) })

    /** Each with its own reference number, or the later ones would be duplicates. */
    private fun transfer(number: Long, amount: String = "1250.00") =
        "يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ $amount جم من حسابك المنتهي بـ ********1111 " +
            "برقم مرجعي ref$number بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666"

    private fun ingest(text: String, at: Long) = runBlocking { messages.ingest("CIB", text, at, at) }

    private fun accepted(fee: Boolean = true, amount: String = "1250.00"): Long {
        val at = sent++
        val id = ingest(transfer(at - twoDaysAgo, amount), at)!!
        val draft = if (fee) null else FeeDraft(on = false)
        assertTrue(runBlocking { acceptance.saveAndAccept(id, draft) { it } })
        assertEquals(CardStatus.QUEUED, status(id))
        return id
    }

    private fun status(id: Long) = runBlocking { db.dao().card(id)?.status }

    private fun items(id: Long) =
        rows("SELECT kind || ' ' || status || ' ' || IFNULL(walletRecordId, 'null') || ' ' || IFNULL(lastError, 'null') " +
            "FROM outbox_item WHERE cardId = $id ORDER BY id")

    private fun count(table: String) = rows("SELECT COUNT(*) FROM $table").single().toInt()

    /** Looks for [parts] in every column of every table. */
    private fun textsWith(vararg parts: String) =
        rows("SELECT name FROM sqlite_master WHERE type = 'table'")
            .flatMap { rows("SELECT * FROM `$it`") }
            .filter { text -> parts.any { it in text } }

    private fun rows(sql: String): List<String> = db.openHelper.readableDatabase.query(sql).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).joinToString("|") { cursor.getString(it) ?: "" })
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length(), ::getJSONObject)
}

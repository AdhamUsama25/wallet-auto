package app.walletauto

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.NetworkType
import androidx.work.WorkManager
import app.walletauto.data.CardStatus
import app.walletauto.data.Sender
import app.walletauto.data.WalletDatabase
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

    /** The body of every request. */
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    /** How many requests failed before the connection was made. */
    private var unreachable = 0
    private var reachable = true
    private var wallet: (JSONArray) -> Pair<Int, String> = ::createAll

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
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("POST /wallet/v1/api/records", "${request.method} ${request.url.encodedPath}")
            if (!reachable) {
                unreachable++
                throw IOException("no connection")
            }
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests.add(body)
            val (code, answer) = wallet(JSONArray(body))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(answer.toResponseBody()).build()
        }.build()
        sender = RecordSender(walletApi(client = client), store, db.dao())
        runBlocking { db.dao().insert(Sender("CIB", defaultAccountId = "a1")) }
    }

    @After
    fun close() {
        store.delete()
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
        answer(207, FEE_FAILED, MAIN)
        assertEquals(false, send())
        assertEquals(CardStatus.PARTIAL, status(id))
        assertEquals(listOf("MAIN SENT r1 null", "FEE FAILED null internal"), items(id))
        assertEquals(1, count("sms_message"))

        // A refusal must not make it forget what is already recorded.
        answer(429)
        assertEquals(true, send())
        assertEquals(CardStatus.PARTIAL, status(id))

        wallet = ::createAll
        send()
        val fee = JSONArray(requests[0]).getJSONObject(1).toString()
        assertEquals(listOf(fee), JSONArray(requests[2]).objects().map { it.toString() })
        assertEquals(3, requests.size)
        assertEquals(0, count("sms_message"))
    }

    @Test
    fun afterAFailedTransactionOnlyTheTransactionIsSentAgain() {
        accepted()
        answer(207, """{"inputIndex":0,"success":false,"error":"no"}""", FEE)
        send()
        wallet = ::createAll
        send()
        val main = JSONArray(requests[0]).getJSONObject(0).toString()
        assertEquals(listOf(main), JSONArray(requests[1]).objects().map { it.toString() })
        assertEquals(0, count("review_card"))
    }

    /** Wallet may have recorded these, so until it is asked (task 023) they are not sent again. */
    @Test
    fun anUnclearAnswerLeavesTheCardSendingAndIsNeverRepeated() {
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
        for ((index, case) in unclear.withIndex()) {
            requests.clear()
            val id = accepted()
            val next = accepted()
            wallet = { case() }
            assertEquals("case $index", true, send())
            assertEquals("the next card waits, case $index", 1, requests.size)
            assertEquals("case $index", listOf(CardStatus.SENDING, CardStatus.QUEUED), listOf(id, next).map(::status))
            assertEquals(listOf("MAIN QUEUED null null", "FEE QUEUED null null"), items(id))

            wallet = ::createAll
            assertEquals(false, send())
            assertEquals("case $index", 2, requests.size)
            assertNotEquals(requests[0], requests[1])
            assertEquals("case $index", listOf(CardStatus.SENDING, null), listOf(id, next).map(::status))
        }
        assertEquals("their messages stay too", unclear.size, count("sms_message"))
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
        assertEquals(listOf("MAIN FAILED null Bad account", "FEE FAILED null internal"), items(id))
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

    private fun answer(code: Int, vararg results: String) {
        wallet = { code to """{"results":[${results.joinToString(",")}]}""" }
    }

    /** Each with its own reference number, or the later ones would be duplicates. */
    private fun transfer(number: Long) =
        "يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 1250.00 جم من حسابك المنتهي بـ ********1111 " +
            "برقم مرجعي ref$number بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666"

    private fun ingest(text: String, at: Long) = runBlocking { messages.ingest("CIB", text, at, at) }

    private fun accepted(fee: Boolean = true): Long {
        val at = sent++
        val id = ingest(transfer(at - twoDaysAgo), at)!!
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

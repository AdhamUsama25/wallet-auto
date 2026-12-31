package app.walletauto.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.math.BigDecimal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "test.db"

@RunWith(AndroidJUnit4::class)
class WalletDatabaseTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: WalletDatabase
    private val dao get() = db.dao()

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun fingerprintIsUnique() = refused { dao.insert(message("a")) }

    @Test
    fun refHashIsUniqueWhenPresent() {
        runBlocking { repeat(2) { dao.insert(message("none $it")) } }
        var next = 0
        refused { dao.insert(message("ref ${next++}").copy(refHash = "r")) }
    }

    @Test
    fun processedHashIsUnique() = refused { dao.insert(ProcessedFingerprint("h", 1)) }

    @Test
    fun oneCardPerMessage() {
        val smsId = runBlocking { dao.insert(message("a")) }
        refused { dao.insert(card(smsId)) }
    }

    @Test
    fun oneFeePerCard() {
        val cardId = newCard("a")
        refused { dao.insert(CardFee(cardId, enabled = true)) }
    }

    @Test
    fun oneOutboxItemPerCardAndKind() {
        val cardId = newCard("a")
        refused { dao.insert(OutboxItem(cardId = cardId, kind = OutboxKind.MAIN, payload = "{}")) }
        runBlocking { dao.insert(OutboxItem(cardId = cardId, kind = OutboxKind.FEE, payload = "{}")) }
    }

    @Test
    fun linkIsUniqueForSenderAndDigits() {
        refused { dao.insert(link("CIB")) }
        runBlocking { dao.insert(link("NBE")) }
    }

    @Test
    fun linkWithoutSenderIsUniqueForDigits() =
        refused { dao.insert(AccountMapping(kind = MappingKind.DEBIT_CARD, digits = "1111", accountId = "x")) }

    @Test
    fun ruleOrderIsUnique() = refused { dao.insert(Rule(order = 1)) }

    @Test
    fun senderAddressIsUnique() = refused { dao.insert(Sender("CIB")) }

    @Test
    fun cacheItemIsUniqueForKindAndId() = refused { dao.insert(WalletCacheItem(CacheKind.LABEL, "1", "Home")) }

    @Test
    fun walletCacheIsReplacedAsAWholeAndHidesArchived() = runBlocking {
        val archived = WalletCacheItem(CacheKind.ACCOUNT, "a2", "Old", archived = true)
        dao.replaceWalletCache(listOf(WalletCacheItem(CacheKind.ACCOUNT, "a1", "CIB", "EGP"), archived))
        assertEquals(listOf("a1"), dao.choices(CacheKind.ACCOUNT).first().map { it.id })

        assertThrows(SQLiteConstraintException::class.java) {
            runBlocking { dao.replaceWalletCache(listOf(archived, archived)) }
        }
        assertEquals(listOf("a1"), dao.choices(CacheKind.ACCOUNT).first().map { it.id })

        dao.replaceWalletCache(listOf(WalletCacheItem(CacheKind.ACCOUNT, "a3", "Cash")))
        assertEquals(listOf("a3"), dao.choices(CacheKind.ACCOUNT).first().map { it.id })
    }

    /**
     * The bytes of the files, because a query does not show what SQLite leaves in unused space. With `secure_delete`,
     * which Android turns on, only about one card in 300 leaves something, so it is off here.
     */
    @Test
    fun deletedTextIsNotLeftInTheFiles() = runBlocking {
        pragma("secure_delete = OFF")
        val ids = (100..130).associateWith { n ->
            val smsId = dao.insert(message("a$n").copy(body = "body<$n>"))
            dao.insert(card(smsId).copy(merchant = "shop<$n>", note = "note<$n>")).also {
                dao.insert(OutboxItem(cardId = it, kind = OutboxKind.MAIN, payload = "payload<$n>"))
            }
        }
        fun found(): List<Int> {
            val text = listOf("", "-journal", "-wal", "-shm").map { File(context.getDatabasePath(NAME).path + it) }
                .filter { it.exists() }.joinToString("") { it.readText(Charsets.ISO_8859_1) }
            return ids.keys.filter { "<$it>" in text }
        }
        val kept = listOf(100, 115, 130)
        dao.inTransaction { for ((n, id) in ids) if (n !in kept) dao.deleteCard(id, now = 1) }
        assertNotEquals("Nothing was left, so this test proves nothing", kept, found())

        val cleaning = launch(Dispatchers.IO) { db.dropDeletedText() }
        try {
            withTimeoutOrNull(10_000) { while (found() != kept) delay(50) }
            assertEquals(kept, found())
            dao.deleteCard(ids.getValue(115), now = 1)
            withTimeoutOrNull(10_000) { while (115 in found()) delay(50) }
            assertEquals(listOf(100, 130), found())
        } finally {
            cleaning.cancel()
        }
    }

    @Test
    fun deletingCardRemovesEverythingItOwnsAndNothingElse() {
        val doomed = newCard("a")
        val kept = newCard("b")
        runBlocking {
            for (id in listOf(doomed, kept)) {
                dao.insert(CardFee(id, enabled = true, amountMinor = 50))
                dao.save(FeeMessage(id, -50, null))
                dao.insert(OutboxItem(cardId = id, kind = OutboxKind.MAIN, payload = "{}"))
                dao.insert(OutboxItem(cardId = id, kind = OutboxKind.FEE, payload = "{}"))
            }
            dao.deleteCard(doomed, now = 5)
        }
        assertEquals(listOf(1, 1, 1, 1, 2), listOf("sms_message", "review_card", "card_fee", "fee_message", "outbox_item").map(::count))
        assertEquals(kept, runBlocking { dao.card(kept) }?.id)
    }

    @Test
    fun valuesSurviveReopening() {
        val feeType = FeeType(
            id = 3, name = "Foreign", method = FeeMethod.PERCENTAGE, rate = BigDecimal("2.75"), fixedMinor = 5,
            minMinor = 50, maxMinor = 2000, autoForTypes = setOf(TransactionType.CC_PURCHASE), labelIds = setOf("l"), order = 3,
        )
        val saved = runBlocking {
            dao.insert(feeType)
            val card = card(dao.insert(message("a"))).copy(
                amountMinor = -125_075,
                labelIds = setOf("x,1", "y\"2"),
                status = CardStatus.QUEUED,
                editedFields = setOf(CardField.AMOUNT, CardField.NOTE),
            )
            card.copy(id = dao.insert(card))
        }
        db.close()
        db = WalletDatabase.open(context, NAME)
        assertEquals(saved, runBlocking { dao.card(saved.id) })
        assertEquals(builtIn + feeType, runBlocking { dao.feeTypesNow() })
    }

    private val builtIn = listOf(
        FeeType(
            id = 1, name = "InstaPay", method = FeeMethod.PERCENTAGE, rate = BigDecimal("0.1"),
            minMinor = 50, maxMinor = 2000, autoForTypes = setOf(TransactionType.IPN_OUT), order = 1,
        ),
        FeeType(id = 2, name = "Other fee", method = FeeMethod.MANUAL, order = 2),
    )

    @Test
    fun builtInFeeTypesAreAddedOnceAndNeverReset() {
        assertEquals(builtIn, runBlocking { dao.feeTypesNow() })
        val changed = listOf(builtIn[0].copy(name = "Mine", maxMinor = 3000, enabled = false), builtIn[1])
        runBlocking { dao.update(changed[0]) }
        db.close()
        db = WalletDatabase.open(context, NAME)
        assertEquals(changed, runBlocking { dao.feeTypesNow() })
    }

    @Test
    fun theFeeCategoryIsFoundOnceTheListsHaveItAndAChoiceStays() = runBlocking {
        fun category(id: String, name: String, archived: Boolean = false) = WalletCacheItem(CacheKind.CATEGORY, id, name, null, archived)
        suspend fun categories() = dao.feeTypesNow().map { it.categoryId }
        dao.replaceWalletCache(
            listOf(category("c1", "Charges"), category("old", "Charges, Fees", true), WalletCacheItem(CacheKind.LABEL, "l", "Charges, Fees")),
        )
        assertEquals("the user has to choose", listOf(null, null), categories())
        dao.update(dao.feeTypesNow()[1].copy(categoryId = "mine"))
        dao.replaceWalletCache(listOf(category("c2", "Charges, Fees")))
        assertEquals(listOf("c2", "mine"), categories())
        dao.replaceWalletCache(listOf(category("c3", "Charges, Fees")))
        assertEquals(listOf("c2", "mine"), categories())
    }

    /** Room checks the migrated tables against the current schema when it opens the file. */
    @Test
    fun migratesFromVersion1() {
        migrateFrom(1, "INSERT INTO sms_message VALUES (7, 'CIB', 'text', 1, 2, 'a')")
        assertEquals("7", firstValue("SELECT id FROM sms_message WHERE fingerprint = 'a' AND refHash IS NULL"))
        assertEquals(true, runBlocking { dao.isChosenSender("CIB") })
    }

    @Test
    fun migratesFromVersion2() {
        migrateFrom(
            2, "INSERT INTO sms_message VALUES (7, 'CIB', 'text', 1, 2, 'a', 'r')",
            "INSERT INTO wallet_cache VALUES ('CATEGORY', 'c1', 'Charges, Fees', NULL, 0)",
            "INSERT INTO review_card (id, smsId, type, last4, accountId, labelIds, occurredAt, status, editedFields) " +
                "VALUES (3, 7, 'ATM', '1111', 'x', '[]', 5, 'PENDING', 'ACCOUNT')",
        )
        val card = ReviewCard(
            id = 3, smsId = 7, type = TransactionType.ATM, last4 = "1111", accountId = "x", occurredAt = 5,
            editedFields = setOf(CardField.ACCOUNT), linkNumber = false,
        )
        assertEquals(card, runBlocking { dao.card(3) })
        assertEquals(builtIn.map { it.copy(categoryId = "c1") }, runBlocking { dao.feeTypesNow() })
    }

    @Test
    fun migratesFromVersion3() {
        migrateFrom(
            3, "INSERT INTO sms_message VALUES (7, 'CIB', 'text', 1, 2, 'a', 'r')",
            "INSERT INTO review_card (id, smsId, type, labelIds, occurredAt, status, editedFields, linkNumber) " +
                "VALUES (3, 7, 'NOT_UNDERSTOOD', '[]', 5, 'PENDING', '', 1)",
        )
        val card = ReviewCard(id = 3, smsId = 7, type = TransactionType.NOT_UNDERSTOOD, occurredAt = 5, linkNumber = true)
        assertEquals(card, runBlocking { dao.card(3) })
        val message = FeeMessage(3, -125, "EGP")
        runBlocking { dao.save(message) }
        assertEquals(listOf(FeeCard(card, message)), runBlocking { dao.feeCardsNow() })
    }

    private fun migrateFrom(version: Int, vararg inserts: String) {
        db.close()
        context.deleteDatabase(NAME)
        val schema = javaClass.classLoader!!.getResource("app.walletauto.data.WalletDatabase/$version.json")!!.readText()
            .let { JSONObject(it).getJSONObject("database") }
        context.openOrCreateDatabase(NAME, Context.MODE_PRIVATE, null).use { old ->
            for (table in schema.getJSONArray("entities").objects()) {
                val statements = listOf(table) + (table.optJSONArray("indices")?.objects().orEmpty())
                statements.forEach { old.execSQL(it.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName"))) }
            }
            val setup = schema.getJSONArray("setupQueries")
            (0 until setup.length()).forEach { old.execSQL(setup.getString(it)) }
            inserts.forEach(old::execSQL)
            old.execSQL("INSERT INTO sender VALUES ('CIB', NULL, NULL, 1)")
            old.version = version
        }
        db = WalletDatabase.open(context, NAME)
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)

    /** 2 is FULL: every commit reaches the disk before the write returns. */
    @Test
    fun commitsAreDurable() {
        assertEquals("truncate", pragma("journal_mode"))
        assertEquals("2", pragma("synchronous"))
    }

    /** Runs the insert twice: the first must work, the second must be refused. */
    private fun refused(insert: suspend () -> Unit) {
        runBlocking { insert() }
        assertThrows(SQLiteConstraintException::class.java) { runBlocking { insert() } }
    }

    private fun message(fingerprint: String) =
        SmsMessage(sender = "CIB", body = "text", sentAt = 1, receivedAt = 2, fingerprint = fingerprint)

    private fun card(smsId: Long) = ReviewCard(smsId = smsId, type = TransactionType.IPN_OUT, occurredAt = 1)

    private fun link(sender: String) =
        AccountMapping(sender = sender, kind = MappingKind.DEBIT_CARD, digits = "1111", accountId = "x")

    private fun newCard(fingerprint: String): Long =
        runBlocking { dao.insert(card(dao.insert(message(fingerprint)))) }

    private fun count(table: String): Int = firstValue("SELECT COUNT(*) FROM $table").toInt()

    private fun pragma(name: String): String = firstValue("PRAGMA $name")

    private fun firstValue(sql: String): String =
        db.openHelper.writableDatabase.query(sql).use { it.moveToFirst(); it.getString(0) }
}

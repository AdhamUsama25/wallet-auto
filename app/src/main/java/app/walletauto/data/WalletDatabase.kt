package app.walletauto.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.AutoMigration
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Update
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.math.BigDecimal
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray

@Database(
    version = 4,
    autoMigrations = [
        AutoMigration(1, 2), // adds sms_message.refHash
        AutoMigration(2, 3), // adds review_card.linkNumber
        AutoMigration(3, 4), // adds fee_message
    ],
    entities = [
        SmsMessage::class, ProcessedFingerprint::class, ReviewCard::class, CardFee::class, FeeMessage::class,
        FeeType::class, OutboxItem::class, AccountMapping::class, Rule::class, Sender::class, WalletCacheItem::class,
    ],
)
@TypeConverters(Converters::class)
abstract class WalletDatabase : RoomDatabase() {
    abstract fun dao(): WalletDao

    /**
     * Runs for as long as the app does, and rewrites the file after each deleted card (NFR-4). SQLite overwrites a deleted
     * row, but not a copy that stayed behind when it moved the row to another page earlier. Also at the start, for a
     * card that was deleted just before the app was killed.
     */
    suspend fun dropDeletedText() = invalidationTracker.createFlow("processed_fingerprint").collect {
        try {
            openHelper.writableDatabase.execSQL("VACUUM")
        } catch (_: SQLiteException) { // for example a full disk: again after the next one
        }
    }

    companion object {
        /**
         * TRUNCATE rather than the default WAL, which on Android may lose the last commits on a power
         * cut. Losing an acceptance, or the note that a send had started, breaks NFR-7.
         */
        fun open(context: Context, name: String): WalletDatabase =
            Room.databaseBuilder(context, WalletDatabase::class.java, name)
                .setJournalMode(JournalMode.TRUNCATE)
                .addCallback(BuiltInFeeTypes)
                .build()
    }
}

/**
 * Adds the two built-in fee types to a table without any, in a new database and in one from before they existed.
 * Fee types can be disabled but not deleted, so what the user makes of them is never reset.
 */
private object BuiltInFeeTypes : RoomDatabase.Callback() {
    override fun onOpen(db: SupportSQLiteDatabase) {
        db.execSQL(
            "INSERT INTO fee_type (name, method, rate, minMinor, maxMinor, autoForTypes, labelIds, `order`, enabled) " +
                "SELECT * FROM (SELECT 'InstaPay', 'PERCENTAGE', '0.1', 50, 2000, 'IPN_OUT', '[]', 1, 1 " +
                "UNION ALL SELECT 'Other fee', 'MANUAL', NULL, NULL, NULL, '', '[]', 2, 1) " +
                "WHERE NOT EXISTS (SELECT 1 FROM fee_type)",
        )
        db.execSQL(FIND_FEE_CATEGORY)
    }
}

/** FEE-5 */
private const val FEE_CATEGORY = "SELECT id FROM wallet_cache WHERE kind = 'CATEGORY' AND NOT archived " +
    "AND TRIM(name) = 'Charges, Fees' COLLATE NOCASE ORDER BY id LIMIT 1"

/** Leaves a category that is already set alone. */
private const val FIND_FEE_CATEGORY = "UPDATE fee_type SET categoryId = ($FEE_CATEGORY) WHERE categoryId IS NULL"

private const val SELECT_CARDS =
    "SELECT review_card.*, body, sentAt, receivedAt, cardId AS fee_cardId, feeTypeId AS fee_feeTypeId, " +
        "enabled AS fee_enabled, card_fee.amountMinor AS fee_amountMinor, isManual AS fee_isManual " +
        "FROM review_card JOIN sms_message ON sms_message.id = smsId LEFT JOIN card_fee ON cardId = review_card.id"

private const val FEE_CARDS =
    "SELECT * FROM review_card WHERE status = 'PENDING' AND id IN (SELECT cardId FROM fee_message) ORDER BY id"

private const val NEWEST_FIRST = "occurredAt DESC, review_card.id DESC"

/** [app.walletauto.missing] finds nothing: keep the two in step. Never null. A null currency differs from none. */
private const val IS_READY = "IFNULL(review_card.amountMinor, 0) != 0 " +
    "AND NOT (IFNULL(enabled, 0) AND IFNULL(card_fee.amountMinor, 0) <= 0) AND accountId IS NOT NULL " +
    "AND NOT EXISTS(SELECT 1 FROM wallet_cache WHERE wallet_cache.kind = 'ACCOUNT' " +
    "AND wallet_cache.id = accountId AND wallet_cache.currency != review_card.currency)"

@Dao
interface WalletDao {
    // Inserts abort on a conflict. Never use REPLACE here: it would silently delete the existing row.
    @Insert suspend fun insert(message: SmsMessage): Long
    @Insert suspend fun insert(fingerprint: ProcessedFingerprint)
    @Insert suspend fun insert(card: ReviewCard): Long
    @Insert suspend fun insert(fee: CardFee)
    @Insert suspend fun insert(feeType: FeeType): Long
    @Insert suspend fun insert(item: OutboxItem): Long
    @Insert suspend fun insert(mapping: AccountMapping): Long
    @Insert suspend fun insert(rule: Rule): Long
    @Insert suspend fun insert(sender: Sender)
    @Insert suspend fun insert(item: WalletCacheItem)
    @Insert suspend fun insert(items: List<WalletCacheItem>)

    @Query("SELECT * FROM review_card WHERE id = :id")
    suspend fun card(id: Long): ReviewCard?

    @Query("SELECT * FROM sms_message WHERE id = :id")
    suspend fun message(id: Long): SmsMessage?

    @Transaction
    @Query("$SELECT_CARDS WHERE status = 'PENDING' ORDER BY $NEWEST_FIRST")
    fun pendingCards(): Flow<List<PendingCard>>

    /** Whatever its status. Empty if it was deleted. */
    @Transaction
    @Query("$SELECT_CARDS WHERE review_card.id = :id")
    fun cardWithItems(id: Long): Flow<List<PendingCard>>

    @Query("SELECT COUNT(*) FROM review_card WHERE status IN (:statuses)")
    fun countCards(statuses: Set<CardStatus>): Flow<Int>

    /**
     * For [app.walletauto.CardFilter]. Null means any, and an empty [accountId] means none. [from] and [to] are both
     * included.
     */
    @Transaction
    @Query(
        "$SELECT_CARDS WHERE status IN (:statuses) AND (:ready IS NULL OR ($IS_READY) = :ready) " +
            "AND (:accountId IS NULL OR IFNULL(accountId, '') = :accountId) AND (:type IS NULL OR type = :type) " +
            "AND occurredAt BETWEEN :from AND :to ORDER BY $NEWEST_FIRST",
    )
    fun cards(
        statuses: Set<CardStatus>, ready: Boolean?, accountId: String?, type: TransactionType?, from: Long, to: Long,
    ): Flow<List<PendingCard>>

    /** The archived and deleted ones included. */
    @Query("SELECT DISTINCT accountId FROM review_card WHERE status IN (:statuses) AND accountId IS NOT NULL")
    fun accountsOfCards(statuses: Set<CardStatus>): Flow<List<String>>

    /**
     * Saves what [edit] makes of the card as it is now, so a change made meanwhile is not lost. Returns
     * false, and saves nothing, if the card was deleted or is no longer pending. For an edit by the user, use
     * [app.walletauto.CardEnricher.edit], which also recalculates the fee.
     */
    @Transaction
    suspend fun editPendingCard(id: Long, edit: (ReviewCard) -> ReviewCard): Boolean {
        val card = card(id)?.takeIf { it.status == CardStatus.PENDING } ?: return false
        update(edit(card))
        return true
    }

    /** Only inside the transaction that read the card: it writes every column. */
    @Update suspend fun update(card: ReviewCard)

    /**
     * Moves the first waiting card with an ID above [after] to SENDING, and returns it as it was before. One transaction,
     * so two workers never get the same card.
     */
    @Transaction
    suspend fun takeCardToSend(after: Long): ReviewCard? =
        nextCardToSend(after)?.also { setStatus(it.id, CardStatus.SENDING) }

    /** Only for [takeCardToSend]. A FAILED item waits for the user, and so does the rest of its card. */
    @Query(
        "SELECT * FROM review_card WHERE status IN ('QUEUED', 'PARTIAL') AND id > :after " +
            "AND EXISTS(SELECT 1 FROM outbox_item WHERE cardId = review_card.id AND outbox_item.status != 'SENT') " +
            "AND NOT EXISTS(SELECT 1 FROM outbox_item WHERE cardId = review_card.id AND outbox_item.status = 'FAILED') " +
            "ORDER BY id LIMIT 1",
    )
    suspend fun nextCardToSend(after: Long): ReviewCard?

    /** Only while nothing is being sent: whatever is still SENDING then was interrupted. */
    @Query("UPDATE review_card SET status = 'VERIFYING' WHERE status = 'SENDING'")
    suspend fun verifyInterruptedCards()

    @Query("SELECT * FROM review_card WHERE status = 'VERIFYING' ORDER BY id")
    suspend fun cardsToVerify(): List<ReviewCard>

    /** The Wallet records that are known to belong to an item. */
    @Query("SELECT walletRecordId FROM outbox_item WHERE walletRecordId IS NOT NULL")
    suspend fun confirmedRecordIds(): List<String>

    @Query("UPDATE review_card SET status = :status WHERE id = :id")
    suspend fun setStatus(id: Long, status: CardStatus)

    /** For a card with a FAILED item: PARTIAL if a part of it is in Wallet, otherwise FAILED. */
    @Query(
        "UPDATE review_card SET status = CASE WHEN EXISTS(SELECT 1 FROM outbox_item WHERE cardId = :id " +
            "AND outbox_item.status = 'SENT') THEN 'PARTIAL' ELSE 'FAILED' END WHERE id = :id",
    )
    suspend fun leaveToUser(id: Long)

    /** What Wallet has not confirmed yet, the transaction before its fee. */
    @Query("SELECT * FROM outbox_item WHERE cardId = :cardId AND status != 'SENT' ORDER BY id")
    suspend fun itemsToSend(cardId: Long): List<OutboxItem>

    @Query("SELECT kind FROM outbox_item WHERE cardId = :cardId AND status = 'SENT'")
    suspend fun kindsInWallet(cardId: Long): List<OutboxKind>

    /** Only inside the transaction that queues a new copy. What is in Wallet stays. */
    @Query("DELETE FROM outbox_item WHERE cardId = :cardId AND status != 'SENT'")
    suspend fun deleteItemsToSend(cardId: Long)

    @Update suspend fun update(item: OutboxItem)

    /** For a transaction that needs more than this class. Another call inside [block] takes part in it. */
    @Transaction
    suspend fun inTransaction(block: suspend () -> Unit) = block()

    /** For recalculating them inside a transaction. A screen uses [pendingCards]. */
    @Query(
        "SELECT review_card.*, sender FROM review_card JOIN sms_message ON sms_message.id = smsId " +
            "WHERE status = 'PENDING'",
    )
    suspend fun pendingCardsWithSender(): List<CardWithSender>

    @Query("SELECT * FROM account_mapping")
    fun links(): Flow<List<AccountMapping>>

    @Query("SELECT * FROM account_mapping WHERE digits = :digits")
    suspend fun linksOf(digits: String): List<AccountMapping>

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate], like every change to a link. */
    @Update suspend fun update(link: AccountMapping)

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate]. */
    @Delete suspend fun delete(link: AccountMapping)

    @Query("SELECT defaultAccountId FROM sender WHERE address = :address")
    suspend fun defaultAccount(address: String): String?

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate]. Null for no default account. */
    @Query("UPDATE sender SET defaultAccountId = :accountId WHERE address = :address")
    suspend fun setDefaultAccount(address: String, accountId: String?)

    /** In the order they apply. */
    @Query("SELECT * FROM rule ORDER BY `order`")
    fun rules(): Flow<List<Rule>>

    /** The same, for use inside a transaction. */
    @Query("SELECT * FROM rule ORDER BY `order`")
    suspend fun rulesNow(): List<Rule>

    /** Adds [rule] as the last one. Only inside [app.walletauto.CardEnricher.changeAndRecalculate], like every change to a rule. */
    @Transaction
    suspend fun addRule(rule: Rule) {
        insert(rule.copy(order = (rulesNow().lastOrNull()?.order ?: 0) + 1))
    }

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate]. */
    @Update suspend fun update(rule: Rule)

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate]. */
    @Delete suspend fun delete(rule: Rule)

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate]. */
    @Query("UPDATE rule SET enabled = :enabled WHERE id = :id")
    suspend fun enableRule(id: Long, enabled: Boolean)

    /**
     * Swaps a rule with the one before or after it, if there is one. Only inside
     * [app.walletauto.CardEnricher.changeAndRecalculate].
     */
    @Transaction
    suspend fun moveRule(id: Long, up: Boolean) {
        val rules = rulesNow()
        val from = rules.indexOfFirst { it.id == id }
        val other = rules.getOrNull(if (up) from - 1 else from + 1)
        if (from < 0 || other == null) return
        // SQLite checks the unique index after each statement, so the moved rule waits at a number nobody has.
        setRuleOrder(id, rules.first().order - 1)
        setRuleOrder(other.id, rules[from].order)
        setRuleOrder(id, other.order)
    }

    /** Only for [moveRule]. */
    @Query("UPDATE rule SET `order` = :order WHERE id = :id")
    suspend fun setRuleOrder(id: Long, order: Int)

    @Query("SELECT * FROM card_fee WHERE cardId = :cardId")
    suspend fun fee(cardId: Long): CardFee?

    @Upsert suspend fun save(fee: CardFee)

    @Query("DELETE FROM card_fee WHERE cardId = :cardId")
    suspend fun deleteFee(cardId: Long)

    @Upsert suspend fun save(message: FeeMessage)

    /** The cards about a fee that wait for an answer. */
    @Transaction
    @Query(FEE_CARDS)
    fun feeCards(): Flow<List<FeeCard>>

    /** The same, for use inside a transaction. */
    @Transaction
    @Query(FEE_CARDS)
    suspend fun feeCardsNow(): List<FeeCard>

    /** Every accepted record that is still here, in Wallet or not. Empty while no message is about a fee. */
    @Query("SELECT payload FROM outbox_item WHERE EXISTS(SELECT 1 FROM fee_message)")
    fun acceptedRecords(): Flow<List<String>>

    /** With [all] also those that Wallet has not confirmed. */
    @Query("SELECT payload FROM outbox_item WHERE cardId = :cardId AND (:all OR status = 'SENT')")
    suspend fun recordsOf(cardId: Long, all: Boolean): List<String>

    /** In the user's order. */
    @Query("SELECT * FROM fee_type ORDER BY `order`, id")
    fun feeTypes(): Flow<List<FeeType>>

    /** The same, for use inside a transaction. */
    @Query("SELECT * FROM fee_type ORDER BY `order`, id")
    suspend fun feeTypesNow(): List<FeeType>

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate], like every change to a fee type. */
    @Update suspend fun update(feeType: FeeType)

    /** Adds [feeType] as the last one. Only inside [app.walletauto.CardEnricher.changeAndRecalculate]. */
    @Transaction
    suspend fun addFeeType(feeType: FeeType) {
        insert(feeType.copy(order = (feeTypesNow().lastOrNull()?.order ?: 0) + 1))
    }

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate]. */
    @Query("UPDATE fee_type SET enabled = :enabled WHERE id = :id")
    suspend fun enableFeeType(id: Long, enabled: Boolean)

    /**
     * Swaps a fee type with the one before or after it, if there is one. Numbers them all again, because nothing
     * stops two of them from having the same `order`. Only inside [app.walletauto.CardEnricher.changeAndRecalculate].
     */
    @Transaction
    suspend fun moveFeeType(id: Long, up: Boolean) {
        val types = feeTypesNow().toMutableList()
        val from = types.indexOfFirst { it.id == id }
        val to = if (up) from - 1 else from + 1
        if (from < 0 || to !in types.indices) return
        types.add(to, types.removeAt(from))
        types.forEachIndexed { index, type -> if (type.order != index + 1) update(type.copy(order = index + 1)) }
    }

    /** The default category of a new fee type, or null if Wallet has no `Charges, Fees`. */
    @Query(FEE_CATEGORY)
    suspend fun feeCategory(): String?

    /** For every fee type. Only inside [app.walletauto.CardEnricher.changeAndRecalculate]. */
    @Query("UPDATE fee_type SET categoryId = :id")
    suspend fun setFeeCategory(id: String)

    @Query("SELECT EXISTS(SELECT 1 FROM sender WHERE address = :address AND enabled)")
    suspend fun isChosenSender(address: String): Boolean

    @Query("SELECT * FROM sender ORDER BY address")
    fun senders(): Flow<List<Sender>>

    /** Keeps the existing row, so a second tap neither fails nor resets the sender. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun chooseSender(sender: Sender)

    @Query("UPDATE sender SET enabled = :enabled WHERE address = :address")
    suspend fun enableSender(address: String, enabled: Boolean)

    /** Only inside [app.walletauto.CardEnricher.changeAndRecalculate]: the sender's default account goes with it. */
    @Query("DELETE FROM sender WHERE address = :address")
    suspend fun removeSender(address: String)

    /** Whether any of [hashes] belongs to a current card or a deleted one. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sms_message WHERE fingerprint IN (:hashes) OR refHash IN (:hashes)) " +
            "OR EXISTS(SELECT 1 FROM processed_fingerprint WHERE hash IN (:hashes))",
    )
    suspend fun isKnown(hashes: List<String>): Boolean

    /**
     * Saves a message with its card and returns the card ID, or null if the message is a duplicate.
     * [card] makes the card from the new message ID, inside the transaction. Transactions run one at a
     * time, so two calls cannot both pass the check, and the unique indices would stop them if they did.
     */
    @Transaction
    suspend fun insertIfNew(message: SmsMessage, card: suspend (Long) -> ReviewCard): Long? =
        if (isKnown(listOfNotNull(message.fingerprint, message.refHash))) null else insert(card(insert(message)))

    /** Deletes the card with its message, fee and outbox items, and keeps only the message's hashes. */
    @Transaction
    suspend fun deleteCard(cardId: Long, now: Long) {
        keepHashes(cardId, now)
        deleteMessageOf(cardId)
    }

    /** Only for [deleteCard]. */
    @Query(
        "INSERT OR IGNORE INTO processed_fingerprint (hash, processedAt) " +
            "SELECT fingerprint, :now FROM sms_message WHERE id = (SELECT smsId FROM review_card WHERE id = :cardId) " +
            "UNION SELECT refHash, :now FROM sms_message " +
            "WHERE id = (SELECT smsId FROM review_card WHERE id = :cardId) AND refHash IS NOT NULL",
    )
    suspend fun keepHashes(cardId: Long, now: Long)

    /** Only for [deleteCard]: on its own it leaves no hashes, so a scan would bring the card back. */
    @Query("DELETE FROM sms_message WHERE id = (SELECT smsId FROM review_card WHERE id = :cardId)")
    suspend fun deleteMessageOf(cardId: Long)

    /** What a picker offers. The archived ones stay in the table, so that an old link can still show its name. */
    @Query("SELECT * FROM wallet_cache WHERE kind = :kind AND NOT archived ORDER BY name COLLATE NOCASE")
    fun choices(kind: CacheKind): Flow<List<WalletCacheItem>>

    /** For showing the names of what is already chosen, the archived ones included. */
    @Query("SELECT * FROM wallet_cache ORDER BY name COLLATE NOCASE")
    fun walletItems(): Flow<List<WalletCacheItem>>

    /** The same, for use inside a transaction. */
    @Query("SELECT * FROM wallet_cache")
    suspend fun walletItemsNow(): List<WalletCacheItem>

    @Transaction
    suspend fun replaceWalletCache(items: List<WalletCacheItem>) {
        clearWalletCache()
        insert(items)
        findFeeCategory()
    }

    /** Only for [replaceWalletCache]. */
    @Query(FIND_FEE_CATEGORY)
    suspend fun findFeeCategory()

    /** Only for [replaceWalletCache]. */
    @Query("DELETE FROM wallet_cache")
    suspend fun clearWalletCache()

    @Query("DELETE FROM processed_fingerprint WHERE processedAt < :time")
    suspend fun deleteHashesBefore(time: Long)
}

class Converters {
    @TypeConverter fun stringsToText(values: Set<String>): String = JSONArray(values).toString()

    @TypeConverter
    fun textToStrings(text: String): Set<String> =
        JSONArray(text).let { array -> (0 until array.length()).mapTo(mutableSetOf(), array::getString) }

    @TypeConverter fun fieldsToText(values: Set<CardField>) = values.joinToString(",") { it.name }
    @TypeConverter fun textToFields(text: String): Set<CardField> = names(text).mapTo(mutableSetOf(), CardField::valueOf)

    @TypeConverter fun typesToText(values: Set<TransactionType>) = values.joinToString(",") { it.name }

    @TypeConverter
    fun textToTypes(text: String): Set<TransactionType> = names(text).mapTo(mutableSetOf(), TransactionType::valueOf)

    @TypeConverter fun decimalToText(value: BigDecimal?): String? = value?.toPlainString()
    @TypeConverter fun textToDecimal(text: String?): BigDecimal? = text?.let(::BigDecimal)

    private fun names(text: String) = text.split(",").filter { it.isNotEmpty() }
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context) = WalletDatabase.open(context, "wallet.db")

    @Provides fun dao(database: WalletDatabase) = database.dao()
}

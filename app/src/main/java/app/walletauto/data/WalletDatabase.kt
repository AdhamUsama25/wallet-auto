package app.walletauto.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.math.BigDecimal
import javax.inject.Singleton
import org.json.JSONArray

@Database(
    version = 1,
    entities = [
        SmsMessage::class, ProcessedFingerprint::class, ReviewCard::class, CardFee::class, FeeType::class,
        OutboxItem::class, AccountMapping::class, Rule::class, Sender::class, WalletCacheItem::class,
    ],
)
@TypeConverters(Converters::class)
abstract class WalletDatabase : RoomDatabase() {
    abstract fun dao(): WalletDao

    companion object {
        /**
         * TRUNCATE rather than the default WAL, which on Android may lose the last commits on a power
         * cut. Losing an acceptance, or the note that a send had started, breaks NFR-7.
         */
        fun open(context: Context, name: String): WalletDatabase =
            Room.databaseBuilder(context, WalletDatabase::class.java, name)
                .setJournalMode(JournalMode.TRUNCATE)
                .build()
    }
}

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

    @Query("SELECT * FROM review_card WHERE id = :id")
    suspend fun card(id: Long): ReviewCard?

    @Query("SELECT * FROM fee_type ORDER BY `order`")
    suspend fun feeTypes(): List<FeeType>

    /** Deletes the message; the cascades take the card, fee and outbox items in the same transaction. */
    @Query("DELETE FROM sms_message WHERE id = (SELECT smsId FROM review_card WHERE id = :cardId)")
    suspend fun deleteCard(cardId: Long)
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

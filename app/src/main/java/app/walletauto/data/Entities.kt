package app.walletauto.data

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import java.io.Serializable
import java.math.BigDecimal

// Every `...Minor` field is whole piasters. Every `...At` and `...Time` field is epoch milliseconds, UTC.
// Enums are stored by name, so renaming a value needs a migration.

enum class TransactionType {
    IPN_OUT, IPN_IN, CC_PURCHASE, CC_REFUND, DEBIT_PURCHASE, DEBIT_REFUND, ATM, NOT_UNDERSTOOD
}

/** There is no "deleted" state: a deleted card is a removed row. */
enum class CardStatus { PENDING, QUEUED, SENDING, VERIFYING, PARTIAL, FAILED }

/** What a user can edit by hand on a card. [FEE] is kept in [CardFee], so a fee type picked by hand stays picked. */
enum class CardField { AMOUNT, TYPE, MERCHANT, ACCOUNT, CATEGORY, LABELS, NOTE, OCCURRED_AT, FEE }

enum class FeeMethod { PERCENTAGE, FIXED, MANUAL }
enum class OutboxKind { MAIN, FEE }
enum class OutboxStatus { QUEUED, SENT, FAILED }
enum class MappingKind { DEBIT_CARD, CREDIT_CARD, ACCOUNT_NUMBER }
enum class RuleOperator { EQUALS, CONTAINS, STARTS_WITH, REGEX }
enum class CacheKind { ACCOUNT, CATEGORY, LABEL }

@Entity(tableName = "sms_message", indices = [Index("fingerprint", unique = true), Index("refHash", unique = true)])
data class SmsMessage(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sender: String,
    val body: String,
    val sentAt: Long?,
    val receivedAt: Long,
    val fingerprint: String,
    /**
     * From [app.walletauto.refHash]. Kept here because the user can edit the card's type, and with it
     * the direction. Null without a reference number, and SQLite allows any number of nulls.
     */
    val refHash: String? = null,
)

/** What remains of a deleted card, so a later scan does not bring it back: a fingerprint or a `refHash`. */
@Entity(tableName = "processed_fingerprint")
data class ProcessedFingerprint(@PrimaryKey val hash: String, val processedAt: Long)

/** Owned by its message: deleting the message deletes the card, then its fee and outbox items. */
@Entity(
    tableName = "review_card",
    foreignKeys = [
        ForeignKey(SmsMessage::class, ["id"], ["smsId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("smsId", unique = true)],
)
data class ReviewCard(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val smsId: Long,
    val type: TransactionType,
    /** Signed: negative for money out. Null until a "not understood" card is completed. */
    val amountMinor: Long? = null,
    val currency: String? = null,
    val merchant: String? = null,
    val last4: String? = null,
    val refNumber: String? = null,
    /** The time written inside the message text. */
    val bodyTime: Long? = null,
    val accountId: String? = null,
    val categoryId: String? = null,
    val labelIds: Set<String> = emptySet(),
    val note: String? = null,
    val occurredAt: Long,
    val status: CardStatus = CardStatus.PENDING,
    val editedFields: Set<CardField> = emptySet(),
    /** MAP-4: link [last4] to [accountId] on acceptance, if the number is still not linked by then. */
    @ColumnInfo(defaultValue = "0") val linkNumber: Boolean = false,
)

/** A card with its fee, if it has one, the original text and times of its message, and once accepted its queued copy. */
data class PendingCard(
    @Embedded val card: ReviewCard,
    val body: String,
    val sentAt: Long?,
    val receivedAt: Long,
    @Embedded("fee_") val fee: CardFee?,
    @Relation(parentColumn = "id", entityColumn = "cardId") val items: List<OutboxItem>,
) {
    /** What `occurredAt` was before any edit by hand. */
    val messageTime get() = messageTime(sentAt, receivedAt)
}

data class CardWithSender(@Embedded val card: ReviewCard, val sender: String)

/** R6: when the message was sent, or received if the sent time is missing or cannot be right. */
fun messageTime(sentAt: Long?, receivedAt: Long): Long = sentAt?.takeIf { it <= receivedAt } ?: receivedAt

@Entity(
    tableName = "card_fee",
    foreignKeys = [
        ForeignKey(ReviewCard::class, ["id"], ["cardId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class CardFee(
    @PrimaryKey val cardId: Long,
    /** Null when the user typed a value without picking a type. */
    val feeTypeId: Long? = null,
    val enabled: Boolean,
    val amountMinor: Long? = null,
    /**
     * Set by hand, whether to another value or to off, so nothing recalculates it. A fee turned off keeps
     * [amountMinor] only if that was typed.
     */
    val isManual: Boolean = false,
)

/**
 * FEE-7: what a message about a fee says, and whether Wallet has that fee already. Kept apart from the card, because the
 * search saves its result while the user may be editing the card.
 */
@Entity(
    tableName = "fee_message",
    foreignKeys = [
        ForeignKey(ReviewCard::class, ["id"], ["cardId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class FeeMessage(
    @PrimaryKey val cardId: Long,
    /** Negative. Only until the card has an amount of its own. */
    val amountMinor: Long,
    val currency: String?,
    /** The [app.walletauto.WantedFee.key] that [found] is about. Null before the first result. */
    val searchedFor: String? = null,
    val found: Boolean = false,
)

data class FeeCard(
    @Embedded val card: ReviewCard,
    @Relation(parentColumn = "id", entityColumn = "cardId") val message: FeeMessage,
)

@Entity(tableName = "fee_type")
data class FeeType(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val method: FeeMethod,
    /** In percent: 0.1 means 0.1%. */
    val rate: BigDecimal? = null,
    val fixedMinor: Long? = null,
    val minMinor: Long? = null,
    val maxMinor: Long? = null,
    val autoForTypes: Set<TransactionType> = emptySet(),
    /** Null when `Charges, Fees` was not found: the user has to choose one, unless a later refresh finds it. */
    val categoryId: String? = null,
    val labelIds: Set<String> = emptySet(),
    val order: Int,
    val enabled: Boolean = true,
) : Serializable

@Entity(
    tableName = "outbox_item",
    foreignKeys = [
        ForeignKey(ReviewCard::class, ["id"], ["cardId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("cardId", "kind", unique = true)],
)
data class OutboxItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cardId: Long,
    val kind: OutboxKind,
    val payload: String,
    val status: OutboxStatus = OutboxStatus.QUEUED,
    val walletRecordId: String? = null,
    val attempts: Int = 0,
    val lastError: String? = null,
)

/** Serializable, so that an unsaved one survives in saved instance state. */
@Entity(tableName = "account_mapping", indices = [Index("sender", "digits", unique = true)])
data class AccountMapping(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Empty for any sender, never null: SQLite would let two null senders share the same digits. */
    val sender: String = "",
    val kind: MappingKind,
    val digits: String,
    val label: String? = null,
    val accountId: String,
) : Serializable

/** Serializable, so that an unsaved one survives in saved instance state. */
@Entity(tableName = "rule", indices = [Index("order", unique = true)])
data class Rule(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val order: Int,
    /** Null, like [pattern], when the rule depends on [transactionType] alone. */
    val operator: RuleOperator? = null,
    val pattern: String? = null,
    val transactionType: TransactionType? = null,
    val categoryId: String? = null,
    val labelIds: Set<String> = emptySet(),
    val noteTemplate: String? = null,
    val enabled: Boolean = true,
) : Serializable

@Entity(tableName = "sender")
data class Sender(
    @PrimaryKey val address: String,
    val bankName: String? = null,
    val defaultAccountId: String? = null,
    val enabled: Boolean = true,
)

/** Local copy of Wallet's accounts, categories and labels. */
@Entity(tableName = "wallet_cache", primaryKeys = ["kind", "id"])
data class WalletCacheItem(
    val kind: CacheKind,
    val id: String,
    val name: String,
    /** Accounts only. */
    val currency: String? = null,
    val archived: Boolean = false,
)

package app.walletauto

import android.content.Context
import app.walletauto.data.FeeMessage
import app.walletauto.data.ReviewCard
import app.walletauto.data.SmsMessage
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletDao
import app.walletauto.data.messageTime
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.days

/** The only way a message becomes a card, for both the live receiver and the inbox scan. */
class MessageIngest @Inject constructor(
    private val dao: WalletDao,
    private val enricher: CardEnricher,
    // Lazy, so that injecting this on the main thread does not load the templates there.
    private val parser: Lazy<SmsParser>,
) {
    /**
     * Returns the new card's ID, or null if there is no card to make: the sender was not chosen, the
     * message moved no money, or it is a duplicate. [text] is the whole message as it arrived.
     * [sentAt] is null or 0 when missing. [receivedAt] is when the phone got the message, not when a
     * scan found it.
     */
    suspend fun ingest(sender: String, text: String, sentAt: Long?, receivedAt: Long): Long? {
        if (!dao.isChosenSender(sender)) return null
        val result = parser.get().parse(sender, text) ?: return null
        val parsed = result as? ParsedSms
        val knownSentAt = sentAt?.takeIf { it > 0 }
        val message = SmsMessage(
            sender = sender,
            body = text,
            sentAt = knownSentAt,
            receivedAt = receivedAt,
            // Never the time of receipt: the receiver and the scan may each report a different one.
            fingerprint = fingerprint(sender, knownSentAt ?: 0, normalize(text)),
            refHash = parsed?.refNumber?.let { refHash(sender, parsed.last4, parsed.amountMinor < 0, it) },
        )
        var cardId: Long? = null
        dao.inTransaction {
            cardId = dao.insertIfNew(message) { smsId -> cardOf(parsed, smsId, messageTime(knownSentAt, receivedAt)) }
                ?.also { id ->
                    enricher.recalculate(id)
                    (result as? NotUnderstood)?.fee?.let { dao.save(FeeMessage(id, it.amountMinor, it.currency)) }
                }
        }
        return cardId
    }

    /**
     * Deletes hashes older than 30 days, except those the next scan may still need. A message is always
     * received before its card is deleted, so a hash made before [nextScanStart] is out of the scan's reach.
     */
    suspend fun deleteOldHashes(now: Long, nextScanStart: Long) =
        dao.deleteHashesBefore(minOf(now - 30.days.inWholeMilliseconds, nextScanStart))
}

/** What the message itself says. [parsed] is null when the message was not understood. */
internal fun cardOf(parsed: ParsedSms?, smsId: Long, occurredAt: Long) = ReviewCard(
    smsId = smsId,
    type = parsed?.type ?: TransactionType.NOT_UNDERSTOOD,
    amountMinor = parsed?.amountMinor,
    currency = parsed?.currency,
    merchant = parsed?.merchant,
    last4 = parsed?.last4,
    refNumber = parsed?.refNumber,
    bodyTime = parsed?.bodyTime(),
    occurredAt = occurredAt,
)

@Module
@InstallIn(SingletonComponent::class)
object ParserModule {
    @Provides
    @Singleton
    fun parser(@ApplicationContext context: Context) = SmsParser.open(context)
}

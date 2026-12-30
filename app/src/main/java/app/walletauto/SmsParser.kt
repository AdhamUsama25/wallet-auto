package app.walletauto

import android.content.Context
import app.walletauto.data.TransactionType
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.time.Duration.Companion.minutes
import org.json.JSONObject

sealed interface SmsResult

/** Has an amount but fits no template. [text] is the message exactly as it arrived. */
data class NotUnderstood(val text: String) : SmsResult

data class ParsedSms(
    val templateId: String,
    val type: TransactionType,
    /** Signed piasters: negative for money out. */
    val amountMinor: Long,
    val currency: String?,
    val last4: String?,
    val merchant: String?,
    val refNumber: String?,
    /** As written in the message, such as "28-12-2026" or "26/12/26". */
    val date: String?,
    val time: String?,
) : SmsResult {
    /** The written date and time as epoch milliseconds. Null if missing or in a format not listed in [WRITTEN]. */
    fun bodyTime(zone: ZoneId = ZoneId.systemDefault()): Long? = try {
        LocalDateTime.parse("$date $time", WRITTEN).atZone(zone).toInstant().toEpochMilli()
    } catch (_: DateTimeException) {
        null
    }
}

private val WRITTEN = DateTimeFormatter.ofPattern("[dd-MM-uuuu][dd/MM/uu] HH:mm", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

/** SMS-10. Never for refunds: their text holds the time of the original purchase. */
fun timeDiffers(type: TransactionType, bodyTime: Long?, messageTime: Long): Boolean =
    bodyTime != null && type != TransactionType.CC_REFUND && type != TransactionType.DEBIT_REFUND &&
        abs(messageTime - bodyTime) > 10.minutes.inWholeMilliseconds

private const val NUMBER = "[0-9][0-9.,]*"
private const val CURRENCY = "EGP|L\\.?E|USD|EUR|GBP|SAR|AED|KWD|QAR|[$€£]"
private const val CURRENCY_AR = "جم(?!\\p{L})|ج\\.م|جنيه|دولار|يورو|ريال|درهم|دينار"

/**
 * A number next to a currency or a word for "amount". Any other three capitals count only next to
 * decimals, so "JPY 500.00" is an amount but "call CIB 19666" is not.
 */
private val AMOUNT_IN_TEXT = Regex(
    "(?i:(?<!\\p{L})(?:$CURRENCY)\\.? ?$NUMBER|$NUMBER ?(?:$CURRENCY)(?!\\p{L})|$NUMBER ?(?:$CURRENCY_AR)" +
        "|(?:$CURRENCY_AR|مبلغ|بقيمة|(?<!\\p{L})amount(?: of)?):? ?$NUMBER)" +
        "|(?<!\\p{L})[A-Z]{3} ?$NUMBER\\.[0-9]{2}(?![0-9])|$NUMBER\\.[0-9]{2} ?[A-Z]{3}(?!\\p{L})",
)

/**
 * Reads bank messages using the templates in [json], so a new bank needs only a JSON change.
 * Every pattern is compiled here, so a broken file fails at once instead of on some later message.
 */
class SmsParser(json: String) {
    private class Template(val id: String, val type: TransactionType, val pattern: String) {
        val regex = Regex(pattern)
        val sign = signOf(type)

        init {
            require(has("amount")) { "$id has no amount group" }
        }

        /** Asking a match for a group its pattern lacks throws, and templates may leave groups out. */
        fun has(group: String) = "(?<$group>" in pattern
    }

    private val exclusions: List<Regex> = JSONObject(json).getJSONObject("exclusions").let { patterns ->
        patterns.keys().asSequence().map { Regex(patterns.getString(it)) }.toList()
    }

    private val templates: Map<String, List<Template>> = JSONObject(json).getJSONObject("templates").let { senders ->
        senders.keys().asSequence().associateWith { sender ->
            val entries = senders.getJSONArray(sender)
            (0 until entries.length()).map(entries::getJSONObject).map {
                Template(it.getString("id"), TransactionType.valueOf(it.getString("type")), it.getString("pattern"))
            }
        }
    }

    /** Reads [text] as it arrived. Null means no card: the message is excluded or has no amount. */
    fun parse(sender: String, text: String): SmsResult? {
        val normalized = normalize(text)
        if (exclusions.any { it.containsMatchIn(normalized) }) return null
        return matches(sender, normalized).firstOrNull()
            ?: if (AMOUNT_IN_TEXT.containsMatchIn(normalized)) NotUnderstood(text) else null
    }

    /** Every template that fits. More than one means two templates overlap, which the tests refuse. */
    internal fun matches(sender: String, normalizedText: String): List<ParsedSms> =
        templates[sender].orEmpty().mapNotNull { read(it, normalizedText) }

    private fun read(template: Template, text: String): ParsedSms? {
        val match = template.regex.find(text) ?: return null
        fun group(name: String) = if (template.has(name)) match.groups[name]?.value else null
        // An amount that cannot be read exactly, such as "1,25", counts as no match rather than a guess.
        val amount = parseMinor(group("amount").orEmpty()) ?: return null
        return ParsedSms(
            templateId = template.id,
            type = template.type,
            amountMinor = template.sign * amount,
            currency = group("currency")?.let { if (it == "جم") "EGP" else it },
            last4 = group("last4"),
            merchant = group("merchant"),
            refNumber = group("ref"),
            date = group("date"),
            time = group("time"),
        )
    }

    companion object {
        fun open(context: Context) =
            SmsParser(context.assets.open("templates.json").bufferedReader().use { it.readText() })

        /** -1 for money out, 1 for money in. */
        internal fun signOf(type: TransactionType): Int = when (type) {
            TransactionType.IPN_OUT, TransactionType.CC_PURCHASE,
            TransactionType.DEBIT_PURCHASE, TransactionType.ATM -> -1
            TransactionType.IPN_IN, TransactionType.CC_REFUND, TransactionType.DEBIT_REFUND -> 1
            TransactionType.NOT_UNDERSTOOD -> throw IllegalArgumentException("$type has no direction")
        }
    }
}

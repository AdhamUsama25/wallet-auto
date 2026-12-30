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

/** Has an amount but fits no template. [text] is the message exactly as it arrived. [fee] is set if it is about a fee. */
data class NotUnderstood(val text: String, val fee: FeeInText? = null) : SmsResult

/** FEE-7. [amountMinor] is negative, like the record of a fee. [currency] is null if the message names none. */
data class FeeInText(val amountMinor: Long, val currency: String?)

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

private val EGP = setOf("EGP", "LE", "L.E", "جم", "ج.م", "جنيه")

/** Like [AMOUNT_IN_TEXT], but it tells the number from its currency. "+" keeps a number from being cut short. */
private val MONEY = Regex(
    "(?i)(?<!\\p{L})(?<before>$CURRENCY)\\.? ?(?<first>[0-9][0-9.,]*+)" +
        "|(?<second>[0-9][0-9.,]*+) ?(?<after>(?:$CURRENCY)(?!\\p{L})|$CURRENCY_AR)(?! ?[0-9])" +
        "|(?:مبلغ|بقيمة|(?<!\\p{L})amount(?: of)?):? ?(?<third>[0-9][0-9.,]*+)(?! ?(?:$CURRENCY|$CURRENCY_AR))",
)
private val SENTENCE_END = Regex("[.؛;!] ")
/** After a fee word: "5 جم" in "500 جم رسوم 5 جم" is the fee, so the 500 is something else. */
private val OWN_AMOUNT = Regex("(?i)^:? ?(?:of |is |قدرها |ب?قيمة |ب?مبلغ )?(?:$CURRENCY|$CURRENCY_AR)?\\.? ?[0-9]")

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

    private val fees = JSONObject(json).optJSONObject("fees")?.let { fees ->
        val words = fees.getJSONArray("words")
        val any = (0 until words.length()).joinToString("|") { Regex.escape(normalize(words.getString(it))) }
        // "and" is not one of the prefixes: "500 جم ورسوم" is not a fee of 500.
        FeeWords(
            Regex("(?i)(?<!\\p{L})(?:[بك]?(?:ال)?|لل|ل)(?:$any)(?!\\p{L})"),
            Regex(fees.getString("unless")), Regex(fees.getString("other")),
        )
    }

    /** [unless] turns the meaning of a fee around. [other] says that an amount before the word belongs to something else. */
    private class FeeWords(val word: Regex, val unless: Regex, val other: Regex)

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
            ?: if (AMOUNT_IN_TEXT.containsMatchIn(normalized)) NotUnderstood(text, feeIn(normalized)) else null
    }

    /**
     * The first amount in a message that no template fits, if a fee word near it says what it was for. Any later amount
     * is usually the balance. In doubt null: a message that only mentions a fee must not be searched for.
     */
    private fun feeIn(text: String): FeeInText? {
        val money = MONEY.find(text) ?: return null
        val word = fees?.word?.findAll(text).orEmpty().find { word ->
            val (one, other) = listOf(word.range, money.range).sortedBy { it.first }
            val between = text.substring(one.last + 1, other.first)
            between.length <= 80 && !SENTENCE_END.containsMatchIn(between)
        } ?: return null
        val wordFirst = word.range.first < money.range.first
        val end = maxOf(word.range.last, money.range.last) + 1
        if (fees!!.unless.containsMatchIn(text.substring(0, end))) return null
        if (!wordFirst && (OWN_AMOUNT.containsMatchIn(text.substring(end)) || fees.other.containsMatchIn(text.substring(0, end)))) {
            return null
        }
        fun group(name: String) = money.groups[name]?.value
        val currency = (group("before") ?: group("after"))?.uppercase()
        val code = when {
            currency in EGP -> "EGP"
            currency == null || currency.matches(Regex("[A-Z]{3}")) -> currency
            else -> return null // "دولار" and "$" do not say which one
        }
        val number = (group("first") ?: group("second") ?: group("third"))!!.trimEnd('.', ',')
        return parseMinor(number)?.takeIf { it > 0 }?.let { FeeInText(-it, code) }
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

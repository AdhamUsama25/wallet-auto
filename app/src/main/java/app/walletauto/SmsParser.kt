package app.walletauto

import android.content.Context
import app.walletauto.data.TransactionType
import org.json.JSONObject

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

    private val templates: Map<String, List<Template>> = JSONObject(json).getJSONObject("templates").let { senders ->
        senders.keys().asSequence().associateWith { sender ->
            val entries = senders.getJSONArray(sender)
            (0 until entries.length()).map(entries::getJSONObject).map {
                Template(it.getString("id"), TransactionType.valueOf(it.getString("type")), it.getString("pattern"))
            }
        }
    }

    /** Null when no template of this sender fits. [normalizedText] comes from [normalize]. */
    fun parse(sender: String, normalizedText: String): ParsedSms? = matches(sender, normalizedText).firstOrNull()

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

        private fun signOf(type: TransactionType): Int = when (type) {
            TransactionType.IPN_OUT, TransactionType.CC_PURCHASE,
            TransactionType.DEBIT_PURCHASE, TransactionType.ATM -> -1
            TransactionType.IPN_IN, TransactionType.CC_REFUND, TransactionType.DEBIT_REFUND -> 1
            TransactionType.NOT_UNDERSTOOD -> throw IllegalArgumentException("A template cannot have type $type")
        }
    }
}

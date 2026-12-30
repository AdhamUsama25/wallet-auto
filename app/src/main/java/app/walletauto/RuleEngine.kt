package app.walletauto

import app.walletauto.data.CacheKind
import app.walletauto.data.CardField
import app.walletauto.data.ReviewCard
import app.walletauto.data.Rule
import app.walletauto.data.RuleOperator
import app.walletauto.data.WalletCacheItem
import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException

/**
 * [card] with the category, labels and description that [rules], in the user's order, give it. Fields edited
 * by hand stay as they are. The others start empty, so the value of a rule that no longer matches goes away.
 */
fun applyRules(card: ReviewCard, rules: List<Rule>): ReviewCard {
    val matching = rules.filter { it.enabled && it.matches(card) }
    val edited = card.editedFields
    return card.copy(
        categoryId = if (CardField.CATEGORY in edited) card.categoryId else matching.firstNotNullOfOrNull { it.categoryId },
        labelIds = if (CardField.LABELS in edited) card.labelIds else matching.flatMapTo(mutableSetOf()) { it.labelIds },
        note = if (CardField.NOTE in edited) card.note
        else matching.firstNotNullOfOrNull { rule -> rule.noteTemplate?.let { describe(it, card) } },
    )
}

/** Whether the condition of this rule fits, even if the rule is off. */
internal fun Rule.matches(card: ReviewCard): Boolean {
    if (transactionType != null && transactionType != card.type) return false
    if (operator == null) return transactionType != null
    val name = normalize(card.merchant.orEmpty())
    val wanted = normalize(pattern.orEmpty())
    if (name.isEmpty() || wanted.isEmpty()) return false
    return when (operator) {
        RuleOperator.EQUALS -> name.equals(wanted, ignoreCase = true)
        RuleOperator.CONTAINS -> name.contains(wanted, ignoreCase = true)
        RuleOperator.STARTS_WITH -> name.startsWith(wanted, ignoreCase = true)
        RuleOperator.REGEX -> ruleRegex(pattern.orEmpty())?.matcher(name)?.find() ?: false
    }
}

/**
 * Null if [pattern] is not valid or far too big. RE2/J, because its time grows only with the sizes of the
 * pattern and the name. Android's own engine can take minutes, and nothing stops it: it copies the text first, so not
 * even a CharSequence that checks a deadline is asked for anything.
 */
internal fun ruleRegex(pattern: String): Pattern? = try {
    Pattern.compile(normalizePattern(pattern), Pattern.CASE_INSENSITIVE).takeIf { it.programSize() <= 10_000 }
} catch (_: PatternSyntaxException) {
    null
}

private val VARIABLE = Regex("( ?)\\{(merchant|amount|last4|ref)\\}")

/** RULE-3. An empty variable goes away with the space before it. Null if nothing is left. */
internal fun describe(template: String, card: ReviewCard): String? {
    // In one pass, so that braces inside a value stay as they are.
    val text = VARIABLE.replace(template) {
        val (space, name) = it.destructured
        val value = when (name) {
            "merchant" -> card.merchant
            "amount" -> unsignedAmount(card)
            "last4" -> card.last4
            else -> card.refNumber
        }
        if (value.isNullOrEmpty()) "" else space + value
    }.trim()
    return cut(text, MOST_CHARACTERS).ifEmpty { null }
}

/** The first [most] characters of [text], but never half of an emoji, which takes two. */
internal fun cut(text: String, most: Int): String = when {
    text.length <= most -> text
    most > 0 && text[most - 1].isHighSurrogate() -> text.take(most - 1).trimEnd()
    else -> text.take(most).trimEnd()
}

/** RULE-7: without the category and labels that Wallet no longer has. */
internal fun Rule.withoutGone(items: List<WalletCacheItem>): Rule = copy(
    categoryId = categoryId.takeIf { gone(items, CacheKind.CATEGORY, setOfNotNull(it)).isEmpty() },
    labelIds = labelIds - gone(items, CacheKind.LABEL, labelIds),
)

/** Those of [ids] that were deleted or archived. An empty copy was never loaded, so it says nothing about any of them. */
internal fun gone(items: List<WalletCacheItem>, kind: CacheKind, ids: Set<String>): Set<String> =
    if (items.isEmpty()) emptySet() else ids - items.filter { it.kind == kind && !it.archived }.mapTo(mutableSetOf()) { it.id }

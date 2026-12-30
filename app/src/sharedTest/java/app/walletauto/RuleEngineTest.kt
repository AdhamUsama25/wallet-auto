package app.walletauto

import app.walletauto.data.CacheKind
import app.walletauto.data.CardField
import app.walletauto.data.ReviewCard
import app.walletauto.data.Rule
import app.walletauto.data.RuleOperator
import app.walletauto.data.RuleOperator.CONTAINS
import app.walletauto.data.RuleOperator.EQUALS
import app.walletauto.data.RuleOperator.REGEX
import app.walletauto.data.RuleOperator.STARTS_WITH
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import kotlin.time.measureTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs on the desktop and on Android, because normalizing uses the regex engine of each. */
class RuleEngineTest {
    @Test
    fun namesMatchWithoutCaseMarksOrSpellingDifferences() {
        assertTrue(matches(EQUALS, "sample  CAFE ", "SAMPLE CAFE"))
        assertFalse(matches(EQUALS, "sample", "SAMPLE CAFE"))
        assertTrue(matches(CONTAINS, "sample store", "PAYMOBS Sample Store"))
        assertFalse(matches(CONTAINS, "sample shop", "PAYMOBS Sample Store"))
        assertTrue(matches(STARTS_WITH, "paymobs", "PAYMOBS Sample Store"))
        assertFalse(matches(STARTS_WITH, "sample", "PAYMOBS Sample Store"))
        assertTrue(matches(CONTAINS, "أحْمـد ٢", "متجر احمد 2"))
        assertTrue("a name typed by hand is not normalized yet", matches(EQUALS, "احمد", "أحمد"))
        assertTrue("only a regex has special characters", matches(CONTAINS, "a.b*", "XA.B*"))
        assertFalse(matches(CONTAINS, "a.b", "AXB"))
        for (operator in RuleOperator.entries) {
            assertFalse(matches(operator, "", "SAMPLE"))
            assertFalse(matches(operator, "\u200F", "SAMPLE"))
            assertFalse(matches(operator, ".*", null))
        }
    }

    @Test
    fun aRegexKeepsItsMeaningAfterNormalizing() {
        assertTrue(matches(REGEX, "^paymobs .*store$", "PAYMOBS Sample Store"))
        assertFalse(matches(REGEX, "^sample", "PAYMOBS Sample Store"))
        assertTrue(matches(REGEX, "أحمد|إيمان", "متجر ايمان"))
        assertTrue(matches(REGEX, "^فرع [٠-٩]{٢}$", "فرع 12"))
        assertFalse(matches(REGEX, "^فرع [٠-٩]{٢}$", "فرع 123"))
        for (letter in listOf("ا", "أ", "ؤ", "ئ", "ي")) assertTrue(letter, matches(REGEX, "^[أ-ي]$", letter))
        assertTrue(matches(REGEX, "^[أإ]$", "ا"))
        assertFalse(matches(REGEX, "^[^أ]$", "ا"))
        assertTrue("a quantifier on something removed", matches(REGEX, "^كـ*تاب$", "كتاب"))
        assertTrue(matches(REGEX, "^كـ+تاب$", "كتـــاب"))
        assertTrue(matches(REGEX, "^a\\ b\\.c$", "A B.c"))
        assertTrue(matches(REGEX, "\\أ[[:digit:]أ]+\\]", "ا1ا]"))
        assertTrue(matches(REGEX, "^[]a]+$", "a]"))
        assertEquals("nothing is trimmed", " a ", normalizePattern("\u200F  a\u00A0"))
        assertTrue(matches(REGEX, "\\bcafe\\b", "SAMPLE CAFE"))
    }

    @Test
    fun aBadRegexIsRefusedAndNeverMatches() {
        for (bad in listOf("(", "[a", "*a", "a(?=b)", "(a)\\1", "a\\", "(((a{1000}){1000}){1000})", "a{1000}".repeat(36))) {
            assertNull(bad, ruleRegex(bad))
            assertFalse(matches(REGEX, bad, "ab"))
        }
        assertNotNull(ruleRegex("a{2}"))
    }

    @Test
    fun aCatastrophicRegexCannotFreezeTheApp() {
        val name = "a".repeat(255)
        for (pattern in listOf("^(a+)+b", "^(.*a){12}b", "(a|aa)+$!", "(x+x+)+y", "a{1000}".repeat(9) + "b")) {
            val duration = measureTime { repeat(50) { assertFalse(matches(REGEX, pattern, name)) } }
            assertTrue("$pattern took $duration for 50 cards", duration.inWholeMilliseconds < 5_000)
        }
    }

    @Test
    fun theTypeIsAConditionAloneOrWithTheName() {
        val transfer = card(null, TransactionType.IPN_OUT)
        val typeOnly = Rule(order = 1, transactionType = TransactionType.IPN_OUT, categoryId = "c")
        assertEquals("c", applyRules(transfer, listOf(typeOnly)).categoryId)
        assertNull(applyRules(card("X", TransactionType.IPN_IN), listOf(typeOnly)).categoryId)
        val both = typeOnly.copy(operator = CONTAINS, pattern = "x")
        assertNull(applyRules(transfer, listOf(both)).categoryId)
        assertEquals("c", applyRules(transfer.copy(merchant = "X"), listOf(both)).categoryId)
        assertNull("no condition at all", applyRules(transfer, listOf(typeOnly.copy(transactionType = null))).categoryId)
    }

    @Test
    fun theFirstCategoryAndDescriptionWinAndLabelsAreCollected() {
        val rules = listOf(
            rule("other", category = "no", labels = setOf("no"), note = "no"),
            rule("sample", category = "off").copy(enabled = false),
            rule("sample", labels = setOf("l1"), note = "{ref}"), // the description is empty, so it sets none
            rule("sample", category = "c1", labels = setOf("l2", "l1")),
            rule("sample", category = "c2", labels = setOf("l3"), note = "second"),
            rule("sample", note = "third"),
        )
        val filled = applyRules(card("Sample"), rules)
        assertEquals(Triple("c1", setOf("l1", "l2", "l3"), "second"), filled.run { Triple(categoryId, labelIds, note) })
        val reversed = applyRules(card("Sample"), rules.reversed())
        assertEquals(Triple("c2", setOf("l1", "l2", "l3"), "third"), reversed.run { Triple(categoryId, labelIds, note) })
    }

    @Test
    fun fieldsEditedByHandStayAndTheOthersStartEmpty() {
        val old = card("Sample").copy(categoryId = "old", labelIds = setOf("old"), note = "old")
        assertEquals(card("Sample"), applyRules(old, emptyList()))
        val rules = listOf(rule("sample", category = "c", labels = setOf("l"), note = "n"))
        val ruled = old.copy(categoryId = "c", labelIds = setOf("l"), note = "n")
        assertEquals(ruled, applyRules(old, rules))
        fun edited(field: CardField, card: ReviewCard) = card.copy(editedFields = setOf(field))
        assertEquals(edited(CardField.CATEGORY, ruled.copy(categoryId = "old")), applyRules(edited(CardField.CATEGORY, old), rules))
        assertEquals(edited(CardField.LABELS, ruled.copy(labelIds = setOf("old"))), applyRules(edited(CardField.LABELS, old), rules))
        assertEquals(edited(CardField.NOTE, ruled.copy(note = "old")), applyRules(edited(CardField.NOTE, old), rules))
        val removed = card("Sample").copy(editedFields = setOf(CardField.CATEGORY, CardField.LABELS, CardField.NOTE))
        assertEquals("a removed value stays removed", removed, applyRules(removed, rules))
    }

    @Test
    fun theDescriptionIsFilledIn() {
        val card = card("Sample {ref} Store").copy(amountMinor = -9_007_199_254_740_993_05, last4 = "1111", refNumber = "a1")
        assertEquals("At Sample {ref} Store: 9007199254740993.05, 1111/a1 {other}", describe("At {merchant}: {amount}, {last4}/{ref} {other}", card))
        assertEquals("$1 \\ 1111", describe(" $1 \\ {last4} ", card))
        val empty = card(null).copy(amountMinor = null)
        assertEquals("From to end", describe("From {merchant} to {ref} end {amount}", empty))
        assertEquals("a  b", describe("{ref} a  b {last4}", empty))
        assertNull(describe(" {ref} {merchant}", empty))
    }

    @Test
    fun theDescriptionIsCutTo255CharactersButNotInsideAnEmoji() {
        assertEquals("a".repeat(255), describe("a".repeat(255), card(null)))
        assertEquals("a".repeat(255), describe("{merchant}", card("a".repeat(300))))
        assertEquals("a".repeat(254), describe("a{merchant}", card("a".repeat(253) + "😀")))
        assertEquals("a".repeat(253) + "😀", describe("{merchant}", card("a".repeat(253) + "😀😀")))
    }

    @Test
    fun onlyThePartThatWalletDeletedIsSkipped() {
        val rule = rule("x", category = "c1", labels = setOf("l1", "l2", "l3"), note = "n")
        assertEquals("a copy never loaded says nothing", rule, rule.withoutGone(emptyList()))
        val items = listOf(
            WalletCacheItem(CacheKind.LABEL, "l1", "One"),
            WalletCacheItem(CacheKind.LABEL, "l2", "Two", archived = true),
            WalletCacheItem(CacheKind.LABEL, "c1", "Another kind"),
        )
        assertEquals(rule.copy(categoryId = null, labelIds = setOf("l1")), rule.withoutGone(items))
        assertEquals(rule.copy(labelIds = setOf("l1")), rule.withoutGone(items + WalletCacheItem(CacheKind.CATEGORY, "c1", "Food")))
    }

    private fun matches(operator: RuleOperator, pattern: String, merchant: String?) =
        Rule(order = 1, operator = operator, pattern = pattern).matches(card(merchant))

    private fun card(merchant: String?, type: TransactionType = TransactionType.CC_PURCHASE) =
        ReviewCard(smsId = 1, type = type, amountMinor = -19900, currency = "EGP", merchant = merchant, occurredAt = 0)

    private fun rule(name: String, category: String? = null, labels: Set<String> = emptySet(), note: String? = null) =
        Rule(order = 1, operator = CONTAINS, pattern = name, categoryId = category, labelIds = labels, noteTemplate = note)
}

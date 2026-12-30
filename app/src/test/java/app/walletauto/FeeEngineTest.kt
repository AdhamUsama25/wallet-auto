package app.walletauto

import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import app.walletauto.data.ReviewCard
import app.walletauto.data.TransactionType
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeeEngineTest {
    private val instaPay = FeeType(
        id = 1, name = "InstaPay", method = FeeMethod.PERCENTAGE, rate = BigDecimal("0.1"), minMinor = 50, maxMinor = 2_000,
        autoForTypes = setOf(TransactionType.IPN_OUT), order = 1,
    )
    private val fixed = FeeType(
        id = 2, name = "Fixed", method = FeeMethod.FIXED, fixedMinor = 500, autoForTypes = setOf(TransactionType.IPN_OUT), order = 2,
    )

    private fun card(minor: Long?, type: TransactionType = TransactionType.IPN_OUT) =
        ReviewCard(id = 7, smsId = 1, type = type, amountMinor = minor, occurredAt = 1)

    /** The four SRS examples, then T15. */
    @Test
    fun instaPayFee() {
        for ((amount, fee) in listOf("100" to 50L, "1,250" to 125L, "20,000" to 2_000L, "70,000" to 2_000L, "20" to 50L)) {
            val minor = parseMinor(amount)!!
            assertEquals(amount, fee, instaPay.feeMinor(-minor))
            assertEquals(amount, fee, instaPay.feeMinor(minor))
        }
    }

    @Test
    fun halfAPiasterRoundsUpBeforeTheLimits() {
        for ((amount, fee) in listOf("1234.99" to 123L, "1235.00" to 124L, "1245.00" to 125L, "504.99" to 50L, "505.00" to 51L)) {
            assertEquals(amount, fee, instaPay.feeMinor(-parseMinor(amount)!!))
        }
        val open = instaPay.copy(minMinor = null, maxMinor = null)
        assertEquals(1L, open.feeMinor(500))
        assertNull("nothing is no fee", open.feeMinor(499))
        assertNull(feeOf(card(-499), listOf(open), null))
        // 1.005% of 100.00 is exactly 100.5 piasters, which a Double puts below the half.
        assertEquals(101L, open.copy(rate = BigDecimal("1.005")).feeMinor(10_000))
    }

    @Test
    fun fixedAndManualFeesDoNotFollowTheAmount() {
        assertEquals(CardFee(7, 2, enabled = true, amountMinor = 500), feeOf(card(-100), listOf(fixed), null))
        assertEquals(CardFee(7, 2, enabled = true, amountMinor = 500), feeOf(card(-900_000), listOf(fixed), null))
        val manual = fixed.copy(method = FeeMethod.MANUAL, fixedMinor = null)
        assertEquals("on, waiting for a value", CardFee(7, 2, enabled = true), feeOf(card(-100), listOf(manual), null))
    }

    @Test
    fun theFirstEnabledTypeForTheTransactionDecides() {
        assertEquals(1L, feeOf(card(-100), listOf(instaPay, fixed), null)?.feeTypeId)
        assertEquals(2L, feeOf(card(-100), listOf(fixed, instaPay), null)?.feeTypeId)
        assertEquals(2L, feeOf(card(-100), listOf(instaPay.copy(enabled = false), fixed), null)?.feeTypeId)
        assertNull(feeOf(card(-100), listOf(instaPay.copy(enabled = false)), null))
        for (type in TransactionType.entries - TransactionType.IPN_OUT) assertNull(feeOf(card(100, type), listOf(instaPay, fixed), null))
    }

    @Test
    fun aFeeSetByHandStays() {
        for (byHand in listOf(CardFee(7, 1, enabled = true, amountMinor = 200, isManual = true), CardFee(7, enabled = false, isManual = true))) {
            assertEquals(byHand, feeOf(card(-5_000_000), listOf(instaPay), byHand))
            assertEquals(byHand, feeOf(card(100, TransactionType.IPN_IN), listOf(instaPay), byHand))
        }
        assertNull(feeOf(card(100, TransactionType.IPN_IN), listOf(instaPay), CardFee(7, 1, enabled = true, amountMinor = 50)))
    }

    @Test
    fun aTypePickedByHandStaysAndItsValueFollowsTheAmount() {
        fun picked(minor: Long?, type: TransactionType = TransactionType.ATM) =
            card(minor, type).copy(editedFields = setOf(CardField.FEE))
        val old = CardFee(7, 1, enabled = true, amountMinor = 125)
        assertEquals(old.copy(amountMinor = 300), feeOf(picked(-300_000), listOf(fixed, instaPay), old))
        assertEquals("not the first that fits", 1L, feeOf(picked(-100, TransactionType.IPN_OUT), listOf(fixed, instaPay), old)?.feeTypeId)
        assertEquals("disabled later", 300L, feeOf(picked(-300_000), listOf(instaPay.copy(enabled = false)), old)?.amountMinor)
        assertEquals("waits for the amount", old.copy(amountMinor = null), feeOf(picked(null), listOf(instaPay), old))
        assertEquals("the type is gone", old, feeOf(picked(-300_000), emptyList(), old))
    }

    @Test
    fun turningOnPicksAnOfferedType() {
        val other = FeeType(id = 3, name = "Other", method = FeeMethod.MANUAL, order = 3)
        val types = listOf(instaPay, fixed, other)
        fun id(draft: FeeDraft, type: TransactionType, from: List<FeeType> = types) = draft.turnedOn(type, from).typeId
        assertEquals(1L, id(FeeDraft(), TransactionType.IPN_OUT))
        assertEquals(3L, id(FeeDraft(), TransactionType.ATM))
        assertEquals("the one it had", 2L, id(FeeDraft(typeId = 2), TransactionType.ATM))
        assertEquals("unless disabled", 3L, id(FeeDraft(typeId = 2), TransactionType.ATM, listOf(instaPay, fixed.copy(enabled = false), other)))
        assertNull(id(FeeDraft(), TransactionType.ATM, listOf(other.copy(enabled = false))))
    }

    @Test
    fun aDraftBecomesAFee() {
        val types = listOf(instaPay)
        val auto = CardFee(7, 1, enabled = true, amountMinor = 125)
        fun applied(draft: FeeDraft, old: CardFee? = auto, card: ReviewCard = card(-125_000)) = draft.applyTo(card, types, old)
        assertEquals("nothing changed", auto, applied(auto.toDraft()))
        assertEquals(CardFee(7, 1, enabled = true, amountMinor = 200, isManual = true), applied(FeeDraft(true, 1, "٢")))

        val off = applied(auto.toDraft().copy(on = false))
        assertEquals(CardFee(7, 1, enabled = false, isManual = true), off)
        assertEquals("calculated again", auto, applied(off.toDraft().copy(on = true), off))
        val typedOff = applied(FeeDraft(false, 1, "2.00"))
        assertEquals("the typed value comes back", 200L, applied(typedOff.toDraft().copy(on = true), typedOff)?.amountMinor)
        assertNull("off, as it was", applied(FeeDraft(), null, card(-100, TransactionType.ATM)))
    }

    @Test
    fun onlyAValueAboveZeroIsAccepted() {
        val wrong = R.string.edit_amount_wrong
        val cases = mapOf("" to R.string.fee_missing, " " to R.string.fee_missing, "0" to R.string.fee_zero, "٠٫٠٠" to R.string.fee_zero,
            "-5" to wrong, "1.234" to wrong, "abc" to wrong, "5" to null, "٥٫٥٠" to null, "0.01" to null)
        for ((text, problem) in cases) {
            val draft = FeeDraft(true, 1, text)
            val fee = draft.applyTo(card(-100), listOf(instaPay), null)
            assertEquals(text, problem, draft.problem(fee))
            assertEquals(text, problem, CardDraft(fee = draft).problems(card(-100), 1, fee)[CardField.FEE])
            assertNull(text, draft.copy(on = false).problem(fee))
        }
        assertNull("a calculated one", FeeDraft(true, 1).problem(CardFee(7, 1, enabled = true, amountMinor = 50)))
        assertEquals(R.string.fee_missing, FeeDraft(true, 1).problem(CardFee(7, 1, enabled = true)))
        assertEquals("untouched", emptyMap<CardField, Int>(), CardDraft(note = "x").problems(card(-100), 1, CardFee(7, 1, enabled = true)))
    }

    @Test
    fun goingBackToTheOldFeeIsNoChange() {
        val auto = FeeDraft(true, 1)
        assertNull(CardDraft().withFee(auto, auto).fee)
        assertNull(CardDraft().withFee(FeeDraft(false, 3), FeeDraft()).fee)
        for (new in listOf(auto.copy(on = false), auto.copy(value = "1.25"), auto.copy(typeId = 2))) {
            assertEquals(new, CardDraft().withFee(new, auto).withoutUnchanged(card(-125_000)).fee)
        }
    }
}

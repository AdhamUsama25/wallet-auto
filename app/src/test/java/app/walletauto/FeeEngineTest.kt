package app.walletauto

import app.walletauto.data.CardFee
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
}

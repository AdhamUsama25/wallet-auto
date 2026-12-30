package app.walletauto

import app.walletauto.FeeTypeDraft.Part
import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeeTypeDraftTest {
    private val instaPay = FeeType(
        id = 1, name = "InstaPay", method = FeeMethod.PERCENTAGE, rate = BigDecimal("0.1"), minMinor = 50, maxMinor = 2_000,
        order = 1,
    )
    private val draft = FeeTypeDraft(instaPay)

    @Test
    fun `an untouched form saves the same fee type`() {
        assertEquals(emptyMap<Part, Int>(), draft.problems())
        assertEquals(instaPay, draft.toFeeType())
    }

    @Test
    fun `the rate is exact, from 0 to 100, with Arabic digits accepted`() {
        val good = mapOf("0.1" to "0.1", "٠٫١٥" to "0.15", " 12.3456789 " to "12.3456789", "100" to "100", "0" to "0")
        good.forEach { (text, rate) -> assertEquals(text, BigDecimal(rate), parseRate(text)) }
        for (text in listOf("", "-0.1", "100.01", "1e1", "0,1", ".5", "5%", "abc")) {
            assertNull(text, parseRate(text))
            assertEquals(text, mapOf(Part.RATE to R.string.fee_type_rate_wrong), draft.copy(rate = text).problems())
        }
    }

    @Test
    fun `refuses a wrong minimum or maximum`() {
        val above = R.string.fee_type_min_above_max
        val wrong = R.string.edit_amount_wrong
        assertEquals(mapOf(Part.MIN to above), draft.copy(min = "20.01").problems())
        assertEquals(mapOf(Part.MIN to above), draft.copy(max = "٠٫٤٩").problems())
        assertEquals(mapOf(Part.MIN to wrong), draft.copy(min = "-1").problems())
        assertEquals(mapOf(Part.MAX to wrong), draft.copy(max = "x").problems())
        assertEquals(mapOf(Part.MAX to R.string.fee_zero), draft.copy(min = "", max = "0").problems())
        assertEquals(emptyMap<Part, Int>(), draft.copy(min = "20").problems())
        val free = draft.copy(min = " ", max = "")
        assertEquals(emptyMap<Part, Int>(), free.problems())
        assertEquals(instaPay.copy(minMinor = null, maxMinor = null), free.toFeeType())
    }

    @Test
    fun `only the fields of the method are checked and saved`() {
        val fixed = draft.copy(type = instaPay.copy(method = FeeMethod.FIXED), rate = "x", min = "-1", fixed = "٥")
        assertEquals(emptyMap<Part, Int>(), fixed.problems())
        assertEquals(
            FeeType(id = 1, name = "InstaPay", method = FeeMethod.FIXED, fixedMinor = 500, order = 1), fixed.toFeeType(),
        )
        val values = mapOf("" to R.string.fee_missing, "0" to R.string.fee_zero, "-5" to R.string.edit_amount_wrong)
        for ((text, problem) in values) assertEquals(text, mapOf(Part.FIXED to problem), fixed.copy(fixed = text).problems())

        val manual = fixed.copy(type = fixed.type.copy(method = FeeMethod.MANUAL), fixed = "x")
        assertEquals(emptyMap<Part, Int>(), manual.problems())
        assertEquals(FeeType(id = 1, name = "InstaPay", method = FeeMethod.MANUAL, order = 1), manual.toFeeType())
    }

    @Test
    fun `a name is needed`() {
        fun named(name: String) = draft.copy(type = instaPay.copy(name = name))
        assertEquals(mapOf(Part.NAME to R.string.fee_type_name_missing), named("  ").problems())
        assertEquals(mapOf(Part.NAME to R.string.edit_too_long), named("a".repeat(256)).problems())
        assertEquals("ATM", named(" ATM ").toFeeType().name)
    }
}

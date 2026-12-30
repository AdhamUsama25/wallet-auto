package app.walletauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MoneyTest {
    @Test
    fun `parses exactly`() {
        val cases = mapOf(
            "1,250.00" to 125_000L,
            "0.5" to 50L,
            "60" to 6_000L,
            "-1,250.75" to -125_075L,
            "-0.05" to -5L,
            "0.29" to 29L, // 0.29 * 100 is 28.999999999999996 in floating point
            "92233720368547758.07" to Long.MAX_VALUE,
        )
        cases.forEach { (text, minor) -> assertEquals(text, minor, parseMinor(text)) }
    }

    @Test
    fun `refuses what it cannot represent exactly`() {
        listOf("", "-", "abc", "1.234", "1,25", "1e5", "60.", "92233720368547758.08")
            .forEach { assertNull(it, parseMinor(it)) }
    }

    @Test
    fun `shows the sign, thousands and currency`() {
        assertEquals("-1,250.00 EGP", displayAmount(-125_000, "EGP"))
        assertEquals("+0.05 USD", displayAmount(5, "USD"))
        assertEquals("+92,233,720,368,547,758.07", displayAmount(Long.MAX_VALUE, null))
    }

    @Test
    fun `formats and reads back`() {
        val cases = mapOf(125_000L to "1250.00", 50L to "0.50", -5L to "-0.05", 0L to "0.00")
        cases.forEach { (minor, text) ->
            assertEquals(text, formatMinor(minor))
            assertEquals(minor, parseMinor(text))
        }
    }
}

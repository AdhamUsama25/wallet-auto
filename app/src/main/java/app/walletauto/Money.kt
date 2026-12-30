package app.walletauto

import java.math.BigDecimal

// ponytail: assumes two decimals for every currency. "1.250" KWD is refused, not rounded.
private val AMOUNT = Regex("-?([0-9]+|[0-9]{1,3}(,[0-9]{3})+)(\\.[0-9]{1,2})?")

/** "1,250.00" to 125000 piasters. Null if the text is not an exact amount, such as "1,25". */
fun parseMinor(text: String): Long? {
    if (!AMOUNT.matches(text)) return null
    return try {
        BigDecimal(text.replace(",", "")).movePointRight(2).longValueExact()
    } catch (_: ArithmeticException) {
        null // too large for a Long
    }
}

/** 125000 piasters to "1250.00". */
fun formatMinor(minor: Long): String = BigDecimal.valueOf(minor, 2).toPlainString()

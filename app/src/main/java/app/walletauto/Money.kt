package app.walletauto

import java.math.BigDecimal
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

// ponytail: assumes two decimals for every currency. "1.250" KWD is refused, not rounded.
private val AMOUNT = Regex("-?([0-9]+|[0-9]{1,3}(,[0-9]{3})+)(\\.[0-9]{1,2})?")

private val RATE = Regex("[0-9]{1,3}(\\.[0-9]{1,10})?")

/** "1,250.00" to 125000 piasters. Null if the text is not an exact amount, such as "1,25". */
fun parseMinor(text: String): Long? {
    if (!AMOUNT.matches(text)) return null
    return try {
        BigDecimal(text.replace(",", "")).movePointRight(2).longValueExact()
    } catch (_: ArithmeticException) {
        null // too large for a Long
    }
}

/** The same for an amount typed by the user, who may have an Arabic keyboard. */
fun parseTyped(text: String): Long? = parseMinor(plainNumber(text))

/** A percentage typed by the user, from 0 to 100: "0.1" means 0.1%. Null if the text is anything else. */
fun parseRate(text: String): BigDecimal? =
    plainNumber(text).takeIf(RATE::matches)?.let(::BigDecimal)?.takeIf { it <= BigDecimal(100) }

private fun plainNumber(text: String) = normalize(text).replace('\u066B', '.').replace('\u066C', ',')

/** 125000 piasters to "1250.00". */
fun formatMinor(minor: Long): String = BigDecimal.valueOf(minor, 2).toPlainString()

/** For reading only: -125000 piasters to "-1,250.00 EGP". Always shows the sign. */
fun displayAmount(minor: Long, currency: String?): String {
    // Not "%+,.2f": Android 8 leaves out the thousands separators of a BigDecimal.
    val format = DecimalFormat("+#,##0.00;-#,##0.00", DecimalFormatSymbols(Locale.ROOT))
    return listOfNotNull(format.format(BigDecimal.valueOf(minor, 2)), currency).joinToString(" ")
}

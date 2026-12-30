package app.walletauto

import app.walletauto.data.CardFee
import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import app.walletauto.data.ReviewCard
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The fee of [card], or null for none. The first of [types], in the user's order, that turns itself on for the
 * card's type decides. A fee set by hand, [old], stays as it is.
 */
fun feeOf(card: ReviewCard, types: List<FeeType>, old: CardFee?): CardFee? {
    if (old?.isManual == true) return old
    val type = types.firstOrNull { it.enabled && card.type in it.autoForTypes } ?: return null
    val amount = type.feeMinor(card.amountMinor)
    // Only a manual type waits for the user to type the value. A fee that rounds to nothing is no fee.
    if (amount == null && type.method != FeeMethod.MANUAL) return null
    return CardFee(card.id, type.id, enabled = true, amountMinor = amount)
}

/** In piasters and always above zero, whatever the sign of [amountMinor]. Null if there is nothing to calculate. */
internal fun FeeType.feeMinor(amountMinor: Long?): Long? = when (method) {
    FeeMethod.PERCENTAGE -> if (amountMinor == null || rate == null) null else {
        val exact = BigDecimal.valueOf(amountMinor).abs().multiply(rate).movePointLeft(2)
        val rounded = exact.setScale(0, RoundingMode.HALF_UP).longValueExact()
        // The maximum comes last, so it wins.
        minOf(maxOf(rounded, minMinor ?: 0), maxMinor ?: Long.MAX_VALUE)
    }
    FeeMethod.FIXED -> fixedMinor
    FeeMethod.MANUAL -> null
}?.takeIf { it > 0 }

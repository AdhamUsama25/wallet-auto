package app.walletauto

import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import java.io.Serializable

/** A fee type in its form, not saved yet: the numbers are as typed. Serializable, to survive in saved instance state. */
data class FeeTypeDraft(
    val type: FeeType,
    val rate: String = type.rate?.toPlainString().orEmpty(),
    val fixed: String = type.fixedMinor?.let(::formatMinor).orEmpty(),
    val min: String = type.minMinor?.let(::formatMinor).orEmpty(),
    val max: String = type.maxMinor?.let(::formatMinor).orEmpty(),
) : Serializable {
    enum class Part { NAME, RATE, FIXED, MIN, MAX }

    /** What to save, without the values that do not belong to the chosen method. Only right if [problems] is empty. */
    fun toFeeType(): FeeType {
        val percentage = type.method == FeeMethod.PERCENTAGE
        return type.copy(
            name = type.name.trim(),
            rate = if (percentage) parseRate(rate) else null,
            fixedMinor = if (type.method == FeeMethod.FIXED) parseTyped(fixed) else null,
            minMinor = if (percentage) parseTyped(min) else null,
            maxMinor = if (percentage) parseTyped(max) else null,
        )
    }

    /** What stops saving: a string resource for each wrong field. */
    fun problems(): Map<Part, Int> = buildMap {
        val made = toFeeType()
        if (made.name.isEmpty()) put(Part.NAME, R.string.fee_type_name_missing)
        if (made.name.length > MOST_CHARACTERS) put(Part.NAME, R.string.edit_too_long)
        when (type.method) {
            FeeMethod.PERCENTAGE -> {
                if (made.rate == null) put(Part.RATE, R.string.fee_type_rate_wrong)
                val least = made.minMinor
                val most = made.maxMinor
                if (min.isNotBlank() && (least == null || least < 0)) put(Part.MIN, R.string.edit_amount_wrong)
                if (max.isNotBlank() && (most == null || most < 0)) put(Part.MAX, R.string.edit_amount_wrong)
                // The maximum wins, so no card would ever get this fee.
                if (most == 0L) put(Part.MAX, R.string.fee_zero)
                if (Part.MIN !in this && Part.MAX !in this && least != null && most != null && least > most) {
                    put(Part.MIN, R.string.fee_type_min_above_max)
                }
            }
            FeeMethod.FIXED -> {
                val value = made.fixedMinor
                if (fixed.isBlank()) put(Part.FIXED, R.string.fee_missing)
                else if (value == null || value < 0) put(Part.FIXED, R.string.edit_amount_wrong)
                else if (value == 0L) put(Part.FIXED, R.string.fee_zero)
            }
            FeeMethod.MANUAL -> {}
        }
    }
}

package app.walletauto

import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import app.walletauto.data.ReviewCard
import app.walletauto.data.TransactionType
import java.io.Serializable

/** What the user has chosen for a fee but not saved yet. Serializable, so that it survives in saved instance state. */
data class FeeDraft(
    val on: Boolean = false,
    val typeId: Long? = null,
    /** As typed. Null means calculated by the fee type, so it follows the amount. */
    val value: String? = null,
) : Serializable {
    /** Turned on with the type it had, or else the one that fits [cardType], or else one that takes any value. */
    fun turnedOn(cardType: TransactionType, types: List<FeeType>): FeeDraft {
        val offered = types.filter { it.enabled }
        val type = offered.find { it.id == typeId }
            ?: offered.find { cardType in it.autoForTypes }
            ?: offered.find { it.method == FeeMethod.MANUAL }
            ?: offered.firstOrNull()
        return copy(on = true, typeId = type?.id)
    }

    /** A manual type calculates nothing, so a typed value stays. Any other type starts calculating again. */
    fun withType(type: FeeType) = copy(typeId = type.id, value = value.takeIf { type.method == FeeMethod.MANUAL })

    /** The fee that this makes of [old], the saved one. The value may still be wrong: see [problem]. */
    fun applyTo(card: ReviewCard, types: List<FeeType>, old: CardFee?): CardFee? {
        val typed = value?.let(::parseTyped)
        if (!on) {
            val untouched = feeOf(card, types, old)
            // The row stays, or the next recalculation would turn the fee on again.
            return if (untouched?.enabled != true) untouched
            else CardFee(card.id, typeId, enabled = false, amountMinor = typed?.takeIf { it > 0 }, isManual = true)
        }
        if (value != null) return CardFee(card.id, typeId, enabled = true, amountMinor = typed, isManual = true)
        return feeOf(card.copy(editedFields = card.editedFields + CardField.FEE), types, CardFee(card.id, typeId, enabled = true))
    }

    /** What stops saving [fee], which [applyTo] made: a string resource. */
    fun problem(fee: CardFee?): Int? {
        val amount = fee?.amountMinor
        return when {
            !on -> null
            amount == null && value.isNullOrBlank() -> R.string.fee_missing
            amount == null || amount < 0 -> R.string.edit_amount_wrong
            amount == 0L -> R.string.fee_zero
            else -> null
        }
    }
}

internal fun CardFee?.toDraft() =
    if (this == null) FeeDraft() else FeeDraft(enabled, feeTypeId, amountMinor?.takeIf { isManual }?.let(::formatMinor))

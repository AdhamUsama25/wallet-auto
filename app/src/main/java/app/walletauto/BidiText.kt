package app.walletauto

import android.text.BidiFormatter
import android.text.TextDirectionHeuristics.ANYRTL_LTR
import android.text.TextDirectionHeuristics.FIRSTSTRONG_LTR
import android.text.TextDirectionHeuristics.LTR
import android.text.TextDirectionHeuristics.RTL

/** "-1,250.00 EGP", "*1111", "SAMPLE STORE 2", "1a2b3c" or "{last4}" between Arabic words. */
private val LATIN = Regex("[-+*#{]*[A-Za-z0-9](?:[ -~]*[A-Za-z0-9])?")

private const val LEFT_TO_RIGHT_MARK = "\u200E"

/**
 * A name, amount, number or address that keeps its own order inside a text of the other direction. For display only: the
 * result has invisible characters, which must not be saved, sent or searched for.
 */
fun isolate(text: String): String =
    BidiFormatter.getInstance().unicodeWrap(keepOrder(text), if (startsRtl(text)) RTL else LTR)

/** Only the Latin parts inside [text], for a longer one that stands alone. For display only, like [isolate]. */
fun keepOrder(text: String): String =
    if (ANYRTL_LTR.isRtl(text, 0, text.length)) text.replace(LATIN, "$LEFT_TO_RIGHT_MARK$0") else text

/** Takes back what [keepOrder] added. */
fun withoutMarks(text: String): String = text.replace(LEFT_TO_RIGHT_MARK, "")

/** By its first letter, before [keepOrder] adds marks that count as one. */
fun startsRtl(text: String): Boolean = FIRSTSTRONG_LTR.isRtl(text, 0, text.length)

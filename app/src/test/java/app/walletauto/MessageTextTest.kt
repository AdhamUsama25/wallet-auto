package app.walletauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MessageTextTest {
    private val cases = mapOf(
        // direction marks
        "\u061Ca\u200Eb\u200Fc\u202Ad\u202Ee\u2066f\u2069" to "abcdef",
        // diacritics
        "\u062A\u064E\u0645\u0651\u064E" to "\u062A\u0645",
        // tatweel
        "بـ" to "ب",
        // Arabic and Persian digits
        "\u0660\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669" to "0123456789",
        "\u06F0\u06F1\u06F2\u06F3\u06F4\u06F5\u06F6\u06F7\u06F8\u06F9" to "0123456789",
        // forms of alef: madda, hamza above, hamza below, wasla
        "\u0622\u0623\u0625\u0671" to "\u0627\u0627\u0627\u0627",
        "إلى" to "الى",
        // spaces, including a pair split by a direction mark
        " a  b\u00A0 c\r\nd \u200F e " to "a b c d e",
        // everything at once
        "\u200Fتَمّ  إضافة مبلغ \u061C١٢٥٠.٧٥  جم إلى بطاقتك المنتهية بـ **٣٣٣٣ " to
            "تم اضافة مبلغ 1250.75 جم الى بطاقتك المنتهية ب **3333",
        // left alone
        "Card#2222, EGP 1,250.00 at Café ى ة ؤ ئ" to "Card#2222, EGP 1,250.00 at Café ى ة ؤ ئ",
        "" to "",
    )

    @Test
    fun `normalizes each step and all together`() =
        cases.forEach { (raw, clean) -> assertEquals(clean, normalize(raw)) }

    @Test
    fun `normalizing twice changes nothing`() =
        cases.keys.forEach { assertEquals(normalize(it), normalize(normalize(it))) }

    @Test
    fun `fingerprint is a known SHA-256`() {
        // printf 'CIB\n1000\nabc' | sha256sum
        assertEquals("e3701b425ce6127dbf37f014341dbf55f9069d1061f15989dbfe086dea53b6df", fingerprint("CIB", 1000, "abc"))
    }

    @Test
    fun `fingerprint changes with sender, time and text`() {
        val original = fingerprint("CIB", 1000, "abc")
        assertEquals(original, fingerprint("CIB", 1000, "abc"))
        assertNotEquals(original, fingerprint("CIC", 1000, "abc"))
        assertNotEquals(original, fingerprint("CIB", 1001, "abc"))
        assertNotEquals(original, fingerprint("CIB", 1000, "abd"))
        // same characters, split differently
        assertNotEquals(fingerprint("CIB1", 1, "a"), fingerprint("CIB", 11, "a"))
    }
}

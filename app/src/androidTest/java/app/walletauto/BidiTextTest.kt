package app.walletauto

import android.icu.text.Bidi
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.walletauto.data.CacheKind
import app.walletauto.data.ReviewCard
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Mixed text as the eye sees it, from left to right, and the times on the screen. */
@RunWith(AndroidJUnit4::class)
class BidiTextTest {
    @get:Rule
    val rule = createComposeRule()

    private val language = Locale.getDefault()
    private val zone = TimeZone.getDefault()

    @After
    fun restore() {
        Locale.setDefault(language)
        TimeZone.setDefault(zone)
    }

    @Test
    fun aValueKeepsItsOrderInsideArabic() {
        Locale.setDefault(Locale.forLanguageTag("ar"))
        for (value in listOf("-1,250.00 EGP", "*1111", "+201000000001", "SAMPLE CAFE (Maadi)", "1a2b3c4d", "0.1%")) {
            assertSeen(value, "المبلغ: ${isolate(value)}، ثم", rtl = true)
            assertEquals("twice is the same", seen("من ${isolate(value)} إلى", true), seen("من ${isolate(isolate(value))} إلى", true))
        }
    }

    @Test
    fun theLatinPartsOfAnArabicTextKeepTheirOrder() {
        val text = "تم خصم -1,250.00 EGP من البطاقة *1111 عند SAMPLE CAFE برقم 1a2b3c4d"
        for (part in listOf("-1,250.00 EGP", "*1111", "SAMPLE CAFE", "1a2b3c4d")) {
            assertSeen(part, keepOrder(text), rtl = true)
            for (tag in listOf("ar", "en")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertSeen(part, isolate(text), rtl = tag == "ar")
            }
        }
        assertEquals(text, withoutMarks(keepOrder(text)))
        assertEquals("Paid -5.00 EGP with *1111", keepOrder("Paid -5.00 EGP with *1111"))
    }

    @Test
    fun anEnglishListThatStartsWithAnArabicNameKeepsItsOrder() {
        Locale.setDefault(Locale.ENGLISH)
        val items = listOf("أكل", "Home", "Trip 2026").mapIndexed { i, name -> WalletCacheItem(CacheKind.LABEL, "$i", name) }
        var names = ""
        rule.setContent { names = namesOf(items, CacheKind.LABEL, setOf("0", "1", "2")) }
        rule.waitForIdle()
        val line = seen("Labels: ${isolate(names)}", rtl = false)
        assertTrue(line, Regex("Labels: [^A-Za-z]+Home.+Trip 2026").matches(line))
    }

    /** The phone's zone changes while the screen is open. */
    @Test
    fun anotherTimeZoneChangesTheShownTimeOnly() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val moment = 1_798_000_000_000 // 04:26:40 UTC
        val card = ReviewCard(1, 1, TransactionType.ATM, -100, "EGP", accountId = "a", occurredAt = moment)
        val sent = recordsOf(card, null, null, emptyList(), null).toString()
        rule.setContent { Text(displayTime(moment)) }
        rule.onNodeWithText("4:26", substring = true).assertExists()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        clockChanges.value++
        rule.onNodeWithText("26", substring = true).assertExists()
        rule.onNodeWithText("4:26", substring = true).assertDoesNotExist()
        assertEquals(sent, recordsOf(card, null, null, emptyList(), null).toString())
        assertTrue(sent, "2026-12-23T04:26:40Z" in sent)
    }

    private fun assertSeen(part: String, text: String, rtl: Boolean) = seen(text, rtl).let { assertTrue(it, part in it) }

    private fun seen(text: String, rtl: Boolean): String =
        Bidi(text, if (rtl) Bidi.RTL.toInt() else Bidi.LTR.toInt())
            .writeReordered(Bidi.DO_MIRRORING.toInt() or Bidi.REMOVE_BIDI_CONTROLS.toInt())
}

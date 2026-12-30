package app.walletauto

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    @After
    fun clear() {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun instaPayMarkersStartWithTheDefaultsAndKeepEdits() {
        assertEquals(DEFAULT_INSTAPAY_MARKERS, Settings(context).instaPayMarkers)
        Settings(context).instaPayMarkers = setOf("NewPay")
        assertEquals(setOf("NewPay"), Settings(context).instaPayMarkers)
    }
}

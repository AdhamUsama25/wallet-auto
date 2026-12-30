package app.walletauto

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Not the settings of the installed app: without them it would ask for its setup again. */
    private val context = object : ContextWrapper(app) {
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("settings-test", mode)
    }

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

package app.walletauto

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainScreenTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    /** The text comes from the Hilt-injected view model, so this also proves injection works. */
    @Test
    fun opensOnMainScreen() {
        rule.onNodeWithText(rule.activity.getString(R.string.main_empty)).assertIsDisplayed()
    }
}

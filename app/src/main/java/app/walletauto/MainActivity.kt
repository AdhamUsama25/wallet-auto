package app.walletauto

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dagger.hilt.android.AndroidEntryPoint

private const val CARD_TO_SHOW = "cardToShow"

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    /** From a tapped notification, until the screen has shown it. */
    private var cardToShow by mutableStateOf<Long?>(null)

    /** From the notification of a pause, until the token screen is open. */
    private var openToken by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // After a rotation the intent is still the old one, and its card may have been shown already.
        cardToShow =
            if (savedInstanceState == null) cardToShow(intent)
            else savedInstanceState.getLong(CARD_TO_SHOW).takeIf { it > 0 }
        openToken = savedInstanceState == null && isForToken(intent)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val setup: SetupViewModel = hiltViewModel()
                when (setup.done) {
                    null -> {} // for a moment, on the first start
                    false -> {
                        LaunchedEffect(openToken) { openToken = false } // the wizard goes to its own token step
                        SetupScreen(setup)
                    }
                    true -> MainScreens()
                }
            }
        }
    }

    @Composable
    private fun MainScreens() {
        val navigation = rememberNavController()
        LaunchedEffect(cardToShow) {
            if (cardToShow != null) navigation.popBackStack("review", inclusive = false)
        }
        LaunchedEffect(openToken) {
            if (openToken) navigation.navigate("token") { launchSingleTop = true }
            openToken = false
        }
        // A second tap does not open a second copy.
        val open: (String) -> Unit = { route -> navigation.navigate(route) { launchSingleTop = true } }
        NavHost(navigation, startDestination = "review") {
            composable("review") { ReviewScreen(open, cardToShow, { cardToShow = null }) }
            composable("notRecorded") {
                NotRecordedScreen(open, { navigation.popBackStack("review", inclusive = false) })
            }
            composable("edit/{cardId}", listOf(navArgument("cardId") { type = NavType.LongType })) {
                // Not popBackStack(): a second tap would close the screen below too.
                val close: () -> Unit = { navigation.popBackStack("edit/{cardId}", inclusive = true) }
                TitledScreen(R.string.edit_title, close) { EditCardScreen(close, it) }
            }
            composable("permissions") {
                TitledScreen(R.string.permissions_title, navigation::popBackStack) { PermissionsScreen(it) }
            }
            composable("senders") {
                TitledScreen(R.string.senders_title, navigation::popBackStack) { SendersScreen(it) }
            }
            composable("links") {
                TitledScreen(R.string.links_title, navigation::popBackStack) { AccountLinksScreen(it) }
            }
            composable("rules") {
                TitledScreen(R.string.rules_title, navigation::popBackStack) { RulesScreen(it) }
            }
            composable("fees") {
                TitledScreen(R.string.fee_types_title, navigation::popBackStack) { FeeTypesScreen(it) }
            }
            composable("token") {
                TitledScreen(R.string.token_title, navigation::popBackStack) { TokenScreen(it) }
            }
            composable("importStart") {
                TitledScreen(R.string.import_title, navigation::popBackStack) { ImportStartScreen(it) }
            }
        }
    }

    /** Can run before the first composition, when Android had closed the app but kept its place. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        cardToShow(intent)?.let { cardToShow = it }
        if (isForToken(intent)) openToken = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        cardToShow?.let { outState.putLong(CARD_TO_SHOW, it) }
    }

    /** Also runs when the user returns to an app that was still open. */
    override fun onStart() {
        super.onStart()
        CatchUpWorker.start(this)
        WalletListsWorker.startDaily(this)
    }
}

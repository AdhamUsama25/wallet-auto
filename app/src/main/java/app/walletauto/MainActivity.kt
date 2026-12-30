package app.walletauto

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val navigation = rememberNavController()
                NavHost(navigation, startDestination = "review") {
                    composable("review") { ReviewScreen(navigation::navigate) }
                    composable("permissions") {
                        TitledScreen(R.string.permissions_title, navigation::popBackStack) { PermissionsScreen(it) }
                    }
                    composable("senders") {
                        TitledScreen(R.string.senders_title, navigation::popBackStack) { SendersScreen(it) }
                    }
                }
            }
        }
    }

    /** Also runs when the user returns to an app that was still open. */
    override fun onStart() {
        super.onStart()
        CatchUpWorker.start(this)
    }
}

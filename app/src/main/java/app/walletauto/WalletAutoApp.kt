package app.walletauto

import android.app.Application
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@HiltAndroidApp
class WalletAutoApp : Application() {
    // Lazy, so that the database is not set up on the main thread.
    @Inject lateinit var notifications: Lazy<CardNotifications>

    override fun onCreate() {
        super.onCreate()
        CoroutineScope(Dispatchers.IO).launch { notifications.get().removeAnswered() }
    }
}

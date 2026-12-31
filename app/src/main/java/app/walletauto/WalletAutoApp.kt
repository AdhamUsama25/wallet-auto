package app.walletauto

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import app.walletauto.data.WalletDatabase
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Counts changes of the phone's time zone, time and 12 or 24 hour setting, which otherwise tell the screens nothing. */
val clockChanges = MutableStateFlow(0)

@HiltAndroidApp
class WalletAutoApp : Application() {
    // Lazy, so that the database is not set up on the main thread.
    @Inject lateinit var notifications: Lazy<CardNotifications>
    @Inject lateinit var db: Lazy<WalletDatabase>

    override fun onCreate() {
        super.onCreate()
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = clockChanges.update { it + 1 }
        }, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED).apply { addAction(Intent.ACTION_TIME_CHANGED) })
        CoroutineScope(Dispatchers.IO).launch { notifications.get().removeAnswered() }
        CoroutineScope(Dispatchers.IO).launch { db.get().dropDeletedText() }
    }
}

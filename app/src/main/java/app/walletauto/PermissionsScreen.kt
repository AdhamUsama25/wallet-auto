package app.walletauto

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
import android.provider.Settings.EXTRA_APP_PACKAGE
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

private val SMS = arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)

/** Empty before Android 13: notifications are on from the start, and only Android settings can change them. */
private val NOTIFICATIONS =
    if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()

fun hasSmsPermission(context: Context) =
    SMS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

enum class Access { GRANTED, NOT_ASKED, REFUSED, BLOCKED }

/**
 * Android does not say that a permission is blocked. The sign is a request that ended without a grant
 * while [showRationale] is false, because Android sets it only after a refusal that allows asking again.
 */
fun access(granted: Boolean, asked: Boolean, showRationale: Boolean) = when {
    granted -> Access.GRANTED
    showRationale -> Access.REFUSED
    asked -> Access.BLOCKED
    else -> Access.NOT_ASKED
}

/** Only the body, so that the setup wizard can put its own title and buttons around it. */
@Composable
fun PermissionsScreen(modifier: Modifier = Modifier) {
    val activity = checkNotNull(LocalActivity.current)
    // The user can also change a permission in Android settings, so check again on every return.
    var checks by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        checks++
        onPauseOrDispose {}
    }

    var smsAsked by rememberSaveable { mutableStateOf(false) }
    val askSms = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        smsAsked = true
        checks++
    }
    val sms = remember(checks) {
        access(hasSmsPermission(activity), smsAsked, SMS.any(activity::shouldShowRequestPermissionRationale))
    }

    var notificationsAsked by rememberSaveable { mutableStateOf(NOTIFICATIONS.isEmpty()) }
    val askNotifications = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        notificationsAsked = true
        checks++
    }
    val notifications = remember(checks) {
        access(
            activity.getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
            notificationsAsked,
            NOTIFICATIONS.any(activity::shouldShowRequestPermissionRationale),
        )
    }

    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PermissionCard(R.string.permission_sms, R.string.permission_sms_why, R.string.permission_sms_refused, sms) {
            // Stays when blocked: closing Android's question without an answer looks the same as a block.
            Button({ askSms.launch(SMS) }) { Text(stringResource(R.string.permission_allow)) }
            if (sms == Access.BLOCKED) {
                Text(
                    stringResource(
                        // Restricted settings exist since Android 13.
                        if (Build.VERSION.SDK_INT >= 33) R.string.permission_sms_steps_restricted
                        else R.string.permission_sms_steps,
                    ),
                )
                OutlinedButton({
                    activity.startActivity(
                        Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
                    )
                }) { Text(stringResource(R.string.permission_open_app_info)) }
            }
        }
        PermissionCard(
            R.string.permission_notifications,
            R.string.permission_notifications_why,
            R.string.permission_notifications_refused,
            notifications,
        ) {
            if (notifications == Access.BLOCKED) {
                OutlinedButton({
                    activity.startActivity(
                        Intent(ACTION_APP_NOTIFICATION_SETTINGS).putExtra(EXTRA_APP_PACKAGE, activity.packageName),
                    )
                }) { Text(stringResource(R.string.permission_open_notification_settings)) }
            } else {
                Button({ askNotifications.launch(NOTIFICATIONS) }) {
                    Text(stringResource(R.string.permission_allow))
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(title: Int, why: Int, refused: Int, access: Access, actions: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(why))
            val granted = access == Access.GRANTED
            Text(
                stringResource(if (granted) R.string.permission_granted else R.string.permission_not_granted),
                color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelLarge,
            )
            if (access == Access.REFUSED || access == Access.BLOCKED) Text(stringResource(refused))
            if (!granted) actions()
        }
    }
}

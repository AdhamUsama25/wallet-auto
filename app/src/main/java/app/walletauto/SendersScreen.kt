package app.walletauto

import android.content.Context
import android.provider.Telephony.Sms
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.Sender
import app.walletauto.data.WalletDao
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class SendersViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: WalletDao,
    private val enricher: CardEnricher,
) : ViewModel() {
    /** Null until loaded. */
    val chosen = dao.senders().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Null until read. Kept in memory only. */
    var inbox by mutableStateOf<List<String>?>(null)
        private set
    var needsPermission by mutableStateOf(false)
        private set

    fun readInbox() {
        needsPermission = !hasSmsPermission(context)
        if (!needsPermission) viewModelScope.launch { inbox = withContext(Dispatchers.IO) { inboxSenders(context) } }
    }

    fun choose(address: String) = viewModelScope.launch { dao.chooseSender(Sender(address)) }
    fun enable(address: String, enabled: Boolean) = viewModelScope.launch { dao.enableSender(address, enabled) }
    fun remove(address: String) = viewModelScope.launch { enricher.changeAndRecalculate { removeSender(address) } }
}

/**
 * Every address in the inbox, exactly as stored, because ingest compares it exactly. Reads no message text.
 * Names come before phone numbers, since banks use names, and the most recent come first within each.
 */
private fun inboxSenders(context: Context): List<String> {
    val addresses = linkedSetOf<String>()
    context.contentResolver.query(Sms.Inbox.CONTENT_URI, arrayOf(Sms.ADDRESS), null, null, "${Sms.DATE} DESC")
        ?.use { while (it.moveToNext()) it.getString(0)?.takeIf(String::isNotBlank)?.let(addresses::add) }
    return addresses.sortedByDescending { it.any(Char::isLetter) }
}

/** Only the body, so that the setup wizard can put its own title and buttons around it. */
@Composable
fun SendersScreen(modifier: Modifier = Modifier, viewModel: SendersViewModel = hiltViewModel()) {
    LifecycleResumeEffect(viewModel) {
        viewModel.readInbox()
        onPauseOrDispose {}
    }
    val chosen = viewModel.chosen.collectAsStateWithLifecycle().value ?: return
    val found = viewModel.inbox?.minus(chosen.mapTo(mutableSetOf()) { it.address })

    LazyColumn(modifier.fillMaxSize()) {
        item { Text(stringResource(R.string.senders_why), Modifier.padding(16.dp)) }

        if (chosen.isNotEmpty()) item { Header(R.string.senders_chosen) }
        items(chosen, key = { "chosen " + it.address }) { sender ->
            ListItem(
                headlineContent = { Text(isolate(sender.address)) },
                supportingContent = if (sender.enabled) null else {
                    { Text(stringResource(R.string.sender_disabled)) }
                },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val remove = stringResource(R.string.edit_remove, isolate(sender.address))
                        TextButton({ viewModel.remove(sender.address) }, Modifier.semantics { contentDescription = remove }) {
                            Text(stringResource(R.string.sender_remove))
                        }
                        val description = stringResource(R.string.sender_enable, isolate(sender.address))
                        Switch(
                            sender.enabled,
                            { viewModel.enable(sender.address, it) },
                            Modifier.semantics { contentDescription = description },
                        )
                    }
                },
            )
        }

        item { Header(R.string.senders_found) }
        if (viewModel.needsPermission) {
            item { Text(stringResource(R.string.senders_need_permission), Modifier.padding(16.dp)) }
        } else if (found != null) {
            if (found.isEmpty()) item { Text(stringResource(R.string.senders_none), Modifier.padding(16.dp)) }
            items(found, key = { "found $it" }) { address ->
                ListItem(
                    headlineContent = { Text(isolate(address)) },
                    trailingContent = {
                        val choose = stringResource(R.string.card_detail, stringResource(R.string.sender_choose), isolate(address))
                        Button({ viewModel.choose(address) }, Modifier.semantics { contentDescription = choose }) {
                            Text(stringResource(R.string.sender_choose))
                        }
                    },
                )
            }
        }
    }
}

@Composable
internal fun Header(title: Int) = Text(
    stringResource(title),
    Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
    color = MaterialTheme.colorScheme.primary,
    style = MaterialTheme.typography.titleSmall,
)

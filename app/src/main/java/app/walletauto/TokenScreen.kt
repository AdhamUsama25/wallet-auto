package app.walletauto

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class TokenViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: TokenStore,
    private val api: WalletApi,
    private val state: SendState,
) : ViewModel() {
    var loaded by mutableStateOf(false)
        private set

    /** The saved token as shown, or null if there is none to use. */
    var masked by mutableStateOf<String?>(null)
        private set

    /** In memory only: saved instance state is written to disk as plain text. */
    var typed by mutableStateOf("")
    var replacing by mutableStateOf(false)
        private set
    var checking by mutableStateOf(false)
        private set

    /** A string resource: the result of the last action. */
    var message by mutableStateOf<Int?>(null)
        private set

    init {
        viewModelScope.launch {
            masked = withContext(Dispatchers.IO) {
                val token = store.read()
                if (token == null && store.exists) message = R.string.token_lost
                token?.let(::maskToken)
            }
            loaded = true
        }
    }

    fun replace(start: Boolean) {
        replacing = start
        typed = ""
        message = null
    }

    fun checkAndSave() = run {
        val token = cleanToken(typed)
        val result = api.check(token)
        if (result != TokenCheck.OK) return@run result.message
        if (!withContext(Dispatchers.IO) { store.save(token) }) return@run R.string.token_not_stored
        WalletListsWorker.refreshNow(context)
        resumeSending()
        masked = maskToken(token)
        replacing = false
        typed = ""
        result.message
    }

    fun test() = run {
        val token = withContext(Dispatchers.IO) { store.read() }
        if (token == null) masked = null
        if (token == null) return@run R.string.token_lost
        val result = api.check(token)
        if (result == TokenCheck.OK) resumeSending()
        result.message
    }

    private suspend fun resumeSending() {
        withContext(Dispatchers.IO) { state.resume() }
        SyncWorker.start(context)
        FeeSearchWorker.start(context)
    }

    fun delete() = viewModelScope.launch {
        withContext(Dispatchers.IO) { store.delete() }
        masked = null
        message = null
    }

    /** One at a time. [action] returns the message to show. */
    private fun run(action: suspend () -> Int) {
        if (checking) return
        checking = true
        message = null
        viewModelScope.launch {
            message = action()
            checking = false
        }
    }
}

/** Only the body, so that the setup wizard can put its own title and buttons around it. */
@Composable
fun TokenScreen(modifier: Modifier = Modifier, viewModel: TokenViewModel = hiltViewModel()) {
    if (!viewModel.loaded) return
    val masked = viewModel.masked
    var deleting by remember { mutableStateOf(false) }

    Column(
        modifier.imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.token_why))
        if (masked != null) {
            Text(stringResource(R.string.token_saved), style = MaterialTheme.typography.titleMedium)
            Text(masked, style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr))
        }
        if (masked == null || viewModel.replacing) {
            OutlinedTextField(
                viewModel.typed,
                { viewModel.typed = it },
                Modifier.fillMaxWidth(),
                enabled = !viewModel.checking,
                label = { Text(stringResource(R.string.token_field)) },
                visualTransformation = PasswordVisualTransformation(),
                // Also stops the keyboard from learning the token.
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                singleLine = true,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(viewModel::checkAndSave, enabled = !viewModel.checking && cleanToken(viewModel.typed).isNotEmpty()) {
                    Text(stringResource(R.string.token_check_save))
                }
                if (masked != null) {
                    TextButton({ viewModel.replace(false) }, enabled = !viewModel.checking) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(viewModel::test, enabled = !viewModel.checking) { Text(stringResource(R.string.token_test)) }
                OutlinedButton({ viewModel.replace(true) }, enabled = !viewModel.checking) {
                    Text(stringResource(R.string.token_replace))
                }
                TextButton({ deleting = true }, enabled = !viewModel.checking) {
                    Text(stringResource(R.string.token_delete))
                }
            }
        }
        val message = if (viewModel.checking) R.string.token_checking else viewModel.message
        if (message != null) {
            Text(
                stringResource(message),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = when (message) {
                    R.string.token_checking -> MaterialTheme.colorScheme.onSurface
                    R.string.token_ok -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.error
                },
            )
        }
    }

    if (deleting) {
        AlertDialog(
            { deleting = false },
            {
                TextButton({
                    deleting = false
                    viewModel.delete()
                }) { Text(stringResource(R.string.token_delete)) }
            },
            dismissButton = { TextButton({ deleting = false }) { Text(stringResource(R.string.cancel)) } },
            title = { Text(stringResource(R.string.token_delete_question)) },
            text = { Text(stringResource(R.string.token_delete_warning)) },
        )
    }
}

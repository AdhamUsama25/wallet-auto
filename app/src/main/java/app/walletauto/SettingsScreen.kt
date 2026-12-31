package app.walletauto

import android.app.admin.DevicePolicyManager.ACTION_SET_NEW_PASSWORD
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.CacheKind
import app.walletauto.data.WalletDao
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The routes, in the order shown. */
private val SCREENS = listOf(
    "token" to R.string.token_title,
    "permissions" to R.string.permissions_title,
    "senders" to R.string.senders_title,
    "links" to R.string.links_title,
    "rules" to R.string.rules_title,
    "fees" to R.string.fee_types_title,
    "instaPay" to R.string.instapay_title,
    "importStart" to R.string.import_title,
)

/** What needs the user: a string resource, and the [name] of what it is about if there are several. */
data class Warning(val message: Int, val name: String? = null)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    dao: WalletDao,
    private val tokens: TokenStore,
    sendState: SendState,
) : ViewModel() {
    /** Nothing reports a change of these two, so [check] looks them up. */
    private class Checked(val smsAllowed: Boolean, val tokenProblem: Int?)

    private val checked = MutableStateFlow<Checked?>(null)

    /** By the route of the screen that fixes them. Empty until known. */
    val warnings = combine(
        combine(checked.filterNotNull(), sendState.paused, ::Pair), dao.senders(), dao.feeTypes(), dao.rules(), dao.walletItems(),
    ) { (checked, paused), senders, feeTypes, rules, names ->
        mapOf(
            "token" to when {
                checked.tokenProblem != null -> listOf(Warning(checked.tokenProblem))
                paused != null -> listOf(Warning(R.string.paused_title), Warning(paused.message))
                else -> emptyList()
            },
            "permissions" to if (checked.smsAllowed) emptyList() else listOf(Warning(R.string.permission_sms_refused)),
            "senders" to if (senders.any { it.enabled }) emptyList() else listOf(Warning(R.string.senders_none_enabled)),
            "rules" to rules.filter { it.enabled && gone(names, CacheKind.CATEGORY, setOfNotNull(it.categoryId)).isNotEmpty() }
                .take(1).map { Warning(R.string.rule_category_gone) },
            "fees" to feeTypes.filter { it.enabled }
                .mapNotNull { type -> categoryWarning(type, names)?.let { Warning(it, type.name) } },
        ).filterValues { it.isNotEmpty() }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val notRecorded = dao.countCards(statusesOf(NOT_RECORDED_STATES))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Whenever another screen of the app or of Android may have changed them. */
    fun check() = viewModelScope.launch {
        checked.value = withContext(Dispatchers.IO) { Checked(hasSmsPermission(context), tokens.problem()) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    open: (route: String) -> Unit,
    lockOn: Boolean,
    /** Whether the phone has a screen lock, read again on every return. */
    lockPossible: () -> Boolean,
    onLock: (Boolean) -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val warnings by viewModel.warnings.collectAsStateWithLifecycle()
    val notRecorded by viewModel.notRecorded.collectAsStateWithLifecycle()
    Scaffold(
        topBar = { TopAppBar({ Text(stringResource(R.string.settings_title)) }) },
        bottomBar = { MainBar("settings", notRecorded, warnings.isNotEmpty(), open) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            for ((route, title) in SCREENS) {
                val problems = warnings[route]
                ListItem(
                    headlineContent = { Text(stringResource(title)) },
                    Modifier.clickable(role = Role.Button) { open(route) },
                    supportingContent = problems?.let {
                        {
                            Column {
                                for ((message, name) in it) {
                                    val text = stringResource(message)
                                    Text(
                                        if (name == null) text else stringResource(R.string.card_detail, isolate(name), text),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    },
                )
            }
            HorizontalDivider()
            LockRow(lockOn, lockPossible, onLock)
        }
    }
}

@Composable
private fun LockRow(on: Boolean, isPossible: () -> Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    var possible by remember { mutableStateOf(isPossible()) }
    LifecycleResumeEffect(Unit) {
        possible = isPossible()
        onPauseOrDispose {}
    }
    val enabled = possible || on
    ListItem(
        headlineContent = { Text(stringResource(R.string.lock_title)) },
        Modifier.toggleable(on, enabled, Role.Switch, onValueChange = onChange),
        supportingContent = {
            Text(
                stringResource(if (possible) R.string.lock_why else if (on) R.string.lock_not_working else R.string.lock_unavailable),
                color = if (on && !possible) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = { Switch(on, null, enabled = enabled) },
    )
    if (!possible) {
        TextButton({ context.startActivity(Intent(ACTION_SET_NEW_PASSWORD)) }, Modifier.padding(horizontal = 4.dp)) {
            Text(stringResource(R.string.lock_set_up))
        }
    }
}

@HiltViewModel
class InstaPayMarkersViewModel @Inject constructor(private val settings: Settings) : ViewModel() {
    var markers by mutableStateOf(settings.instaPayMarkers)
        private set

    /** Returns what is wrong with [typed], or null once it is added. */
    fun add(typed: String): Int? {
        val new = normalize(typed)
        return when {
            new.isEmpty() -> R.string.instapay_blank
            markers.any { normalize(it).equals(new, ignoreCase = true) } -> R.string.instapay_duplicate
            else -> null.also { save(markers + typed.trim()) }
        }
    }

    fun remove(marker: String) = save(markers - marker)

    fun restore() = save(DEFAULT_INSTAPAY_MARKERS)

    private fun save(new: Set<String>) {
        settings.instaPayMarkers = new
        markers = new
    }
}

/** Only the body. */
@Composable
fun InstaPayMarkersScreen(modifier: Modifier = Modifier, viewModel: InstaPayMarkersViewModel = hiltViewModel()) {
    var typed by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<Int?>(null) }
    fun add() {
        problem = viewModel.add(typed)
        if (problem == null) typed = ""
    }
    Column(modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.instapay_why))
            OutlinedTextField(
                typed,
                {
                    typed = it
                    problem = null
                },
                Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
                label = { Text(stringResource(R.string.instapay_field)) },
                supportingText = problem?.let { { ProblemText(it) } },
                isError = problem != null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions { add() },
                singleLine = true,
            )
            Button(::add) { Text(stringResource(R.string.instapay_add)) }
        }
        if (viewModel.markers.isEmpty()) Text(stringResource(R.string.instapay_none), Modifier.padding(16.dp))
        for (marker in viewModel.markers.sorted()) {
            ListItem(
                headlineContent = { Text(isolate(marker)) },
                trailingContent = {
                    val description = stringResource(R.string.edit_remove, marker)
                    TextButton({ viewModel.remove(marker) }, Modifier.semantics { contentDescription = description }) {
                        Text(stringResource(R.string.sender_remove))
                    }
                },
            )
        }
        OutlinedButton(viewModel::restore, Modifier.padding(16.dp), enabled = viewModel.markers != DEFAULT_INSTAPAY_MARKERS) {
            Text(stringResource(R.string.instapay_restore))
        }
    }
}

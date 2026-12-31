package app.walletauto

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.CacheKind
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** In the order of the wizard. Saved by name. */
enum class SetupStep(val title: Int) {
    TOKEN(R.string.token_title),
    PERMISSIONS(R.string.permissions_title),
    SENDERS(R.string.senders_title),
    LINKS(R.string.links_title),
    FEE_CATEGORY(R.string.setup_fee_title),
    IMPORT_START(R.string.import_title),
}

/**
 * Whether messages may become cards. The first call decides for good whether the wizard is needed: an installation from
 * before it, which has scanned the inbox or has a sender, is in use and goes on as it was.
 */
suspend fun isSetUp(settings: Settings, dao: WalletDao): Boolean = settings.setupDone
    ?: (settings.lastScan > 0 || dao.senders().first().isNotEmpty())
        .also { inUse -> if (inUse) settings.finishSetup() else settings.startSetup() }

@HiltViewModel
class SetupViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: Settings,
    private val dao: WalletDao,
    private val enricher: CardEnricher,
    sendState: SendState,
) : ViewModel() {
    /** Null until known. */
    var done by mutableStateOf(settings.setupDone)
        private set
    var step by mutableStateOf(settings.setupStep)
        private set

    val paused = sendState.paused

    // Null until loaded.
    val senders = dao.senders().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val links = dao.links().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val names = dao.walletItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val feeTypes = dao.feeTypes().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        if (done == null) viewModelScope.launch { done = isSetUp(settings, dao) }
    }

    fun go(to: SetupStep) {
        step = to
        settings.setupStep = to
    }

    fun chooseFeeCategory(id: String) =
        viewModelScope.launch { enricher.changeAndRecalculate { setFeeCategory(id) } }

    fun finish() {
        settings.finishSetup()
        CatchUpWorker.start(context)
        done = true
    }
}

/** Puts a title, the reason for waiting and the buttons around the screens that the settings open too. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetupScreen(
    setup: SetupViewModel,
    token: TokenViewModel = hiltViewModel(),
    chosen: SendersViewModel = hiltViewModel(),
    accountLinks: AccountLinksViewModel = hiltViewModel(),
    importStart: ImportStartViewModel = hiltViewModel(),
    pickers: PickerViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    var smsAllowed by remember { mutableStateOf(hasSmsPermission(context)) }
    LifecycleResumeEffect(Unit) {
        smsAllowed = hasSmsPermission(context)
        onPauseOrDispose {}
    }
    val paused by setup.paused.collectAsStateWithLifecycle()
    val senders = setup.senders.collectAsStateWithLifecycle().value ?: return
    val links = setup.links.collectAsStateWithLifecycle().value ?: return
    val names = setup.names.collectAsStateWithLifecycle().value ?: return
    val feeTypes = setup.feeTypes.collectAsStateWithLifecycle().value ?: return
    if (!token.loaded) return

    /** The first step that still lacks something the app cannot do without. */
    val missing = when {
        token.masked == null || paused != null -> SetupStep.TOKEN
        !smsAllowed -> SetupStep.PERMISSIONS
        senders.none { it.enabled } -> SetupStep.SENDERS
        else -> null
    }
    // What an earlier step did can be undone, such as a permission in Android settings.
    val step = if (missing != null && missing < setup.step) missing else setup.step
    LaunchedEffect(step) { if (step != setup.step) setup.go(step) }
    val previous = SetupStep.entries.getOrNull(step.ordinal - 1)
    val next = SetupStep.entries.getOrNull(step.ordinal + 1)
    BackHandler(previous != null) { previous?.let(setup::go) }

    val categoryWarning = feeTypes.firstNotNullOfOrNull { categoryWarning(it, names) }
    val skipping = when (step) {
        SetupStep.LINKS -> links.isEmpty() && senders.all { it.defaultAccountId == null }
        SetupStep.FEE_CATEGORY -> names.isEmpty() || categoryWarning != null
        else -> false
    }
    val hint = when {
        missing == step -> when (step) {
            SetupStep.TOKEN -> if (token.masked == null) R.string.setup_need_token else R.string.setup_token_refused
            SetupStep.PERMISSIONS -> R.string.setup_need_permission
            else -> R.string.setup_need_sender
        }
        skipping -> R.string.setup_optional
        else -> null
    }

    Scaffold(
        topBar = { TopAppBar({ Text(stringResource(step.title)) }) },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(
                    Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    if (hint != null) Text(stringResource(hint), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    FlowRow(Modifier.align(Alignment.End), Arrangement.spacedBy(8.dp)) {
                        if (previous != null) TextButton({ setup.go(previous) }) { Text(stringResource(R.string.back)) }
                        Button({ if (next == null) setup.finish() else setup.go(next) }, enabled = missing != step) {
                            Text(
                                stringResource(
                                    when {
                                        next == null -> R.string.setup_finish
                                        skipping -> R.string.setup_skip
                                        else -> R.string.setup_next
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            Text(
                stringResource(R.string.setup_step, "${step.ordinal + 1}", "${SetupStep.entries.size}"),
                Modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
            )
            Box(Modifier.weight(1f)) {
                when (step) {
                    SetupStep.TOKEN -> TokenScreen(viewModel = token)
                    SetupStep.PERMISSIONS -> PermissionsScreen()
                    SetupStep.SENDERS -> SendersScreen(viewModel = chosen)
                    SetupStep.LINKS ->
                        if (names.isEmpty()) LoadLists(pickers)
                        else AccountLinksScreen(viewModel = accountLinks, pickers = pickers)
                    SetupStep.FEE_CATEGORY ->
                        if (names.isEmpty()) LoadLists(pickers)
                        else FeeCategory(
                            feeTypes.mapNotNullTo(mutableSetOf()) { it.categoryId }, names, categoryWarning,
                            setup::chooseFeeCategory, pickers,
                        )
                    SetupStep.IMPORT_START -> ImportStartScreen(viewModel = importStart)
                }
            }
        }
    }
}

/** Leaves the composition once the lists are in the database, whoever loaded them. */
@Composable
private fun LoadLists(pickers: PickerViewModel) {
    LaunchedEffect(Unit) { pickers.refresh() }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(16.dp)) {
        val problem = pickers.problem
        if (problem == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator()
                Text(stringResource(R.string.setup_loading), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        } else {
            Text(
                stringResource(problem),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
            Button(pickers::refresh) { Text(stringResource(R.string.setup_try_again)) }
        }
    }
}

/** One category for every fee type. The fee types screen can give each its own. */
@Composable
private fun FeeCategory(
    ids: Set<String>, names: List<WalletCacheItem>, warning: Int?, onPick: (String) -> Unit, pickers: PickerViewModel,
) {
    var picking by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Text(stringResource(R.string.setup_fee_why), Modifier.padding(16.dp))
        PickRow(R.string.card_category, CacheKind.CATEGORY, ids, names, { picking = true }, null, warning)
    }
    if (picking) {
        SinglePicker(CacheKind.CATEGORY, ids.singleOrNull(), {
            onPick(it)
            picking = false
        }, { picking = false }, pickers)
    }
}

/** With today, this stays inside the 30 days that [InboxScan.importFrom] allows. */
private const val DAYS_BACK = 29L

@HiltViewModel
class ImportStartViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: Settings,
    private val inbox: InboxScan,
) : ViewModel() {
    var start by mutableStateOf(settings.importStart)
        private set

    /** Shows what was saved, which [InboxScan.importFrom] may have limited. */
    fun change(time: Long) = viewModelScope.launch {
        inbox.importFrom(time)
        start = settings.importStart
        CatchUpWorker.start(context) // finds nothing before the setup is finished
    }
}

/** Only the body, for the wizard and the settings. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportStartScreen(modifier: Modifier = Modifier, viewModel: ImportStartViewModel = hiltViewModel()) {
    var picking by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.import_since))
        Text(
            displayTime(viewModel.start),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.titleMedium,
        )
        Text(stringResource(R.string.import_why, "$DAYS_BACK"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ picking = true }) { Text(stringResource(R.string.import_choose)) }
            OutlinedButton({ viewModel.change(System.currentTimeMillis()) }) { Text(stringResource(R.string.import_now)) }
        }
    }
    if (picking) {
        val today = LocalDate.now()
        // Without a selected day, because Done would turn the exact time into the start of that day.
        val state = rememberDatePickerState(
            yearRange = today.minusDays(DAYS_BACK).year..today.year,
            selectableDates = remember(today) {
                object : SelectableDates {
                    override fun isSelectableDate(utcTimeMillis: Long) =
                        fromPicker(utcTimeMillis) in today.minusDays(DAYS_BACK)..today
                }
            },
        )
        val day = state.selectedDateMillis?.let(::fromPicker)
        DatePickerDialog({ picking = false }, {
            TextButton({
                viewModel.change(day!!.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
                picking = false
            }, enabled = day != null) { Text(stringResource(R.string.picker_done)) }
        }, dismissButton = { TextButton({ picking = false }) { Text(stringResource(R.string.cancel)) } }) {
            DatePicker(state, Modifier.verticalScroll(rememberScrollState()))
        }
    }
}

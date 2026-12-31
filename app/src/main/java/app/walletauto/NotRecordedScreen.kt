package app.walletauto

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.CardStatus
import app.walletauto.data.OutboxKind
import app.walletauto.data.OutboxStatus
import app.walletauto.data.PendingCard
import app.walletauto.data.WalletDao
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val FILTER = "filter"

/** The last "Resend all": the cards it took, chosen once at its start, and how many it left out. */
data class ResendRun(val cards: Set<Long>, val skipped: Int)

/**
 * What became of a [ResendRun] so far. Read from the cards themselves, so it stays true if the connection drops, the
 * screen is left or the app is closed: only a card that Wallet has confirmed is gone.
 */
data class ResendSummary(val recorded: Int, val remaining: Int, val waiting: Boolean, val skipped: Int)

/** Why nothing is sent now: a string resource, and for how many minutes if that is known. */
data class Blocked(val message: Int, val minutes: Long = 0)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class NotRecordedViewModel @Inject constructor(
    private val savedState: SavedStateHandle,
    private val dao: WalletDao,
    private val settings: Settings,
    private val acceptance: Acceptance,
    private val sendState: SendState,
    private val tokens: TokenStore,
) : ViewModel() {
    val paused = sendState.paused

    val filter = savedState.getStateFlow(FILTER, CardFilter())

    /** Newest first. Null until loaded. */
    val cards = filter.flatMapLatest { dao.cards(it, NOT_RECORDED_STATES) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Whatever the filters are. */
    private val all = dao.cards(CardFilter(), NOT_RECORDED_STATES)

    val count = dao.countCards(statusesOf(NOT_RECORDED_STATES))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val accounts = dao.accountsOfCards(statusesOf(NOT_RECORDED_STATES))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val names = dao.walletItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val feeTypes = dao.feeTypes().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val run = MutableStateFlow(settings.resendRun)

    /** Null if there was no "Resend all", or its summary was closed. */
    val summary = combine(run, all) { run, all ->
        run?.let {
            val left = all.cards.filter { it.card.id in run.cards }
            ResendSummary(run.cards.size - left.size, left.size, left.any { !it.canRetry }, run.skipped)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Looked up every second, because a wait ends by itself and nothing reports it. */
    val blocked = flow {
        while (true) {
            emit(blockedNow())
            delay(1.seconds)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private fun blockedNow(): Blocked? {
        val wait = sendState.waitLeft()
        val tokenProblem = tokens.problem()
        return when {
            sendState.paused.value != null -> Blocked(R.string.blocked_paused)
            tokenProblem != null -> Blocked(tokenProblem)
            wait.isPositive() -> Blocked(R.string.blocked_wait, wait.inWholeMinutes + 1)
            else -> null
        }
    }

    fun show(filter: CardFilter) {
        savedState[FILTER] = filter
    }

    fun retry(cardId: Long, confirmed: Boolean = false) = viewModelScope.launch { acceptance.retry(cardId, confirmed) }

    /** Leaving the screen does not stop it halfway. */
    fun resendAll() = viewModelScope.launch {
        withContext(NonCancellable) {
            val (ready, skipped) = dao.cards(filter.value, NOT_RECORDED_STATES).first().cards.partition { it.canResend }
            val ids = ready.mapTo(mutableSetOf()) { it.card.id }
            save(ResendRun(ids, skipped.size)) // first, so that it is known even if the app is closed now
            acceptance.resend(ids)
        }
    }

    fun delete(cardId: Long) = viewModelScope.launch {
        withContext(NonCancellable) {
            // Before it is gone, or the summary would count it as recorded.
            val before = run.value?.takeIf { cardId in it.cards }
            if (before != null) save(before.copy(cards = before.cards - cardId))
            if (!acceptance.delete(cardId) && before != null) save(before)
        }
    }

    fun closeSummary() = save(null)

    private fun save(new: ResendRun?) {
        settings.resendRun = new
        run.value = new
    }

    var oldestFirst by mutableStateOf(settings.notRecordedOldestFirst)
        private set

    fun reverseOrder() {
        oldestFirst = !oldestFirst
        settings.notRecordedOldestFirst = oldestFirst
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotRecordedScreen(
    open: (route: String) -> Unit,
    /** Whether the settings have a warning. */
    warn: Boolean = false,
    viewModel: NotRecordedViewModel = hiltViewModel(),
) {
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val filtered by viewModel.cards.collectAsStateWithLifecycle()
    val count by viewModel.count.collectAsStateWithLifecycle()
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val names by viewModel.names.collectAsStateWithLifecycle()
    val feeTypes by viewModel.feeTypes.collectAsStateWithLifecycle()
    val paused by viewModel.paused.collectAsStateWithLifecycle()
    val blocked by viewModel.blocked.collectAsStateWithLifecycle()
    val summary by viewModel.summary.collectAsStateWithLifecycle()
    val cards = if (viewModel.oldestFirst) filtered?.cards?.asReversed() else filtered?.cards
    val list = rememberLazyListState()
    var openCard by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleting by rememberSaveable { mutableStateOf<Long?>(null) }
    var confirming by rememberSaveable { mutableStateOf<Long?>(null) }
    var resending by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.not_recorded_title)) },
                actions = {
                    OrderButton(viewModel.oldestFirst) {
                        viewModel.reverseOrder()
                        list.requestScrollToItem(0)
                    }
                },
            )
        },
        bottomBar = { MainBar("notRecorded", count, warn, open) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            AboveCards {
                paused?.let { PausedBanner(it) { open("token") } }
                if (filter.on || filtered?.let { it.filter.on || it.cards.isNotEmpty() } == true) {
                    FilterBar(filter, NOT_RECORDED_STATES, accounts, names, cards.orEmpty().size, {
                        viewModel.show(it)
                        list.requestScrollToItem(0)
                    }, Modifier.padding(horizontal = 16.dp))
                }
            }
            if (cards == null) return@Column
            LazyColumn(
                Modifier.fillMaxSize(),
                list,
                PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // One item, because the list would keep its place and hide a new one above it.
                item("top") {
                    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
                        // The banner and the summary say it already.
                        if (paused == null && summary == null && cards.isNotEmpty()) blocked?.let { BlockedText(it) }
                        summary?.let { Summary(it, blocked, viewModel::closeSummary) }
                        if (cards.isNotEmpty()) Button({ resending = true }) { Text(stringResource(R.string.resend_all)) }
                        else NoCards(
                            filtered?.filter?.on == true, R.string.not_recorded_empty, R.string.not_recorded_empty_hint,
                        )
                    }
                }
                items(cards, key = { it.card.id }) { item ->
                    val id = item.card.id
                    CardItem(item, names, feeTypes, notice = { NotRecordedReason(item) }) {
                        FlowRow(Modifier.align(Alignment.End)) {
                            CardButton(item.card, R.string.review_open_message) { openCard = id }
                            if (item.canEdit) CardButton(item.card, R.string.review_edit) { open("edit/$id") }
                        }
                        FlowRow(Modifier.align(Alignment.End), Arrangement.spacedBy(8.dp)) {
                            if (item.canDelete) DeleteButton(R.string.token_delete, item.card) { deleting = id }
                            if (item.canRetry) {
                                Button({
                                    if (errorOf(item.items) == SendError.SIMILAR_RECORD) confirming = id
                                    else viewModel.retry(id)
                                }, Modifier.onCard(R.string.retry, item.card)) { Text(stringResource(R.string.retry)) }
                            }
                        }
                    }
                }
            }
        }
    }

    cards?.find { it.card.id == openCard }?.let { MessageDialog(it.body) { openCard = null } }
    cards?.find { it.card.id == deleting && it.canDelete }?.let { item ->
        val text = when {
            item.items.any { it.status == OutboxStatus.SENT } -> R.string.delete_text_partial
            item.canRetry && errorOf(item.items) != SendError.REFUSED -> R.string.delete_text_unclear
            else -> R.string.delete_text
        }
        DeleteDialog(item.card, R.string.delete_title, text, R.string.token_delete, {
            viewModel.delete(item.card.id)
            deleting = null
        }) { deleting = null }
    }
    cards?.find { it.card.id == confirming && it.canRetry }?.let {
        SimilarDialog({
            viewModel.retry(it.card.id, confirmed = true)
            confirming = null
        }) { confirming = null }
    }
    if (resending && cards != null) {
        ResendDialog(cards, blocked, {
            viewModel.resendAll()
            list.requestScrollToItem(0)
            resending = false
        }) { resending = false }
    }
}

/** The three main screens, with how many accepted cards are not in Wallet and whether the settings [warn]. */
@Composable
internal fun MainBar(current: String, notRecorded: Int, warn: Boolean, open: (route: String) -> Unit) = NavigationBar {
    @Composable
    fun Item(route: String, icon: Int, title: Int, badge: (@Composable () -> Unit)?, description: String) =
        NavigationBarItem(
            route == current,
            { if (route != current) open(route) },
            { BadgedBox({ badge?.invoke() }) { Icon(painterResource(icon), null) } },
            label = {
                // Here, because a screen reader is not told about the icon of an item with a label.
                Text(
                    stringResource(title),
                    if (badge != null) Modifier.semantics { contentDescription = description } else Modifier,
                    textAlign = TextAlign.Center, // two lines in a large font
                )
            },
        )
    Item("review", R.drawable.ic_card, R.string.review_title, null, "")
    Item(
        "notRecorded", R.drawable.ic_not_recorded, R.string.not_recorded_title,
        if (notRecorded > 0) ({ Badge { Text(notRecorded.toString()) } }) else null,
        stringResource(R.string.not_recorded_count, notRecorded.toString()),
    )
    Item(
        "settings", R.drawable.ic_settings, R.string.settings_title,
        if (warn) ({ Badge() }) else null, stringResource(R.string.settings_warning),
    )
}

/** CARD-9: the state of an accepted card, and why it is not in Wallet yet. */
@Composable
internal fun NotRecordedReason(item: PendingCard) {
    val status = item.card.status
    val colors = MaterialTheme.colorScheme
    Text(
        stringResource(NOT_RECORDED_STATES.first { status in it.statuses }.label),
        color = if (item.canRetry) colors.error else colors.primary,
        style = MaterialTheme.typography.labelLarge,
    )
    val inWallet = item.items.filter { it.status == OutboxStatus.SENT }.map { it.kind }
    if (OutboxKind.MAIN in inWallet) Text(stringResource(R.string.part_main_sent))
    if (OutboxKind.FEE in inWallet) Text(stringResource(R.string.part_fee_sent))
    val error = errorOf(item.items)
    when (status) {
        CardStatus.QUEUED -> Text(stringResource(R.string.waiting_queued))
        CardStatus.SENDING -> Text(stringResource(R.string.waiting_sending))
        CardStatus.VERIFYING -> Text(stringResource(R.string.waiting_verifying))
        else -> {
            error?.let { Text(stringResource(it.message)) }
            if (error == SendError.UNCLEAR) Text(stringResource(R.string.retry_before_edit))
        }
    }
    for (part in item.items.sortedBy { it.kind }) {
        val words = part.lastError?.let { sendError(it).second } ?: continue
        Detail(if (part.kind == OutboxKind.FEE) R.string.wallet_says_fee else R.string.wallet_says, words)
    }
}

/** Sending does not search first, so only the user can say that the record in Wallet is another one. */
@Composable
internal fun SimilarDialog(onSend: () -> Unit, onClose: () -> Unit) = AlertDialog(
    onClose,
    { TextButton(onSend) { Text(stringResource(R.string.similar_send)) } },
    dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
    title = { Text(stringResource(R.string.similar_title)) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Text(stringResource(SendError.SIMILAR_RECORD.message))
            Text(stringResource(R.string.similar_text))
        }
    },
)

@Composable
private fun ResendDialog(cards: List<PendingCard>, blocked: Blocked?, onSend: () -> Unit, onClose: () -> Unit) {
    val ready = cards.count { it.canResend }
    val skipped = cards.size - ready
    AlertDialog(
        onClose,
        {
            if (ready > 0 && blocked == null) TextButton(onSend) { Text(stringResource(R.string.similar_send)) }
            else TextButton(onClose) { Text(stringResource(R.string.close)) }
        },
        dismissButton = {
            if (ready > 0 && blocked == null) TextButton(onClose) { Text(stringResource(R.string.cancel)) }
        },
        title = { Text(stringResource(R.string.resend_all)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                blocked?.let { BlockedText(it) }
                Text(stringResource(R.string.resend_count, ready.toString()))
                if (skipped > 0) Text(stringResource(R.string.resend_skipped, skipped.toString()))
            }
        },
    )
}

@Composable
private fun Summary(summary: ResendSummary, blocked: Blocked?, onClose: () -> Unit) = Card(
    Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    colors = CardDefaults.cardColors(MaterialTheme.colorScheme.secondaryContainer),
) {
    Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp), Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(if (summary.waiting) R.string.resend_running else R.string.resend_finished),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(stringResource(R.string.resend_recorded, summary.recorded.toString()))
        Text(stringResource(R.string.resend_remaining, summary.remaining.toString()))
        if (summary.skipped > 0) Text(stringResource(R.string.resend_skipped, summary.skipped.toString()))
        if (summary.waiting) if (blocked == null) Text(stringResource(R.string.resend_waiting)) else BlockedText(blocked)
        TextButton(onClose, Modifier.align(Alignment.End)) { Text(stringResource(R.string.close)) }
    }
}

@Composable
private fun BlockedText(blocked: Blocked) =
    Text(stringResource(blocked.message, blocked.minutes.toString()), color = MaterialTheme.colorScheme.error)

package app.walletauto

import android.content.ClipData
import android.content.Context
import android.icu.text.DateFormat
import android.icu.text.ListFormatter
import android.text.format.DateFormat.is24HourFormat
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.CacheKind
import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.CardStatus
import app.walletauto.data.FeeType
import app.walletauto.data.PendingCard
import app.walletauto.data.ReviewCard
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val FILTER = "filter"

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ReviewViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val savedState: SavedStateHandle,
    private val dao: WalletDao,
    private val settings: Settings,
    private val enricher: CardEnricher,
    private val acceptance: Acceptance,
    sendState: SendState,
) : ViewModel() {
    val paused = sendState.paused

    val filter = savedState.getStateFlow(FILTER, CardFilter())

    /** Newest first. Null until loaded. */
    val cards = filter.flatMapLatest { dao.cards(it, REVIEW_STATES) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val accounts = dao.accountsOfCards(statusesOf(REVIEW_STATES))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val names = dao.walletItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val feeTypes = dao.feeTypes().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val notRecorded = dao.countCards(statusesOf(NOT_RECORDED_STATES))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    private val feeChecks = dao.feeChecks().shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)

    /** FEE-7: the cards about a fee that is recorded already. */
    val recordedFees = feeChecks.map { it.recorded }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    init {
        // Also while another screen is open above this one, where an edit or a link gives a card another account.
        viewModelScope.launch {
            var before = emptySet<String>()
            feeChecks.map { it.toSearch }.distinctUntilChanged().collect {
                if ((it - before).isNotEmpty()) FeeSearchWorker.start(context) // not when one is done, or it would stop the rest
                before = it
            }
        }
    }

    /** The message does not say in a known way whether the money went out or came in, so the user chooses the type. */
    fun mentionsInstaPay(message: String) = isInstaPay(message, settings.instaPayMarkers)

    fun show(filter: CardFilter) {
        savedState[FILTER] = filter
    }

    /** Clears the filters for a card that they hide. One that is not in the list at all leaves them on. */
    fun reveal(cardId: Long) = viewModelScope.launch {
        if (dao.card(cardId)?.status == CardStatus.PENDING) show(CardFilter())
    }

    fun saveFee(cardId: Long, fee: FeeDraft) = viewModelScope.launch { enricher.edit(cardId, fee) { it } }

    fun accept(cardId: Long) = viewModelScope.launch { acceptance.accept(cardId) }

    fun reject(cardId: Long) = viewModelScope.launch { acceptance.reject(cardId) }

    var oldestFirst by mutableStateOf(settings.oldestFirst)
        private set

    fun reverseOrder() {
        oldestFirst = !oldestFirst
        settings.oldestFirst = oldestFirst
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReviewScreen(
    open: (route: String) -> Unit,
    /** Scrolled to and outlined once it is in the list, then reported with [onCardShown]. */
    cardToShow: Long? = null,
    onCardShown: () -> Unit = {},
    /** Whether the settings have a warning. */
    warn: Boolean = false,
    viewModel: ReviewViewModel = hiltViewModel(),
) {
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val filtered by viewModel.cards.collectAsStateWithLifecycle()
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val names by viewModel.names.collectAsStateWithLifecycle()
    val feeTypes by viewModel.feeTypes.collectAsStateWithLifecycle()
    val paused by viewModel.paused.collectAsStateWithLifecycle()
    val notRecorded by viewModel.notRecorded.collectAsStateWithLifecycle()
    val recordedFees by viewModel.recordedFees.collectAsStateWithLifecycle()
    val cards = if (viewModel.oldestFirst) filtered?.cards?.asReversed() else filtered?.cards
    ReportDrawnWhen { filtered != null } // logs the opening time of NFR-6
    val list = rememberLazyListState()
    var openCard by rememberSaveable { mutableStateOf<Long?>(null) }
    var openFee by rememberSaveable { mutableStateOf<Long?>(null) }
    var rejecting by rememberSaveable { mutableStateOf<Long?>(null) }
    var outlined by rememberSaveable { mutableStateOf<Long?>(null) }
    SideEffect {
        val index = if (cardToShow == null) -1 else cards.orEmpty().indexOfFirst { it.card.id == cardToShow }
        if (index >= 0) {
            list.requestScrollToItem(index)
            outlined = cardToShow
            openCard = null
            openFee = null
            rejecting = null
            onCardShown()
        } else if (list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0) {
            // Item keys hold the visible cards still when the list changes, so a new first card would stay hidden above them.
            list.requestScrollToItem(0)
        }
    }

    LaunchedEffect(cardToShow, filtered) {
        val hidden = filtered?.let { now -> now.filter.on && now.cards.none { it.card.id == cardToShow } } == true
        if (cardToShow != null && hidden) viewModel.reveal(cardToShow)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.review_title)) },
                actions = {
                    OrderButton(viewModel.oldestFirst) {
                        viewModel.reverseOrder()
                        list.requestScrollToItem(0)
                    }
                },
            )
        },
        bottomBar = { MainBar("review", notRecorded, warn, open) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            AboveCards {
                paused?.let { PausedBanner(it) { open("token") } }
                // A filter that is not on anymore may still have given the empty list, which is about to change.
                if (filter.on || filtered?.let { it.filter.on || it.cards.isNotEmpty() } == true) {
                    FilterBar(filter, REVIEW_STATES, accounts, names, cards.orEmpty().size, {
                        viewModel.show(it)
                        list.requestScrollToItem(0)
                    }, Modifier.padding(horizontal = 16.dp))
                }
            }
            when {
                cards == null -> {}
                cards.isEmpty() ->
                    NoCards(filtered?.filter?.on == true, R.string.review_empty, R.string.review_empty_hint)
                else -> LazyColumn(
                    Modifier.fillMaxSize(),
                    list,
                    PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(cards, key = { it.card.id }) { item ->
                        val id = item.card.id
                        CardItem(item, names, feeTypes, id == outlined, {
                            if (id in recordedFees) AlreadyRecorded()
                            if (item.card.type == TransactionType.NOT_UNDERSTOOD && remember(item.body) { viewModel.mentionsInstaPay(item.body) }) {
                                Text(stringResource(R.string.instapay_mentioned), style = MaterialTheme.typography.bodyMedium)
                            }
                        }) { missing ->
                            FlowRow(Modifier.align(Alignment.End)) {
                                CardButton(item.card, R.string.review_open_message) { openCard = id }
                                CardButton(item.card, if (item.fee?.enabled == true) R.string.fee_edit else R.string.fee_add) {
                                    openFee = id
                                }
                                CardButton(item.card, R.string.review_edit) { open("edit/$id") }
                            }
                            FlowRow(Modifier.align(Alignment.End), Arrangement.spacedBy(8.dp)) {
                                DeleteButton(R.string.card_reject, item.card) { rejecting = id }
                                // The account's currency is not known until the names are loaded.
                                Button(
                                    { viewModel.accept(id) },
                                    Modifier.onCard(R.string.card_accept, item.card),
                                    enabled = names != null && missing.isEmpty(),
                                ) {
                                    Text(stringResource(R.string.card_accept))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    cards?.find { it.card.id == openCard }?.let { MessageDialog(it.body) { openCard = null } }
    feeTypes?.let { types ->
        cards?.find { it.card.id == openFee }?.let { item ->
            FeeDialog(item, currencyOf(names, item.card.accountId) ?: item.card.currency, types, {
                viewModel.saveFee(item.card.id, it)
                openFee = null
            }) { openFee = null }
        }
    }
    cards?.find { it.card.id == rejecting }?.let { (card) ->
        DeleteDialog(card, R.string.reject_title, R.string.reject_text, R.string.card_reject, {
            viewModel.reject(card.id)
            rejecting = null
        }) { rejecting = null }
    }
}

@Composable
internal fun OrderButton(oldestFirst: Boolean, onReverse: () -> Unit) {
    val reverse = stringResource(R.string.review_reverse)
    TextButton(onReverse, Modifier.semantics { onClick(reverse, null) }) {
        Icon(painterResource(R.drawable.ic_reverse), null)
        Text(stringResource(if (oldestFirst) R.string.review_oldest_first else R.string.review_newest_first))
    }
}

/** [title] and [hint] are for when no filter is on. */
@Composable
internal fun NoCards(filtered: Boolean, title: Int, hint: Int) = Column(
    Modifier.fillMaxSize().padding(32.dp),
    Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    Alignment.CenterHorizontally,
) {
    Text(
        stringResource(if (filtered) R.string.filter_empty else title),
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center,
    )
    Text(stringResource(if (filtered) R.string.filter_empty_hint else hint), textAlign = TextAlign.Center)
}

/** The banner and the filters. In a large font they get half of the height and scroll, or no room is left for the cards. */
@Composable
internal fun AboveCards(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints.copy(maxHeight = constraints.maxHeight / 2))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }.verticalScroll(rememberScrollState()),
    content = content,
)

/** Shown until sending goes on, like the notification of [SendState]. */
@Composable
internal fun PausedBanner(reason: PauseReason, onOpenToken: () -> Unit) = Card(
    Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
    colors = CardDefaults.cardColors(MaterialTheme.colorScheme.errorContainer),
) {
    Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp), Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.paused_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(reason.message), style = MaterialTheme.typography.bodyMedium)
        TextButton(onOpenToken, Modifier.align(Alignment.End)) { Text(stringResource(R.string.paused_open_token)) }
    }
}

/** [notice] comes first. [buttons] get what [missing] found. */
@Composable
internal fun CardItem(
    item: PendingCard,
    names: List<WalletCacheItem>?,
    feeTypes: List<FeeType>?,
    outlined: Boolean = false,
    notice: @Composable () -> Unit = {},
    buttons: @Composable ColumnScope.(missing: Set<CardField>) -> Unit,
) {
    val card = item.card
    val notUnderstood = card.type == TransactionType.NOT_UNDERSTOOD
    val colors = MaterialTheme.colorScheme
    Card(
        Modifier.fillMaxWidth().semantics { if (outlined) selected = true },
        colors = if (notUnderstood) CardDefaults.cardColors(colors.errorContainer) else CardDefaults.cardColors(),
        border = if (outlined) BorderStroke(2.dp, colors.primary) else null,
    ) {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 4.dp), Arrangement.spacedBy(4.dp)) {
            notice()
            val type = stringResource(typeName(card.type))
            // In a large font the amount gets its own line, or it would leave the name a few letters per line.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    card.merchant?.let(::isolate) ?: type,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                card.amountMinor?.let {
                    Text(
                        displayAmount(it, card.currency),
                        color = if (it > 0) colors.primary else colors.onSurface,
                        // Otherwise Arabic moves the sign to the other end.
                        style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                    )
                }
            }
            val accountCurrency = currencyOf(names, card.accountId)
            val fee = item.fee?.takeIf { it.enabled }
            if (fee != null) FeeLine(fee, feeTypes?.find { it.id == fee.feeTypeId }?.name, accountCurrency ?: card.currency)
            if (card.merchant != null) Text(type, style = MaterialTheme.typography.bodyMedium)
            if (notUnderstood) MessageText(item.body, maxLines = 4)
            val missing = missing(card, item.fee, accountCurrency)
            Missing(missing - CardField.FEE, card.currency, accountCurrency) // FeeLine says it for the fee
            Detail(R.string.card_account, namesOf(names, CacheKind.ACCOUNT, setOfNotNull(card.accountId)))
            Detail(R.string.card_category, namesOf(names, CacheKind.CATEGORY, setOfNotNull(card.categoryId)))
            if (names != null && !hasCategory(card, names)) NoCategory()
            Detail(R.string.card_labels, namesOf(names, CacheKind.LABEL, card.labelIds))
            Detail(R.string.card_note, card.note.orEmpty())

            val time = displayTime(card.occurredAt)
            val bodyTime = card.bodyTime
            if (card.occurredAt != item.messageTime) {
                Text(time)
                TimeChanged(item.messageTime)
            } else if (bodyTime != null && timeDiffers(card.type, bodyTime, card.occurredAt)) {
                Text(stringResource(R.string.review_message_time, time))
                Text(stringResource(R.string.review_body_time, displayTime(bodyTime)), color = colors.error)
            } else {
                Text(time)
            }
            buttons(missing)
        }
    }
}

/** FEE-7: a warning that blocks nothing. */
@Composable
private fun AlreadyRecorded() {
    val color = MaterialTheme.colorScheme.error
    Text(stringResource(R.string.fee_recorded_title), color = color, style = MaterialTheme.typography.labelLarge)
    Text(stringResource(R.string.fee_recorded_text), style = MaterialTheme.typography.bodyMedium)
}

/** What [missing] found, one line each. */
@Composable
internal fun Missing(fields: Collection<CardField>, currency: String?, accountCurrency: String?) {
    for (field in fields) {
        val text = when (field) {
            CardField.AMOUNT ->
                if (differ(currency, accountCurrency)) stringResource(R.string.card_other_currency, accountCurrency!!)
                else stringResource(R.string.edit_amount_missing)
            CardField.TYPE -> stringResource(R.string.edit_type_missing)
            CardField.FEE -> stringResource(R.string.fee_missing)
            else -> stringResource(R.string.card_no_account)
        }
        Text(text, color = MaterialTheme.colorScheme.error)
    }
}

/** CARD-2: a warning that blocks nothing. */
@Composable
internal fun NoCategory(modifier: Modifier = Modifier) =
    Text(stringResource(R.string.card_no_category), modifier, color = MaterialTheme.colorScheme.tertiary)

/** Tells a screen reader which card a button is about, because every card has the same buttons. */
@Composable
internal fun Modifier.onCard(label: Int, card: ReviewCard): Modifier {
    val about = listOfNotNull(
        card.merchant ?: stringResource(typeName(card.type)), card.amountMinor?.let { displayAmount(it, card.currency) },
    )
    val description = stringResource(R.string.card_detail, stringResource(label), about.joinToString(", "))
    return semantics { contentDescription = description }
}

@Composable
internal fun CardButton(card: ReviewCard, label: Int, onClick: () -> Unit) =
    TextButton(onClick, Modifier.onCard(label, card)) { Text(stringResource(label)) }

/** [card] is null in a dialog, which has one button of its kind. */
@Composable
internal fun DeleteButton(label: Int, card: ReviewCard? = null, onClick: () -> Unit) = TextButton(
    onClick,
    if (card == null) Modifier else Modifier.onCard(label, card),
    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
) { Text(stringResource(label)) }

/** CARD-5 and CARD-9 */
@Composable
internal fun DeleteDialog(
    card: ReviewCard, title: Int, text: Int, action: Int, onDelete: () -> Unit, onClose: () -> Unit,
) = AlertDialog(
    onClose,
    { DeleteButton(action, onClick = onDelete) },
    dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
    title = { Text(stringResource(title)) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Text(
                card.merchant?.let(::isolate) ?: stringResource(typeName(card.type)),
                style = MaterialTheme.typography.titleMedium,
            )
            card.amountMinor?.let {
                Text(isolate(displayAmount(it, card.currency)), style = MaterialTheme.typography.titleMedium)
            }
            Text(stringResource(text))
        }
    },
)

/** Under the amount and drawn like it, because it becomes a second record. [currency] is the account's, like the record. */
@Composable
internal fun FeeLine(fee: CardFee, name: String?, currency: String?) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        val label = stringResource(R.string.fee_separate)
        Text(
            if (name == null) label
            else stringResource(R.string.card_detail, label, isolate(name)),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
        fee.amountMinor?.let {
            Text(
                displayAmount(-it, currency),
                style = MaterialTheme.typography.titleSmall.copy(textDirection = TextDirection.Ltr),
            )
        }
    }
    if (fee.amountMinor == null) Text(stringResource(R.string.fee_missing), color = MaterialTheme.colorScheme.error)
}

/** One line for a field that is set, nothing for an empty one. */
@Composable
internal fun Detail(label: Int, value: String) {
    if (value.isEmpty()) return
    Text(
        stringResource(R.string.card_detail, stringResource(label), isolate(value)),
        style = MaterialTheme.typography.bodyMedium,
    )
}

/** CARD-4: shown under a time that is not the message's own. */
@Composable
internal fun TimeChanged(messageTime: Long) {
    Text(stringResource(R.string.card_time_changed), color = MaterialTheme.colorScheme.tertiary)
    Text(stringResource(R.string.review_message_time, displayTime(messageTime)))
}

/**
 * The names behind [ids]. One that Wallet no longer has is not left out, or it would look as if nothing was chosen.
 * Empty while [items] is still null, before they are loaded.
 */
@Composable
internal fun namesOf(items: List<WalletCacheItem>?, kind: CacheKind, ids: Set<String>): String {
    if (items == null || ids.isEmpty()) return ""
    val known = items.filter { it.kind == kind && it.id in ids }.map { isolate(it.name) }
    val all = if (known.size == ids.size) known else known + stringResource(R.string.card_unknown_name)
    return ListFormatter.getInstance(LocalConfiguration.current.locales[0]).format(all)
}

@Composable
internal fun MessageDialog(body: String, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    confirmButton = { TextButton(onClose) { Text(stringResource(R.string.close)) } },
    title = { Text(stringResource(R.string.review_message_title)) },
    text = {
        val clipboard = LocalClipboard.current
        // What is copied may be pasted into a rule or a card, so it must be the bank's own text.
        val clean = remember(clipboard) {
            object : Clipboard by clipboard {
                override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                    val text = clipEntry?.clipData?.getItemAt(0)?.text
                    val copied = text?.let { ClipEntry(ClipData.newPlainText(null, withoutMarks(it.toString()))) }
                    clipboard.setClipEntry(copied ?: clipEntry)
                }
            }
        }
        CompositionLocalProvider(LocalClipboard provides clean) {
            SelectionContainer(Modifier.verticalScroll(rememberScrollState())) { MessageText(body) }
        }
    },
)

/** The direction follows the message, not the app's language. */
@Composable
internal fun MessageText(body: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) = Text(
    remember(body) { keepOrder(body) },
    modifier.fillMaxWidth(),
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
    style = MaterialTheme.typography.bodyMedium.copy(
        textDirection = if (startsRtl(body)) TextDirection.Rtl else TextDirection.Ltr,
    ),
)

/** Date and time in the app's language and the phone's 12 or 24 hour setting. */
@Composable
internal fun displayTime(time: Long): String {
    clockChanges.collectAsStateWithLifecycle().value // read, so that a new time zone shows at once
    val hours = if (is24HourFormat(LocalContext.current)) "Hm" else "hma"
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(hours, locale, TimeZone.getDefault()) {
        // Always 0-9, like the amounts and the bank's own messages.
        val digits = Locale.Builder().setLocale(locale).setUnicodeLocaleKeyword("nu", "latn").build()
        DateFormat.getInstanceForSkeleton("yMMMEd$hours", digits)
    }
    return format.format(Date(time))
}

internal fun typeName(type: TransactionType): Int = when (type) {
    TransactionType.IPN_OUT -> R.string.type_ipn_out
    TransactionType.IPN_IN -> R.string.type_ipn_in
    TransactionType.CC_PURCHASE -> R.string.type_cc_purchase
    TransactionType.CC_REFUND -> R.string.type_cc_refund
    TransactionType.DEBIT_PURCHASE -> R.string.type_debit_purchase
    TransactionType.DEBIT_REFUND -> R.string.type_debit_refund
    TransactionType.ATM -> R.string.type_atm
    TransactionType.NOT_UNDERSTOOD -> R.string.type_not_understood
}

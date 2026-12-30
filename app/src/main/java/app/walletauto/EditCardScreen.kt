package app.walletauto

import android.text.BidiFormatter
import android.text.TextDirectionHeuristics
import android.text.format.DateFormat.is24HourFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDialog
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.CacheKind
import app.walletauto.data.CardField
import app.walletauto.data.CardStatus
import app.walletauto.data.OutboxKind
import app.walletauto.data.OutboxStatus
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletDao
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class EditCardViewModel @Inject constructor(
    savedState: SavedStateHandle,
    dao: WalletDao,
    private val enricher: CardEnricher,
    private val acceptance: Acceptance,
) : ViewModel() {
    private val cardId: Long = checkNotNull(savedState["cardId"])

    /** Null until loaded, then empty if the card was deleted or cannot be edited now. */
    val card = dao.cardWithItems(cardId).map { cards -> cards.filter { it.canEdit } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val names = dao.walletItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val feeTypes = dao.feeTypes().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val links = dao.links().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    var saved by mutableStateOf(false)
        private set

    /** From the tap on, so that an accepted card does not show as gone just before the screen closes. */
    var saving by mutableStateOf(false)
        private set

    /** If the card is gone, [card] says so and nothing is saved. */
    fun save(draft: CardDraft, accept: Boolean = false) = save {
        if (accept) acceptance.saveAndAccept(cardId, draft.fee, draft::applyTo)
        else enricher.edit(cardId, draft.fee, draft::applyTo)
    }

    /** For a card that was accepted before. [confirmed] as in [Acceptance.retry]. */
    fun resend(draft: CardDraft, confirmed: Boolean) =
        save { acceptance.saveAndResend(cardId, draft.fee, confirmed, draft::applyTo) }

    private fun save(write: suspend () -> Boolean) = viewModelScope.launch {
        saving = true
        val done = write()
        // A second tap finds the card already accepted, which does not undo the first.
        if (done) saved = true else saving = false
    }
}

private enum class Dialog { MESSAGE, ACCOUNT, CATEGORY, LABELS, DATE, TIME, SIMILAR }

/** Only the body. Every way out except Save drops the changes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditCardScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: EditCardViewModel = hiltViewModel(),
    pickers: PickerViewModel = hiltViewModel(),
) {
    var draft by rememberSaveable { mutableStateOf(CardDraft()) }
    var dialog by rememberSaveable { mutableStateOf<Dialog?>(null) }
    /** Problems show from the first refused save, then follow every change. */
    var refused by rememberSaveable { mutableIntStateOf(0) }
    val firstProblem = remember { BringIntoViewRequester() }

    LaunchedEffect(viewModel.saved) { if (viewModel.saved) onClose() }
    LaunchedEffect(refused) { if (refused > 0) firstProblem.bringIntoView() }

    val found = viewModel.card.collectAsStateWithLifecycle().value ?: return
    val names by viewModel.names.collectAsStateWithLifecycle()
    val feeTypes = viewModel.feeTypes.collectAsStateWithLifecycle().value ?: return
    val links by viewModel.links.collectAsStateWithLifecycle()
    val item = found.firstOrNull()
    if (item == null) {
        if (viewModel.saving || viewModel.saved) return
        Column(modifier.padding(16.dp), Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.edit_gone))
            Button(onClose) { Text(stringResource(R.string.close)) }
        }
        return
    }
    val card = item.card
    /** CARD-10: what is in Wallet already is shown, but cannot change. */
    val inWallet = item.items.filter { it.status == OutboxStatus.SENT }.map { it.kind }
    val mainLocked = OutboxKind.MAIN in inWallet
    val feeLocked = OutboxKind.FEE in inWallet
    LaunchedEffect(mainLocked, feeLocked) { // what was typed before it was recorded
        if (mainLocked) draft = CardDraft(fee = draft.fee) else if (feeLocked) draft = draft.copy(fee = null)
    }
    val type = draft.type ?: card.type
    val occurredAt = draft.occurredAt ?: card.occurredAt
    val account = draft.account ?: card.accountId.orEmpty()
    val accountCurrency = currencyOf(names, account)
    val currency = accountCurrency ?: card.currency
    /** MAP-6: the saved amount is no use to this account, so the field starts empty. */
    val otherCurrency = draft.amount == null && card.amountMinor != null && differ(card.currency, accountCurrency)
    val feeBasis = draft.feeBasis(card)
    val untouchedFee = if (feeLocked) item.fee else feeOf(feeBasis, feeTypes, item.fee)
    val feeDraft = draft.fee ?: untouchedFee.toDraft()
    val fee = if (draft.fee == null) untouchedFee else feeDraft.applyTo(feeBasis, feeTypes, item.fee)
    fun problemsNow() = draft.problems(card, System.currentTimeMillis(), fee)
    val problems = if (refused > 0) problemsNow() else emptyMap()

    fun change(new: CardDraft) {
        draft = new.withoutUnchanged(card)
    }

    fun pickAccount(id: String, link: Boolean? = draft.linkNumber) =
        change(draft.copy(account = id, linkNumber = link).inCurrency(currencyOf(names, id) ?: card.currency))

    fun Modifier.field(field: CardField) =
        if (problems.keys.firstOrNull() == field) bringIntoViewRequester(firstProblem) else this

    @Composable
    fun problem(field: CardField): (@Composable () -> Unit)? =
        problems[field]?.let { { Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } }

    @Composable
    fun PickRow(label: Int, kind: CacheKind, ids: Set<String>, open: Dialog, onRemove: () -> Unit) =
        PickRow(label, kind, ids, names, { dialog = open }, onRemove)

    Column(modifier.imePadding()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
            Arrangement.spacedBy(8.dp),
        ) {
            val wide = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            if (card.status != CardStatus.PENDING) Column(wide, Arrangement.spacedBy(4.dp)) { NotRecordedReason(item) }
            if (card.type == TransactionType.NOT_UNDERSTOOD) MessageText(item.body, wide)
            TextButton({ dialog = Dialog.MESSAGE }, Modifier.padding(horizontal = 4.dp)) {
                Text(stringResource(R.string.review_open_message))
            }
            if (mainLocked) {
                Column(wide, Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.edit_main_locked))
                    card.amountMinor?.let {
                        val amount = BidiFormatter.getInstance().unicodeWrap(displayAmount(it, currency), TextDirectionHeuristics.LTR)
                        Detail(R.string.edit_amount, amount)
                    }
                    Detail(R.string.edit_merchant, card.merchant.orEmpty())
                    Detail(R.string.card_account, namesOf(names, CacheKind.ACCOUNT, setOfNotNull(card.accountId)))
                    Detail(R.string.edit_time, displayTime(card.occurredAt))
                }
                FeeFields(
                    feeDraft, fee, type, currency, feeTypes, problems[CardField.FEE],
                    { change(draft.withFee(it, untouchedFee.toDraft())) }, Modifier.field(CardField.FEE),
                )
                return@Column
            }
            OutlinedTextField(
                draft.amount ?: if (otherCurrency) "" else unsignedAmount(card),
                { change(draft.copy(amount = it, currency = currency)) },
                wide.field(CardField.AMOUNT),
                textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
                label = { Text(stringResource(R.string.edit_amount)) },
                suffix = (if (draft.amount == null) currency else draft.currency)?.let {
                    { Text(it, Modifier.padding(horizontal = 8.dp)) }
                },
                supportingText = problem(CardField.AMOUNT) ?: when {
                    otherCurrency -> {
                        {
                            val original = "${unsignedAmount(card)} ${card.currency}"
                            Text(
                                stringResource(
                                    R.string.edit_original_amount,
                                    BidiFormatter.getInstance().unicodeWrap(original, TextDirectionHeuristics.LTR),
                                    currency!!,
                                ),
                            )
                        }
                    }
                    type == TransactionType.NOT_UNDERSTOOD -> null
                    else -> {
                        val direction = if (SmsParser.signOf(type) < 0) R.string.edit_money_out else R.string.edit_money_in
                        { Text(stringResource(direction)) }
                    }
                },
                isError = CardField.AMOUNT in problems,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
            )
            var choosingType by remember { mutableStateOf(false) }
            ExposedDropdownMenuBox(choosingType, { choosingType = it }, wide.field(CardField.TYPE)) {
                OutlinedTextField(
                    stringResource(typeName(type)),
                    {},
                    Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                    readOnly = true,
                    label = { Text(stringResource(R.string.edit_type)) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(choosingType) },
                    supportingText = problem(CardField.TYPE),
                    isError = CardField.TYPE in problems,
                    singleLine = true,
                )
                ExposedDropdownMenu(choosingType, { choosingType = false }) {
                    for (choice in TransactionType.entries) {
                        // Offered only as the way back from a type picked by mistake.
                        if (choice == TransactionType.NOT_UNDERSTOOD && card.type != choice) continue
                        DropdownMenuItem({ Text(stringResource(typeName(choice))) }, {
                            choosingType = false
                            change(draft.copy(type = choice))
                        })
                    }
                }
            }
            if (feeLocked) Column(wide, Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.edit_fee_locked))
                item.fee?.let { FeeLine(it, feeTypes.find { type -> type.id == it.feeTypeId }?.name, currency) }
            } else FeeFields(
                feeDraft, fee, type, currency, feeTypes, problems[CardField.FEE],
                { change(draft.withFee(it, untouchedFee.toDraft())) }, Modifier.field(CardField.FEE),
            )
            OutlinedTextField(
                draft.merchant ?: card.merchant.orEmpty(),
                { change(draft.copy(merchant = it)) },
                wide.field(CardField.MERCHANT),
                textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
                label = {
                    Text(
                        stringResource(
                            when (type) {
                                TransactionType.IPN_OUT -> R.string.edit_recipient
                                TransactionType.IPN_IN -> R.string.edit_sender
                                else -> R.string.edit_merchant
                            },
                        ),
                    )
                },
                supportingText = problem(CardField.MERCHANT),
                isError = CardField.MERCHANT in problems,
                singleLine = true,
            )

            val category = draft.category ?: card.categoryId.orEmpty()
            PickRow(R.string.card_account, CacheKind.ACCOUNT, idSet(account), Dialog.ACCOUNT) {
                pickAccount("", link = false)
            }
            val digits = card.last4
            if (digits != null && draft.accountPicked(card) && links?.none { it.digits == digits } == true) {
                val on = draft.linkNumber ?: card.linkNumber
                ListItem(
                    headlineContent = { Text(stringResource(R.string.edit_link)) },
                    Modifier.toggleable(on, role = Role.Switch) { change(draft.copy(linkNumber = it)) },
                    supportingContent = { Text(stringResource(R.string.edit_link_hint, digits)) },
                    trailingContent = { Switch(on, null) },
                )
            }
            PickRow(R.string.card_category, CacheKind.CATEGORY, idSet(category), Dialog.CATEGORY) {
                change(draft.copy(category = ""))
            }
            names?.let { if (!hasCategory(card.copy(categoryId = category.ifEmpty { null }), it)) NoCategory(wide) }
            PickRow(R.string.card_labels, CacheKind.LABEL, draft.labels ?: card.labelIds, Dialog.LABELS) {
                change(draft.copy(labels = emptySet()))
            }

            OutlinedTextField(
                draft.note ?: card.note.orEmpty(),
                { change(draft.copy(note = it)) },
                wide.field(CardField.NOTE),
                textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
                label = { Text(stringResource(R.string.card_note)) },
                supportingText = problem(CardField.NOTE),
                isError = CardField.NOTE in problems,
                maxLines = 5,
            )

            Column(wide.field(CardField.OCCURRED_AT)) {
                Text(
                    stringResource(R.string.edit_time),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(displayTime(occurredAt), style = MaterialTheme.typography.bodyLarge)
                if (occurredAt != item.messageTime) TimeChanged(item.messageTime)
                problems[CardField.OCCURRED_AT]?.let {
                    Text(
                        stringResource(it),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ dialog = Dialog.DATE }) { Text(stringResource(R.string.edit_change_date)) }
                    TextButton({ dialog = Dialog.TIME }) { Text(stringResource(R.string.edit_change_time)) }
                    if (occurredAt != item.messageTime) {
                        TextButton({ change(draft.copy(occurredAt = item.messageTime)) }) {
                            Text(stringResource(R.string.edit_use_message_time))
                        }
                    }
                }
            }
        }
        val incomplete = draft.stillMissing(card, fee, accountCurrency)
        fun save(accept: Boolean) {
            when {
                problemsNow().isNotEmpty() -> refused++
                card.status == CardStatus.PENDING -> viewModel.save(draft, accept)
                errorOf(item.items) == SendError.SIMILAR_RECORD -> dialog = Dialog.SIMILAR
                else -> viewModel.resend(draft, confirmed = false)
            }
        }
        // One line at most, to leave room for the fields, and not one that a field already shows.
        Column(Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp)) {
            Missing((incomplete - problems.keys).take(1), draft.currency ?: card.currency, accountCurrency)
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            TextButton(onClose) { Text(stringResource(R.string.cancel)) }
            val pending = card.status == CardStatus.PENDING
            if (pending) OutlinedButton({ save(accept = false) }) { Text(stringResource(R.string.edit_save)) }
            // With the transaction in Wallet and no fee, there is nothing to send.
            val ready = names != null && incomplete.isEmpty() && !(mainLocked && fee?.enabled != true)
            Button({ save(accept = true) }, enabled = ready) {
                Text(stringResource(if (pending) R.string.edit_save_accept else R.string.edit_save_send))
            }
        }
    }

    val close = { dialog = null }
    when (dialog) {
        null -> {}
        Dialog.MESSAGE -> MessageDialog(item.body, close)
        Dialog.SIMILAR -> SimilarDialog({
            viewModel.resend(draft, confirmed = true)
            close()
        }, close)
        Dialog.ACCOUNT -> SinglePicker(CacheKind.ACCOUNT, draft.account ?: card.accountId, {
            pickAccount(it)
            close()
        }, close, pickers)
        Dialog.CATEGORY -> SinglePicker(CacheKind.CATEGORY, draft.category ?: card.categoryId, {
            change(draft.copy(category = it))
            close()
        }, close, pickers)
        Dialog.LABELS -> LabelsPicker(draft.labels ?: card.labelIds, {
            change(draft.copy(labels = it))
            close()
        }, close, pickers)
        Dialog.DATE -> {
            val state = rememberDatePickerState(dateOf(occurredAt))
            DatePickerDialog(close, {
                TextButton({
                    state.selectedDateMillis?.let { change(draft.copy(occurredAt = withDate(occurredAt, it))) }
                    close()
                }, enabled = state.selectedDateMillis != null) { Text(stringResource(R.string.picker_done)) }
            }, dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } }) {
                DatePicker(state, Modifier.verticalScroll(rememberScrollState()))
            }
        }
        Dialog.TIME -> {
            val shown = occurredAt.at(ZoneId.systemDefault())
            val state = rememberTimePickerState(shown.hour, shown.minute, is24HourFormat(LocalContext.current))
            TimePickerDialog(close, {
                TextButton({
                    change(draft.copy(occurredAt = withTime(occurredAt, state.hour, state.minute)))
                    close()
                }) { Text(stringResource(R.string.picker_done)) }
            }, title = { Text(stringResource(R.string.edit_change_time)) }, dismissButton = {
                TextButton(close) { Text(stringResource(R.string.cancel)) }
            }) { TimePicker(state) }
        }
    }
}

private fun idSet(id: String): Set<String> = if (id.isEmpty()) emptySet() else setOf(id)

package app.walletauto

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import android.provider.Telephony.Sms
import android.text.BidiFormatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.AccountMapping
import app.walletauto.data.CacheKind
import app.walletauto.data.MappingKind
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private typealias LinkChange = suspend WalletDao.() -> Unit

@HiltViewModel
class AccountLinksViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: WalletDao,
    private val enricher: CardEnricher,
    private val parser: Lazy<SmsParser>,
) : ViewModel() {
    // Null until loaded.
    val links = dao.links().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val names = dao.walletItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val senders = dao.senders().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Links without an account yet, one for each number in the inbox. Null until read. Kept in memory only. */
    var found by mutableStateOf<List<AccountMapping>?>(null)
        private set
    var needsPermission by mutableStateOf(false)
        private set

    fun readInbox() {
        needsPermission = !hasSmsPermission(context)
        if (needsPermission) return
        viewModelScope.launch {
            val senders = dao.senders().first().filter { it.enabled }.map { it.address }
            found = withContext(Dispatchers.IO) { numbersInInbox(context, senders, parser.get()) }
        }
    }

    /** How many pending cards [change] would update, following new cards. Null if it would be refused. */
    fun affected(change: LinkChange): Flow<Int?> = dao.pendingCards().map {
        try {
            enricher.countAffected(change)
        } catch (_: SQLiteConstraintException) {
            null
        }
    }

    /** False, and nothing is saved, if the number is already linked for that sender. */
    suspend fun save(change: LinkChange): Boolean = try {
        enricher.changeAndRecalculate(change)
        true
    } catch (_: SQLiteConstraintException) {
        false
    }
}

/** The numbers in the messages of [senders], the most recent first. Only the numbers leave this function. */
private fun numbersInInbox(context: Context, senders: List<String>, parser: SmsParser): List<AccountMapping> {
    val found = linkedMapOf<String, AccountMapping>()
    inboxOf(context, senders)?.use {
        while (it.moveToNext()) {
            val sender = it.getString(0)
            val sms = parser.parse(sender, it.getString(1).orEmpty()) as? ParsedSms ?: continue
            val digits = sms.last4 ?: continue
            found.getOrPut(digits) {
                AccountMapping(sender = sender, kind = kindOf(sms.type), digits = digits, accountId = "")
            }
        }
    }
    return found.values.toList()
}

/** The sender and text of every message from [senders], the most recent first. Needs the SMS permission. */
internal fun inboxOf(context: Context, senders: List<String>): Cursor? = context.contentResolver.query(
    Sms.Inbox.CONTENT_URI,
    arrayOf(Sms.ADDRESS, Sms.BODY),
    "${Sms.ADDRESS} IN (${senders.joinToString { "?" }})",
    senders.toTypedArray(),
    "${Sms.DATE} DESC",
)

internal fun kindOf(type: TransactionType): MappingKind = when (type) {
    TransactionType.CC_PURCHASE, TransactionType.CC_REFUND -> MappingKind.CREDIT_CARD
    TransactionType.DEBIT_PURCHASE, TransactionType.DEBIT_REFUND, TransactionType.ATM -> MappingKind.DEBIT_CARD
    TransactionType.IPN_OUT, TransactionType.IPN_IN, TransactionType.NOT_UNDERSTOOD -> MappingKind.ACCOUNT_NUMBER
}

/** Only the body, so that the setup wizard can put its own title and buttons around it. */
@Composable
fun AccountLinksScreen(
    modifier: Modifier = Modifier,
    viewModel: AccountLinksViewModel = hiltViewModel(),
    pickers: PickerViewModel = hiltViewModel(),
) {
    LifecycleResumeEffect(viewModel) {
        viewModel.readInbox()
        onPauseOrDispose {}
    }
    /** What the open form holds. A new link has the ID 0, and an empty account until one is chosen. */
    var form by rememberSaveable { mutableStateOf<AccountMapping?>(null) }
    var deleting by rememberSaveable { mutableStateOf<AccountMapping?>(null) }
    var pickingDefaultFor by rememberSaveable { mutableStateOf<String?>(null) }
    /** A sender and its new default account, or null to remove it. */
    var newDefault by rememberSaveable { mutableStateOf<Pair<String, String?>?>(null) }

    val links = viewModel.links.collectAsStateWithLifecycle().value ?: return
    val names = viewModel.names.collectAsStateWithLifecycle().value ?: return
    val senders = viewModel.senders.collectAsStateWithLifecycle().value ?: return
    val accounts = names.filter { it.kind == CacheKind.ACCOUNT }
    val usable = accounts.filter { !it.archived }.mapTo(mutableSetOf()) { it.id }
    // An empty copy was never loaded, so it says nothing about any account.
    fun isGone(accountId: String) = names.isNotEmpty() && accountId !in usable
    val byAccount = links.groupBy { it.accountId }
    val shownAccounts = (accounts.map { it.id }.filter { it in usable || it in byAccount } + byAccount.keys).distinct()
    // A link matches its digits from any sender, so a number that has one needs no other.
    val found = viewModel.found?.filter { number -> links.none { it.digits == number.digits } }

    LazyColumn(modifier.fillMaxSize()) {
        item {
            Column(Modifier.padding(16.dp), Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.links_why))
                Button({ form = AccountMapping(kind = MappingKind.DEBIT_CARD, digits = "", accountId = "") }) {
                    Text(stringResource(R.string.links_add))
                }
            }
        }

        item { Header(R.string.links_found) }
        if (viewModel.needsPermission) {
            item { Text(stringResource(R.string.links_need_permission), Modifier.padding(16.dp)) }
        } else if (found != null) {
            if (found.isEmpty()) item { Text(stringResource(R.string.links_found_none), Modifier.padding(16.dp)) }
            items(found, key = { "found " + it.digits }) { number ->
                val description = stringResource(R.string.link_number, number.digits)
                Number(number) {
                    Button({ form = number }, Modifier.semantics { contentDescription = description }) {
                        Text(stringResource(R.string.link_action))
                    }
                }
            }
        }

        item { Header(R.string.links_accounts) }
        if (shownAccounts.isEmpty()) {
            item { Text(stringResource(R.string.links_no_accounts), Modifier.padding(16.dp)) }
        }
        for (id in shownAccounts) {
            val linked = byAccount[id].orEmpty()
            item("account $id") {
                HorizontalDivider()
                ListItem(
                    headlineContent = { Text(accountName(names, id), style = MaterialTheme.typography.titleMedium) },
                    supportingContent = when {
                        isGone(id) -> { { GoneWarning() } }
                        linked.isEmpty() -> { { Text(stringResource(R.string.links_none)) } }
                        else -> null
                    },
                )
            }
            items(linked, key = { "link ${it.id}" }) { link ->
                Number(link, Modifier.padding(start = 16.dp)) {
                    val edit = stringResource(R.string.link_edit_number, link.digits)
                    TextButton({ form = link }, Modifier.semantics { contentDescription = edit }) {
                        Text(stringResource(R.string.review_edit))
                    }
                    val delete = stringResource(R.string.link_delete_number, link.digits)
                    TextButton({ deleting = link }, Modifier.semantics { contentDescription = delete }) {
                        Text(stringResource(R.string.token_delete))
                    }
                }
            }
        }

        if (senders.isNotEmpty()) {
            item {
                HorizontalDivider(Modifier.padding(bottom = 8.dp))
                Header(R.string.links_defaults)
                Text(stringResource(R.string.links_defaults_why), Modifier.padding(horizontal = 16.dp))
            }
        }
        items(senders, key = { "default " + it.address }) { sender ->
            val account = sender.defaultAccountId
            ListItem(
                headlineContent = {
                    Text(if (account == null) stringResource(R.string.edit_not_set) else accountName(names, account))
                },
                Modifier.clickable(role = Role.Button) { pickingDefaultFor = sender.address },
                overlineContent = { Text(shown(sender.address)) },
                supportingContent = if (account != null && isGone(account)) { { GoneWarning() } } else null,
                trailingContent = if (account == null) null else {
                    {
                        val description = stringResource(R.string.edit_remove, shown(sender.address))
                        TextButton(
                            { newDefault = sender.address to null },
                            Modifier.semantics { contentDescription = description },
                        ) { Text(stringResource(R.string.sender_remove)) }
                    }
                },
            )
        }
    }

    form?.let { LinkForm(it, { form = it }, links, names, senders.map { it.address }, viewModel, pickers) }
    deleting?.let { link ->
        Confirm(
            stringResource(R.string.links_delete, link.digits), R.string.token_delete, viewModel, { delete(link) },
        ) { deleting = null }
    }
    pickingDefaultFor?.let { address ->
        SinglePicker(CacheKind.ACCOUNT, senders.find { it.address == address }?.defaultAccountId, {
            newDefault = address to it
            pickingDefaultFor = null
        }, { pickingDefaultFor = null }, pickers)
    }
    newDefault?.let { (address, account) ->
        Confirm(
            if (account == null) stringResource(R.string.links_remove_default, shown(address))
            else stringResource(R.string.links_set_default, accountName(names, account), shown(address)),
            if (account == null) R.string.sender_remove else R.string.edit_save,
            viewModel,
            { setDefaultAccount(address, account) },
        ) { newDefault = null }
    }
}

@Composable
private fun Number(link: AccountMapping, modifier: Modifier = Modifier, buttons: @Composable () -> Unit) = ListItem(
    headlineContent = { Text(link.digits) },
    modifier,
    supportingContent = {
        val details = listOf(link.label.orEmpty(), stringResource(kindName(link.kind)), link.sender)
        val bidi = BidiFormatter.getInstance()
        Text(details.filter { it.isNotEmpty() }.joinToString(" · ") { bidi.unicodeWrap(it) })
    },
    trailingContent = { Row { buttons() } },
)

@Composable
private fun GoneWarning() = Text(stringResource(R.string.links_account_gone), color = MaterialTheme.colorScheme.error)

@Composable
private fun accountName(names: List<WalletCacheItem>, id: String): String =
    BidiFormatter.getInstance().unicodeWrap(namesOf(names, CacheKind.ACCOUNT, setOf(id)))

/** Adds the link of [draft], or edits it if it has an ID. [onChange] gets null to close the form. */
@Composable
private fun LinkForm(
    draft: AccountMapping,
    onChange: (AccountMapping?) -> Unit,
    links: List<AccountMapping>,
    names: List<WalletCacheItem>,
    senders: List<String>,
    viewModel: AccountLinksViewModel,
    pickers: PickerViewModel,
) {
    var picking by rememberSaveable { mutableStateOf(false) }
    /** Problems show from the first refused save, then follow every change. */
    var refused by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val link = draft.copy(digits = normalize(draft.digits), label = draft.label?.trim()?.ifEmpty { null })
    val duplicate = links.find { it.id != link.id && it.sender == link.sender && it.digits == link.digits }
    val digitsProblem = when {
        !link.digits.matches(Regex("[0-9]{4}")) -> stringResource(R.string.link_digits_wrong)
        duplicate != null -> stringResource(R.string.link_duplicate, accountName(names, duplicate.accountId))
        else -> null
    }
    val valid = digitsProblem == null && link.accountId.isNotEmpty()
    val change: LinkChange = { if (link.id == 0L) insert(link) else update(link) }
    val affected = if (valid) affected(viewModel, link, change) else null
    val problem: @Composable (String) -> Unit = {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
    }

    AlertDialog(
        { onChange(null) },
        {
            Button({
                if (valid) scope.launch { if (viewModel.save(change)) onChange(null) else refused = true }
                else refused = true
            }, enabled = !valid || affected != null) { Text(stringResource(R.string.edit_save)) }
        },
        Modifier.imePadding(),
        dismissButton = { TextButton({ onChange(null) }) { Text(stringResource(R.string.cancel)) } },
        title = { Text(stringResource(if (link.id == 0L) R.string.links_add else R.string.link_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        draft.digits,
                        { onChange(draft.copy(digits = it)) },
                        Modifier.fillMaxWidth(),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
                        label = { Text(stringResource(R.string.link_digits)) },
                        supportingText = digitsProblem?.takeIf { refused }?.let { { problem(it) } },
                        isError = refused && digitsProblem != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                    )
                    ListItem(
                        headlineContent = {
                            Text(
                                if (link.accountId.isEmpty()) stringResource(R.string.edit_not_set)
                                else accountName(names, link.accountId),
                            )
                        },
                        Modifier.clickable(role = Role.Button) { picking = true },
                        overlineContent = { Text(stringResource(R.string.card_account)) },
                        supportingContent = if (refused && link.accountId.isEmpty()) {
                            { problem(stringResource(R.string.link_account_missing)) }
                        } else null,
                        trailingContent = {
                            Text(stringResource(R.string.sender_choose), color = MaterialTheme.colorScheme.primary)
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent), // the dialog has its own
                    )
                    Choice(R.string.link_kind, link.kind, MappingKind.entries, { stringResource(kindName(it)) }) {
                        onChange(draft.copy(kind = it))
                    }
                    // Only from this list: ingest compares the sender exactly. A link can outlive its sender.
                    Choice(
                        R.string.link_sender, link.sender, (listOf("") + senders + link.sender).distinct(),
                        { if (it.isEmpty()) stringResource(R.string.link_any_sender) else shown(it) },
                    ) { onChange(draft.copy(sender = it)) }
                    OutlinedTextField(
                        draft.label.orEmpty(),
                        { onChange(draft.copy(label = it)) },
                        Modifier.fillMaxWidth(),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
                        label = { Text(stringResource(R.string.link_name)) },
                        singleLine = true,
                    )
                }
                // Outside the scrolling part, so that the keyboard cannot hide it.
                AffectedCards(affected)
            }
        },
        properties = DialogProperties(
            dismissOnClickOutside = false, // it would drop what was typed
            decorFitsSystemWindows = false, // or imePadding does nothing, and the keyboard covers Save
        ),
    )
    if (picking) {
        SinglePicker(CacheKind.ACCOUNT, link.accountId, {
            onChange(draft.copy(accountId = it))
            picking = false
        }, { picking = false }, pickers)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> Choice(label: Int, value: T, choices: List<T>, name: @Composable (T) -> String, onPick: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded, { expanded = it }) {
        OutlinedTextField(
            name(value),
            {},
            Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            readOnly = true,
            label = { Text(stringResource(label)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            singleLine = true,
        )
        ExposedDropdownMenu(expanded, { expanded = false }) {
            for (choice in choices) {
                DropdownMenuItem({ Text(name(choice)) }, {
                    expanded = false
                    onPick(choice)
                })
            }
        }
    }
}

/** Shows how many cards [change] affects before making it. */
@Composable
private fun Confirm(
    title: String,
    action: Int,
    viewModel: AccountLinksViewModel,
    change: LinkChange,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val affected = affected(viewModel, Unit, change)
    AlertDialog(
        onClose,
        {
            TextButton({
                scope.launch {
                    viewModel.save(change)
                    onClose()
                }
            }, enabled = affected != null) { Text(stringResource(action)) }
        },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
        title = { Text(title) },
        text = { AffectedCards(affected) },
    )
}

/** Null while counting. [id] says when [change] is another one: then the old count is not shown meanwhile. */
@Composable
private fun affected(viewModel: AccountLinksViewModel, id: Any, change: LinkChange): Int? = key(id) {
    remember { viewModel.affected(change) }.collectAsStateWithLifecycle(null).value
}

/** Always 0-9, like every other number in the app. */
@Composable
private fun AffectedCards(count: Int?) = Text(
    if (count == null) "" else stringResource(R.string.links_affected, count.toString()),
    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
)

private fun kindName(kind: MappingKind): Int = when (kind) {
    MappingKind.DEBIT_CARD -> R.string.link_debit_card
    MappingKind.CREDIT_CARD -> R.string.link_credit_card
    MappingKind.ACCOUNT_NUMBER -> R.string.link_account_number
}

package app.walletauto

import android.content.Context
import android.text.BidiFormatter
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.CacheKind
import app.walletauto.data.ReviewCard
import app.walletauto.data.Rule
import app.walletauto.data.RuleOperator
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PREVIEWED_MESSAGES = 50

/** The last messages: how many were read, and the cards that the transactions among them would make. */
class RecentMessages(val count: Int, val cards: List<ReviewCard>)

@HiltViewModel
class RulesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: WalletDao,
    private val enricher: CardEnricher,
    private val parser: Lazy<SmsParser>,
) : ViewModel() {
    // Null until loaded.
    val rules = dao.rules().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val names = dao.walletItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Null until read. Kept in memory only. */
    var recent by mutableStateOf<RecentMessages?>(null)
        private set
    var needsPermission by mutableStateOf(false)
        private set

    fun readInbox() {
        needsPermission = !hasSmsPermission(context)
        if (needsPermission) return
        viewModelScope.launch {
            val senders = dao.senders().first().filter { it.enabled }.map { it.address }
            recent = withContext(Dispatchers.IO) { recentMessages(context, senders, parser.get()) }
        }
    }

    /** The cards of [messages] that [rule] matches, as all of [rules] would fill them in once it is saved and on. */
    suspend fun preview(
        rule: Rule, rules: List<Rule>, names: List<WalletCacheItem>, messages: RecentMessages,
    ): List<ReviewCard> = withContext(Dispatchers.Default) {
        val tried = rule.copy(enabled = true)
        val all = if (rule.id == 0L) rules + tried else rules.map { if (it.id == rule.id) tried else it }
        val usable = all.map { it.withoutGone(names) }
        messages.cards.filter { tried.matches(it) }.map { applyRules(it, usable) }
    }

    suspend fun save(rule: Rule) =
        enricher.changeAndRecalculate { if (rule.id == 0L) addRule(rule) else update(rule) }

    fun delete(rule: Rule) = change { delete(rule) }
    fun enable(rule: Rule, enabled: Boolean) = change { enableRule(rule.id, enabled) }
    fun move(rule: Rule, up: Boolean) = change { moveRule(rule.id, up) }

    private fun change(change: suspend WalletDao.() -> Unit) =
        viewModelScope.launch { enricher.changeAndRecalculate(change) }
}

private fun recentMessages(context: Context, senders: List<String>, parser: SmsParser): RecentMessages {
    var count = 0
    val cards = mutableListOf<ReviewCard>()
    inboxOf(context, senders)?.use {
        while (count < PREVIEWED_MESSAGES && it.moveToNext()) {
            count++
            val sms = parser.parse(it.getString(0), it.getString(1).orEmpty()) as? ParsedSms ?: continue
            cards += cardOf(sms, smsId = 0, occurredAt = 0)
        }
    }
    return RecentMessages(count, cards)
}

/** Only the body, so that the setup wizard can put its own title and buttons around it. */
@Composable
fun RulesScreen(
    modifier: Modifier = Modifier,
    viewModel: RulesViewModel = hiltViewModel(),
    pickers: PickerViewModel = hiltViewModel(),
) {
    LifecycleResumeEffect(viewModel) {
        viewModel.readInbox()
        onPauseOrDispose {}
    }
    /** What the open form holds. A new rule has the ID 0. */
    var form by rememberSaveable { mutableStateOf<Rule?>(null) }
    var deleting by rememberSaveable { mutableStateOf<Rule?>(null) }
    /** Its new place is read out by a screen reader. */
    var moved by remember { mutableStateOf<Long?>(null) }

    val rules = viewModel.rules.collectAsStateWithLifecycle().value ?: return
    val names = viewModel.names.collectAsStateWithLifecycle().value ?: return

    LazyColumn(modifier.fillMaxSize()) {
        item {
            Column(Modifier.padding(16.dp), Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.rules_why))
                Button({ form = Rule(order = 0, operator = RuleOperator.CONTAINS) }) {
                    Text(stringResource(R.string.rule_add))
                }
                if (rules.isEmpty()) Text(stringResource(R.string.rules_none))
            }
        }
        itemsIndexed(rules, key = { _, rule -> rule.id }) { index, rule ->
            val condition = conditionOf(rule)
            Column(Modifier.animateItem()) {
                HorizontalDivider()
                ListItem(
                    headlineContent = { Text(condition) },
                    leadingContent = {
                        val place = if (rule.id == moved) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
                        Text((index + 1).toString(), place, style = MaterialTheme.typography.titleMedium)
                    },
                    supportingContent = {
                        Column {
                            Results(rule.categoryId, rule.labelIds, rule.noteTemplate, names)
                            warnings(rule, names).forEach {
                                Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    },
                    trailingContent = {
                        val description = stringResource(R.string.rule_enable, condition)
                        Switch(
                            rule.enabled, { viewModel.enable(rule, it) },
                            Modifier.semantics { contentDescription = description },
                        )
                    },
                )
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), Arrangement.End) {
                    @Composable
                    fun Action(name: Int, enabled: Boolean = true, onClick: () -> Unit) {
                        val description = stringResource(R.string.card_detail, stringResource(name), condition)
                        TextButton(onClick, Modifier.semantics { contentDescription = description }, enabled) {
                            Text(stringResource(name))
                        }
                    }
                    Action(R.string.rule_move_up, index > 0) {
                        moved = rule.id
                        viewModel.move(rule, up = true)
                    }
                    Action(R.string.rule_move_down, index < rules.lastIndex) {
                        moved = rule.id
                        viewModel.move(rule, up = false)
                    }
                    Action(R.string.review_edit) { form = rule }
                    Action(R.string.token_delete) { deleting = rule }
                }
            }
        }
    }

    form?.let { RuleForm(it, { form = it }, rules, names, viewModel, pickers) }
    deleting?.let { rule ->
        AlertDialog(
            { deleting = null },
            {
                TextButton({
                    viewModel.delete(rule)
                    deleting = null
                }) { Text(stringResource(R.string.token_delete)) }
            },
            dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.cancel)) } },
            title = { Text(stringResource(R.string.rule_delete)) },
            text = { Text(conditionOf(rule)) },
        )
    }
}

@Composable
private fun conditionOf(rule: Rule): String {
    val name = when (rule.operator) {
        null -> null
        RuleOperator.EQUALS -> R.string.rule_name_equals
        RuleOperator.CONTAINS -> R.string.rule_name_contains
        RuleOperator.STARTS_WITH -> R.string.rule_name_starts
        RuleOperator.REGEX -> R.string.rule_name_matches
    }?.let { stringResource(it, BidiFormatter.getInstance().unicodeWrap(rule.pattern.orEmpty())) }
    return listOfNotNull(name, rule.transactionType?.let { stringResource(typeName(it)) }).joinToString(" · ")
}

@Composable
private fun Results(category: String?, labels: Set<String>, note: String?, names: List<WalletCacheItem>) {
    Detail(R.string.card_category, namesOf(names, CacheKind.CATEGORY, setOfNotNull(category)))
    Detail(R.string.card_labels, namesOf(names, CacheKind.LABEL, labels))
    Detail(R.string.card_note, note.orEmpty())
}

/** RULE-7 */
private fun warnings(rule: Rule, names: List<WalletCacheItem>): List<Int> = listOfNotNull(
    R.string.rule_category_gone.takeIf { gone(names, CacheKind.CATEGORY, setOfNotNull(rule.categoryId)).isNotEmpty() },
    R.string.rule_labels_gone.takeIf { gone(names, CacheKind.LABEL, rule.labelIds).isNotEmpty() },
)

private enum class Problem { CONDITION, PATTERN, RESULT, NOTE }

/** What stops saving: a string resource for each wrong part of the form. */
private fun problems(rule: Rule): Map<Problem, Int> = buildMap {
    val pattern = rule.pattern.orEmpty()
    when {
        rule.operator == null -> if (rule.transactionType == null) put(Problem.CONDITION, R.string.rule_condition_missing)
        normalize(pattern).isEmpty() -> put(Problem.PATTERN, R.string.rule_text_missing)
        pattern.length > MOST_CHARACTERS -> put(Problem.PATTERN, R.string.edit_too_long)
        rule.operator == RuleOperator.REGEX && ruleRegex(pattern) == null ->
            put(Problem.PATTERN, R.string.rule_regex_wrong)
    }
    if (rule.categoryId == null && rule.labelIds.isEmpty() && rule.noteTemplate == null) {
        put(Problem.RESULT, R.string.rule_result_missing)
    }
    if (rule.noteTemplate.orEmpty().length > MOST_CHARACTERS) put(Problem.NOTE, R.string.edit_too_long)
}

/** Adds the rule of [draft], or edits it if it has an ID. [onChange] gets null to close the form. */
@Composable
private fun RuleForm(
    draft: Rule,
    onChange: (Rule?) -> Unit,
    rules: List<Rule>,
    names: List<WalletCacheItem>,
    viewModel: RulesViewModel,
    pickers: PickerViewModel,
) {
    var picking by rememberSaveable { mutableStateOf<CacheKind?>(null) }
    /** Problems show from the first refused save, then follow every change. */
    var refused by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val rule = draft.copy(
        // Spaces around a regex can mean something.
        pattern = draft.pattern?.takeIf { draft.operator != null }
            ?.let { if (draft.operator == RuleOperator.REGEX) it else it.trim() },
        noteTemplate = draft.noteTemplate?.trim()?.ifEmpty { null },
    )
    val problems = problems(rule)
    val shown = if (refused) problems else emptyMap()
    val warnings = warnings(rule, names)
    val close = { onChange(null) }

    @Composable
    fun problem(part: Problem): (@Composable () -> Unit)? = shown[part]?.let {
        {
            Text(
                stringResource(it),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
        }
    }

    Dialog(
        close,
        // The whole screen. Without decorFitsSystemWindows = false, imePadding does nothing.
        DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // A dialog has its own window, which does not follow the theme by itself.
        val window = (LocalView.current.parent as DialogWindowProvider).window
        val light = !isSystemInDarkTheme()
        SideEffect {
            WindowCompat.getInsetsController(window, window.decorView).run {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        }
        TitledScreen(if (rule.id == 0L) R.string.rule_add else R.string.rule_edit, close) { modifier ->
            Column(modifier.imePadding()) {
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    Arrangement.spacedBy(8.dp),
                ) {
                    val wide = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                    val style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content)
                    Column(wide, Arrangement.spacedBy(8.dp)) {
                        Choice(
                            R.string.rule_name, draft.operator, RuleOperator.entries + null,
                            { stringResource(operatorName(it)) },
                        ) { onChange(draft.copy(operator = it)) }
                        if (draft.operator != null) {
                            OutlinedTextField(
                                draft.pattern.orEmpty(),
                                { onChange(draft.copy(pattern = it)) },
                                Modifier.fillMaxWidth(),
                                textStyle = style,
                                label = { Text(stringResource(R.string.rule_text)) },
                                supportingText = problem(Problem.PATTERN) ?: { Text(stringResource(R.string.rule_text_hint)) },
                                isError = Problem.PATTERN in shown,
                                singleLine = true,
                            )
                        }
                        Choice(
                            R.string.rule_type, draft.transactionType,
                            listOf(null) + (TransactionType.entries - TransactionType.NOT_UNDERSTOOD),
                            { stringResource(if (it == null) R.string.rule_any_type else typeName(it)) },
                        ) { onChange(draft.copy(transactionType = it)) }
                        problem(Problem.CONDITION)?.invoke()
                    }
                    PickRow(
                        R.string.card_category, CacheKind.CATEGORY, setOfNotNull(draft.categoryId), names,
                        { picking = CacheKind.CATEGORY }, { onChange(draft.copy(categoryId = null)) },
                        R.string.rule_category_gone.takeIf { it in warnings },
                    )
                    PickRow(
                        R.string.card_labels, CacheKind.LABEL, draft.labelIds, names,
                        { picking = CacheKind.LABEL }, { onChange(draft.copy(labelIds = emptySet())) },
                        R.string.rule_labels_gone.takeIf { it in warnings },
                    )
                    Column(wide, Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            draft.noteTemplate.orEmpty(),
                            { onChange(draft.copy(noteTemplate = it)) },
                            Modifier.fillMaxWidth(),
                            textStyle = style,
                            label = { Text(stringResource(R.string.card_note)) },
                            supportingText = problem(Problem.NOTE) ?: { Text(stringResource(R.string.rule_note_hint)) },
                            isError = Problem.NOTE in shown,
                            maxLines = 5,
                        )
                        problem(Problem.RESULT)?.invoke()
                    }
                    if (Problem.CONDITION !in problems && Problem.PATTERN !in problems || viewModel.needsPermission) {
                        Preview(rule, rules, names, viewModel)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(close) { Text(stringResource(R.string.cancel)) }
                    Button({
                        if (problems.isNotEmpty()) refused = true
                        else if (!saving) { // a second tap would add the rule twice
                            saving = true
                            scope.launch {
                                viewModel.save(rule)
                                close()
                            }
                        }
                    }) { Text(stringResource(R.string.edit_save)) }
                }
            }
        }
    }
    when (picking) {
        CacheKind.CATEGORY -> SinglePicker(CacheKind.CATEGORY, draft.categoryId, {
            onChange(draft.copy(categoryId = it))
            picking = null
        }, { picking = null }, pickers)
        // Without the deleted ones, which the list does not show, so they could not be unticked.
        CacheKind.LABEL -> LabelsPicker(draft.labelIds - gone(names, CacheKind.LABEL, draft.labelIds), {
            onChange(draft.copy(labelIds = it))
            picking = null
        }, { picking = null }, pickers)
        else -> {}
    }
}

/** RULE-6 */
@Composable
private fun Preview(rule: Rule, rules: List<Rule>, names: List<WalletCacheItem>, viewModel: RulesViewModel) {
    val messages = viewModel.recent
    val cards by produceState<List<ReviewCard>?>(null, rule, rules, names, messages) {
        value = messages?.let { viewModel.preview(rule, rules, names, it) }
    }
    val found = cards
    // The numbers are always 0-9, like every other number in the app.
    val text = when {
        viewModel.needsPermission -> stringResource(R.string.rule_preview_permission)
        messages == null || found == null -> return
        messages.count == 0 -> stringResource(R.string.rule_preview_empty)
        found.isEmpty() -> stringResource(R.string.rule_preview_no_match, messages.count.toString())
        else -> stringResource(R.string.rule_preview_count, found.size.toString(), messages.count.toString())
    }
    Header(R.string.rule_preview)
    Text(text, Modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite })
    if (viewModel.needsPermission) return
    for (card in found.orEmpty()) {
        ListItem(
            headlineContent = {
                Text(card.merchant?.let(BidiFormatter.getInstance()::unicodeWrap) ?: stringResource(typeName(card.type)))
            },
            supportingContent = { Column { Results(card.categoryId, card.labelIds, card.note, names) } },
            trailingContent = {
                Text(
                    displayAmount(checkNotNull(card.amountMinor), card.currency),
                    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                )
            },
        )
    }
}

private fun operatorName(operator: RuleOperator?): Int = when (operator) {
    null -> R.string.rule_any_name
    RuleOperator.EQUALS -> R.string.rule_equals
    RuleOperator.CONTAINS -> R.string.rule_contains
    RuleOperator.STARTS_WITH -> R.string.rule_starts
    RuleOperator.REGEX -> R.string.rule_regex
}

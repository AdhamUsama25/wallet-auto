package app.walletauto

import android.icu.text.ListFormatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.CacheKind
import app.walletauto.data.FeeMethod
import app.walletauto.data.FeeType
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class FeeTypesViewModel @Inject constructor(private val dao: WalletDao, private val enricher: CardEnricher) : ViewModel() {
    // Null until loaded.
    val types = dao.feeTypes().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val names = dao.walletItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    suspend fun newType() = FeeType(name = "", method = FeeMethod.PERCENTAGE, categoryId = dao.feeCategory(), order = 0)

    suspend fun save(type: FeeType) =
        enricher.changeAndRecalculate { if (type.id == 0L) addFeeType(type) else update(type) }

    fun enable(type: FeeType, enabled: Boolean) = change { enableFeeType(type.id, enabled) }
    fun move(type: FeeType, up: Boolean) = change { moveFeeType(type.id, up) }

    private fun change(change: suspend WalletDao.() -> Unit) =
        viewModelScope.launch { enricher.changeAndRecalculate(change) }
}

/** Only the body, so that the setup wizard can put its own title and buttons around it. */
@Composable
fun FeeTypesScreen(
    modifier: Modifier = Modifier,
    viewModel: FeeTypesViewModel = hiltViewModel(),
    pickers: PickerViewModel = hiltViewModel(),
) {
    /** What the open form holds. A new fee type has the ID 0. */
    var form by rememberSaveable { mutableStateOf<FeeTypeDraft?>(null) }
    var moved by remember { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()

    val types = viewModel.types.collectAsStateWithLifecycle().value ?: return
    val names = viewModel.names.collectAsStateWithLifecycle().value ?: return

    LazyColumn(modifier.fillMaxSize()) {
        item {
            Column(Modifier.padding(16.dp), Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.fee_types_why))
                Button({ scope.launch { form = FeeTypeDraft(viewModel.newType()) } }) {
                    Text(stringResource(R.string.fee_type_add))
                }
            }
        }
        itemsIndexed(types, key = { _, type -> type.id }) { index, type ->
            OrderedRow(
                index, types.lastIndex, isolate(type.name), type.id == moved, type.enabled, R.string.fee_type_enable,
                onEnable = { viewModel.enable(type, it) },
                onMove = {
                    moved = type.id
                    viewModel.move(type, up = it)
                },
                onEdit = { form = FeeTypeDraft(type) },
                Modifier.animateItem(),
            ) {
                Detail(R.string.fee_type_method, calculationOf(type))
                Detail(R.string.fee_type_auto, typesOf(type).ifEmpty { stringResource(R.string.fee_type_auto_none) })
                Detail(R.string.card_category, namesOf(names, CacheKind.CATEGORY, setOfNotNull(type.categoryId)))
                Detail(R.string.card_labels, namesOf(names, CacheKind.LABEL, type.labelIds))
                listOfNotNull(categoryWarning(type, names), labelsWarning(type, names)).forEach {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    form?.let { FeeTypeForm(it, { form = it }, names, viewModel, pickers) }
}

/** The numbers are always 0-9, like every other number in the app. */
@Composable
private fun calculationOf(type: FeeType): String = when (type.method) {
    FeeMethod.PERCENTAGE -> listOfNotNull(
        type.rate?.let { it.toPlainString() + "%" },
        type.minMinor?.let { stringResource(R.string.fee_type_at_least, formatMinor(it)) },
        type.maxMinor?.let { stringResource(R.string.fee_type_at_most, formatMinor(it)) },
    ).joinToString(" · ")
    FeeMethod.FIXED -> type.fixedMinor?.let(::formatMinor).orEmpty()
    FeeMethod.MANUAL -> stringResource(R.string.fee_type_manual)
}

@Composable
private fun typesOf(type: FeeType): String {
    val names = TransactionType.entries.filter { it in type.autoForTypes }.map { stringResource(typeName(it)) }
    return if (names.isEmpty()) "" else ListFormatter.getInstance(LocalConfiguration.current.locales[0]).format(names)
}

internal fun categoryWarning(type: FeeType, names: List<WalletCacheItem>): Int? = when {
    type.categoryId == null -> R.string.fee_type_category_missing
    gone(names, CacheKind.CATEGORY, setOf(type.categoryId)).isNotEmpty() -> R.string.fee_type_category_gone
    else -> null
}

private fun labelsWarning(type: FeeType, names: List<WalletCacheItem>): Int? =
    R.string.fee_type_labels_gone.takeIf { gone(names, CacheKind.LABEL, type.labelIds).isNotEmpty() }

/** Adds the fee type of [draft], or edits it if it has an ID. [onChange] gets null to close the form. */
@Composable
private fun FeeTypeForm(
    draft: FeeTypeDraft,
    onChange: (FeeTypeDraft?) -> Unit,
    names: List<WalletCacheItem>,
    viewModel: FeeTypesViewModel,
    pickers: PickerViewModel,
) {
    var picking by rememberSaveable { mutableStateOf<CacheKind?>(null) }
    /** Problems show from the first refused save, then follow every change. */
    var refused by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()

    val type = draft.type
    val problems = draft.problems()
    val shown = if (refused) problems else emptyMap()
    fun change(type: FeeType) = onChange(draft.copy(type = type))

    @Composable
    fun Field(part: FeeTypeDraft.Part, label: Int, value: String, suffix: String? = null, onType: (String) -> Unit) {
        val text = part == FeeTypeDraft.Part.NAME
        OutlinedTextField(
            value,
            onType,
            Modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                textDirection = if (text) TextDirection.Content else TextDirection.Ltr,
            ),
            label = { Text(stringResource(label)) },
            suffix = suffix?.let { { Text(it) } },
            supportingText = shown[part]?.let { { ProblemText(it) } },
            isError = part in shown,
            keyboardOptions = if (text) KeyboardOptions.Default else KeyboardOptions(keyboardType = KeyboardType.Decimal),
            singleLine = true,
        )
    }

    FormDialog(
        if (type.id == 0L) R.string.fee_type_add else R.string.fee_type_edit,
        valid = problems.isEmpty(),
        onRefused = {
            refused = true
            scope.launch { scroll.animateScrollTo(0) } // every field that can be wrong is at the top
        },
        onSave = { viewModel.save(draft.toFeeType()) },
        onClose = { onChange(null) },
        scroll,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
            Field(FeeTypeDraft.Part.NAME, R.string.fee_type_name, type.name) { change(type.copy(name = it)) }
            Choice(
                R.string.fee_type_method, type.method, FeeMethod.entries, { stringResource(methodName(it)) },
            ) { change(type.copy(method = it)) }
            when (type.method) {
                FeeMethod.PERCENTAGE -> {
                    Field(FeeTypeDraft.Part.RATE, R.string.fee_type_rate, draft.rate, "%") { onChange(draft.copy(rate = it)) }
                    Field(FeeTypeDraft.Part.MIN, R.string.fee_type_min, draft.min) { onChange(draft.copy(min = it)) }
                    Field(FeeTypeDraft.Part.MAX, R.string.fee_type_max, draft.max) { onChange(draft.copy(max = it)) }
                }
                FeeMethod.FIXED ->
                    Field(FeeTypeDraft.Part.FIXED, R.string.fee_value, draft.fixed) { onChange(draft.copy(fixed = it)) }
                FeeMethod.MANUAL -> {}
            }
        }
        // Without a button to clear it: every fee needs a category.
        PickRow(
            R.string.card_category, CacheKind.CATEGORY, setOfNotNull(type.categoryId), names,
            { picking = CacheKind.CATEGORY }, null, categoryWarning(type, names),
        )
        PickRow(
            R.string.card_labels, CacheKind.LABEL, type.labelIds, names,
            { picking = CacheKind.LABEL }, { change(type.copy(labelIds = emptySet())) }, labelsWarning(type, names),
        )
        Header(R.string.fee_type_auto)
        for (choice in TransactionType.entries - TransactionType.NOT_UNDERSTOOD) {
            val on = choice in type.autoForTypes
            ListItem(
                headlineContent = { Text(stringResource(typeName(choice))) },
                Modifier.toggleable(on, role = Role.Checkbox) {
                    change(type.copy(autoForTypes = if (it) type.autoForTypes + choice else type.autoForTypes - choice))
                },
                leadingContent = { Checkbox(on, null) },
            )
        }
    }
    when (picking) {
        CacheKind.CATEGORY -> SinglePicker(CacheKind.CATEGORY, type.categoryId, {
            change(type.copy(categoryId = it))
            picking = null
        }, { picking = null }, pickers)
        // Without the deleted ones, which the list does not show, so they could not be unticked.
        CacheKind.LABEL -> LabelsPicker(type.labelIds - gone(names, CacheKind.LABEL, type.labelIds), {
            change(type.copy(labelIds = it))
            picking = null
        }, { picking = null }, pickers)
        else -> {}
    }
}

private fun methodName(method: FeeMethod): Int = when (method) {
    FeeMethod.PERCENTAGE -> R.string.fee_type_percentage
    FeeMethod.FIXED -> R.string.fee_type_fixed
    FeeMethod.MANUAL -> R.string.fee_type_manual
}

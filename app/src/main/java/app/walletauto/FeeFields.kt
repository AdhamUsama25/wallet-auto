package app.walletauto

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.walletauto.data.CardFee
import app.walletauto.data.FeeType
import app.walletauto.data.PendingCard
import app.walletauto.data.TransactionType

/** The fee option of the card and of the edit screen. [fee] is what [draft] comes to. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FeeFields(
    draft: FeeDraft,
    fee: CardFee?,
    cardType: TransactionType,
    currency: String?,
    types: List<FeeType>,
    problem: Int?,
    onChange: (FeeDraft) -> Unit,
    modifier: Modifier = Modifier,
) = Column(modifier, Arrangement.spacedBy(8.dp)) {
    ListItem(
        headlineContent = { Text(stringResource(R.string.fee_add)) },
        Modifier.toggleable(draft.on, role = Role.Switch) {
            onChange(if (it) draft.turnedOn(cardType, types) else draft.copy(on = false))
        },
        supportingContent = { Text(stringResource(R.string.fee_hint)) },
        trailingContent = { Switch(draft.on, null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent), // a dialog has its own
    )
    if (!draft.on) return@Column
    val wide = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
    var choosing by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(choosing, { choosing = it }, wide) {
        OutlinedTextField(
            types.find { it.id == draft.typeId }?.name?.let(::isolate) ?: stringResource(R.string.edit_not_set),
            {},
            Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            readOnly = true,
            label = { Text(stringResource(R.string.fee_type)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(choosing) },
        )
        ExposedDropdownMenu(choosing, { choosing = false }) {
            for (type in types.filter { it.enabled }) {
                DropdownMenuItem({ Text(isolate(type.name)) }, {
                    choosing = false
                    onChange(draft.withType(type))
                })
            }
        }
    }
    OutlinedTextField(
        draft.value ?: fee?.amountMinor?.let(::formatMinor).orEmpty(),
        { onChange(draft.copy(value = it)) },
        wide,
        textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
        label = { Text(stringResource(R.string.fee_value)) },
        suffix = currency?.let { { Text(it, Modifier.padding(horizontal = 8.dp)) } },
        supportingText = problem?.let {
            { Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        },
        isError = problem != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
    )
}

/** Opened from the card. A card without a fee starts with it turned on. [currency] is what the fee is recorded in. */
@Composable
internal fun FeeDialog(
    item: PendingCard, currency: String?, types: List<FeeType>, onSave: (FeeDraft) -> Unit, onClose: () -> Unit,
) {
    val card = item.card
    var edited by rememberSaveable { mutableStateOf<FeeDraft?>(null) }
    var refused by rememberSaveable { mutableStateOf(false) }
    val draft = edited ?: item.fee.toDraft().let { if (it.on) it else it.turnedOn(card.type, types) }
    val fee = draft.applyTo(card, types, item.fee)
    val problem = draft.problem(fee)
    AlertDialog(
        onClose,
        { TextButton({ if (problem == null) onSave(draft) else refused = true }) { Text(stringResource(R.string.edit_save)) } },
        Modifier.imePadding(),
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
        title = { Text(stringResource(R.string.fee_title)) },
        text = {
            FeeFields(
                draft, fee, card.type, currency, types, problem.takeIf { refused }, { edited = it },
                Modifier.verticalScroll(rememberScrollState()),
            )
        },
        properties = DialogProperties(decorFitsSystemWindows = false), // or imePadding does nothing
    )
}

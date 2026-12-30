package app.walletauto

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.launch

/** A row of a list whose order the user decides: the rules and the fee types. */
@Composable
internal fun OrderedRow(
    index: Int,
    lastIndex: Int,
    name: String,
    /** Its new place is read out by a screen reader. */
    moved: Boolean,
    enabled: Boolean,
    /** A string resource that takes [name]. */
    enableLabel: Int,
    onEnable: (Boolean) -> Unit,
    onMove: (up: Boolean) -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
    onDelete: (() -> Unit)? = null,
    details: @Composable ColumnScope.() -> Unit,
) = Column(modifier) {
    HorizontalDivider()
    ListItem(
        headlineContent = { Text(name) },
        leadingContent = {
            val place = if (moved) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
            Text((index + 1).toString(), place, style = MaterialTheme.typography.titleMedium)
        },
        supportingContent = { Column(content = details) },
        trailingContent = {
            val description = stringResource(enableLabel, name)
            Switch(enabled, onEnable, Modifier.semantics { contentDescription = description })
        },
    )
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), Arrangement.End) {
        @Composable
        fun Action(label: Int, enabled: Boolean = true, onClick: () -> Unit) {
            val description = stringResource(R.string.card_detail, stringResource(label), name)
            TextButton(onClick, Modifier.semantics { contentDescription = description }, enabled) {
                Text(stringResource(label))
            }
        }
        Action(R.string.rule_move_up, index > 0) { onMove(true) }
        Action(R.string.rule_move_down, index < lastIndex) { onMove(false) }
        Action(R.string.review_edit, onClick = onEdit)
        if (onDelete != null) Action(R.string.token_delete, onClick = onDelete)
    }
}

/** A form over the whole screen, with Cancel and Save. [onSave] runs only if [valid], and then the form closes. */
@Composable
internal fun FormDialog(
    title: Int,
    valid: Boolean,
    onRefused: () -> Unit,
    onSave: suspend () -> Unit,
    onClose: () -> Unit,
    scroll: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) = Dialog(
    onClose,
    // The whole screen. Without decorFitsSystemWindows = false, imePadding does nothing.
    DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
) {
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // A dialog has its own window, which does not follow the theme by itself.
    val window = (LocalView.current.parent as DialogWindowProvider).window
    val light = !isSystemInDarkTheme()
    SideEffect {
        WindowCompat.getInsetsController(window, window.decorView).run {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }
    TitledScreen(title, onClose) { modifier ->
        Column(modifier.imePadding()) {
            Column(
                Modifier.weight(1f).verticalScroll(scroll).padding(vertical = 8.dp),
                Arrangement.spacedBy(8.dp),
                content = content,
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClose) { Text(stringResource(R.string.cancel)) }
                Button({
                    if (!valid) onRefused()
                    else if (!saving) { // a second tap would add it twice
                        saving = true
                        scope.launch {
                            onSave()
                            onClose()
                        }
                    }
                }) { Text(stringResource(R.string.edit_save)) }
            }
        }
    }
}

/** What is wrong with a part of a form. */
@Composable
internal fun ProblemText(text: Int) = Text(
    stringResource(text),
    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    color = MaterialTheme.colorScheme.error,
)

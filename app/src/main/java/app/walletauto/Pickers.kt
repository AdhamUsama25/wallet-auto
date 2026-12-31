package app.walletauto

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.walletauto.data.CacheKind
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltViewModel
class PickerViewModel @Inject constructor(private val dao: WalletDao, private val lists: WalletLists) : ViewModel() {
    var refreshing by mutableStateOf(false)
        private set

    /** A string resource: why the last refresh failed. */
    var problem by mutableStateOf<Int?>(null)
        private set

    fun choices(kind: CacheKind) = dao.choices(kind)

    fun refresh() {
        if (refreshing) return
        refreshing = true
        problem = null
        viewModelScope.launch {
            problem = lists.refresh().takeIf { it != TokenCheck.OK }?.message
            refreshing = false
        }
    }
}

/** A field that opens a picker, with a button to clear it unless [onRemove] is null. */
@Composable
internal fun PickRow(
    label: Int,
    kind: CacheKind,
    ids: Set<String>,
    names: List<WalletCacheItem>?,
    onOpen: () -> Unit,
    onRemove: (() -> Unit)?,
    warning: Int? = null,
) = ListItem(
    headlineContent = { Text(if (ids.isEmpty()) stringResource(R.string.edit_not_set) else namesOf(names, kind, ids)) },
    Modifier.clickable(role = Role.Button, onClick = onOpen),
    overlineContent = { Text(stringResource(label)) },
    supportingContent = warning?.let { { Text(stringResource(it), color = MaterialTheme.colorScheme.error) } },
    trailingContent = if (ids.isEmpty() || onRemove == null) null else {
        {
            val description = stringResource(R.string.edit_remove, stringResource(label))
            TextButton(onRemove, Modifier.semantics { contentDescription = description }) {
                Text(stringResource(R.string.sender_remove))
            }
        }
    },
)

/** Picks one account or category. A tap picks and closes. */
@Composable
fun SinglePicker(
    kind: CacheKind,
    selected: String?,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
    viewModel: PickerViewModel = hiltViewModel(),
) = Picker(kind, setOfNotNull(selected), { onPick(it) }, null, onDismiss, viewModel)

/** Picks any number of labels. */
@Composable
fun LabelsPicker(
    selected: Set<String>,
    onPick: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
    viewModel: PickerViewModel = hiltViewModel(),
) {
    var ticked by rememberSaveable { mutableStateOf(selected) }
    Picker(
        CacheKind.LABEL, ticked, { ticked = if (it in ticked) ticked - it else ticked + it }, { onPick(ticked) },
        onDismiss, viewModel,
    )
}

/** [onDone] is null for a single choice. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Picker(
    kind: CacheKind,
    selected: Set<String>,
    onTap: (String) -> Unit,
    onDone: (() -> Unit)?,
    onDismiss: () -> Unit,
    viewModel: PickerViewModel,
) {
    val choices by remember(kind) { viewModel.choices(kind) }.collectAsStateWithLifecycle(null)
    AlertDialog(
        onDismiss,
        { if (onDone != null) TextButton(onDone) { Text(stringResource(R.string.picker_done)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
        title = {
            Text(
                stringResource(
                    when (kind) {
                        CacheKind.ACCOUNT -> R.string.pick_account
                        CacheKind.CATEGORY -> R.string.pick_category
                        CacheKind.LABEL -> R.string.pick_labels
                    },
                ),
            )
        },
        text = {
            PullToRefreshBox(viewModel.refreshing, viewModel::refresh) {
                // A fixed height, so that an empty list can be pulled too.
                LazyColumn(Modifier.fillMaxWidth().height(400.dp)) {
                    viewModel.problem?.let {
                        item {
                            Text(
                                stringResource(it),
                                Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    if (choices?.isEmpty() == true) {
                        item { Text(stringResource(R.string.picker_empty), Modifier.padding(16.dp)) }
                    }
                    items(choices.orEmpty(), key = { it.id }) { choice ->
                        val on = choice.id in selected
                        ListItem(
                            headlineContent = { Text(isolate(choice.name)) },
                            Modifier.then(
                                if (onDone == null) Modifier.selectable(on, role = Role.RadioButton) { onTap(choice.id) }
                                else Modifier.toggleable(on, role = Role.Checkbox) { onTap(choice.id) },
                            ),
                            supportingContent = choice.currency?.let { { Text(it) } },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent), // the dialog has its own
                            leadingContent = { if (onDone == null) RadioButton(on, null) else Checkbox(on, null) },
                        )
                    }
                }
            }
        },
    )
}

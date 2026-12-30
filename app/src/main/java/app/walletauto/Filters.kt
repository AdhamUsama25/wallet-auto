package app.walletauto

import android.icu.text.DateIntervalFormat
import android.icu.util.DateInterval
import android.text.BidiFormatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.walletauto.data.CacheKind
import app.walletauto.data.CardStatus
import app.walletauto.data.PendingCard
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import java.io.Serializable
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** CARD-12: a status as the user sees it. */
enum class CardState(val label: Int, val statuses: Set<CardStatus>, val ready: Boolean? = null) {
    READY(R.string.state_ready, setOf(CardStatus.PENDING), ready = true),
    INCOMPLETE(R.string.state_incomplete, setOf(CardStatus.PENDING), ready = false),
    FAILED(R.string.state_failed, setOf(CardStatus.FAILED)),
    WAITING(R.string.state_waiting, setOf(CardStatus.QUEUED, CardStatus.SENDING, CardStatus.VERIFYING)),
    PARTIAL(R.string.state_partial, setOf(CardStatus.PARTIAL)),
}

val REVIEW_STATES = listOf(CardState.READY, CardState.INCOMPLETE)
val NOT_RECORDED_STATES = listOf(CardState.FAILED, CardState.WAITING, CardState.PARTIAL)

/** The [CardFilter.account] of the cards without one. */
const val NO_ACCOUNT = ""

/** Null means any. Serializable, so that it survives in saved instance state. */
data class CardFilter(
    val state: CardState? = null,
    val account: String? = null,
    val type: TransactionType? = null,
    /** The first and the last day, both included. */
    val dates: Pair<LocalDate, LocalDate>? = null,
) : Serializable {
    val on get() = this != CardFilter()
}

/** [filter] is the one that gave [cards]: right after a change it is still the previous one. */
data class FilteredCards(val cards: List<PendingCard>, val filter: CardFilter)

/** Newest first. [states] are those of the screen, for when the user picked none of them. */
fun WalletDao.cards(filter: CardFilter, states: List<CardState>): Flow<FilteredCards> {
    val times = filter.dates?.let { (from, to) -> timesOf(from, to) }
    return cards(
        statusesOf(filter.state?.let(::listOf) ?: states), filter.state?.ready, filter.account, filter.type,
        times?.first ?: Long.MIN_VALUE, times?.last ?: Long.MAX_VALUE,
    ).map { FilteredCards(it, filter) }
}

fun statusesOf(states: List<CardState>): Set<CardStatus> = states.flatMapTo(mutableSetOf()) { it.statuses }

/** Every moment of these days here. Not 24 hours a day: some are longer or shorter, and may not start at midnight. */
internal fun timesOf(from: LocalDate, to: LocalDate, zone: ZoneId = ZoneId.systemDefault()): LongRange =
    from.atStartOfDay(zone).toInstant().toEpochMilli()..<to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

/** For the Review and Not recorded screens. [accounts] are those that the cards of the screen have. */
@Composable
fun FilterBar(
    filter: CardFilter,
    states: List<CardState>,
    accounts: List<String>,
    names: List<WalletCacheItem>?,
    count: Int,
    onChange: (CardFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    var choosingDates by rememberSaveable { mutableStateOf(false) }
    FlowRow(modifier, Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        ChoiceChip(R.string.filter_status, filter.state, states, { stringResource(it.label) }) {
            onChange(filter.copy(state = it))
        }
        ChoiceChip(
            R.string.card_account, filter.account, (listOf(NO_ACCOUNT) + accounts + listOfNotNull(filter.account)).distinct(),
            { if (it == NO_ACCOUNT) stringResource(R.string.filter_no_account) else namesOf(names, CacheKind.ACCOUNT, setOf(it)) },
        ) { onChange(filter.copy(account = it)) }
        ChoiceChip(R.string.edit_type, filter.type, TransactionType.entries, { stringResource(typeName(it)) }) {
            onChange(filter.copy(type = it))
        }
        Chip(R.string.filter_date, filter.dates?.let { (from, to) -> displayDates(from, to) }, choosingDates) {
            choosingDates = true
        }
        if (filter.on) {
            Text(
                stringResource(R.string.filter_count, count.toString()),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton({ onChange(CardFilter()) }) { Text(stringResource(R.string.filter_clear)) }
        }
    }
    if (choosingDates) {
        DatesDialog(filter.dates, {
            onChange(filter.copy(dates = it))
            choosingDates = false
        }) { choosingDates = false }
    }
}

/** A chip with a menu of [choices] and "Any", which is null. */
@Composable
private fun <T : Any> ChoiceChip(
    label: Int, value: T?, choices: List<T>, name: @Composable (T) -> String, onPick: (T?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Chip(label, value?.let { name(it) }, expanded) { expanded = true }
        DropdownMenu(expanded, { expanded = false }) {
            for (choice in listOf(null) + choices) {
                val on = choice == value
                DropdownMenuItem(
                    { Text(if (choice == null) stringResource(R.string.filter_any) else name(choice)) },
                    {
                        expanded = false
                        onPick(choice)
                    },
                    Modifier.semantics {
                        role = Role.RadioButton
                        selected = on
                    },
                    leadingIcon = { RadioButton(on, null) },
                )
            }
        }
    }
}

/** Shows [label], or [value] once there is one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Chip(label: Int, value: String?, expanded: Boolean, onClick: () -> Unit) {
    val name = stringResource(label)
    val shown = value?.let(BidiFormatter.getInstance()::unicodeWrap)
    val description = if (shown == null) name else stringResource(R.string.card_detail, name, shown)
    FilterChip(
        value != null,
        onClick,
        {
            Text(
                shown ?: name,
                Modifier.widthIn(max = 200.dp).padding(vertical = 4.dp).semantics { contentDescription = description },
                overflow = TextOverflow.Ellipsis,
                maxLines = 1,
            )
        },
        Modifier.semantics { role = Role.DropdownList },
        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded, Modifier.size(FilterChipDefaults.IconSize)) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DatesDialog(
    dates: Pair<LocalDate, LocalDate>?, onPick: (Pair<LocalDate, LocalDate>?) -> Unit, onClose: () -> Unit,
) {
    val state = rememberDateRangePickerState(dates?.first?.toPicker(), dates?.second?.toPicker())
    val from = state.selectedStartDateMillis?.let(::fromPicker)
    val to = state.selectedEndDateMillis?.let(::fromPicker)
    DatePickerDialog(
        onClose,
        {
            TextButton({ onPick(from!! to to!!) }, enabled = from != null && to != null) {
                Text(stringResource(R.string.picker_done))
            }
        },
        dismissButton = {
            if (dates != null) TextButton({ onPick(null) }) { Text(stringResource(R.string.filter_any)) }
            TextButton(onClose) { Text(stringResource(R.string.cancel)) }
        },
    ) {
        val shown = when {
            from == null -> stringResource(R.string.filter_choose_dates)
            to == null -> displayDates(from, from) + " – …"
            else -> displayDates(from, to)
        }
        // The picker's own headline puts the two dates side by side, which breaks them up in a large font.
        DateRangePicker(state, Modifier.weight(1f), title = null, headline = {
            Text(
                shown,
                Modifier.padding(start = 24.dp, top = 16.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleLarge,
            )
        })
    }
}

/** The date picker works in midnights UTC, wherever the phone is. */
private fun LocalDate.toPicker() = toEpochDay() * 1.days.inWholeMilliseconds
internal fun fromPicker(time: Long) = LocalDate.ofEpochDay(Math.floorDiv(time, 1.days.inWholeMilliseconds))

/** Such as "Dec 3 – 9, 2026", in the app's language. */
@Composable
private fun displayDates(from: LocalDate, to: LocalDate): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(from, to, locale) {
        fun noon(date: LocalDate) = date.atTime(LocalTime.NOON).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val digits = Locale.Builder().setLocale(locale).setUnicodeLocaleKeyword("nu", "latn").build() // like displayTime
        DateIntervalFormat.getInstance("yMMMd", digits).format(DateInterval(noon(from), noon(to)))
    }
}

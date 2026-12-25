package dev.warden.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.warden.data.SystemUsage
import dev.warden.data.UsageStore
import dev.warden.design.Radii
import dev.warden.design.Spacing
import dev.warden.design.Tile
import dev.warden.design.Warden
import dev.warden.design.formatBytes
import dev.warden.design.tabular
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.math.sqrt
import java.time.format.TextStyle as DateStyle
import dev.warden.design.R as DesignR

/** Round calendar button beside the range control: lime while a day is shown or the calendar is open. */
@Composable
internal fun CalendarButton(active: Boolean, onClick: () -> Unit) {
    val c = Warden.colors
    val description = stringResource(R.string.data_pick_day)
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(if (active) c.primary else c.surfaceVariant)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(DesignR.drawable.ph_calendar_blank), null, Modifier.size(20.dp), tint = if (active) c.onPrimary else c.text)
    }
}

/** The picked day, big, with a step back and forward. Tapping the date reopens the calendar. */
@Composable
internal fun DayStepper(day: Long, onDay: (Long) -> Unit, onOpenCalendar: () -> Unit) {
    val c = Warden.colors
    val date = day.toDate()
    val first = UsageStore.keptSince.toDate()
    val locale = Locale.getDefault()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        StepArrow(back = true, enabled = date > first, R.string.data_day_previous) { onDay(date.minusDays(1).toMillis()) }
        Column(
            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(Radii.small)).clickable(onClick = onOpenCalendar),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(date.dayOfWeek.getDisplayName(DateStyle.FULL, locale).uppercase(locale), style = Warden.type.caption, color = c.muted)
            Text(date.format(DateTimeFormatter.ofPattern(pattern("MMMMdy"), locale)), style = Warden.type.title.tabular())
        }
        // Forward past yesterday lands on today, which the caller shows as the Today range.
        StepArrow(back = false, enabled = date < LocalDate.now(), R.string.data_day_next) { onDay(date.plusDays(1).toMillis()) }
    }
}

/**
 * A month of days, from the first one Warden has saved to today. Each day carries a small bar for the data it used (square
 * root scaled, so light days still show), so heavy days stand out before you tap them.
 */
@Composable
internal fun DayCalendar(selected: Long?, onPick: (Long) -> Unit) {
    val c = Warden.colors
    val context = LocalContext.current
    val locale = Locale.getDefault()
    val today = LocalDate.now()
    val first = minOf(UsageStore.keptSince.toDate(), today)
    var month by rememberSaveable { mutableStateOf(YearMonth.from(selected?.toDate() ?: today)) }
    val usage by produceState(emptyMap<Long, Long>(), month) {
        value = SystemUsage.daily(context, month.atDay(1).toMillis(), month.plusMonths(1).atDay(1).toMillis())
    }
    val peak = (usage.values.maxOrNull() ?: 0L).coerceAtLeast(1L)

    Tile(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(month.format(DateTimeFormatter.ofPattern(pattern("MMMMy"), locale)), Modifier.weight(1f), style = Warden.type.title)
            StepArrow(back = true, enabled = month > YearMonth.from(first), R.string.data_month_previous) { month = month.minusMonths(1) }
            StepArrow(back = false, enabled = month < YearMonth.from(today), R.string.data_month_next) { month = month.plusMonths(1) }
        }
        val firstDay = WeekFields.of(locale).firstDayOfWeek
        Row {
            repeat(DAYS_IN_WEEK) { i ->
                Text(
                    firstDay.plus(i.toLong()).getDisplayName(DateStyle.NARROW, locale),
                    Modifier.weight(1f),
                    style = Warden.type.caption,
                    color = c.muted,
                    textAlign = TextAlign.Center,
                )
            }
        }
        val lead = (month.atDay(1).dayOfWeek.value - firstDay.value + DAYS_IN_WEEK) % DAYS_IN_WEEK
        val weeks = (lead + month.lengthOfMonth() + DAYS_IN_WEEK - 1) / DAYS_IN_WEEK
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            repeat(weeks) { w ->
                Row {
                    repeat(DAYS_IN_WEEK) { d ->
                        val n = w * DAYS_IN_WEEK + d - lead + 1
                        if (n in 1..month.lengthOfMonth()) {
                            val date = month.atDay(n)
                            val millis = date.toMillis()
                            DayCell(
                                date,
                                usage[millis],
                                peak,
                                selected = millis == selected,
                                today = date == today,
                                enabled = date in first..today,
                            ) { onPick(millis) }
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        Text(stringResource(R.string.data_calendar_hint), style = Warden.type.label, color = c.muted)
    }
}

@Composable
private fun RowScope.DayCell(
    date: LocalDate,
    bytes: Long?,
    peak: Long,
    selected: Boolean,
    today: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val c = Warden.colors
    val shape = RoundedCornerShape(Radii.small)
    val description = date.format(DateTimeFormatter.ofPattern(pattern("MMMMd"), Locale.getDefault())) +
        (bytes?.let { ", " + formatBytes(it) } ?: "")
    Column(
        Modifier
            .weight(1f)
            .height(CELL_HEIGHT)
            .clip(shape)
            .then(
                when {
                    selected -> Modifier.background(c.primary)
                    today -> Modifier.border(1.dp, c.outline, shape)
                    else -> Modifier
                },
            )
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .semantics {
                contentDescription = description
                this.selected = selected
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            date.dayOfMonth.toString(),
            style = Warden.type.body.copy(fontWeight = if (selected || today) FontWeight.Medium else FontWeight.Normal).tabular(),
            color = if (selected) c.onPrimary else c.text,
        )
        Spacer(Modifier.height(Spacing.xs))
        // Usage bar: empty track on days with nothing recorded, so the grid keeps its rhythm.
        val share = if (bytes != null && bytes > 0) sqrt(bytes.toFloat() / peak).coerceIn(MIN_BAR, 1f) else 0f
        val ink = if (selected) c.onPrimary else c.accentInk
        Box(
            Modifier
                .width(BAR_WIDTH)
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(if (selected) c.onPrimary.copy(alpha = 0.2f) else c.surfaceVariant),
        ) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(share).background(ink))
        }
    }
}

@Composable
private fun StepArrow(back: Boolean, enabled: Boolean, label: Int, onClick: () -> Unit) {
    val c = Warden.colors
    val description = stringResource(label)
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(DesignR.drawable.ph_caret_right),
            null,
            Modifier.size(20.dp).rotate(if (back) 180f else 0f),
            tint = if (enabled) c.text else c.muted.copy(alpha = DISABLED_ALPHA),
        )
    }
}

private fun pattern(skeleton: String) = android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), skeleton)

private fun Long.toDate(): LocalDate = Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).toLocalDate()

private fun LocalDate.toMillis(): Long = atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

private const val DAYS_IN_WEEK = 7
private const val DISABLED_ALPHA = 0.35f
private const val MIN_BAR = 0.08f
private val CELL_HEIGHT = 52.dp
private val BAR_WIDTH = 20.dp

package dev.warden.dashboard

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.warden.data.AppTotals
import dev.warden.data.History
import dev.warden.data.Range
import dev.warden.data.UsageStore
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import dev.warden.design.Motion
import dev.warden.design.BarSpacer
import dev.warden.design.IconBadge
import dev.warden.design.Radii
import dev.warden.design.SectionLabel
import dev.warden.design.SegmentedControl
import dev.warden.design.Spacing
import dev.warden.design.Tile
import dev.warden.design.Warden
import dev.warden.design.formatBytes
import dev.warden.design.tabular
import dev.warden.rules.Trackers
import androidx.compose.runtime.produceState
import java.text.NumberFormat
import dev.warden.rules.Blocklists
import androidx.compose.foundation.layout.Spacer
import dev.warden.rules.Owners
import dev.warden.rules.PLAY_BUILD
import dev.warden.rules.Routing
import dev.warden.rules.Route
import dev.warden.rules.appsOn
import dev.warden.rules.summarizeTrackers
import dev.warden.design.R as DesignR

/** Home's tools. Each is a box on Home and a screen of its own; new tools add an entry here. */
internal enum class Tool(@StringRes val title: Int, @DrawableRes val icon: Int) {
    Trackers(R.string.tool_trackers, DesignR.drawable.ph_eye_slash_light),
    Data(R.string.tool_data, DesignR.drawable.ph_cell_signal_full),
    Vpn(R.string.tool_vpn, DesignR.drawable.ph_lock_key_light),
    Blocklists(R.string.tool_blocklists, DesignR.drawable.ph_shield_check),
}

/** Headline numbers for every tool over one range, from saved history. */
private class ToolData(
    val all: List<AppTotals>,
    val domains: List<String>,
)

@Composable
private fun toolData(range: Range): ToolData {
    val all by remember(range) { History.apps(range, limit = MAX_APPS) }.collectAsState(emptyList())
    val domains by remember(range) { History.domains(range) }.collectAsState(emptyList())
    return ToolData(all, domains)
}

/** Tool boxes, two to a row (2×2), kept short. */
@Composable
internal fun ToolsGrid(range: Range, vpnCountry: suspend (ip: String) -> String?, onOpen: (Tool) -> Unit) {
    val d = toolData(range)
    val trackers = remember(d.domains) { summarizeTrackers(d.domains) }
    val (access, _) = rememberUsageAccess()
    val usage = systemApps(range, access) ?: d.all.asUsage().takeUnless { access } // null while Android's counters load
    val dataText = usage?.let { u -> formatBytes(u.sumOf { it.total }) } ?: "…"
    val values = mapOf(
        Tool.Trackers to (
            trackers.trackers.toString() to
                pluralStringResource(R.plurals.dashboard_n_companies, trackers.companies, trackers.companies)
            ),
        Tool.Data to (dataText to stringResource(if (access) R.string.tool_data_box_system else R.string.tool_data_box)),
        Tool.Vpn to vpnBox(vpnCountry),
        Tool.Blocklists to blocklistBox(),
    )
    val p = Warden.colors.palette
    val hues = listOf(Warden.colors.blocked, p[0], p[3], p[4])
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Tool.entries.filter { it != Tool.Blocklists || !PLAY_BUILD }.chunked(PER_ROW).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                row.forEach { tool ->
                    val (value, caption) = values.getValue(tool)
                    ToolBox(tool, hues[tool.ordinal % hues.size], value, caption, Modifier.weight(1f)) { onOpen(tool) }
                }
                repeat(PER_ROW - row.size) { Spacer(Modifier.weight(1f)) } // a short last row keeps box widths
            }
        }
    }
}

/** The blocklists box: how many lists are on, and how many domains they hold. */
@Composable
private fun blocklistBox(): Pair<String, String> {
    val states by Blocklists.states.collectAsState()
    val on = states.values.filter { it.enabled }
    if (on.isEmpty()) return stringResource(R.string.tool_vpn_off) to stringResource(R.string.tool_bl_none)
    val domains = on.sumOf { it.entries }
    val count = NumberFormat.getIntegerInstance().format(domains)
    return on.size.toString() to pluralStringResource(R.plurals.tool_bl_domains, domains, count)
}

/** The VPN box: the ticked server (or Off), and who uses it. */
@Composable
private fun vpnBox(vpnCountry: suspend (ip: String) -> String?): Pair<String, String> {
    val servers by Routing.servers.collectAsState()
    val selected by Routing.selected.collectAsState()
    val routes by Routing.routes.collectAsState()
    val all by Routing.vpnForAll.collectAsState()
    val server = servers.firstOrNull { it.id == selected }
        ?: return stringResource(R.string.tool_vpn_off) to stringResource(R.string.tool_vpn_add)
    val installed by Owners.installed.collectAsState()
    val apps = routes.appsOn(Route.Vpn, installed).size
    // The server's flag before its name, from its IP (offline lookup).
    val iso by produceState<String?>(null, server.config.endpoint) { value = vpnCountry(server.config.endpoint) }
    val flag = iso?.let(::flagEmoji)
    return (if (flag != null) "$flag ${server.name}" else server.name) to if (all) {
        stringResource(R.string.tool_vpn_all)
    } else {
        pluralStringResource(R.plurals.tool_vpn_apps, apps, apps)
    }
}

@Composable
private fun ToolBox(tool: Tool, hue: Color, value: String, caption: String, modifier: Modifier, onClick: () -> Unit) {
    val c = Warden.colors
    Column(
        modifier
            .aspectRatio(1.7f)
            .clip(RoundedCornerShape(Radii.medium))
            .background(hue.copy(alpha = if (c.isDark) 0.22f else 0.13f))
            .clickable(onClick = onClick)
            .padding(Spacing.m),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(tool.icon), null, Modifier.size(16.dp), tint = hue)
            Text(
                stringResource(tool.title).uppercase(),
                Modifier.weight(1f).padding(start = Spacing.xs),
                style = Warden.type.caption,
                color = c.muted,
                maxLines = 1,
            )
        }
        Column {
            Text(value, style = Warden.type.title.tabular(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(caption, style = Warden.type.label, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A tool's own screen: range, a one-line answer, then the apps (or companies) behind it. */
@Composable
internal fun ToolScreen(
    tool: Tool,
    initialRange: Range,
    appLabel: (Int) -> String,
    appIcon: (Int) -> ImageBitmap?,
    onOpenApp: (Int) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val c = Warden.colors
    var picked by rememberSaveable { mutableStateOf(initialRange) }
    // Data comes from Android's counters when Usage access is on (works with Warden off), else Warden's own history.
    val (access, requestAccess) = rememberUsageAccess()
    // A year and "since install" only exist in Android's counters (kept by UsageStore); history keeps 30 days.
    val ranges = if (tool == Tool.Data && access) Range.entries else Range.entries.take(SHORT_RANGES)
    val range = if (picked in ranges) picked else Range.Month
    // One calendar day instead of a range (Android's counters only).
    var pickedDay by rememberSaveable { mutableStateOf<Long?>(null) }
    var calendarOpen by rememberSaveable { mutableStateOf(false) }
    val day = pickedDay.takeIf { tool == Tool.Data && access }
    val d = toolData(range)
    val system = systemApps(range, access, day)
    val usage = remember(access, system, d.all) { if (access) system.orEmpty() else d.all.asUsage() }
    val rows = remember(tool, usage) { rows(tool, usage) }
    val most = rows.maxOfOrNull { it.value }?.coerceAtLeast(1f) ?: 1f

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onBack),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            ) {
                Icon(
                    painterResource(DesignR.drawable.ph_arrow_left),
                    stringResource(R.string.tool_back),
                    Modifier.size(20.dp),
                    tint = c.text,
                )
                SectionLabel(stringResource(R.string.dashboard_title))
            }
        }
        item {
            Text(stringResource(tool.title), style = Warden.type.headline)
            Text(stringResource(about(tool)), style = Warden.type.body, color = c.muted)
        }
        item {
            val days = tool == Tool.Data && access
            // Today is already a range; picking it (or stepping onto it) shows it as one.
            val pickDay: (Long) -> Unit = { new ->
                calendarOpen = false
                if (new >= UsageStore.dayStart(System.currentTimeMillis())) {
                    picked = Range.Today
                    pickedDay = null
                } else {
                    pickedDay = new
                }
            }
            Column(Modifier.padding(vertical = Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    SegmentedControl(
                        // Five options need the short words to fit beside the calendar button.
                        ranges.map { stringResource(if (days) shortRangeLabel(it) else rangeLabel(it)) },
                        if (day != null) -1 else range.ordinal, // -1: no segment while a day is shown
                        {
                            picked = ranges[it]
                            pickedDay = null
                            calendarOpen = false
                        },
                        Modifier.weight(1f),
                    )
                    if (days) CalendarButton(active = calendarOpen || day != null) { calendarOpen = !calendarOpen }
                }
                if (days) {
                    val reduceMotion = Warden.reduceMotion
                    AnimatedVisibility(
                        calendarOpen,
                        enter = if (reduceMotion) EnterTransition.None else expandVertically(Motion.emphasized(Motion.LONG)) + fadeIn(),
                        exit = if (reduceMotion) ExitTransition.None else shrinkVertically(Motion.emphasized(Motion.MEDIUM)) + fadeOut(),
                    ) {
                        DayCalendar(day, pickDay)
                    }
                    if (day != null && !calendarOpen) DayStepper(day, pickDay) { calendarOpen = true }
                }
            }
        }
        if (tool == Tool.Data && !access) item { UsageAccessCard(requestAccess) }
        if (tool == Tool.Data && rows.isNotEmpty()) item { DataOverview(usage, range, system = access, day = day) }
        if (tool == Tool.Trackers) {
            item { TrackerCompanies(d.domains, range) }
        } else if (access && system == null) {
            Unit // still loading: neither the old range's numbers nor "nothing yet"
        } else if (rows.isEmpty()) {
            item { Text(stringResource(R.string.tool_empty), style = Warden.type.body, color = c.muted) }
        } else {
            itemsIndexed(rows, key = { _, r -> r.uid }) { i, r ->
                AppRow(r, appLabel, appIcon, c.palette[i % c.palette.size], r.value / most) { onOpenApp(r.uid) }
            }
        }
        item { BarSpacer() }
    }
}

private class AppLine(val uid: Int, val value: Float, val usage: Usage)

private fun rows(tool: Tool, usage: List<Usage>): List<AppLine> = when (tool) {
    Tool.Trackers -> emptyList()
    Tool.Data -> usage.map { AppLine(it.uid, it.total.toFloat(), it) }.filter { it.value > 0 }
    Tool.Vpn, Tool.Blocklists -> emptyList() // have their own screens
}.sortedByDescending { it.value }

@Composable
private fun AppRow(
    r: AppLine,
    appLabel: (Int) -> String,
    appIcon: (Int) -> ImageBitmap?,
    hue: Color,
    share: Float,
    onClick: () -> Unit,
) {
    val c = Warden.colors
    Tile(Modifier.fillMaxWidth(), onClick = onClick) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalAlignment = Alignment.CenterVertically) {
            val icon = appIcon(r.uid)
            if (icon != null) Image(icon, null, Modifier.size(36.dp)) else IconBadge(DesignR.drawable.ph_squares_four, hue)
            Column(Modifier.weight(1f)) {
                Text(appLabel(r.uid), style = Warden.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                UsageCaption(r.usage)
            }
            Text(formatBytes(r.usage.total), style = Warden.type.body.copy(fontWeight = FontWeight.Medium).tabular())
            Icon(painterResource(DesignR.drawable.ph_caret_right), null, Modifier.size(16.dp), tint = c.muted)
        }
        Box(Modifier.fillMaxWidth().height(4.dp).background(c.surfaceVariant, RoundedCornerShape(2.dp))) {
            Box(Modifier.fillMaxWidth(share.coerceIn(0f, 1f)).fillMaxHeight().background(hue, RoundedCornerShape(2.dp)))
        }
    }
}

/**
 * Wi-Fi and mobile on their own lines (Android's counters), the amounts lined up in one column so they
 * compare at a glance; or sent / received on one line (Warden's own history).
 */
@Composable
private fun UsageCaption(u: Usage) {
    val style = Warden.type.label.tabular()
    val color = Warden.colors.muted
    if (u.wifi == null || u.mobile == null) {
        Text(stringResource(R.string.tool_data_caption, formatBytes(u.up), formatBytes(u.down)), style = style, color = color, maxLines = 1)
        return
    }
    listOf(R.string.tool_data_wifi to u.wifi, R.string.tool_data_mobile to u.mobile).forEach { (label, bytes) ->
        Row {
            Text(stringResource(label), Modifier.width(CAPTION_LABEL_WIDTH), style = style, color = color, maxLines = 1)
            Text(formatBytes(bytes), style = style, color = color, maxLines = 1)
        }
    }
}

private val CAPTION_LABEL_WIDTH = 56.dp
private const val SHORT_RANGES = 3 // Today, Week, Month

/** Every company seen, with what it does and which of its domains were contacted. */
@Composable
private fun TrackerCompanies(domains: List<String>, range: Range) {
    val c = Warden.colors
    val t = remember(domains) { summarizeTrackers(domains) }
    val byCompany =
        remember(domains) { domains.filter { Trackers.lookup(it) != null }.groupBy { Trackers.lookup(it)!!.company } }
    val period = stringResource(period(range))
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Text(
            if (t.trackers == 0) {
                stringResource(R.string.dashboard_trackers_none, period)
            } else {
                stringResource(
                    R.string.dashboard_trackers_sentence,
                    pluralStringResource(R.plurals.dashboard_n_trackers, t.trackers, t.trackers),
                    pluralStringResource(R.plurals.dashboard_n_companies, t.companies, t.companies),
                    period,
                )
            },
            style = Warden.type.title,
        )
        t.byCompany.forEach { (company, categories) ->
            Tile(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(company, Modifier.weight(1f), style = Warden.type.body.copy(fontWeight = FontWeight.Medium))
                    Text(categories.joinToString(" · "), style = Warden.type.label, color = c.muted)
                }
                HorizontalDivider(color = c.outline)
                byCompany[company].orEmpty().sorted().forEach {
                    Text(it, style = Warden.type.label, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@StringRes
private fun about(tool: Tool): Int = when (tool) {
    Tool.Trackers -> R.string.tool_trackers_about
    Tool.Data -> R.string.tool_data_about
    Tool.Vpn -> R.string.tool_vpn
    Tool.Blocklists -> R.string.tool_blocklists
}

private const val MAX_APPS = 500

private const val PER_ROW = 2

/** Flag emoji from a two-letter country code; null for anything else. */
private fun flagEmoji(iso: String): String? {
    val code = iso.uppercase()
    if (code.length != 2 || !code.all { it in 'A'..'Z' }) return null
    return code.map { String(Character.toChars(REGIONAL_A + (it - 'A'))) }.joinToString("")
}

private const val REGIONAL_A = 0x1F1E6

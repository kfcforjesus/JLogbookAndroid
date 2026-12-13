package com.example.jlogbook

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset.UTC
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

@Composable private fun <T> metricResult(vararg inputs: Any?, build: () -> T): T? {
    val request = remember(*inputs) { Any() }
    return key(request) { produceState<T?>(null) { value = withContext(Dispatchers.Default) { build() } }.value }
}

private val LocalMetricPulse = staticCompositionLocalOf<State<Float>?> { null }

@Composable private fun MetricLoading(isLoading: Boolean, content: @Composable () -> Unit) {
    val alpha = if (isLoading) {
        val animation = rememberInfiniteTransition(label = "Loading metric values")
        animation.animateFloat(0.13f, 0.32f, infiniteRepeatable(tween(850), RepeatMode.Reverse), label = "Pulse")
    } else null
    CompositionLocalProvider(LocalMetricPulse provides alpha, content = content)
}

@Composable private fun MetricPlaceholder(modifier: Modifier = Modifier, height: Dp = 12.dp) {
    val tint = PaletteNow.current.tint
    val pulse = LocalMetricPulse.current
    Canvas(modifier.fillMaxWidth().height(height)) {
        drawRoundRect(tint.copy(alpha = pulse?.value ?: 0.20f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(minOf(size.height / 2, 6.dp.toPx())))
    }
}

@Composable private fun MetricChartPlaceholder(height: Dp = 144.dp) {
    val heights = listOf(0.28f, 0.48f, 0.37f, 0.59f, 0.46f, 0.69f, 0.56f, 0.82f, 0.72f)
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(Modifier.fillMaxWidth().height(height - 20.dp), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.Bottom) {
            heights.forEach { fraction -> MetricPlaceholder(Modifier.weight(1f), (height - 20.dp) * fraction) }
        }
        HorizontalDivider(color = PaletteNow.current.border)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            repeat(4) { MetricPlaceholder(Modifier.width(20.dp), 6.dp) }
        }
    }
}

@Composable private fun MetricBreakdownPlaceholder() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            MetricPlaceholder(Modifier.width(110.dp))
            MetricPlaceholder(Modifier.width(48.dp))
        }
        MetricPlaceholder(height = 6.dp)
    }
}

@Composable private fun MetricValue(label: String, value: String?, inset: Boolean = false) {
    if (value != null) ValueRow(label, value, inset = inset) else {
        val p = PaletteNow.current
        Row(
            Modifier.fillMaxWidth().then(if (inset) Modifier.background(p.inset, RoundedCornerShape(9.dp)).padding(11.dp)
                else Modifier.padding(vertical = 4.dp)),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Txt(label, 13, Modifier.weight(1f), color = p.muted)
            MetricPlaceholder(Modifier.width(54.dp))
        }
    }
}

internal data class Period(val kind: String = "All time", val year: Int = LocalDate.now().year, val month: Int = LocalDate.now().monthValue) {
    fun accepts(day: LocalDate?, today: LocalDate) = when (kind) {
        "Year" -> day?.year == year
        "Month" -> day?.year == year && day.monthValue == month
        "Last 6 months" -> day != null && day in today.minusMonths(6)..today
        else -> true
    }
    val title get() = when (kind) {
        "Year" -> "$year logbook"
        "Month" -> YearMonth.of(year, month).format(DateTimeFormatter.ofPattern("MMM yyyy")) + " logbook"
        "Last 6 months" -> "Last 6 months"
        else -> "All-time logbook"
    }
}

internal data class Balance(val aircraft: List<JSONObject>, val simulator: List<JSONObject>) {
    val credits get() = aircraft.flatMap { it.list("credits") }
    val day get() = credits.sumOf { it.whole("dayMinutes") }
    val night get() = credits.sumOf { it.whole("nightMinutes") }
    val instrument get() = aircraft.sumOf { it.whole("instrumentMinutes") }
    val sim get() = simulator.sumOf { it.whole("minutes") }
    fun byType() = aircraft.groupBy { aircraftName(it.text("type")) }.mapValues { (_, items) ->
        items.sumOf { item -> item.list("credits").sumOf { it.whole("dayMinutes") + it.whole("nightMinutes") } }
    }
}
internal fun balance(book: JSONObject, period: Period, group: JSONObject? = null): Balance {
    if (period.kind != "All time" || group?.let { it.text("capacity").isNotBlank() ||
            it.optBoolean("nightOnly") || it.optBoolean("approachesOnly") } == true) return Balance(emptyList(), emptyList())
    val source = book.objectValue("openingBalance")
    val type = group?.text("aircraft").orEmpty()
    fun included(item: JSONObject) = type.isBlank() || aircraftName(item.text("type")).equals(type, true)
    return Balance(source.list("aircraft").filter(::included), source.list("simulators").filter(::included))
}

private data class Totals(val flights: List<Entry>, val simulator: List<Entry>, val opening: Balance) {
    val block get() = flights.sumOf { it.block } + opening.day + opening.night
    val day get() = flights.sumOf { flight -> flight.night?.let { flight.block - it } ?: 0 } + opening.day
    val night get() = flights.sumOf { it.night ?: 0 } + opening.night
    val instrument get() = flights.sumOf { it.instrument } + opening.instrument
    val simulatorInstrument get() = simulator.sumOf { it.instrument } + opening.sim
    val simulatorTime get() = simulator.sumOf { it.block } + flights.sumOf { it.details.objectValue("logTen").whole("simulatorMinutes") } + opening.sim
    val crossCountry get() = flights.sumOf { flight -> flight.allocations.values.sumOf { it.whole("crossCountryMinutes") } }
    val commandCross get() = flights.sumOf { flight -> listOf("pic", "picus").sumOf { flight.allocations[it]?.whole("crossCountryMinutes") ?: 0 } }
    val nonDualNight get() = capacities.keys.filter { it != "dual" }.sumOf(::nightTime)
    fun credit(key: String) = flights.sumOf { it.allocations[key]?.whole("minutes") ?: 0 } +
        opening.credits.filter { it.text("capacity") == key }.sumOf { it.whole("dayMinutes") + it.whole("nightMinutes") }
    fun nightTime(key: String) = flights.sumOf { flightNightCredit(it, it.allocations[key]) ?: 0 } +
        opening.credits.filter { it.text("capacity") == key }.sumOf { it.whole("nightMinutes") }
    fun condition(engine: String, role: String, night: Boolean): Int {
        val recorded = flights.filter { flight -> engine == flight.engine }.sumOf { item ->
            val allocation = item.allocations[role]
            val dark = flightNightCredit(item, allocation)
            val total = allocation?.whole("minutes") ?: 0
            if (night) dark ?: 0 else if (dark != null) total - dark else if (item.conditions == "day") total else 0
        }
        return recorded + opening.aircraft.filter { it.text("engine") == engine }.flatMap { it.list("credits") }
            .filter { it.text("capacity") == role }.sumOf { it.whole(if (night) "nightMinutes" else "dayMinutes") }
    }
}

private fun flightNightCredit(entry: Entry, credit: JSONObject?): Int? {
    val total = credit?.whole("minutes") ?: return null
    return credit.number("nightMinutes")?.toInt() ?: when (entry.conditions) {
        "day" -> 0
        "night" -> total
        else -> entry.night.takeIf { total == entry.block }
    }
}

internal val presets = listOf(
    json("id" to "00000000-0000-4000-8000-000000000001", "name" to "ATPL(A) experience", "folder" to "Career"),
    json("id" to "00000000-0000-4000-8000-000000000002", "name" to "PIC flights", "folder" to "Career", "capacity" to "pic"),
    json("id" to "00000000-0000-4000-8000-000000000003", "name" to "Instrument approaches", "folder" to "Recency evidence", "approachesOnly" to true),
    json("id" to "00000000-0000-4000-8000-000000000004", "name" to "Night flying", "folder" to "Recency evidence", "nightOnly" to true)
)
private fun applies(entry: Entry, group: JSONObject?): Boolean {
    if (group == null) return true
    val selectedType = group.text("aircraft")
    val capacity = group.text("capacity")
    return (selectedType.isBlank() || entry.type.equals(selectedType, true)) &&
        (capacity.isBlank() || (entry.allocations[capacity]?.whole("minutes") ?: 0) > 0) &&
        (!group.optBoolean("nightOnly") || if (entry.simulator) entry.conditions in listOf("night", "both") else (entry.night ?: 0) > 0) &&
        (!group.optBoolean("approachesOnly") || !entry.simulator && entry.details.optBoolean("instrumentApproachConducted"))
}

private fun compute(entries: List<Entry>, book: JSONObject, period: Period, group: JSONObject? = null): Totals {
    val now = Instant.now()
    val today = now.day()
    val eligible = entries.filter {
        period.accepts(it.date, today) && applies(it, group) && (it.on ?: it.off ?: Instant.EPOCH) <= now
    }
    return Totals(eligible.filterNot { it.simulator }, eligible.filter { it.simulator }, balance(book, period, group))
}

@Composable private fun PeriodPicker(period: Period, years: List<Int>, update: (Period) -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
        Segments(
            listOf("All time", "Year", "Month", "Last 6 months"),
            period.kind,
            { update(period.copy(kind = it)) },
            modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth()
        )
    }
    if (period.kind == "Year" || period.kind == "Month") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Pick("Year", period.year.toString(), years.map(Int::toString), Modifier.weight(1f)) { update(period.copy(year = it.toInt())) }
        if (period.kind == "Month") {
            val labels = (1..12).map { month -> YearMonth.of(2000, month).format(DateTimeFormatter.ofPattern("MMM")) }
            Pick("Month", labels[period.month - 1], labels, Modifier.weight(1f)) { update(period.copy(month = labels.indexOf(it) + 1)) }
        }
    }
}

@Composable internal fun TotalsScreen(state: LogbookState, open: (Screen) -> Unit) {
    val tabs = listOf("Logbook", "Summary", "Experience", "Groups")
    var section by rememberSaveable { mutableStateOf("Logbook") }
    var scope by rememberSaveable { mutableStateOf("All time") }
    var year by rememberSaveable { mutableIntStateOf(LocalDate.now().year) }
    var month by rememberSaveable { mutableIntStateOf(LocalDate.now().monthValue) }
    val period = Period(scope, year, month)
    val groups = (state.groups + presets).distinctBy { it.text("id") }.sortedBy { it.text("name") }
    val entries = state.entries
    val book = state.book
    val years = remember(state.entries) { (state.entries.mapNotNull { it.date?.year } + LocalDate.now().year).distinct().sortedDescending() }
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Segments(tabs, section, { section = it }, listOf("chart", "table", "book", "backup"))
        if (section == "Groups") {
            FlowPage {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.weight(1f)) { PanelTitle("Filter groups", "backup") }
                    ButtonTile("New group", "plus", Modifier) { open(Screen("group-edit")) }
                }
                groups.groupBy { it.text("folder").ifBlank { "My groups" } }.forEach { (folder, entries) ->
                    Panel {
                        PanelTitle(folder, "backup")
                        entries.forEach { item -> OpenRow(item.text("name"), symbol = "filter") { open(Screen("group", data = item)) } }
                    }
                }
            }
        } else {
            PeriodPicker(period, years) { scope = it.kind; year = it.year; month = it.month }
            val totals = metricResult(entries, book, period) { compute(entries, book, period) }
            MetricLoading(totals == null) {
                FlowPage {
                    when (section) {
                        "Summary" -> Traditional(totals)
                        "Experience" -> Experience(totals)
                        else -> Overview(totals, period.title)
                    }
                }
            }
        }
    }
}

@Composable private fun Overview(totals: Totals?, title: String) {
    val p = PaletteNow.current
    val shape = RoundedCornerShape(18.dp)
    val gradient = if (p.night) {
        Brush.horizontalGradient(listOf(Color(0xff081f43), Color(0xff053967), Color(0xff047c97)))
    } else {
        Brush.linearGradient(listOf(Color.White, Color(0xfff7fcff), Color(0xffdef0ff)))
    }
    val heading = if (p.night) Color.White else Color(0xff0f264a)
    val metric = if (p.night) Color(0xffc8dcf1) else p.muted
    val day = if (p.night) Color(0xff76e5ff) else p.tint
    val night = if (p.night) Color(0xffd1b6ff) else Color(0xff54389e)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(gradient)
            .border(1.dp, if (p.night) Color.Transparent else p.tint.copy(alpha = 0.15f), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Txt(title, 19, bold = true, color = heading)
        HorizontalDivider(color = (if (p.night) Color.White else p.tint).copy(alpha = 0.13f))
        Txt("Block time", 13, color = metric)
        if (totals == null) MetricPlaceholder(Modifier.width(116.dp), 41.dp)
        else Txt(hours(totals.block) + " h", 35, bold = true, color = heading)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (totals == null) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Txt("Logged day", 12, color = day)
                    MetricPlaceholder(Modifier.width(69.dp))
                }
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Txt("Logged night", 12, color = night)
                    MetricPlaceholder(Modifier.width(69.dp))
                }
            } else {
                Txt("Logged day · ${hours(totals.day)} h", 12, Modifier.weight(1f), color = day)
                Txt("Logged night · ${hours(totals.night)} h", 12, color = night)
            }
        }
        if (totals == null) MetricPlaceholder(height = 6.dp)
        else Meter(if (totals.block == 0) 0f else totals.day.toFloat() / totals.block, if (p.night) Color(0xff66def7) else p.tint)
    }
    Panel {
        PanelTitle("Flight experience", "plane")
        MetricValue("Flights", totals?.flights?.size?.toString())
        capacities.forEach { (key, title) ->
            val amount = totals?.credit(key)
            if (key == "pic" || key == "copilot" || (amount ?: 0) > 0) {
                MetricValue(title, amount?.let { hours(it) + " h" })
                if (amount == null) MetricPlaceholder(height = 6.dp)
                else Meter(amount.toFloat() / (totals?.block ?: 0).coerceAtLeast(1))
            }
        }
    }
}

@Composable private fun Traditional(totals: Totals?) {
    val p = PaletteNow.current
    listOf("single" to "Single-engine", "multi" to "Multi-engine").forEach { (engine, label) ->
        Panel {
            PanelTitle(label, "plane")
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                Txt("Day", 12, Modifier.width(66.dp), bold = true, color = p.muted)
                Txt("Night", 12, Modifier.width(66.dp), bold = true, color = p.muted)
            }
            (listOf("picus" to "ICUS", "dual" to "Dual", "pic" to "Command") + if (engine == "multi") listOf("copilot" to "Co-pilot") else emptyList())
                .forEach { (role, title) ->
                    Row(Modifier.fillMaxWidth().background(p.inset, RoundedCornerShape(8.dp)).padding(9.dp)) {
                        Txt(title, 14, Modifier.weight(1f), bold = true)
                        if (totals == null) {
                            MetricPlaceholder(Modifier.width(48.dp).padding(end = 9.dp))
                            MetricPlaceholder(Modifier.width(48.dp))
                        } else {
                            Txt(hours(totals.condition(engine, role, false)), 14, Modifier.width(61.dp))
                            Txt(hours(totals.condition(engine, role, true)), 14, Modifier.width(61.dp))
                        }
                    }
                }
        }
    }
    Panel {
        PanelTitle("Instrument", "filter")
        MetricValue("In flight", totals?.instrument?.let { hours(it) + " h" }, inset = true)
        MetricValue("Simulator", totals?.simulatorInstrument?.let { hours(it) + " h" }, inset = true)
    }
}

@Composable private fun Experience(totals: Totals?) {
    Panel {
        PanelTitle("Flight experience", "profile")
        MetricValue("Recorded pilot time", totals?.let { hours(capacities.keys.sumOf(it::credit)) + " h" })
        MetricValue("Flight time", totals?.block?.let { hours(it) + " h" })
        MetricValue("Cross-country", totals?.crossCountry?.let { hours(it) + " h" })
        MetricValue("Flight time at night", totals?.night?.let { hours(it) + " h" })
        MetricValue("Simulator sessions", totals?.simulator?.size?.toString())
        MetricValue("Simulator time", totals?.simulatorTime?.let { hours(it) + " h" })
    }
    capacities.forEach { (key, label) ->
        Panel {
            PanelTitle(label, "profile")
            MetricValue("Total", totals?.credit(key)?.let { hours(it) + " h" })
            MetricValue("Day", totals?.let { hours((it.credit(key) - it.nightTime(key)).coerceAtLeast(0)) + " h" })
            MetricValue("Night", totals?.nightTime(key)?.let { hours(it) + " h" })
            MetricValue("Cross-country", totals?.let { hours(it.flights.sumOf { flight -> flight.allocations[key]?.whole("crossCountryMinutes") ?: 0 }) + " h" })
        }
    }
}

@Composable internal fun GroupEditor(state: LogbookState, group: JSONObject?, close: () -> Unit) {
    var name by remember { mutableStateOf(group?.text("name").orEmpty()) }
    var folder by remember { mutableStateOf(group?.text("folder").orEmpty()) }
    var type by remember { mutableStateOf(group?.text("aircraft").orEmpty()) }
    var role by remember { mutableStateOf(group?.text("capacity").orEmpty()) }
    var dark by remember { mutableStateOf(group?.optBoolean("nightOnly") ?: false) }
    var approach by remember { mutableStateOf(group?.optBoolean("approachesOnly") ?: false) }
    SheetPage(if (group == null) "New group" else "Edit group", "filter", close, back = "Cancel", footer = {
        ButtonTile("Save group", "check") {
            if (name.isBlank()) state.message = Message("Save group", "Enter a group name.")
            else {
                state.saveGroup((group?.copy() ?: json("id" to uuid())).put("name", name.trim()).put("folder", folder.trim())
                    .put("aircraft", type.trim()).put("capacity", role).put("nightOnly", dark).put("approachesOnly", approach))
                close()
            }
        }
    }) {
        Panel {
            Input("Name", name, { name = it })
            Input("Folder", folder, { folder = it })
            Input("Aircraft type", type, { type = it })
            Pick("Flight capacity", capacities[role] ?: "Any capacity", listOf("Any capacity") + capacities.values) {
                role = capacities.entries.firstOrNull { pair -> pair.value == it }?.key.orEmpty()
            }
            ToggleRow("Night flying only", dark) { dark = it }
            ToggleRow("Instrument approaches only", approach) { approach = it }
        }
    }
}

@Composable internal fun GroupDetail(state: LogbookState, original: JSONObject, open: (Screen) -> Unit, close: () -> Unit) {
    val group = state.groups.firstOrNull { it.text("id") == original.text("id") } ?: original
    val atpl = group.text("id").endsWith("000000000001")
    val entries = state.entries
    val book = state.book
    val totals = metricResult(entries, book, group) { compute(entries, book, Period(), group) }
    var flightTarget by remember(group) { mutableStateOf(group.number("targetFlights")?.toInt()?.toString().orEmpty()) }
    var timeTarget by remember(group) { mutableStateOf(group.number("targetMinutes")?.toInt()?.let(::hours).orEmpty()) }
    var editing by remember { mutableStateOf(false) }
    val name = group.text("name")
    MetricLoading(totals == null) {
        SheetPage(name, "filter", close) {
            if (atpl) Panel {
                PanelTitle("ATPL(A) experience references", "filter")
                val pic = totals?.credit("pic") ?: 0
                val picus = totals?.credit("picus") ?: 0
                val command = maxOf(picus / 30_000f, minOf((pic + picus) / 15_000f, pic / 4_200f))
                val pilot = totals?.let { capacities.keys.sumOf(it::credit) }
                listOf(
                    Triple("Aeronautical experience", pilot, 90_000),
                    Triple("Flight time as pilot", pilot, 84_000),
                    Triple("Cross-country flight", totals?.crossCountry, 12_000),
                    Triple("Cross-country as PIC or PICUS", totals?.commandCross, 6000),
                    Triple("Night outside dual training", totals?.nonDualNight, 6000),
                    Triple("Instrument flight", totals?.instrument, 2700),
                    Triple("Combined instrument time", totals?.let { it.instrument + it.simulatorInstrument }, 4500)
                ).forEachIndexed { index, (label, value, target) ->
                    Target(label, value?.let { "${hours(it)} / ${hours(target)} h" }, value?.let { it.toFloat() / target }, hasTarget = true)
                    if (index == 1) Target("Command experience", totals?.let { "${hours(pic)} h PIC · ${hours(picus)} h PICUS" }, command, hasTarget = true)
                }
            }
            Panel {
                PanelTitle("Group targets", "chart")
                val time = totals?.let { data ->
                    when {
                        group.optBoolean("nightOnly") -> capacities.keys.sumOf(data::nightTime)
                        group.optBoolean("approachesOnly") -> data.instrument
                        group.text("capacity").isNotBlank() -> data.credit(group.text("capacity"))
                        else -> data.block
                    }
                }
                val flightGoal = group.number("targetFlights")?.takeIf { it > 0 }
                val timeGoal = group.number("targetMinutes")?.takeIf { it > 0 }
                val flightCount = totals?.flights?.size
                Target("Flights", flightCount?.let { "$it" + (flightGoal?.let { goal -> " / ${goal.toInt()}" } ?: "") },
                    flightCount?.let { count -> flightGoal?.let { (count / it).toFloat() } }, hasTarget = flightGoal != null)
                Target("Time", time?.let { "${hours(it)} h" + (timeGoal?.let { goal -> " / ${hours(goal.toInt())} h" } ?: "") },
                    time?.let { minutes -> timeGoal?.let { (minutes / it).toFloat() } }, hasTarget = timeGoal != null)
                ButtonTile("Edit targets", primary = false) { editing = !editing }
                AnimatedVisibility(editing) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Input("Flight target", flightTarget, { flightTarget = it }, keyboard = digitsKeyboard)
                        Input("Target hours", timeTarget, { timeTarget = it }, keyboard = decimalKeyboard)
                        ButtonTile("Save targets") {
                            val flights = flightTarget.trim().toIntOrNull()
                            val mins = timeTarget.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 && it < 100_000 }?.let { (it * 60).roundToInt() }
                            if (flightTarget.isNotBlank() && (flights == null || flights <= 0) || timeTarget.isNotBlank() && mins == null)
                                state.message = Message("Group targets", "Enter positive targets in flights and hours.")
                            else {
                                state.saveGroup(group.copy().put("targetFlights", flights ?: JSONObject.NULL).put("targetMinutes", mins ?: JSONObject.NULL))
                                editing = false
                            }
                        }
                    }
                }
                ButtonTile("Show matching flights", "plane", primary = false, enabled = totals?.flights?.isNotEmpty() == true) {
                    open(Screen("matches", entries = totals?.flights.orEmpty(), title = name))
                }
                if (presets.none { it.text("id") == group.text("id") }) {
                    ButtonTile("Edit group", "settings", primary = false) { open(Screen("group-edit", data = group)) }
                    ButtonTile("Remove group", primary = false) {
                        state.message = Message("Remove group?", name, "filter", "Remove group", "Cancel", { state.saveGroup(group, true); close() }, true)
                    }
                }
            }
            Experience(totals)
        }
    }
}

@Composable private fun Target(title: String, value: String?, fraction: Float?, hasTarget: Boolean = false) {
    val p = PaletteNow.current
    val color = if (fraction == null) p.tint else if (fraction >= 1) p.green else p.warning
    MetricValue(title, value)
    if (value == null && hasTarget) MetricPlaceholder(height = 6.dp)
    else if (value != null) fraction?.let { Meter(it, color) }
}

internal data class Breakdown(val name: String, val minutes: Int, val flights: List<Entry>, val inPeriod: List<Entry>, val visits: Int = 0)
private val graphLabels = listOf("Aircraft", "Crew", "Routes", "Ports", "Limits", "Personal")
private val aircraftGroupingLabels = listOf("Hours by aircraft type", "Hours by aircraft registration")
private const val minimumAircraftMinutes = 50 * 60

@Composable internal fun GraphsScreen(state: LogbookState, open: (Screen) -> Unit) {
    var section by rememberSaveable { mutableStateOf("Aircraft") }
    var selectedYear by rememberSaveable { mutableStateOf("All time") }
    var search by rememberSaveable { mutableStateOf("") }
    var rego by rememberSaveable { mutableStateOf(false) }
    var pilots by rememberSaveable { mutableStateOf(true) }
    var cabin by rememberSaveable { mutableStateOf(false) }
    var low by rememberSaveable { mutableStateOf(false) }
    var isolated by rememberSaveable { mutableStateOf<String?>(null) }
    val entries = remember(state.entries) { state.entries.filter { !it.simulator && (it.on ?: Instant.EPOCH) <= Instant.now() } }
    val years = remember(entries) { listOf("All time") + entries.mapNotNull { it.date?.year }.distinct().sortedDescending().map(Int::toString) }
    val palette = PaletteNow.current
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Segments(graphLabels, section, { section = it; search = ""; isolated = null },
            listOf("plane", "crew", "route", "globe", "clock", "calendar"))
        when (section) {
            "Limits" -> Limits(state, open)
            "Personal" -> PersonalData(state, open)
            else -> {
                val year = selectedYear.toIntOrNull()
                val inPeriod = remember(entries, year) { entries.filter { year == null || it.date?.year == year } }
                val opening = balance(state.book, if (year == null) Period() else Period("Year", year))
                Pick("Period", selectedYear, years, dayReportStyle = true) { selectedYear = it; isolated = null }
                if (section in listOf("Crew", "Routes", "Ports")) Search(search, { search = it }, when (section) {
                    "Crew" -> "Find crew"; "Ports" -> "Find a port"; else -> "Find a route"
                })
                val roles = state.crewRoles
                val owner = state.profile.text("fullName")
                val metric = section
                val registration = rego
                val ranked = metricResult(entries, inPeriod, metric, registration, roles, owner, opening) {
                    breakdown(entries, inPeriod, metric, registration, roles, owner, opening)
                }
                val isLoading = ranked == null
                val query = search.trim()
                val data = remember(ranked, query) {
                    val rows = ranked.orEmpty()
                    if (query.isEmpty()) rows else rows.mapValues { (_, group) -> group.filter { it.name.contains(query, true) } }
                }
                val sizes = remember(data) { data.values.flatten() }
                val max = sizes.maxOfOrNull { if (section == "Ports") it.visits else it.minutes }?.coerceAtLeast(1) ?: 1
                val chartTypes = if (section == "Aircraft" && !isLoading) remember(inPeriod, opening) {
                    val carried = opening.byType().mapKeys { it.key.uppercase(Locale.ROOT) }
                    inPeriod.filter { it.type.isNotBlank() }.groupBy { it.type.uppercase(Locale.ROOT) }
                        .mapValues { (type, flights) -> flights.sumOf(Entry::block) + (carried[type] ?: 0) }
                        .filterValues { it >= minimumAircraftMinutes }
                        .toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
                        .map { it.first }
                } else emptyList()
                MetricLoading(isLoading) {
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(if (section == "Aircraft") 0.dp else 6.dp)) {
                        when (section) {
                            "Aircraft" -> {
                                if (isLoading || chartTypes.isNotEmpty()) item(key = "aircraft-history") {
                                    if (isLoading) Panel {
                                        PanelTitle("Hours by type over time", "chart")
                                        MetricChartPlaceholder()
                                        MetricPlaceholder(Modifier.width(124.dp))
                                    } else AircraftHoursChart(inPeriod, year, chartTypes, isolated) { name ->
                                        isolated = if (isolated == name) null else name
                                    }
                                    Spacer(Modifier.height(12.dp))
                                }
                                item(key = "aircraft-grouping") {
                                    AircraftListSurface(first = true, last = sizes.isEmpty() && !isLoading) {
                                        Segments(aircraftGroupingLabels, aircraftGroupingLabels[if (rego) 1 else 0],
                                            { rego = it == aircraftGroupingLabels[1] })
                                        HorizontalDivider(color = palette.border)
                                        if (sizes.isEmpty() && !isLoading) Txt(
                                            if (rego) "Log an aircraft registration to see its hours here." else "No matching entries.",
                                            14, color = palette.muted
                                        )
                                    }
                                }
                                if (isLoading) items(5, key = { "aircraft-placeholder-$it" }) { index ->
                                    AircraftListSurface(last = index == 4) { MetricBreakdownPlaceholder() }
                                }
                                val ranked = if (rego) sizes else sizes.filter { it.minutes >= minimumAircraftMinutes }
                                val hidden = if (rego) emptyList() else sizes.filter { it.minutes < minimumAircraftMinutes }
                                itemsIndexed(ranked, key = { _, row -> "aircraft/${row.name}" }) { index, row ->
                                    AircraftListSurface(last = index == ranked.lastIndex && hidden.isEmpty()) {
                                        BreakdownRow(row, max, section, state, open)
                                    }
                                }
                                if (hidden.isNotEmpty()) item(key = "aircraft-off-chart") {
                                    AircraftListSurface(last = !low) {
                                        if (ranked.isNotEmpty()) HorizontalDivider(color = palette.border)
                                        OpenRow("Aircraft under 50 hours", "${hidden.size} types", "plane") { low = !low }
                                    }
                                }
                                if (low) itemsIndexed(hidden, key = { _, row -> "aircraft/${row.name}" }) { index, row ->
                                    AircraftListSurface(last = index == hidden.lastIndex) {
                                        BreakdownRow(row, max, section, state, open)
                                    }
                                }
                            }
                            "Crew" -> {
                                if (sizes.isEmpty() && !isLoading) item {
                                    Panel { PanelTitle("Hours with crew", "chart"); Txt("No matching entries.", color = palette.muted) }
                                }
                                listOf("Pilots" to pilots, "Cabin Crew" to cabin).forEachIndexed { i, (label, expanded) ->
                                    val group = data[label].orEmpty()
                                    item(key = label) {
                                        CrewSectionRow(label, group.size, isLoading) { if (i == 0) pilots = !pilots else cabin = !cabin }
                                    }
                                    if (expanded && isLoading) items(4, key = { "$label-placeholder-$it" }) {
                                        Panel(spacing = 5) { MetricBreakdownPlaceholder() }
                                    }
                                    if (expanded) items(group, key = { "$label/${it.name}" }) { row ->
                                        Panel(spacing = 5) { BreakdownRow(row, max, section, state, open, label) }
                                    }
                                }
                            }
                            else -> {
                                val heading = if (section == "Ports") "Arrivals by port" else "Hours by route"
                                if (isLoading) {
                                    item { PanelTitle(heading, "route") }
                                    items(5, key = { "breakdown-placeholder-$it" }) { Panel(spacing = 5) { MetricBreakdownPlaceholder() } }
                                } else if (sizes.isEmpty()) item {
                                    Panel { PanelTitle(heading, "chart"); Txt("No matching entries.", color = palette.muted) }
                                } else {
                                    item { PanelTitle(heading, "route") }
                                    items(sizes, key = { it.name }) { row ->
                                        Panel(spacing = 5) { BreakdownRow(row, max, section, state, open) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun CrewSectionRow(label: String, count: Int, isLoading: Boolean, toggle: () -> Unit) {
    if (!isLoading) {
        OpenRow(label, "$count crew members", "crew", onTap = toggle)
    } else {
        val p = PaletteNow.current
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(p.inset).clickable(onClick = toggle)
            .padding(horizontal = 11.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Glyph("crew", p.tint, Modifier.size(19.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Txt(label, 14, bold = true)
                MetricPlaceholder(Modifier.width(68.dp), 11.dp)
            }
            Glyph("next", p.faint, Modifier.size(15.dp))
        }
    }
}

@Composable private fun AircraftHoursChart(
    entries: List<Entry>, year: Int?, types: List<String>, isolated: String?, select: (String) -> Unit
) {
    val palette = PaletteNow.current
    val monthFormat = remember { DateTimeFormatter.ofPattern("MMM") }
    val buckets = remember(entries, year) {
        if (year != null) (1..12).map { YearMonth.of(year, it).format(monthFormat) }
        else {
            val years = entries.mapNotNull { it.date?.year }
            val last = years.maxOrNull() ?: 0
            ((years.minOrNull() ?: last).coerceAtLeast(last - 110)..last).map(Int::toString)
        }
    }
    val byBucket = remember(entries, year) {
        entries.groupBy { entry ->
            if (year == null) entry.date?.year?.toString().orEmpty() else entry.date?.format(monthFormat).orEmpty()
        }.mapValues { it.value.groupBy { entry -> entry.type.uppercase(Locale.ROOT) }.mapValues { group -> group.value.sumOf(Entry::block) } }
    }
    val visible = if (isolated in types) types.filter { it == isolated } else types
    Panel {
        PanelTitle("Hours by type over time", "chart")
        Bars(buckets, visible.map { name -> name to buckets.map { byBucket[it]?.get(name) ?: 0 } }, "Hours by type over time", types)
        types.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { name ->
                    ButtonTile(name, modifier = Modifier.weight(1f), primary = false,
                        foreground = chartColor(types.indexOf(name), palette), onTap = { select(name) })
                }
            }
        }
    }
}

@Composable private fun AircraftListSurface(
    first: Boolean = false, last: Boolean = false, content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(topStart = if (first) 16.dp else 0.dp, topEnd = if (first) 16.dp else 0.dp,
        bottomStart = if (last) 16.dp else 0.dp, bottomEnd = if (last) 16.dp else 0.dp)
    Column(
        Modifier.fillMaxWidth().background(PaletteNow.current.surface, shape)
            .padding(horizontal = 14.dp, vertical = if (first || last) 12.dp else 5.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content
    )
}

private fun breakdown(entries: List<Entry>, inPeriod: List<Entry>, section: String, rego: Boolean,
                      overrides: JSONObject, ownName: String, opening: Balance): Map<String, List<Breakdown>> {
    val selected = inPeriod.map(Entry::key).toSet()
    val ownKey = crewIdentity(ownName)
    val words = ownName.split(' ').filter(String::isNotBlank)
    val ownShort = crewIdentity((words.firstOrNull()?.take(1) ?: "") + (words.lastOrNull() ?: ""))
    val pilotNames = if (section == "Crew") entries.flatMap { listOf(it.pic, it.copilot) }
        .map(::crewKey).filter(String::isNotBlank).toSet() else emptySet()
    val raw = mutableMapOf<Pair<String, String>, MutableList<Entry>>()
    entries.forEach { item ->
        val names = when (section) {
            "Aircraft" -> listOf(section to if (rego) item.registration else item.type)
            "Routes" -> listOf(section to item.route)
            "Ports" -> item.segments.map { section to it.second }
            else -> (item.crew + item.pic + item.copilot).distinctBy(::crewKey).filter {
                val key = crewKey(it)
                val identity = crewIdentity(it)
                key.isNotBlank() && key.trim(' ', '.', '(', ')', '[', ']') != "self" &&
                    identity != ownKey && identity != ownShort
            }.map { name ->
                val key = crewKey(name)
                val override = overrides.text(key)
                val pilot = override.equals("pilot", true) || override.isBlank() && key in pilotNames
                (if (pilot) "Pilots" else "Cabin Crew") to name
            }
        }
        names.filter { (_, name) -> name.isNotBlank() }.forEach { (group, name) ->
            raw.getOrPut(group to name.trim().uppercase(Locale.ROOT)) { mutableListOf() }.add(item)
        }
    }
    val carry = if (section == "Aircraft" && !rego) opening.byType().mapKeys { it.key.uppercase(Locale.ROOT) } else emptyMap()
    carry.keys.forEach { raw.putIfAbsent(section to it, mutableListOf()) }
    return raw.entries.groupBy { it.key.first }.mapValues { (_, list) ->
        list.mapNotNull { (name, matches) ->
            val all = matches.distinctBy(Entry::key)
            val active = all.filter { it.key in selected }
            val carryMinutes = carry[name.second] ?: 0
            if (active.isEmpty() && carryMinutes == 0) null else Breakdown(name.second, active.sumOf { it.block } + carryMinutes,
                all, active, matches.count { it.key in selected })
        }.sortedWith(compareByDescending<Breakdown> { if (section == "Ports") it.visits else it.minutes }.thenBy { it.name })
    }
}

@Composable private fun BreakdownRow(row: Breakdown, max: Int, section: String, state: LogbookState, open: (Screen) -> Unit, role: String? = null) {
    val p = PaletteNow.current
    var expanded by rememberSaveable(row.name) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Txt(row.name, 14, Modifier.weight(1f), bold = expanded)
            Txt(if (section == "Ports") "${row.visits} arrivals" else hours(row.minutes) + " h", 13, color = p.muted)
            Spacer(Modifier.width(8.dp))
            Txt(if (expanded) "⌃" else "⌄", 14, color = p.muted)
        }
        Meter((if (section == "Ports") row.visits else row.minutes).toFloat() / max)
        AnimatedVisibility(expanded) {
            Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                HorizontalDivider(color = p.border)
                ValueRow("Flights", row.inPeriod.size.toString())
                ValueRow("Average block time", hours(row.inPeriod.map { it.block }.average().takeIf(Double::isFinite)?.roundToInt() ?: 0) + " h")
                ValueRow("Longest flight", hours(row.inPeriod.maxOfOrNull { it.block } ?: 0) + " h")
                if (role != null) Pick("Crew role", role, listOf("Pilots", "Cabin Crew", "Automatic")) {
                    state.saveCrewRole(row.name, when (it) { "Pilots" -> "pilot"; "Cabin Crew" -> "cabin"; else -> null })
                }
                if (row.flights.isNotEmpty()) ButtonTile("Show matching flights", "plane") {
                    open(Screen("matches", entries = row.flights, title = row.name))
                }
            }
        }
    }
}

private fun chartColor(index: Int, p: Palette): Color =
    listOf(p.tint, Color(0xff24c8e5), Color(0xffb88dff), Color(0xff58ce8c), Color(0xffffa85b), Color(0xfff576a5))[index % 6]

@Composable internal fun Bars(labels: List<String>, series: List<Pair<String, List<Int>>>, title: String, colors: List<String> = series.map { it.first }) {
    val p = PaletteNow.current
    val max = labels.indices.maxOfOrNull { i -> series.sumOf { it.second.getOrNull(i) ?: 0 } }?.coerceAtLeast(1) ?: 1
    val shown by animateFloatAsState(if (series.isEmpty()) 0f else 1f, label = "Chart columns")
    Canvas(Modifier.fillMaxWidth().height(144.dp).semantics { contentDescription = title }) {
        repeat(5) { i -> drawLine(p.border, Offset(0f, size.height * i / 4), Offset(size.width, size.height * i / 4), 1f) }
        val step = size.width / labels.size.coerceAtLeast(1)
        val thickness = (step * 0.65f).coerceAtLeast(1f)
        labels.indices.forEach { bucket ->
            var bottom = size.height
            series.forEach { (name, values) ->
                val height = (values.getOrNull(bucket) ?: 0).toFloat() / max * size.height * shown
                if (height > 0) drawRect(chartColor(colors.indexOf(name).coerceAtLeast(0), p),
                    Offset(bucket * step + (step - thickness) / 2, bottom - height), Size(thickness, height))
                bottom -= height
            }
        }
    }
    val ticks = if (labels.size <= 6) labels else listOf(labels.first(), labels[labels.size / 2], labels.last())
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { ticks.forEach { Txt(it, 10, color = p.muted) } }
}

@Composable private fun Trend(values: List<Float>, max: Float, color: Color, title: String) {
    val p = PaletteNow.current
    Canvas(Modifier.fillMaxWidth().height(155.dp).semantics { contentDescription = title }) {
        repeat(5) { i -> drawLine(p.border, Offset(0f, size.height * i / 4), Offset(size.width, size.height * i / 4), 1f) }
        if (values.isNotEmpty()) {
            val progress = size.width / values.lastIndex.coerceAtLeast(1)
            val line = Path()
            values.forEachIndexed { index, value ->
                val y = size.height * (1f - value / max.coerceAtLeast(1f))
                if (index == 0) line.moveTo(0f, y) else line.lineTo(index * progress, y)
            }
            val fill = Path().apply { addPath(line); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
            drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.35f), color.copy(alpha = 0.02f))))
            drawPath(line, color, style = Stroke(width = 2.3.dp.toPx(), cap = StrokeCap.Round))
        }
    }
}

internal data class Window(val start: Instant, val end: Instant, val day: LocalDate)
private data class LoggedTime(val duration: Int, val day: LocalDate, val window: Window?)

internal fun rosterDuties(days: List<JSONObject>, now: Instant = Instant.now()): List<Window> =
    days.flatMap { day ->
        val date = day.number("date")?.instant()?.day() ?: return@flatMap emptyList()
        val activities = day.list("activities")
        val complete = mutableListOf<Window>()
        var from: Instant? = null
        var probableEnd: Instant? = null
        fun finish() {
            val start = from
            val end = probableEnd
            if (start != null && end != null && start < end && end <= now && end.epochSecond - start.epochSecond <= 72_000) {
                complete.add(Window(start, end, date))
            }
            from = null
            probableEnd = null
        }
        for (item in activities) {
            if (item.text("code") in listOf("OFF", "DO", "AL", "LSL", "RDO")) continue
            val checkIn = item.number("checkIn")?.instant()
            val checkOut = item.number("checkOut")?.instant()
            val departure = item.number("departure")?.instant()
            val arrival = item.number("arrival")?.instant()
            if (checkIn != null && from != null && probableEnd?.let { checkIn > it } == true) finish()
            from = from ?: checkIn ?: departure
            probableEnd = checkOut ?: arrival ?: probableEnd
            if (checkOut != null) finish()
        }
        finish()
        complete
    }.distinctBy { it.start to it.end }.sortedBy(Window::start)

private fun rosterKind(activity: JSONObject): String {
    val code = activity.text("code")
    val flags = activity.text("designator").split(Regex("[^A-Z]+"))
    return when {
        code in listOf("STB", "AVL", "RAS") -> "standby"
        code in listOf("CO2", "CO4", "C02", "C04", "XSB", "XAV") -> "callout"
        "D" in flags || "P" in flags -> "positioning"
        activity.optJSONObject("flight") != null -> "flight"
        else -> "other"
    }
}

private fun activityMinutes(activity: JSONObject): Int {
    val start = (activity.number("departure") ?: activity.number("checkIn"))?.instant() ?: return 0
    val end = (activity.number("arrival") ?: activity.number("checkOut"))?.instant() ?: return 0
    return durationMinutes(start, end).takeIf { it in 1..1440 } ?: 0
}

internal fun reportProjection(book: JSONObject, entries: List<Entry>): JSONObject {
    val days = book.objectValue("roster").list("days")
    val byId = entries.associateBy { it.id }
    val roster = days.mapNotNull { day ->
        val date = day.number("date")?.instant()?.day() ?: return@mapNotNull null
        val base = day.text("base")
        val zone = when (base) {
            "BNE", "OOL", "CNS" -> "Australia/Brisbane"
            "PER" -> "Australia/Perth"
            "ADL" -> "Australia/Adelaide"
            "SYD" -> "Australia/Sydney"
            else -> "Australia/Melbourne"
        }
        json("date" to "${date}T00:00:00Z", "base" to base, "zone" to zone, "activities" to JSONArray(
            day.list("activities").filter { it.text("code").isNotBlank() }.map { activity ->
                val projection = json("code" to activity.text("code"), "designator" to activity.text("designator"),
                    "origin" to activity.text("origin"), "destination" to activity.text("destination"), "kind" to rosterKind(activity))
                listOf("checkIn", "departure", "arrival", "checkOut").forEach { field ->
                    activity.number(field)?.instant()?.let { projection.put(field, it.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()) }
                }
                val flightId = activity.objectValue("flight").text("id")
                if (flightId.isNotEmpty()) projection.put("flightID", flightId)
                val elapsed = byId[flightId]?.block ?: activityMinutes(activity)
                if (elapsed in 1..1440) projection.put("minutes", elapsed)
                projection
            }
        ))
    }
    val duties = rosterDuties(days).map { window -> json("day" to "${window.day}T00:00:00Z",
        "start" to window.start.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString(),
        "end" to window.end.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()) }
    val stays = days.flatMap { day ->
        val date = day.number("date")?.instant()?.day() ?: return@flatMap emptyList()
        day.list("hotels").mapNotNull { hotel ->
            val until = hotel.number("checkOutDay")?.instant()?.day() ?: return@mapNotNull null
            val nights = java.time.temporal.ChronoUnit.DAYS.between(date, until).coerceIn(0, 366)
            if (nights == 0L || hotel.text("port").isBlank()) null else json("port" to hotel.text("port"), "hotel" to hotel.text("hotel"),
                "dates" to JSONArray((0 until nights).map { "${date.plusDays(it)}T00:00:00Z" }))
        }
    }
    return json("schema" to 1, "days" to JSONArray(roster), "duties" to JSONArray(duties), "stays" to JSONArray(stays),
        "openingBalance" to book.optJSONObject("openingBalance"))
}

private enum class Limit(val label: String, val hours: Int, val days: Int, val duty: Boolean, val trendDays: Int) {
    FLIGHT_28("Flight time · 28 days", 100, 28, false, 28),
    DUTY_168("Duty time · 168 hours", 60, 7, true, 28),
    DUTY_336("Duty time · 336 hours", 100, 14, true, 28),
    FLIGHT_365("Flight time · 365 days", 1000, 365, false, 365)
}

@Composable private fun Limits(state: LogbookState, open: (Screen) -> Unit) {
    val p = PaletteNow.current
    val zone = ZoneId.of("Australia/Melbourne")
    val now = Instant.now()
    val today = now.atZone(zone).toLocalDate()
    val book = state.book
    val entries = state.entries
    val source = metricResult(book, entries, today) {
        val roster = book.objectValue("roster").list("days")
        val intervals = rosterDuties(roster, now)
        val flights = entries.filter { !it.simulator && it.block > 0 &&
            (it.on ?: it.off ?: Instant.EPOCH) <= now }.mapNotNull { entry ->
            val day = entry.off?.atZone(zone)?.toLocalDate() ?: entry.date ?: return@mapNotNull null
            val start = entry.off
            val end = entry.on
            LoggedTime(entry.block, day, if (start != null && end != null) Window(start, end, day) else null)
        }
        Triple(roster, intervals, flights)
    }
    val roster = source?.first.orEmpty()
    val intervals = source?.second.orEmpty()
    val flights = source?.third.orEmpty()
    val first = maxOf(today.minusYears(3), (flights.map { it.day } + intervals.map { it.day }).minOrNull() ?: today)
    val range = java.time.temporal.ChronoUnit.DAYS.between(first, today).toInt()
    var metric by rememberSaveable { mutableStateOf("Flight time · 28 days") }
    var offset by rememberSaveable { mutableFloatStateOf(0f) }
    val selected = Limit.entries.first { it.label == metric }
    fun end(day: LocalDate) = if (day >= today) now else day.plusDays(1).atStartOfDay(zone).toInstant()
    fun overlap(window: Window, start: Instant, end: Instant): Long =
        (minOf(window.end, end).epochSecond - maxOf(window.start, start).epochSecond).coerceAtLeast(0)
    val points = if (source == null) null else metricResult(flights, intervals, selected, first, today) {
        val stats = ((first.minusDays(selected.trendDays.toLong())).toEpochDay()..today.toEpochDay()).map { stamp ->
            val day = LocalDate.ofEpochDay(stamp)
            val cutoff = end(day)
            val earliest = day.minusDays(selected.days.toLong() - 1)
            val start = if (selected.duty) cutoff.minusSeconds(selected.days * 86400L) else earliest.atStartOfDay(zone).toInstant()
            if (selected.duty) intervals.sumOf { overlap(it, start, cutoff) } / 60f
            else flights.sumOf { item -> item.window?.let { overlap(it, start, cutoff) } ?: (item.duration * 60L).takeIf { item.day in earliest..day } ?: 0L } / 60f
        }
        stats
    }
    val position = range - offset.coerceIn(0f, range.toFloat())
    val through = first.plusDays(position.roundToInt().toLong())
    val lower = through.minusDays(selected.trendDays.toLong() - 1)
    val step = if (selected.trendDays > 50) 7 else 1
    val chart = points?.let { (0..selected.trendDays step step).map { d ->
        val index = position + d
        val whole = index.toInt().coerceIn(0, points.lastIndex)
        val a = points[whole]
        val b = points.getOrElse(whole + 1) { a }
        a + (b - a) * (index - whole).coerceIn(0f, 1f)
    }
    }
    MetricLoading(points == null) {
        FlowPage {
            Panel {
                PanelTitle(metric, "chart")
                if (points == null || chart == null) {
                    MetricPlaceholder(Modifier.width(145.dp), 13.dp)
                    MetricPlaceholder(Modifier.width(83.dp), 25.dp)
                    MetricChartPlaceholder(height = 144.dp)
                    MetricPlaceholder(height = 9.dp)
                } else {
                    Txt("${lower.label()} – ${through.label()}", 13, color = p.muted)
                    Txt(if (selected.duty && roster.isEmpty()) "Roster needed" else hours(points[(position.roundToInt() + selected.trendDays).coerceIn(0, points.lastIndex)].roundToInt()) + " h",
                        24, bold = true, color = p.tint)
                    Trend(chart, maxOf(selected.hours * 60f, chart.maxOrNull() ?: 1f), p.tint, metric)
                    if (range > 0) Slider(value = position, onValueChange = { offset = range - it }, valueRange = 0f..range.toFloat(),
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Limits history" })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Txt(first.label(), 11, color = p.faint)
                        Txt("Now", 11, color = p.tint)
                    }
                }
            }
            PanelTitle("Rolling totals", "clock")
            Txt("CAO 48.1 Appendix 2 reference limits.", 12, color = p.muted)
            Limit.entries.forEach { limit ->
                val cutoff = end(through)
                val startDay = through.minusDays(limit.days.toLong() - 1)
                val start = if (limit.duty) cutoff.minusSeconds(limit.days * 86400L) else startDay.atStartOfDay(zone).toInstant()
                val value = if (limit.duty) intervals.sumOf { overlap(it, start, cutoff) } / 60
                else flights.sumOf { item -> item.window?.let { overlap(it, start, cutoff) } ?: (item.duration * 60L).takeIf { item.day in startDay..through } ?: 0L } / 60
                val color = if (value >= limit.hours * 60) p.warning else p.tint
                Panel(Modifier.clickable { metric = limit.label }, edge = if (limit == selected) p.tint else p.border) {
                    PanelTitle(limit.label, "clock")
                    if (source == null) {
                        MetricPlaceholder(Modifier.width(84.dp), 26.dp)
                        MetricPlaceholder(height = 6.dp)
                    } else {
                        Txt(if (limit.duty && roster.isEmpty()) "Roster needed" else hours(value.toInt()) + " h", 24, bold = true, color = color)
                        Meter(value.toFloat() / (limit.hours * 60), color)
                    }
                    Txt("${limit.hours} h reference limit", 12, color = p.muted)
                }
            }
        }
    }
}

private val personalMetrics = listOf("Block hours", "Duty", "Standby", "Positioning", "Overnights")

private data class PersonalReport(
    val years: List<String>, val labels: List<String>, val days: List<JSONObject>, val readings: Map<String, List<Int>>
)

private fun preparePersonal(book: JSONObject, entries: List<Entry>, current: Int?): PersonalReport {
    val days = book.objectValue("roster").list("days")
    val years = listOf("All time") + (days.mapNotNull { it.number("date")?.instant()?.day()?.year } + entries.mapNotNull { it.date?.year })
        .distinct().sortedDescending().map(Int::toString)
    val dateRows = days.filter { current == null || it.number("date")?.instant()?.day()?.year == current }
    val window = rosterDuties(dateRows)
    val flights = entries.filter { !it.simulator && (current == null || it.date?.year == current) }
    val monthFormat = DateTimeFormatter.ofPattern("MMM")
    fun span(day: LocalDate?) = if (current == null) day?.year?.toString().orEmpty() else day?.format(monthFormat).orEmpty()
    val roster = dateRows.groupBy { span(it.number("date")?.instant()?.day()) }
    val blocks = flights.groupBy { span(it.date) }
    val shifts = window.groupBy { span(it.day) }
    val labels = if (current == null) (roster.keys + blocks.keys).filter(String::isNotBlank).distinct().sorted()
    else (1..12).map { YearMonth.of(current, it).format(monthFormat) }
    fun value(metric: String, name: String): Int {
        val records = roster[name].orEmpty()
        val activities = records.flatMap { it.list("activities") }
        return when (metric) {
            "Duty" -> shifts[name].orEmpty().sumOf { durationMinutes(it.start, it.end) }
            "Standby" -> activities.filter { rosterKind(it) == "standby" }.sumOf(::activityMinutes)
            "Positioning" -> activities.filter { rosterKind(it) == "positioning" }.sumOf(::activityMinutes)
            "Overnights" -> records.sumOf { it.list("hotels").size }
            else -> blocks[name].orEmpty().sumOf(Entry::block)
        }
    }
    val readings = personalMetrics.associateWith { metric -> labels.map { value(metric, it) } }
    val visibleDays = dateRows.filter { it.list("activities").isNotEmpty() }.sortedByDescending { it.number("date") }.take(100)
    return PersonalReport(years, labels, visibleDays, readings)
}

@Composable private fun PersonalData(state: LogbookState, open: (Screen) -> Unit) {
    val p = PaletteNow.current
    var selected by rememberSaveable { mutableStateOf("Block hours") }
    var year by rememberSaveable { mutableStateOf("All time") }
    var average by rememberSaveable { mutableStateOf(false) }
    val book = state.book
    val entries = state.entries
    val current = year.toIntOrNull()
    val report = metricResult(book, entries, current) { preparePersonal(book, entries, current) }
    var availableYears by remember { mutableStateOf(listOf("All time")) }
    LaunchedEffect(report?.years) { report?.years?.let { availableYears = it } }
    val years = report?.years ?: availableYears
    val labels = report?.labels.orEmpty()
    val dateRows = report?.days.orEmpty()
    val values = report?.readings.orEmpty()
    MetricLoading(report == null) {
        FlowPage {
            Pick("Period", year, years, dayReportStyle = true) { year = it }
            Segments(personalMetrics, selected, { selected = it })
            Panel {
                PanelTitle(selected, "chart")
                if (report == null) {
                    MetricPlaceholder(Modifier.width(90.dp), 27.dp)
                    ToggleRow("Monthly average", average) { average = it }
                    MetricChartPlaceholder()
                } else if (labels.isEmpty()) Txt("Sync a roster to see workload and trip data.", color = p.muted)
                else {
                    val readings = values.getValue(selected)
                    Txt(if (selected == "Overnights") readings.sum().toString() else hours(readings.sum()) + " h", 25, bold = true, color = p.tint)
                    ToggleRow("Monthly average", average) { average = it }
                    Bars(labels, listOf(selected to readings.map { amount -> if (average && current == null) amount / 12 else amount }), selected)
                }
            }
            if (report == null || labels.isNotEmpty()) Panel {
                PanelTitle("Flight and duty hours", "chart")
                if (report == null) {
                    MetricChartPlaceholder()
                } else {
                    val block = values.getValue("Block hours")
                    val duty = values.getValue("Duty")
                    Bars(labels, listOf("Block" to block,
                        "Other duty" to duty.zip(block) { dutyTime, blockTime -> (dutyTime - blockTime).coerceAtLeast(0) }), "Flight and duty hours")
                }
                Txt("Block hours · Other duty", 12, color = p.muted)
            }
            Panel {
                PanelTitle("Roster activity", "calendar")
                if (report == null) repeat(3) { MetricBreakdownPlaceholder() }
                else if (dateRows.isEmpty()) Txt("No roster days for this period.", color = p.muted)
                else dateRows.forEach { rosterDay ->
                    OpenRow(rosterDay.number("date")?.instant()?.day()?.label().orEmpty(),
                        rosterDay.list("activities").joinToString(" · ") { it.text("code") }, "calendar") {
                        open(Screen("duty", data = rosterDay))
                    }
                }
            }
        }
    }
}

@Composable internal fun RosterDayScreen(day: JSONObject, state: LogbookState, open: (Screen) -> Unit, close: () -> Unit) {
    SheetPage(day.number("date")?.instant()?.day()?.label() ?: "Roster duty", "calendar", close) {
        Panel {
            PanelTitle("Roster duty", "clock")
            ValueRow("Base", day.text("base"))
            val window = rosterDuties(listOf(day))
            ValueRow("Duty time", hours(window.sumOf { durationMinutes(it.start, it.end) }) + " h")
        }
        day.list("activities").forEach { activity ->
            Panel {
                PanelTitle(activity.text("code"), if (rosterKind(activity) == "flight") "plane" else "calendar")
                ValueRow("Duty designator", activity.text("designator"))
                ValueRow("Route", listOf(activity.text("origin"), activity.text("destination")).filter(String::isNotBlank).joinToString(" → "))
                listOf("checkIn" to "Check-in", "departure" to "Off-block", "arrival" to "On-block", "checkOut" to "Check-out").forEach { (field, label) ->
                    activity.number(field)?.instant()?.let { ValueRow(label + " (UTC)", it.clock()) }
                }
                val existing = state.entries.firstOrNull { it.id == activity.objectValue("flight").text("id") }
                if (existing != null) ButtonTile("View flight", "plane", primary = false) { open(Screen("record", existing)) }
            }
        }
        day.list("hotels").forEach { hotel ->
            Panel {
                PanelTitle("Overnight", "globe")
                ValueRow("Port", hotel.text("port"))
                ValueRow("Hotel", hotel.text("hotel"))
            }
        }
    }
}

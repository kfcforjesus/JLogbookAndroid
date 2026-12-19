package com.example.jlogbook

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable internal fun LogbookScreen(state: LogbookState, open: (Screen) -> Unit) {
    val p = PaletteNow.current
    var search by rememberSaveable { mutableStateOf("") }
    var showsSearch by rememberSaveable { mutableStateOf(false) }
    val searchFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    var upcoming by rememberSaveable { mutableStateOf(false) }
    var incomplete by rememberSaveable { mutableStateOf<String?>(null) }
    val years = remember { mutableStateMapOf<Int, Boolean>() }
    val months = remember { mutableStateMapOf<String, Boolean>() }
    val now = Instant.now()
    val today = now.day()
    val all = remember(state.entries, state.book, upcoming) {
        val completed = state.entries.filter { upcoming || (it.on ?: it.off ?: Instant.EPOCH) <= now }
        if (upcoming) (upcomingEntries(state.book, now, state.entries) + completed).distinctBy { it.key } else completed
    }
    val count = all.count { it.review && !it.simulator && !it.raw.optBoolean("provisional") }
    val activeIncomplete = incomplete.takeIf { count > 0 }
    LaunchedEffect(count) {
        if (count == 0) incomplete = null
    }
    val duplicates = remember(state.entries) { state.duplicateFlightPairs().size }
    val query = search.trim()
    val visible = remember(all, query, activeIncomplete) {
        all.filter { (query.isEmpty() || it.searchable.contains(query, ignoreCase = true)) &&
            (activeIncomplete == null || it.review && !it.simulator && !it.raw.optBoolean("provisional") &&
                (activeIncomplete == "*" || it.date?.toString()?.startsWith(activeIncomplete) == true)) }
    }
    val groups = remember(visible) { visible.groupBy { it.date?.year ?: 0 }.toSortedMap(compareByDescending { it }) }
    val focused = query.isNotEmpty() || activeIncomplete != null
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        if (!state.hasProfile) {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Txt("Set up your pilot profile", 16, bold = true)
                        Txt("Add your pilot details and Jetstar training history.", 13, color = p.muted)
                    }
                    ButtonTile("Set up", modifier = Modifier) { open(Screen("pilot")) }
                }
            }
        } else if (!state.canSyncRoster) CareerStatus(false) { open(Screen("career")) }

        Column(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(13.dp)).background(p.surface).padding(9.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Txt("Entries", 18, Modifier.weight(1f), bold = true)
                Txt(all.size.toString(), 12, color = p.muted)
                ButtonTile(if (upcoming) "Upcoming ✓" else "Upcoming", "calendar", Modifier, primary = false) {
                    upcoming = !upcoming; incomplete = null
                }
                if (all.isNotEmpty() || showsSearch) {
                    val description = if (showsSearch) "Close entry search" else "Find an entry"
                    Box(
                        Modifier.size(44.dp).clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) {
                                if (showsSearch) {
                                    focusManager.clearFocus()
                                    search = ""
                                    years.clear()
                                    months.clear()
                                }
                                showsSearch = !showsSearch
                            }.semantics { contentDescription = description },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(Modifier.size(32.dp).background(p.inset, RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                            Glyph(if (showsSearch) "close" else "search", p.tint, Modifier.size(17.dp))
                        }
                    }
                }
            }
            if (showsSearch) {
                Search(search, { search = it; years.clear(); months.clear() }, "Find an entry",
                    Modifier.focusRequester(searchFocus), onSearch = { focusManager.clearFocus() })
                LaunchedEffect(searchFocus) { searchFocus.requestFocus() }
            }
            if (count > 0) {
                ButtonTile(if (activeIncomplete == null) "Incomplete records · $count" else "Clear incomplete records filter · $count",
                    primary = false, color = p.warning.copy(alpha = if (activeIncomplete == null) 0.06f else 0.14f),
                    foreground = p.warning) {
                    incomplete = if (activeIncomplete == null) "*" else null
                    years.clear()
                    months.clear()
                }
            }
            if (duplicates > 0) {
                ButtonTile("Review duplicates · $duplicates", "plane", primary = false,
                    color = p.warning.copy(alpha = 0.10f), foreground = p.warning) { open(Screen("duplicates")) }
            }
            if (visible.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Glyph("book", p.tint, Modifier.size(36.dp))
                        Txt(if (all.isEmpty()) "No entries yet" else "No matching entries", 18, bold = true)
                        if (all.isEmpty()) Txt("Tap Sync or Add Flight.", 14, color = p.muted)
                    }
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp),
                    contentPadding = PaddingValues(bottom = 8.dp)) {
                    groups.forEach { (year, rows) ->
                        val opened = years[year] ?: (focused || year == today.year)
                        item(key = "year-$year") {
                            PeriodTitle(if (year == 0) "Unknown date" else year.toString(), opened, rows, false,
                                onToggle = { years[year] = !opened }, onIncomplete = { incomplete = year.toString() })
                        }
                        if (opened) {
                            rows.groupBy { it.date?.monthValue ?: 0 }.toSortedMap(compareByDescending { it }).forEach { (month, entries) ->
                                val period = "%04d-%02d".format(Locale.ROOT, year, month)
                                val monthOpen = months[period] ?: (focused || year == today.year && month == today.monthValue)
                                val title = if (month == 0 || year == 0) "Unknown" else YearMonth.of(year, month).format(DateTimeFormatter.ofPattern("MMMM"))
                                item(key = "month-$period") {
                                    Box(Modifier.padding(start = 10.dp)) {
                                        PeriodTitle(title, monthOpen, entries, true,
                                            onToggle = { months[period] = !monthOpen }, onIncomplete = { incomplete = period })
                                    }
                                }
                                if (monthOpen) items(entries, key = Entry::key) { entry ->
                                    SavedEntryRow(entry) { open(Screen("record", entry)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun PeriodTitle(title: String, open: Boolean, entries: List<Entry>, month: Boolean,
                                    onToggle: () -> Unit, onIncomplete: () -> Unit) {
    val p = PaletteNow.current
    val incomplete = entries.count { it.review && !it.simulator && !it.raw.optBoolean("provisional") }
    val accent = if (month && incomplete > 0) p.warning else p.tint
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(
        if (month && incomplete > 0) p.warning.copy(alpha = 0.13f) else p.inset
    ), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(onClick = onToggle).padding(9.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (open) Txt("⌄", 16, bold = true, color = accent) else Glyph("next", accent, Modifier.size(13.dp))
            Txt(title, 14, Modifier.weight(1f), bold = true, color = if (month && incomplete > 0) accent else p.text)
            Txt(entries.size.toString(), 12, color = p.muted)
        }
        if (incomplete > 0) Txt("! $incomplete", 12, Modifier.clickable(onClick = onIncomplete).padding(horizontal = 9.dp, vertical = 8.dp),
            bold = true, color = p.warning)
    }
}

// Keeps simulator and upcoming roster rows compact alongside the saved flight cards.
@Composable private fun SavedEntryRow(entry: Entry, action: () -> Unit) {
    if (entry.simulator || entry.raw.optBoolean("provisional")) EntryRow(entry, action)
    else LogbookFlightCard(entry, action)
}

@Composable internal fun EntryRow(entry: Entry, action: () -> Unit) {
    val p = PaletteNow.current
    val provisional = entry.raw.optBoolean("provisional")
    val tint = if (entry.review && !provisional) p.warning else p.tint
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).clickable(onClick = action).padding(horizontal = 9.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Glyph(if (entry.simulator) "sim" else "plane", tint, Modifier.size(18.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt(entry.title, 15, bold = true, lines = 1)
                if (entry.edited) Txt("Edited", 10, color = p.faint)
            }
            Txt(listOf(if (entry.simulator) entry.raw.text("location") else entry.route, entry.type).filter { it.isNotBlank() }.joinToString(" · "),
                12, color = p.muted, lines = 2)
            Txt(entry.date?.label()?.plus(" UTC") ?: "No date", 11, color = p.faint)
        }
        Txt(if (provisional) "Upcoming" else if (entry.block > 0) hours(entry.block) else "—", 13, color = if (provisional) p.tint else p.muted)
        Glyph("next", p.faint, Modifier.size(14.dp))
    }
}

@Composable internal fun EntryDetail(state: LogbookState, entry: Entry, open: (Screen) -> Unit, close: () -> Unit) {
    val actual = state.entries.firstOrNull { it.key == entry.key } ?: entry
    val p = PaletteNow.current
    val provisional = actual.raw.optBoolean("provisional")
    val title = if (actual.simulator) "Simulator session" else "Flight " + actual.number
    SheetPage(title.trim(), if (actual.simulator) "sim" else "plane", close, back = "Done",
        footer = if (provisional) null else { {
            ButtonTile(if (actual.review) "Complete entry" else "Edit entry", "settings") {
                open(Screen(if (actual.simulator) "sim" else "flight", actual))
            }
        } }) {
        if (actual.edited) Txt("Edited", 12, color = p.muted)
        if (!actual.simulator && !provisional && state.entries.any { other ->
            !other.simulator && other.id != actual.id && blockIntervalsOverlap(actual, other)
        }) {
            Txt("Overlaps another flight", 13, color = p.warning)
        }
        if (actual.review || provisional) {
            Txt(if (provisional) "Upcoming roster flight" else "Needs review", 14, bold = true, color = p.warning)
        }
        Panel {
            PanelTitle(if (actual.simulator) "Simulator details" else "Actual block times (UTC)", if (actual.simulator) "sim" else "clock")
            if (!actual.simulator) {
                ValueRow("Off-block", actual.off?.let { "${it.day().label()} ${it.clock()}" }.orEmpty())
                ValueRow("On-block", actual.on?.let { "${it.day().label()} ${it.clock()}" }.orEmpty())
                ValueRow("Block time", hours(actual.block))
            } else {
                ValueRow("Start (UTC)", actual.date?.label().orEmpty() + if (!actual.raw.optBoolean("dateOnly")) " ${actual.off?.clock().orEmpty()}" else "")
                ValueRow("Activity", actual.activity)
                ValueRow("Location", actual.raw.text("location"))
                ValueRow("Simulator time", hours(actual.block))
                if (actual.raw.text("rosterDutyCode").isNotEmpty()) ValueRow("Duty code", actual.raw.text("rosterDutyCode"))
            }
        }
        Panel {
            PanelTitle("Aircraft", "plane")
            ValueRow("Aircraft type", actual.type)
            if (!actual.simulator) ValueRow("Aircraft registration", actual.registration.ifBlank { "Missing" }, actual.registration.isBlank() && !provisional)
            if (!actual.simulator) ValueRow("Engines", when (actual.engine) { "single" -> "Single-engine"; "multi" -> "Multi-engine"; else -> "" })
        }
        if (!actual.simulator) {
            Panel {
                PanelTitle("Flown route", "route")
                actual.segments.forEach { (from, to) -> ValueRow("Route", "$from → $to") }
            }
            Panel {
                PanelTitle("Conditions", "sun")
                ValueRow("Day", actual.night?.let { hours(actual.block - it) }.orEmpty())
                ValueRow("Night", actual.night?.let(::hours).orEmpty())
            }
            Panel {
                PanelTitle("Operating crew", "crew")
                val (pic, other) = pilotSeats(actual, state.profile.text("fullName"))
                ValueRow("PIC", pic)
                ValueRow("Other", other)
                if (actual.crew.isNotEmpty()) ValueRow("Crew", actual.crew.joinToString(", "))
            }
        }
        Panel {
            PanelTitle("Flight time by capacity", "profile")
            capacities.forEach { (key, label) ->
                val value = actual.allocations[key]
                ValueRow(label, value?.whole("minutes")?.let(::hours).orEmpty())
                value?.number("nightMinutes")?.takeIf { it > 0 }?.let { ValueRow("$label night time", hours(it.toInt())) }
                value?.number("crossCountryMinutes")?.takeIf { it > 0 }?.let { ValueRow("$label cross-country", hours(it.toInt())) }
            }
            if (actual.instructor > 0) ValueRow("Instructor", hours(actual.instructor))
            if (actual.examiner > 0) ValueRow("Examiner", hours(actual.examiner))
        }
        if (!actual.simulator) Panel {
            PanelTitle("Instrument flying", "filter")
            ValueRow("Instrument flight time", hours(actual.instrument))
            actual.details.optJSONArray("approachProcedures")?.strings()?.takeIf { it.isNotEmpty() }?.let { ValueRow("Approaches", it.joinToString(", ")) }
        }
        if (actual.details.text("remarks").isNotEmpty()) Panel { PanelTitle("Remarks", "book"); Txt(actual.details.text("remarks")) }
        if (!provisional && !actual.simulator) {
            if (actual.rosterSourceID() != null) {
                val pending = actual.id in state.book.pendingRosterReplacementIDs()
                if (pending) Txt("The next roster sync will look for changed flight details.", 13, color = p.muted)
                ButtonTile(if (pending) "Cancel roster replacement" else "Replace from roster", "sync", primary = false) {
                    state.setFlightRosterAction(actual, if (pending) FlightRosterAction.CANCELLED else FlightRosterAction.REQUESTED)
                }
            }
            ButtonTile("Exclude from logbook", foreground = p.red, primary = false) {
                state.message = Message("Exclude this flight?",
                    "The flight will be hidden from your logbook and stay excluded on future roster syncs. To restore it, sync with JLogbook Web and open Excluded flights there.",
                    "plane", "Exclude flight", "Cancel", {
                        state.setFlightRosterAction(actual, FlightRosterAction.EXCLUDED, close)
                    }, true)
            }
        }

    }
}

@Composable internal fun DuplicateFlightReview(state: LogbookState, close: () -> Unit) {
    val p = PaletteNow.current
    val pairs = remember(state.entries) { state.duplicateFlightPairs() }
    var comparison by remember { mutableStateOf<DuplicateFlightPair?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    val review = comparison
    Column(Modifier.fillMaxSize().background(p.canvas).navigationBarsPadding()) {
        ModalHeader("Review duplicates", "plane", "Done", close)
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp),
            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (review == null) {
                if (pairs.isEmpty()) item { Txt("No duplicates to review", 16, color = p.muted) }
                items(pairs, key = { it.ids.joinToString(separator = "") }) { pair ->
                    Panel {
                        OpenRow(pair.first.number.ifBlank { "Flight" }, "${pair.first.route} · ${pair.first.date?.label().orEmpty()}", "plane") {
                            selected = null
                            comparison = pair
                        }
                    }
                }
            } else {
                item {
                    ButtonTile("Back to duplicates", primary = false) { comparison = null; selected = null }
                    Spacer(Modifier.height(9.dp))
                    Txt("Choose the correct record. JLogbook will keep it and remove the other copy from totals and linked devices.", 14, color = p.muted)
                }
                items(listOf(review.first, review.second), key = Entry::key) { flight ->
                    Panel {
                        PanelTitle(if (flight.id == review.first.id) "Flight A" else "Flight B", "plane")
                        ValueRow("Flight", listOf(flight.number, flight.route).filter(String::isNotBlank).joinToString(" · "))
                        ValueRow("Date (UTC)", flight.date?.label().orEmpty())
                        ValueRow("Aircraft", listOf(flight.type, flight.registration).filter(String::isNotBlank).joinToString(" · "))
                        ValueRow("Off-block", flight.off?.let { "${it.day().label()} ${it.clock()}" }.orEmpty())
                        ValueRow("On-block", flight.on?.let { "${it.day().label()} ${it.clock()}" }.orEmpty())
                        ValueRow("Block time", hours(flight.block) + " h")
                        if (flight.pic.isNotBlank()) ValueRow("PIC", flight.pic)
                        ButtonTile(if (selected == flight.id) "Selected" else "Select this flight",
                            primary = selected == flight.id) { selected = flight.id }
                    }
                }
                item {
                    ButtonTile("Keep selected flight", enabled = selected != null) {
                        selected?.let { state.resolveDuplicate(review, it) { comparison = null; selected = null } }
                    }
                }
            }
        }
    }
}

@Composable internal fun MatchingScreen(
    title: String, entries: List<Entry>, open: (Screen) -> Unit, close: () -> Unit, mapScope: String? = null, mapAirports: String? = null
) {
    val p = PaletteNow.current
    val years = remember(entries) {
        entries.sortedWith(compareByDescending<Entry> { it.date }.thenByDescending { it.off }).groupBy { it.date?.year }
    }
    @Composable fun Content(modifier: Modifier) {
        Column(modifier.background(p.canvas)) {
            ModalHeader(if (mapScope == null) title else "Flights by route", if (mapScope == null) "plane" else "route", "Done", close)
            LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 14.dp), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                if (mapScope == null) {
                    Panel {
                        PanelTitle("Matching flights", "chart")
                        ValueRow("Flights", entries.size.toString())
                        ValueRow("Block time", hours(entries.sumOf { it.block }) + " h")
                    }
                } else {
                    MapRouteTotals(title, mapAirports, entries, mapScope)
                }
            }
            years.forEach { (year, flights) ->
                item(key = "year/" + year) { Txt(year?.toString() ?: "Undated", 16, Modifier.padding(6.dp), bold = true) }
                items(flights, key = Entry::key) { entry -> SavedEntryRow(entry) { open(Screen("record", entry)) } }
            }
            }
        }
    }
    if (mapScope == null) Content(Modifier.fillMaxSize().navigationBarsPadding())
    else androidx.compose.ui.window.Dialog(close, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            Content(Modifier.widthIn(max = 630.dp).fillMaxWidth().heightIn(max = maxHeight)
                .clip(RoundedCornerShape(22.dp)))
        }
    }
}

@Composable private fun MapRouteTotals(title: String, airports: String?, entries: List<Entry>, scope: String) {
    val palette = PaletteNow.current
    val minutes = remember(entries) { entries.map(Entry::block) }
    val total = minutes.sum()
    Panel(Modifier.padding(bottom = 8.dp), spacing = 12) {
        PanelTitle(title, "route")
        airports?.takeIf(String::isNotBlank)?.let { Txt(it, 14, color = palette.muted) }
        Txt(scope, 13, color = palette.muted)
        HorizontalDivider(color = palette.border)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Txt(hours(total) + " h", 26, bold = true, color = palette.tint)
                Txt("Block time", 12, color = palette.muted)
            }
            Column(Modifier.weight(1f)) {
                Txt(String.format(Locale.getDefault(), "%,d", entries.size), 26, bold = true, color = palette.tint)
                Txt("Flights", 12, color = palette.muted)
            }
        }
        ValueRow("Average block time", hours(if (minutes.isEmpty()) 0 else kotlin.math.round(total.toDouble() / minutes.size).toInt()) + " h")
        ValueRow("Longest block time", hours(minutes.maxOrNull() ?: 0) + " h")
        if (entries.any { it.segments.size > 1 }) Txt("Block time covers each full logbook entry.", 12, color = palette.muted)
    }
}

private const val australianPrefix = "VH-"
private const val australiaRegistrationLabel = "🇦🇺 Australia"
private const val otherRegistrationLabel = "Other"
private const val flightNumberLabel = "Flight number (optional)"
private const val aircraftRegistrationLabel = "Aircraft registration"
private val instrumentApproaches = listOf("ILS", "RNP", "RNP-AR", "GLS", "VOR", "NDB", "DME", "LOC")
private val australianMarks = Regex("VH-[A-Z0-9]{3}")
private val flightDateDisplay = DateTimeFormatter.ofPattern("MMM d uuuu", Locale.US)

@Composable internal fun EditorScreen(state: LogbookState, original: Entry?, simulator: Boolean, close: () -> Unit, draft: Boolean = false,
                                             convert: (() -> Unit)? = null, conversionSource: Entry? = null,
                                             conversionSaved: () -> Unit = close) {
    val p = PaletteNow.current
    val actual = original?.raw
    val context = androidx.compose.ui.platform.LocalContext.current
    val daylight = remember(context) { FlightLight(context) }
    val reference = original?.off
    val manualFlight = original == null && !simulator && !draft
    val aircraftHistory = remember(state.entries, manualFlight) {
        if (manualFlight) FlightAircraftHistory(state.entries) else null
    }
    var date by rememberSaveable { mutableStateOf((original?.date ?: LocalDate.now()).toString()) }
    var useTimestamps by rememberSaveable {
        mutableStateOf(reference != null && if (simulator) actual?.optBoolean("dateOnly") == false else original?.on != null)
    }
    var off by rememberSaveable { mutableStateOf(reference?.clock().orEmpty()) }
    var on by rememberSaveable { mutableStateOf(original?.on?.clock().orEmpty()) }
    var block by rememberSaveable { mutableStateOf(original?.block?.takeIf { it > 0 }?.let(::clockDuration).orEmpty()) }
    var condition by rememberSaveable { mutableStateOf(when (original?.conditions) { "night" -> "Night"; "both" -> "Day and night"; else -> "Day" }) }
    var night by rememberSaveable { mutableStateOf(original?.night?.let(::clockDuration).orEmpty()) }
    var estimated by rememberSaveable { mutableStateOf(original?.details?.objectValue("blockLight")?.optBoolean("isEstimated") == true) }
    var number by rememberSaveable { mutableStateOf(original?.number.orEmpty()) }
    var type by rememberSaveable { mutableStateOf(original?.type.orEmpty()) }
    var suggestedType by rememberSaveable { mutableStateOf<String?>(null) }
    val aircraftPickerOpen = rememberSaveable { mutableStateOf(false) }
    var reg by rememberSaveable { mutableStateOf(original?.registration.orEmpty().ifBlank { if (simulator) "" else australianPrefix }) }
    var literal by rememberSaveable {
        mutableStateOf(original?.details?.optBoolean("literalRegistration") == true ||
            original?.registration?.takeIf(String::isNotBlank)?.let { !australianMarks.matches(registration(it)) } == true)
    }
    var engine by rememberSaveable { mutableStateOf(if (original?.engine == "single") "Single-engine" else "Multi-engine") }
    var activity by rememberSaveable { mutableStateOf(original?.activity.orEmpty()) }
    var location by rememberSaveable { mutableStateOf(actual?.text("location").orEmpty()) }
    var pic by rememberSaveable { mutableStateOf(original?.pic.orEmpty()) }
    var other by rememberSaveable { mutableStateOf(original?.copilot.orEmpty()) }
    var crew by rememberSaveable { mutableStateOf(original?.crew?.joinToString(", ").orEmpty()) }
    var instrument by rememberSaveable { mutableStateOf(original?.instrument?.takeIf { it > 0 }?.let(::clockDuration).orEmpty()) }
    var usesInstrumentDefault by rememberSaveable { mutableStateOf(original == null && !simulator) }
    var instructor by rememberSaveable { mutableStateOf(original?.instructor?.takeIf { it > 0 }?.let(::clockDuration).orEmpty()) }
    var examiner by rememberSaveable { mutableStateOf(original?.examiner?.takeIf { it > 0 }?.let(::clockDuration).orEmpty()) }
    var approached by rememberSaveable { mutableStateOf(original?.details?.optBoolean("instrumentApproachConducted") ?: false) }
    var approaches by rememberSaveable { mutableStateOf(original?.details?.optJSONArray("approachProcedures")?.strings()?.joinToString(", ").orEmpty()) }
    var notes by rememberSaveable { mutableStateOf(original?.details?.text("remarks").orEmpty()) }
    val route = remember { mutableStateListOf<Pair<String, String>>().apply {
        addAll(original?.segments.orEmpty().ifEmpty { listOf("" to "") })
    } }
    val credits = remember { mutableStateMapOf<String, Triple<String, String, String>>().apply {
        capacities.keys.forEach { key ->
            val credit = original?.allocations?.get(key)
            put(key, Triple(credit?.number("minutes")?.toInt()?.let(::clockDuration).orEmpty(),
                credit?.number("nightMinutes")?.toInt()?.let(::clockDuration).orEmpty(),
                credit?.number("crossCountryMinutes")?.toInt()?.let(::clockDuration).orEmpty()))
        }
    } }
    val loggedMinutes = maxOf(credits.values.sumOf { minutes(it.first) ?: 0 }, minutes(instructor) ?: 0, minutes(examiner) ?: 0)
    val defaultInstrumentMinutes = (loggedMinutes.takeIf { it > 0 } ?: 30).coerceAtMost(30)
    val instrumentInput = when {
        !usesInstrumentDefault -> instrument
        defaultInstrumentMinutes == 30 -> "0.5"
        else -> clockDuration(defaultInstrumentMinutes)
    }
    val title = when {
        conversionSource != null -> if (simulator) "Convert to simulator session" else "Convert to flight"
        draft -> "Review entry"
        simulator -> if (original == null) "New simulator session" else "Edit simulator session"
        original?.review == true -> "Complete entry"
        original != null -> "Edit flight"
        else -> "Add Flight"
    }
    fun validated(text: String): Int? {
        if (text.isBlank()) return null
        return requireNotNull(minutes(text)) { "Use decimal hours or hours and minutes (H:MM)." }
    }
    val fields = buildList {
        add("Date (UTC)")
        if (useTimestamps) {
            add(if (simulator) "Start (HH:MM)" else "Off-block (HH:MM)")
            if (!simulator) add("On-block (HH:MM)")
        }
        if (!useTimestamps || simulator) add(if (simulator) "Simulator time (H:MM)" else "Block time (H:MM)")
        if (manualFlight) add(aircraftRegistrationLabel)
        add("Aircraft type")
        if (simulator) {
            add("Activity")
            add("Location")
        } else {
            if (!manualFlight) add(aircraftRegistrationLabel)
            add(flightNumberLabel)
            route.indices.forEach { index -> add("from-$index"); add("to-$index") }
            if (condition == "Day and night") add("Night block time (H:MM)")
            add("Pilot in command")
            add("Other crew")
            add("Crew names, separated by commas")
        }
        capacities.keys.forEach { key ->
            add(key)
            if (credits.getValue(key).first.isNotBlank()) {
                add("$key-night")
                if (!simulator) add("$key-cross")
            }
        }
        add("Instructor time (H:MM)")
        add("Examiner time (H:MM)")
        if (!simulator) add("Instrument flight time (H:MM)")
        if (!simulator) {
            add("Remarks")
        }
    }
    val optionalFields = buildSet {
        addAll(listOf(flightNumberLabel, "Location", "Pilot in command", "Other crew", "Crew names, separated by commas",
            "Instructor time (H:MM)", "Examiner time (H:MM)", "Instrument flight time (H:MM)", "Instrument ground time (H:MM)",
            "Remarks"))
        capacities.keys.forEach { key ->
            if (key != "pic" || loggedMinutes > 0) add(key)
            add("$key-night")
            add("$key-cross")
        }
    }
    val focus = LocalFocusManager.current
    val focusTargets = remember { mutableMapOf<String, FocusRequester>() }
    val order = FlightInputOrder(fields, optionalFields, focusTargets) { focus.clearFocus() }
    fun flightDate(): LocalDate? = runCatching { LocalDate.parse(date) }.getOrNull()
    fun completedRegistration(marks: String) =
        if (literal) marks.any(Char::isLetterOrDigit) else australianMarks.matches(marks)
    fun registrationType(marks: String = reg): String? {
        if (!completedRegistration(marks)) return null
        return flightDate()?.let { aircraftHistory?.typeForRegistration(marks, it) }
    }
    fun updateSuggestion(marks: String = reg) {
        if (manualFlight && (type.isBlank() || type == suggestedType)) {
            suggestedType = registrationType(marks)
            type = suggestedType.orEmpty()
        }
    }
    fun openAircraftPicker() {
        if (aircraftPickerOpen.value) return
        aircraftPickerOpen.value = true
        focus.clearFocus()
    }
    fun submitRegistration(marks: String) {
        if (!completedRegistration(marks)) return
        updateSuggestion(marks)
        if (type.isBlank()) openAircraftPicker()
        else order.advance("Aircraft type")
    }
    LaunchedEffect(date, aircraftHistory) { updateSuggestion() }
    fun registrationText(text: String): String {
        val marks = text.uppercase(Locale.ROOT)
        if (literal) return marks
        if (australianMarks.matches(reg) && marks.length > reg.length && marks.startsWith(reg)) return reg
        if (marks.startsWith(australianPrefix)) return marks
        if (marks == "VH") return australianPrefix
        val normalized = registration(marks)
        return if (marks.matches(Regex("[A-Z0-9]{0,3}"))) australianPrefix + marks else normalized
    }
    fun completePort(value: String) = daylight.completeAirportCode(value.uppercase(Locale.ROOT))
    CompositionLocalProvider(LocalFlightInputOrder provides order) {
        SheetPage(title, if (simulator) "sim" else "plane", close, back = "Cancel", footer = {
            ButtonTile(if (draft) "Update draft" else "Save entry", "check") {
                try {
                    val allocations = JSONObject()
                    credits.forEach { (key, value) ->
                        val (total, dark, cross) = value
                        validated(total)?.let { mins ->
                            val credit = json("minutes" to mins)
                            validated(dark)?.let { credit.put("nightMinutes", it) }
                            validated(cross)?.let { credit.put("crossCountryMinutes", it) }
                            allocations.put(key, credit)
                        }
                    }
                    val entry = json("id" to original?.id, "kind" to if (simulator) "simulator" else "flight",
                        "date" to date, "timing" to if (useTimestamps) "times" else "duration",
                        "offTime" to off, "onTime" to on, "minutes" to validated(block), "number" to number,
                        "aircraftType" to type, "activity" to activity, "location" to location,
                        "engineClass" to if (engine == "Single-engine") "single" else "multi",
                        "registration" to reg.takeUnless { !literal && it.startsWith(australianPrefix) && !australianMarks.matches(it) }, "literalRegistration" to literal, "allocation" to allocations,
                        "conditions" to when (condition) { "Night" -> "night"; "Day and night" -> "both"; else -> "day" },
                        "nightMinutes" to validated(night), "nightEstimated" to estimated, "pic" to pic, "copilot" to other,
                        "crew" to JSONArray(crew.split(',').map(String::trim).filter(String::isNotEmpty)),
                        "instructorMinutes" to validated(instructor), "examinerMinutes" to validated(examiner),
                        "instrumentMinutes" to if (simulator) original?.raw?.number("instrumentGroundMinutes")?.toInt() else validated(instrumentInput), "approachConducted" to approached,
                        "approaches" to JSONArray(approaches.split(',').map(String::trim).filter(String::isNotEmpty)),
                        "remarks" to notes, "route" to JSONArray(route.map { (a, b) -> JSONArray(listOf(a, b)) }))
                        .asNative(original)
                    if (draft) {
                        val review = state.importReview ?: error("Open the import review again.")
                        state.importReview = review.copy(entries = review.entries.map { if (it.key == entry.key) entry else it })
                        close()
                    } else if (conversionSource != null) {
                        state.convertEntry(conversionSource, entry, conversionSaved)
                    } else state.saveEntry(entry) { state.rememberAircraft(entry.type); close() }
                } catch (error: Exception) {
                    state.showError(title, if (error is java.time.DateTimeException) IllegalArgumentException("Enter a date as YYYY-MM-DD and times as HH:MM.") else error)
                }
            }
        }) {
            if (convert != null) ButtonTile(if (simulator) "Convert to flight" else "Convert to simulator session",
                if (simulator) "plane" else "sim", primary = false, onTap = convert)
            Panel {
                PanelTitle(if (simulator) "Simulator time (UTC)" else "Flight time (UTC)", "clock")
                val durationLabel = if (simulator) "Duration" else "Block time only"
                val timestampsLabel = if (simulator) "Block times" else "Off/on-block times"
                Segments(listOf(durationLabel, timestampsLabel), if (useTimestamps) timestampsLabel else durationLabel,
                    { useTimestamps = it == timestampsLabel })
                DateInput("Date (UTC)", date, if (simulator) null else flightDateDisplay) { date = it }
                if (useTimestamps) {
                    val completeClock: (String) -> Boolean = { runCatching { LocalTime.parse(it) }.isSuccess }
                    PatternInput(if (simulator) "Start (HH:MM)" else "Off-block (HH:MM)", off, clockPattern, completeClock) { off = it }
                    if (!simulator) PatternInput("On-block (HH:MM)", on, clockPattern, completeClock) { on = it }
                }
                if (!useTimestamps || simulator) {
                    DurationInput(if (simulator) "Simulator time (H:MM)" else "Block time (H:MM)", block, { block = it },
                        allowsZero = false)
                }
            }
            Panel {
                PanelTitle("Aircraft", "plane")
                if (!simulator) {
                    Segments(listOf(australiaRegistrationLabel, otherRegistrationLabel),
                        if (literal) otherRegistrationLabel else australiaRegistrationLabel, { format ->
                            val unrestricted = format == otherRegistrationLabel
                            if (literal != unrestricted) {
                                literal = unrestricted
                                if (unrestricted && reg == australianPrefix) reg = ""
                                if (!unrestricted) reg = registration(reg).takeIf(australianMarks::matches) ?: australianPrefix
                                updateSuggestion()
                            }
                        })
                }
                if (manualFlight) {
                    RegistrationInput(reg, literal, ::registrationText, completed = ::submitRegistration) {
                        reg = it
                        updateSuggestion()
                    }
                }
                Input("Aircraft type", type, { suggestedType = null; type = it })
                val recent = remember(state.entries, state.customAircraft, manualFlight) {
                    val standard = if (manualFlight) listOf("A320 CEO", "A320 NEO", "A321 CEO", "A321 NEO", "B787") else emptyList()
                    (state.entries.map(Entry::type) + state.customAircraft + standard)
                        .filter(String::isNotBlank).distinct().let { types ->
                            if (manualFlight) types.sorted() else types.take(18)
                        }
                }
                if (recent.isNotEmpty()) Pick("Recorded aircraft types", type, recent, expandedState = aircraftPickerOpen) {
                    suggestedType = null
                    type = it
                    order.advance("Aircraft type")
                }
                if (!simulator) {
                    if (!manualFlight) RegistrationInput(reg, literal, ::registrationText) { reg = it }
                    Input(flightNumberLabel, number, { number = it.uppercase(Locale.ROOT) })
                    Segments(listOf("Single-engine", "Multi-engine"), engine, { engine = it })
                } else {
                    Input("Activity", activity, { activity = it })
                    Input("Location", location, { location = it })
                }
            }
            if (!simulator) Panel {
                PanelTitle("Flown route", "route")
                route.forEachIndexed { i, (origin, destination) ->
                    if (route.size > 1) Row(verticalAlignment = Alignment.CenterVertically) {
                        Txt("Segment ${i+1}", 14, Modifier.weight(1f), bold = true)
                        ButtonTile("Remove", modifier = Modifier, primary = false) { route.removeAt(i) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Input("From", origin, { route[i] = it.uppercase(Locale.ROOT) to destination }, Modifier.weight(1f),
                            fieldId = "from-$i", completed = ::completePort)
                        Input("To", destination, { route[i] = origin to it.uppercase(Locale.ROOT) }, Modifier.weight(1f),
                            fieldId = "to-$i", completed = ::completePort)
                    }
                }
                ButtonTile("Add segment", "plus", primary = false) { route.add(route.last().second to "") }
            }
            Panel {
                PanelTitle("Conditions", "sun")
                Segments(listOf("Day", "Night", "Day and night"), condition, { condition = it; estimated = false })
                if (!simulator && condition == "Day and night") DurationInput("Night block time (H:MM)", night, { night = it; estimated = false })
                if (!simulator && useTimestamps) {
                    ButtonTile("Use route estimate", "sun", primary = false) {
                        val estimate = runCatching {
                            val start = LocalDate.parse(date).atClock(off)
                            val finish = flightOnBlock(start, on, original)
                            val dark = daylight.nightMinutes(route, start, finish) ?: error("Enter airports with known coordinates and valid block times.")
                            dark to durationMinutes(start, finish)
                        }
                        estimate.onSuccess { (dark, total) ->
                            night = clockDuration(dark)
                            condition = when (FlightLight.condition(dark, total)) { "day" -> "Day"; "night" -> "Night"; else -> "Day and night" }
                            estimated = true
                        }.onFailure { state.message = Message("Day and night", "Enter airports with known coordinates and valid block times.") }
                    }
                    if (estimated) Txt("Estimated from route and block times", 12, color = p.muted)
                }
            }
            if (!simulator) Panel {
                PanelTitle("Operating crew", "crew")
                CrewInput("Pilot in command", pic, state, { pic = it })
                if (state.hasProfile) ButtonTile("Use my name", primary = false) {
                    pic = state.profile.text("fullName")
                    order.advance("Pilot in command")
                }
                CrewInput("Other crew", other, state, { other = it })
                Input("Crew names, separated by commas", crew, { crew = it })
            }
            Panel {
                PanelTitle("Flight time by capacity", "profile")
                capacities.forEach { (key, name) ->
                    val (total, dark, cross) = credits.getValue(key)
                    DurationInput("$name time (H:MM)", total, { credits[key] = Triple(it, dark, cross) }, fieldId = key)
                    AnimatedVisibility(total.isNotBlank()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DurationInput("Night (H:MM)", dark, { credits[key] = Triple(total, it, cross) }, Modifier.weight(1f), fieldId = "$key-night")
                            if (!simulator) DurationInput("Cross-country", cross, { credits[key] = Triple(total, dark, it) }, Modifier.weight(1f), fieldId = "$key-cross")
                        }
                    }
                }
                DurationInput("Instructor time (H:MM)", instructor, { instructor = it })
                DurationInput("Examiner time (H:MM)", examiner, { examiner = it })
            }
            if (!simulator) Panel {
                PanelTitle("Instrument flying", "filter")
                DurationInput("Instrument flight time (H:MM)", instrumentInput, {
                    usesInstrumentDefault = false
                    instrument = it
                })
                if (!simulator) {
                    ApproachPicker(approaches, approached) {
                        approaches = it.joinToString(", ")
                        approached = it.isNotEmpty()
                    }
                }
            }
            if (!simulator) Panel { PanelTitle("Remarks", "book"); Input("Remarks", notes, { notes = it }, multi = true) }
        }
    }
}

@Composable private fun ApproachPicker(value: String, conducted: Boolean, change: (List<String>) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val summary = value.ifBlank { if (conducted) "Type not recorded" else "Select approaches" }
    OpenRow("Instrument approaches", summary, "filter") {
        focus.clearFocus()
        open = true
    }
    if (open) {
        val selected = value.split(',').map { it.trim().uppercase(Locale.ROOT) }.filter(String::isNotEmpty).toSet()
        InstrumentApproachDialog(selected, close = { open = false }, change = change)
    }
}

@Composable private fun InstrumentApproachDialog(selected: Set<String>, close: () -> Unit, change: (List<String>) -> Unit) {
    val p = PaletteNow.current
    val shape = RoundedCornerShape(20.dp)
    val choices = instrumentApproaches + (selected - instrumentApproaches.toSet()).sorted()
    var selection by rememberSaveable { mutableStateOf(ArrayList(selected)) }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.padding(20.dp).widthIn(max = 440.dp).fillMaxWidth().clip(shape)
            .background(p.surface).border(1.dp, p.border, shape)) {
            Row(Modifier.fillMaxWidth().background(p.header).padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Glyph("filter", Color.White, Modifier.size(22.dp))
                Txt("Instrument approaches", 20, bold = true, color = Color.White)
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Txt("Select all approaches flown.", 14, color = p.muted)
                for (pair in choices.chunked(2)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (procedure in pair) {
                            val checked = procedure in selection
                            val tile = RoundedCornerShape(10.dp)
                            Row(Modifier.weight(1f).heightIn(min = 48.dp).clip(tile)
                                .background(if (checked) p.tint.copy(alpha = 0.12f) else p.inset)
                                .border(1.dp, if (checked) p.tint else p.border, tile)
                                .toggleable(checked, role = Role.Checkbox) { enabled ->
                                    selection = ArrayList(if (enabled) selection + procedure else selection - procedure)
                                }.padding(horizontal = 9.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Checkbox(checked, onCheckedChange = null)
                                Txt(procedure, 15, bold = true)
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ButtonTile("Cancel", modifier = Modifier.weight(1f), primary = false, onTap = close)
                ButtonTile("Done", modifier = Modifier.weight(1f)) {
                    if (selection.toSet() != selected) change(choices.filter(selection::contains))
                    close()
                }
            }
        }
    }
}

@Composable private fun RegistrationInput(value: String, literal: Boolean, normalize: (String) -> String,
    completed: ((String) -> Unit)? = null, update: (String) -> Unit) {
    val label = aircraftRegistrationLabel
    val p = PaletteNow.current
    val order = LocalFlightInputOrder.current
    val prefixOnly = !literal && value == australianPrefix
    var input by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    val displayed = if (input.text == value) input else TextFieldValue(value, TextRange(value.length))
    val modifier = Modifier.fillMaxWidth().onFocusChanged { focus ->
        if (focus.isFocused && prefixOnly) input = TextFieldValue(value, TextRange(value.length))
    }
    fun finish(registration: String) {
        if (completed != null) completed(registration) else order?.advance(label)
    }
    OutlinedTextField(displayed, { edited ->
        if (edited.text == value) {
            input = if (prefixOnly && edited.selection.collapsed) edited.copy(selection = TextRange(value.length)) else edited
        } else {
            val registration = normalize(edited.text)
            input = if (registration.length == edited.text.length) edited.copy(text = registration)
                else TextFieldValue(registration, TextRange(registration.length))
            update(registration)
            if (registration != value && !literal && australianMarks.matches(registration)) finish(registration)
        }
    }, modifier.then(if (order == null) Modifier else Modifier.focusRequester(order.target(label))),
        label = { Txt(label, 13, color = p.muted) }, singleLine = true, textStyle = inputTextStyle,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrect = false, imeAction = ImeAction.Next),
        keyboardActions = KeyboardActions(onNext = { finish(value) }),
        colors = inputColors(), shape = RoundedCornerShape(11.dp))
}

internal fun clockDuration(minutes: Int) = "%d:%02d".format(Locale.ROOT, minutes / 60, minutes % 60)

@Composable internal fun DateInput(label: String, selected: String, displayFormat: DateTimeFormatter? = null,
                                      earliest: LocalDate = LocalDate.of(1900, 1, 1), latest: LocalDate = LocalDate.now(),
                                      onDate: (String) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    var editing by remember { mutableStateOf(false) }
    val parsed = remember(selected) { runCatching { LocalDate.parse(selected) }.getOrNull() }
    val current = parsed ?: LocalDate.now()
    val text = if (editing || displayFormat == null) null else parsed?.format(displayFormat)
    val order = LocalFlightInputOrder.current
    if (choosing) LogbookDatePicker(label, current, earliest.coerceAtMost(latest), latest, { choosing = false }) { date ->
        onDate(date.toString())
        order?.advance(label)
        choosing = false
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Input(label, text ?: isoDatePattern.digits(selected), { onDate(isoDatePattern.format(isoDatePattern.digits(it))) },
            Modifier.weight(1f).onFocusChanged { editing = it.isFocused }, keyboard = digitsKeyboard,
            transformation = if (text == null) isoDatePattern else VisualTransformation.None,
            completed = { value ->
                val date = isoDatePattern.format(isoDatePattern.digits(value))
                dateOrNull(date)?.let { it in earliest..latest } == true
            })
        ButtonTile("Date", "calendar", Modifier, primary = false) {
            if (displayFormat != null) focus.clearFocus()
            choosing = true
        }
    }
}

internal fun upcomingEntries(book: JSONObject, now: Instant, saved: List<Entry>): List<Entry> {
    val ids = saved.map(Entry::id).toSet()
    return book.objectValue("roster").list("days").flatMap { day ->
        day.list("activities").mapNotNull { activity ->
            val flight = activity.optJSONObject("flight") ?: return@mapNotNull null
            val id = flight.text("id")
            val start = activity.number("departure")?.instant() ?: return@mapNotNull null
            val end = activity.number("arrival")?.instant()
            if (id in ids || (end ?: start) <= now) return@mapNotNull null
            val from = activity.text("origin")
            val to = activity.text("destination")
            Entry(false, json("id" to id, "number" to activity.text("code"), "aircraftType" to flight.text("aircraftType"),
                "origin" to from, "destination" to to, "offBlock" to start.apple(), "onBlock" to end?.apple(),
                "provisional" to true, "details" to json("operatingCrew" to flight.optJSONArray("operatingCrew"))))
        }
    }.sortedBy { it.off }
}

@Composable private fun CrewInput(label: String, value: String, state: LogbookState, onChange: (String) -> Unit) {
    val suggestions = remember(state.entries) {
        state.entries.flatMap { it.crew + it.pic + it.copilot }.filter(String::isNotBlank)
            .distinctBy(::crewKey).sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
    Input(label, value, onChange)
    if (value.trim().isNotBlank()) {
        suggestions.filter { it != value && (crewIdentity(it).startsWith(crewIdentity(value)) || crewIdentity(it.substringAfterLast(" ")).startsWith(crewIdentity(value))) }.take(4).forEach { candidate ->
            OpenRow(candidate, symbol = "profile") { onChange(candidate) }
        }
    }
}

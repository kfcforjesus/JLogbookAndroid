package com.example.jlogbook

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.YearMonth

@Composable internal fun ImportScreen(state: LogbookState, activity: MainActivity, engine: LocalInterchange, close: () -> Unit, startEmpty: (() -> Unit)? = null) {
    val p = PaletteNow.current
    var order by rememberSaveable { mutableStateOf("Automatic") }
    var clock by rememberSaveable { mutableStateOf("Automatic") }
    SheetPage("Import logbook", "import", startEmpty ?: close, back = if (startEmpty == null) "Cancel" else "Start empty") {
        if (startEmpty != null) Panel {
            PanelTitle("Bring in your existing logbook", "book")
            Txt("Choose an export, then review your flights and simulator sessions before saving.", color = p.muted)
            ValueRow("LogTen", "Export Flights (Tab)")
            ValueRow("ForeFlight", "Logbook CSV")
            ValueRow("Other logbooks", "CSV, spreadsheet or tab-delimited text")
        }
        Panel {
            PanelTitle("Import a logbook", "import")
            Txt("Choose a LogTen Pro tab export, a ForeFlight logbook, or a spreadsheet with your flight records.", color = p.muted)
            Txt("Numeric dates", 14, bold = true)
            Segments(listOf("Automatic", "Day first", "Month first"), order, { order = it })
            Txt("Clock times without a time zone", 14, bold = true)
            Segments(listOf("Automatic", "UTC", "Unknown zone"), clock, { clock = it })
            ButtonTile("Choose logbook export", "import") {
                activity.choose(arrayOf("*/*")) { uri ->
                    state.work("Reading logbook…") {
                        val bytes = state.io { activity.read(uri, 24 * 1024 * 1024) }
                        val review = engine.import(bytes, state.entries, order, clock)
                        state.importSelection = null
                        state.importReview = review
                    }
                }
            }
        }
    }
}

@Composable internal fun RosterSyncScreen(state: LogbookState, activity: MainActivity, close: () -> Unit) {
    val p = PaletteNow.current
    var staffNumber by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf(state.cwpAccount == null) }
    var range by rememberSaveable { mutableStateOf(CwpRange.LATEST) }
    var month by rememberSaveable { mutableStateOf(state.lastRosterMonth()) }
    val canSubmit = !editing && state.cwpAccount != null || staffNumber.isNotBlank() && password.isNotEmpty()
    fun start(individually: Boolean) {
        val from = if (range == CwpRange.FROM) runCatching { YearMonth.parse(month).atDay(1) }.getOrNull() else null
        if (range == CwpRange.FROM && from == null) {
            state.message = Message("Roster history", "Enter the start month as YYYY-MM.")
            return
        }
        state.rememberRosterMonth(month)
        state.cwpDownload(if (editing) staffNumber else "", if (editing) password else "", range, from, individually)
        password = ""
    }
    if (state.choosingRosterTimeMode) {
        androidx.compose.ui.window.Dialog(onDismissRequest = state::dismissRosterTimeMode) {
            Panel {
                PanelTitle("Roster time mode", "clock")
                Txt("Choose the time mode used when this PDF was downloaded.", color = p.muted)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CwpTimeMode.entries.forEach { mode ->
                        ButtonTile(mode.label, modifier = Modifier.weight(1f), primary = false) {
                            state.chooseRosterTimeMode(mode)
                        }
                    }
                }
                ButtonTile("Cancel", "close", primary = false, onTap = state::dismissRosterTimeMode)
            }
        }
    }
    var dismissedWait by remember { mutableStateOf<String?>(null) }
    val progress = state.rosterSyncProgress
    if (progress != null) {
        RosterSyncProgressScreen(progress, state.canStopWork, cancel = state::stopWork, review = state::stopMatchingAndReview)
        val minute = progress.waitingMinutes
        if (minute != null && minute >= 3 && state.canStopWork) {
            val wait = "${progress.section?.number}/${progress.section?.limit}/$minute"
            if (dismissedWait != wait) {
                BrandedAlert(Message("Still waiting for CWP",
                    "CWP has spent $minute minutes preparing the roster PDF. You can keep waiting. This PDF request times out after five minutes.",
                    "clock", "Keep waiting", "Cancel sync", cancelAction = state::stopWork)) { dismissedWait = wait }
            }
        }
        return
    }
    SideEffect { dismissedWait = null }
    SheetPage("Sync", "down", close, back = "Cancel") {
        Panel {
            PanelTitle("Crew Web Portal", "globe")
            if (editing) {
                Input("CWP staff number", staffNumber, { staffNumber = it },
                    keyboard = if (staffNumber.any(Char::isLetter)) androidx.compose.foundation.text.KeyboardOptions.Default else digitsKeyboard)
                Input("CWP password", password, { password = it }, secret = true)
                Txt("JLogbook saves your login securely after CWP accepts it.", 13, color = p.muted)
                if (state.cwpAccount != null) ButtonTile("Use saved login", primary = false) { editing = false }
            } else {
                ValueRow("Saved CWP login", state.cwpAccount.orEmpty(), inset = true)
                ButtonTile("Change login", "settings", primary = false) { editing = true; staffNumber = state.cwpAccount.orEmpty() }
                ButtonTile("Forget saved login", primary = false) {
                    state.message = Message("Forget CWP login?", "This device will ask for your staff number and password next time.",
                        "globe", "Forget login", "Cancel", { state.forgetCwp(); editing = true; staffNumber = "" })
                }
            }
        }
        Panel {
            PanelTitle("Roster history", "calendar")
            Segments(CwpRange.entries.map { it.label }, range.label,
                { label -> range = CwpRange.entries.first { it.label == label } },
                symbols = listOf("clock", "calendar", "backup"))
            Txt(when (range) {
                CwpRange.LATEST -> "Downloads the latest published roster period."
                CwpRange.FROM -> "Downloads roster periods from the selected month."
                CwpRange.ALL -> "Downloads every roster period available in CWP."
            }, 13, color = p.muted)
            if (range == CwpRange.FROM) {
                val today = YearMonth.now()
                val lower = state.history.number("joinedOn")?.instant()?.day()?.let(YearMonth::from)
                    ?: YearMonth.of(2004, 1)
                val selected = (runCatching { YearMonth.parse(month) }.getOrNull() ?: today)
                    .coerceIn(minOf(lower, today), today)
                val monthNames = (1..12).map { selected.withMonth(it) }.filter { it in lower..today }
                    .associateBy { it.month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault()) }
                Pick("Start month", selected.month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault()),
                    monthNames.keys.toList()) { name -> month = monthNames.getValue(name).toString() }
                Pick("Year", selected.year.toString(), (today.year downTo minOf(today.year, lower.year)).map(Int::toString)) {
                    month = selected.withYear(it.toInt()).coerceIn(minOf(lower, today), today).toString()
                }
            }
        }
        ButtonTile("Download roster", "down", enabled = canSubmit) { start(false) }
        if (range != CwpRange.LATEST) ButtonTile("Download individual periods", "calendar", primary = false, enabled = canSubmit) { start(true) }
        ButtonTile("Choose a CWP roster PDF", "import", primary = false) {
            activity.choose(arrayOf("application/pdf")) { uri ->
                state.readRosterPdf { activity.read(uri, 10_000_000) }
            }
        }
        ButtonTile("Open CWP", "globe", primary = false) { activity.openWebsite("$cwpOrigin/CWP_WA/CWP_Reports.aspx") }
    }
}

@Composable internal fun ImportReviewScreen(state: LogbookState, review: ImportReview, open: (Screen) -> Unit, close: () -> Unit, done: () -> Unit, createProfile: () -> Unit = {}) {
    val p = PaletteNow.current
    val all = remember(review.entries) { review.entries.map(Entry::key).toSet() }
    val selected = state.importSelection ?: all
    val pending = remember(state.book) { state.book.pendingRosterReplacementIDs() }
    val count = selected.count { it in all }
    Column(Modifier.fillMaxSize().background(p.canvas).navigationBarsPadding()) {
        ModalHeader(if (review.roster) "Review flights" else "Review import", "import", "Cancel", close)
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                Panel {
                    PanelTitle("Import review", "check")
                    ValueRow("Flights", review.entries.count { !it.simulator }.toString())
                    ValueRow("Simulator sessions", review.entries.count { it.simulator }.toString())
                    if (review.duplicates > 0) ValueRow("Already recorded", review.duplicates.toString())
                    if (review.roster && review.rosterFlightCount > 0) {
                        Txt("%,d of %,d flights have aircraft registrations".format(
                            review.rosterRegistrationsMatched, review.rosterFlightCount), 13, bold = true)
                    }
                    if (review.days.isNotEmpty()) ValueRow("Roster days", review.days.size.toString())
                    if (review.warnings.isNotEmpty()) {
                        Txt(review.warnings.take(7).joinToString("\n"), 13, color = p.warning)
                        if (review.warnings.size > 7) Txt("${review.warnings.size - 7} more rows need review", 12, color = p.muted)
                    }
                    if (review.entries.isNotEmpty()) ButtonTile(if (count == review.entries.size) "Clear selection" else "Select all", primary = false) {
                        state.importSelection = if (count == review.entries.size) emptySet() else all
                    }
                }
            }
            val candidates = review.rosterReplacements.filter { it.saved.id in pending }
            if (review.roster && pending.size > candidates.size) {
                item { Txt("Some requested replacements have no changed sector in this download. You can edit those flights directly.", 13) }
            }
            items(candidates, key = { it.saved.key }) { candidate ->
                Panel {
                    PanelTitle("Replace ${candidate.saved.number} from roster", "sync")
                    ValueRow("Saved (UTC)", "${candidate.saved.off?.clock().orEmpty()} → ${candidate.saved.on?.clock().orEmpty()} · ${candidate.saved.type}")
                    ValueRow("Roster (UTC)", "${candidate.source.off?.clock().orEmpty()} → ${candidate.source.on?.clock().orEmpty()} · ${candidate.source.type}")
                    Txt("This uses the roster’s times and credits.", 13)
                    ButtonTile("Use roster version", "check") { state.acceptRosterReplacement(candidate) }
                }
            }
            items(review.entries, key = Entry::key) { entry ->
                Row(Modifier.fillMaxWidth().background(p.surface, RoundedCornerShape(10.dp)), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(entry.key in selected, { checked ->
                        state.importSelection = if (checked) selected + entry.key else selected - entry.key
                    })
                    Box(Modifier.weight(1f)) {
                        EntryRow(entry) { open(Screen(if (entry.simulator) "draft-sim" else "draft-flight", entry)) }
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().background(p.surface).padding(13.dp)) {
            ButtonTile(if (count == 0) "Save roster data" else "Save $count ${if (count == 1) "entry" else "entries"}", "check",
                enabled = count > 0 || review.days.isNotEmpty() || review.opening != null) {
                if (!review.roster && !state.hasPilotDetails) createProfile()
                else state.saveImport(review, selected, done)
            }
        }
    }
}

@Composable internal fun RevisionScreen(revision: CwpRevision, close: () -> Unit, open: () -> Unit) {
    val p = PaletteNow.current
    SheetPage("Roster revision", "calendar", close, back = "Back to Sync", footer = { ButtonTile("Open CWP", "globe", onTap = open) }) {
        Panel(edge = p.warning.copy(alpha = 0.65f)) {
            PanelTitle("Sync paused", "!", p.warning)
            Txt("Review and acknowledge the revision in CWP, then return to Sync and tap Download roster.", 14)
        }
        val changes = revision.changes
        if (changes == null) Panel { Txt("The comparison couldn’t be loaded. You can review the full revision in CWP.", color = p.muted) }
        else {
            Panel {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    listOf("Changed" to p.tint, "Added" to p.green, "Removed" to p.warning).forEach { (key, color) ->
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Txt(changes.count { it.label == key }.toString(), 24, bold = true, color = color)
                            Txt(key, 12, color = p.muted)
                        }
                    }
                }
                Txt("Time mode · ${revision.timeMode ?: "As displayed in CWP"}", 13, color = p.muted)
                if (changes.isEmpty()) Txt("The displayed activities match the previous roster. CWP still requires you to review this revision.", color = p.muted)
            }
            changes.groupBy { it.entry.day }.forEach { (day, rows) ->
                day?.let { Txt(it.label(), 17, bold = true) }
                rows.forEach { change ->
                    val color = when (change.label) { "Added" -> p.green; "Removed" -> p.warning; else -> p.tint }
                    Panel {
                        PanelTitle(change.entry.code, "plane", color)
                        Txt(change.label, 13, bold = true, color = color)
                        val previous = change.old
                        val revised = change.new
                        if (previous != null && revised != null) {
                            if (previous.day != revised.day) ValueRow("Activity date", "${previous.day?.label()} → ${revised.day?.label()}")
                            if (previous.route != revised.route) {
                                ValueRow("Previous route", previous.route, inset = true)
                                ValueRow("Revised route", revised.route, inset = true)
                            } else if (revised.route.isNotBlank()) ValueRow("Route", revised.route)
                            change.fields.filter { it !in listOf("Dep", "Arr") }.forEach { key ->
                                ValueRow(revisionLabel(key), "${previous.values[key].orEmpty().ifBlank { "None" }} → ${revised.values[key].orEmpty().ifBlank { "None" }}")
                            }
                        } else {
                            if (change.entry.route.isNotBlank()) ValueRow("Route", change.entry.route)
                            change.entry.values.entries.filter { it.key !in listOf("Activity", "Dep", "Arr") && it.value.isNotBlank() }
                                .forEach { (key, value) -> ValueRow(revisionLabel(key), value) }
                        }
                    }
                }
            }
        }
    }
}

private fun revisionLabel(key: String) = mapOf("Checkin" to "Check-in", "Checkout" to "Check-out", "AcType" to "Aircraft type",
    "AcVersion" to "Aircraft version", "DD" to "Duty designator", "Cat" to "Category")[key] ?: key

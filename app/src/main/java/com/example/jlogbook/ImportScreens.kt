package com.example.jlogbook

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.OnBackPressedCallback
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
    var showingConversion by rememberSaveable { mutableStateOf(false) }
    if (showingConversion) {
        DisposableEffect(activity) {
            val callback = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { showingConversion = false }
            }
            activity.onBackPressedDispatcher.addCallback(activity, callback)
            onDispose { callback.remove() }
        }
        SpreadsheetConversionScreen(state, activity) { showingConversion = false }
        return
    }
    SheetPage("Import logbook", "import", startEmpty ?: close, back = if (startEmpty == null) "Cancel" else "Start empty",
        footer = {
            ButtonTile("Choose logbook export", "import") {
                activity.choose(arrayOf("*/*")) { uri ->
                    state.work("Reading logbook…") {
                        val bytes = state.io { activity.read(uri, 24 * 1024 * 1024) }
                        val review = engine.import(bytes, state.entries, order, clock)
                        state.importSelection = null
                        state.importReview = state.prepareExternalImport(review)
                    }
                }
            }
        }) {
        Panel {
            PanelTitle(if (startEmpty == null) "Choose an export" else "Bring in your existing logbook", "book")
            ValueRow("LogTen", "Export Flights (Tab)")
            ValueRow("ForeFlight", "Logbook CSV")
            ValueRow("JLogbook Import CSV", "Choose the converted file you received from Ben")
            ValueRow("Other logbooks", "CSV, spreadsheet or tab-delimited text")
        }
        Panel {
            OpenRow("Get help with a custom Excel logbook", "Send Ben the workbook for conversion", "table") {
                showingConversion = true
            }
        }
        Panel {
            PanelTitle("Numeric dates", "calendar")
            Segments(listOf("Automatic", "Day first", "Month first"), order, { order = it })
            Txt(when (order) {
                "Day first" -> "Reads 03/04/2025 as 3 April 2025."
                "Month first" -> "Reads 03/04/2025 as 4 March 2025."
                else -> "Reads ForeFlight dates month first and other numeric dates day first."
            }, 13, color = p.muted)
        }
        Panel {
            PanelTitle("Clock times without a time zone", "clock")
            Segments(listOf("Automatic", "UTC", "Unknown zone"), clock, { clock = it })
            Txt(when (clock) {
                "UTC" -> "Reads times without a time zone as UTC."
                "Unknown zone" -> "Keeps the flight date and logged duration when the time zone is unknown."
                else -> "Uses UTC for LogTen's dated flight export times."
            }, 13, color = p.muted)
        }
        if (startEmpty == null && state.entries.any { !it.simulator && it.details.has("logTen") }) {
            OpenRow("Review saved imports", "Aircraft, day and night, and flight time", "check") { state.reviewSavedImports() }
        }
    }
}

private const val conversionRecipient = "BACornett@gmail.com"

@Composable private fun SpreadsheetConversionScreen(state: LogbookState, activity: MainActivity, close: () -> Unit) {
    val p = PaletteNow.current
    var attachment by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    SheetPage("Custom Excel logbook", "table", close) {
        Panel {
            PanelTitle("Get help converting your workbook", "import")
            Txt("Send your Excel logbook to Ben. When you get the converted JLogbook Import CSV back, open Import and choose the returned file.")
            Txt(conversionRecipient, bold = true, color = p.tint)
            ButtonTile("Copy email address", primary = false) {
                activity.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("JLogbook conversion email", conversionRecipient))
            }
        }
        Panel {
            Txt("Your workbook may contain personal or crew details. Check the file before you send it.", color = p.muted)
            if (name.isNotBlank()) ValueRow("Excel workbook", name)
            ButtonTile(if (attachment == null) "Choose Excel workbook" else "Choose a different workbook", "table") {
                activity.choose(arrayOf(
                    "application/vnd.ms-excel",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/vnd.ms-excel.sheet.macroEnabled.12",
                    "application/vnd.ms-excel.sheet.binary.macroEnabled.12"
                )) { uri ->
                    name = runCatching {
                        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    }.getOrNull() ?: "Excel workbook"
                    attachment = uri.toString()
                }
            }
            attachment?.let { selection ->
                ButtonTile("Open email draft", "import", primary = false) {
                    val uri = Uri.parse(selection)
                    val draft = Intent(Intent.ACTION_SEND).apply {
                        type = activity.contentResolver.getType(uri) ?: "application/vnd.ms-excel"
                        putExtra(Intent.EXTRA_EMAIL, arrayOf(conversionRecipient))
                        putExtra(Intent.EXTRA_SUBJECT, "JLogbook Excel conversion request")
                        putExtra(Intent.EXTRA_TEXT, "Hi Ben, please convert the attached Excel logbook for import into JLogbook.")
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newUri(activity.contentResolver, "Excel workbook", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try {
                        activity.startActivity(Intent.createChooser(draft, "Email Excel workbook"))
                    } catch (error: ActivityNotFoundException) {
                        state.showError("Open email draft", error)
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
    var showEntries by rememberSaveable(review.roster) { mutableStateOf(review.roster) }
    var showWarnings by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(p.canvas).navigationBarsPadding()) {
        ModalHeader(if (review.roster) "Review flights" else "Import summary", "import", "Cancel", close)
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                Panel {
                    PanelTitle(if (review.roster) "Roster history" else review.sourceFormat, "check")
                    Txt("%,d".format(count), 32, bold = true)
                    Txt("Entries selected", 13, color = p.muted)
                    val flights = review.entries.filterNot(Entry::simulator)
                    val sessions = review.entries.filter(Entry::simulator)
                    val mixedSimulatorTime = flights.sumOf { it.details.objectValue("logTen").whole("simulatorMinutes") }
                    ValueRow("Flights", "%,d · %s h".format(flights.size, hours(flights.sumOf(Entry::block))))
                    ValueRow("Simulator sessions", "%,d · %s h".format(sessions.size, hours(sessions.sumOf(Entry::block))))
                    if (mixedSimulatorTime > 0) ValueRow("Simulator time on flight rows", hours(mixedSimulatorTime) + " h")
                    if (review.duplicates > 0) ValueRow("Already recorded", review.duplicates.toString())
                    if (review.roster && review.rosterFlightCount > 0) {
                        Txt("%,d of %,d flights have aircraft registrations".format(
                            review.rosterRegistrationsMatched, review.rosterFlightCount), 13, bold = true)
                    }
                    if (review.days.isNotEmpty()) ValueRow("Roster days", review.days.size.toString())
                    if (review.missingRosterPeriods.isNotEmpty()) {
                        PanelTitle("Roster periods still missing", "calendar", p.warning)
                        Txt("You can save the periods CWP supplied.", 13, color = p.muted)
                        review.missingRosterPeriods.forEach { (first, last) ->
                            Txt("${first.label()} – ${last.label()}", 13, color = p.warning)
                        }
                    }
                    if (review.warnings.isNotEmpty()) OpenRow("Rows skipped", review.warnings.size.toString(), "!") {
                        showWarnings = !showWarnings
                    }
                    if (!review.roster && review.entries.isNotEmpty()) {
                        OpenRow(if (showEntries) "Hide entries" else "Review entries", "%,d".format(review.entries.size), "book") {
                            showEntries = !showEntries
                        }
                    }
                    if (showEntries && review.entries.isNotEmpty()) ButtonTile(if (count == review.entries.size) "Clear selection" else "Select all", primary = false) {
                        state.importSelection = if (count == review.entries.size) emptySet() else all
                    }
                }
            }
            if (showWarnings) items(review.warnings) { warning -> Txt(warning, 13, color = p.warning) }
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
            if (showEntries) items(review.entries, key = Entry::key) { entry ->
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
            val saveLabel = when {
                count > 0 -> "Save $count ${if (count == 1) "entry" else "entries"}"
                !review.roster -> "Update matching flights"
                else -> "Save roster data"
            }
            ButtonTile(saveLabel, "check",
                enabled = count > 0 || review.days.isNotEmpty() || review.opening != null || review.externalLinks.isNotEmpty()) {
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

@Composable internal fun ImportCorrectionsScreen(state: LogbookState, ids: Set<String>, close: () -> Unit) {
    val p = PaletteNow.current
    var proposals by remember(ids) { mutableStateOf<List<ImportCorrection>?>(null) }
    var aircraft by rememberSaveable { mutableStateOf(true) }
    var light by rememberSaveable { mutableStateOf(true) }
    var credit by rememberSaveable { mutableStateOf(true) }
    var registration by rememberSaveable { mutableStateOf(false) }
    var utc by rememberSaveable { mutableStateOf(false) }
    var changes by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(ids) {
        proposals = state.importedCorrections(ids)
        if (proposals.isNullOrEmpty()) close()
    }
    val options = proposals.orEmpty()
    val aircraftCount = options.count { it.registration != null }
    val lightCount = options.count { it.light != null && (utc || !it.needsUtc) }
    val creditCount = options.count { it.credit != null }
    val missing = options.filter { it.entry.registration.isBlank() }
    val candidateIDs = if (!registration) emptySet() else missing.map { it.entry.id }.toSet()
    val hasUnzoned = options.any { it.needsUtc || it.entry.registration.isBlank() && it.entry.off == null &&
        it.entry.details.objectValue("logTen").text("reportedOut").isNotBlank() }
    val enabled = aircraft && aircraftCount > 0 || light && lightCount > 0 ||
        credit && creditCount > 0 || candidateIDs.isNotEmpty()
    Column(Modifier.fillMaxSize().background(p.canvas).navigationBarsPadding()) {
        ModalHeader(if (changes) "Review changes" else "Review flight corrections", "check",
            if (changes) "Back" else "Not now", { if (changes) changes = false else close() })
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp),
            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (changes) {
                items(options.filter { it.registration != null || it.light != null || it.credit != null }, key = { it.entry.key }) { proposal ->
                    Panel {
                        PanelTitle(proposal.entry.title, "plane")
                        if (proposal.registration != null) {
                            ValueRow("Registration", proposal.registration)
                            proposal.type?.let { ValueRow("Aircraft type", it) }
                        }
                        if (proposal.light != null && (!proposal.needsUtc || utc)) {
                            ValueRow("Day / night", "${hours(proposal.entry.block - proposal.light)} / ${hours(proposal.light)} h")
                        }
                        proposal.credit?.let { ValueRow("Flight time", if (it == "pic") "PIC" else "Co-pilot") }
                    }
                }
            } else {
                item {
                    Panel {
                        PanelTitle("Fix imported flight details", "check")
                        Txt("Review aircraft registrations and types, estimate missing day and night time, and fill missing pilot credit when a crew name matches your profile.", 14, color = p.muted)
                        if (proposals == null) Txt("Checking imported flights…", 14, color = p.muted)
                    }
                }
                if (aircraftCount > 0) item { CorrectionOption("Correct aircraft details", "$aircraftCount flights", aircraft) { aircraft = it } }
                if (lightCount > 0 || options.any { it.needsUtc }) item {
                    CorrectionOption("Fill missing day and night time", "$lightCount estimates from block times and civil twilight", light) { light = it }
                }
                if (creditCount > 0) item { CorrectionOption("Fill missing flight time by capacity", "$creditCount pilot name matches", credit) { credit = it } }
                if (missing.isNotEmpty()) item {
                    CorrectionOption("Find missing registrations", "${missing.size} imported flights without a registration", registration) { registration = it }
                }
                if (hasUnzoned) item {
                    CorrectionOption("My LogTen Out and In times are UTC", "Use unzoned export times for estimates and registration matching.", utc) { utc = it }
                }
                if (aircraftCount + lightCount + creditCount > 0) item {
                    OpenRow("Review changes", "", "book") { changes = true }
                }
            }
        }
        if (!changes) Column(Modifier.fillMaxWidth().background(p.surface).padding(12.dp)) {
            ButtonTile(if (enabled && candidateIDs.isNotEmpty()) "Apply corrections and match registrations" else "Apply corrections",
                "check", enabled = enabled) { state.applyImportCorrections(options, aircraft, light, credit, utc, candidateIDs) }
        }
    }
}

@Composable private fun CorrectionOption(title: String, subtitle: String, checked: Boolean, select: (Boolean) -> Unit) {
    val p = PaletteNow.current
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Txt(title, 15, bold = true)
                Txt(subtitle, 13, color = p.muted)
            }
            androidx.compose.material3.Switch(checked, select)
        }
    }
}

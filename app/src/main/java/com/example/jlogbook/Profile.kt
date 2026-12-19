package com.example.jlogbook

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

internal val fleets = linkedMapOf("Airbus" to "Airbus", "Airbus A330" to "Airbus A330", "Boeing 717" to "Boeing 717",
    "Boeing" to "Boeing 787", "Beechcraft 1900" to "Beechcraft 1900")

@Composable internal fun CareerStatus(complete: Boolean, onTap: (() -> Unit)? = null) {
    val p = PaletteNow.current
    val color = if (complete) p.green else p.warning
    val shape = RoundedCornerShape(11.dp)
    val interaction = if (onTap != null) Modifier.clickable(onClick = onTap) else Modifier
    Row(Modifier.fillMaxWidth().clip(shape).background(color.copy(alpha = 0.12f)).then(interaction).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Glyph(if (complete) "check" else "!", color, Modifier.size(19.dp))
        Txt(if (complete) "Career progression complete" else "Career progression incomplete", 14, Modifier.weight(1f), bold = true, color = color)
        if (onTap != null) Glyph("next", color, Modifier.size(15.dp))
    }
}

@Composable internal fun ProfileScreen(state: LogbookState, open: (Screen) -> Unit) {
    val p = PaletteNow.current
    val history = state.history
    val complete = state.canSyncRoster
    val transition = rememberInfiniteTransition(label = "Career progression")
    val pulse by transition.animateFloat(initialValue = 0.46f, targetValue = 0.97f,
        animationSpec = infiniteRepeatable(tween(1450), RepeatMode.Reverse), label = "Incomplete career border")
    FlowPage {
        Panel {
            PanelTitle("Pilot details", "profile")
            ValueRow("Full name", state.profile.text("fullName"), inset = true)
            ValueRow("Date of birth", state.profile.number("dateOfBirth")?.instant()?.day()?.label().orEmpty(), inset = true)
            Spacer(Modifier.height(3.dp))
            ButtonTile(if (state.hasProfile) "Edit pilot details" else "Set up pilot profile", "profile") { open(Screen("pilot")) }
        }
        Panel(edge = if (complete) p.border else p.warning.copy(alpha = pulse)) {
            CareerStatus(complete)
            ValueRow("Jetstar joining date", history.number("joinedOn")?.instant()?.day()?.label().orEmpty(), inset = true)
            ValueRow("Joining fleet", fleets[history.text("joinedFleet")].orEmpty(), inset = true)
            history.list("training").sortedBy { it.number("startedOn") }.forEach { event ->
                Row(Modifier.fillMaxWidth().background(p.inset, RoundedCornerShape(9.dp)).padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Glyph("plane", p.tint, Modifier.size(22.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Txt("${fleets[event.text("fleet")] ?: event.text("fleet")} · ${event.text("role")}", 14, bold = true)
                        Txt("Training started · ${event.number("startedOn")?.instant()?.day()?.label().orEmpty()}", 12, color = p.muted)
                        event.number("checkedToLineOn")?.instant()?.day()?.let { Txt("Checked to line · ${it.label()}", 12, color = p.green) }
                    }
                }
            }
            Spacer(Modifier.height(3.dp))
            ButtonTile("Edit company history", "calendar") { open(Screen(if (state.hasProfile) "career" else "pilot")) }
        }
    }
}

private data class TrainingDraft(val id: String, val fleet: String, val role: String, val start: String, val checked: String) {
    companion object {
        fun read(event: JSONObject) = TrainingDraft(event.text("id").ifBlank(::uuid),
            event.text("fleet").ifBlank { "Airbus" }, event.text("role").ifBlank { "First Officer" },
            event.number("startedOn")?.instant()?.day()?.toString().orEmpty(),
            event.number("checkedToLineOn")?.instant()?.day()?.toString().orEmpty())
    }
}

@Composable internal fun ProfileEditor(state: LogbookState, company: Boolean, close: () -> Unit) {
    val p = PaletteNow.current
    val profile = state.profile
    val history = state.history
    var name by rememberSaveable { mutableStateOf(profile.text("fullName")) }
    val savedBirth = profile.number("dateOfBirth")?.instant()?.day()
    var birthDay by rememberSaveable { mutableStateOf(savedBirth?.dayOfMonth?.toString().orEmpty()) }
    var birthMonth by rememberSaveable { mutableStateOf(savedBirth?.monthValue?.toString().orEmpty()) }
    var birthYear by rememberSaveable { mutableStateOf(savedBirth?.year?.toString().orEmpty()) }
    var joined by rememberSaveable { mutableStateOf(history.number("joinedOn")?.instant()?.day()?.toString().orEmpty()) }
    var fleet by rememberSaveable { mutableStateOf(history.text("joinedFleet").ifBlank { "Airbus" }) }
    val milestones = remember { mutableStateListOf<TrainingDraft>().apply { addAll(history.list("training").map(TrainingDraft::read)) } }
    var expanded by remember { mutableStateOf<String?>(null) }
    var confirmed by rememberSaveable { mutableStateOf(history.optBoolean("confirmedComplete")) }
    val today = LocalDate.now(ZoneId.of("Australia/Melbourne"))
    val earliestBirth = LocalDate.of(1900, 1, 1)
    val latestBirth = history.number("joinedOn")?.instant()?.day()?.coerceAtMost(today) ?: today
    val birthComplete = birthDay.isNotEmpty() && birthMonth.isNotEmpty() && birthYear.length == 4
    val birthDate = if (birthComplete) runCatching {
        LocalDate.of(birthYear.toInt(), birthMonth.toInt(), birthDay.toInt())
    }.getOrNull() else null
    val birthError = if (latestBirth < today) {
        "Enter a valid date of birth on or before the joining date."
    } else {
        "Enter a valid date of birth from 1900 through today."
    }
    val validBirth = birthDate?.takeIf { it in earliestBirth..latestBirth }
    var chooseBirth by remember { mutableStateOf(false) }
    if (chooseBirth) LogbookDatePicker("Date of birth", validBirth ?: latestBirth.minusYears(30),
        earliestBirth, latestBirth, { chooseBirth = false }) { day ->
        birthDay = day.dayOfMonth.toString()
        birthMonth = day.monthValue.toString()
        birthYear = day.year.toString()
        chooseBirth = false
    }

    LaunchedEffect(savedBirth) {
        if (savedBirth != null && birthDay.isEmpty() && birthMonth.isEmpty() && birthYear.isEmpty()) {
            birthDay = savedBirth.dayOfMonth.toString()
            birthMonth = savedBirth.monthValue.toString()
            birthYear = savedBirth.year.toString()
        }
    }

    fun save(markComplete: Boolean = confirmed) {
        try {
            val next = profile.copy()
            if (!company) {
                require(name.trim().isNotBlank() && name.length <= 160) { "Enter your full name." }
                requireNotNull(validBirth) { birthError }
                next.put("fullName", name.trim()).put("dateOfBirth", validBirth.apple())
            } else {
                val date = LocalDate.parse(joined)
                val birthday = profile.number("dateOfBirth")?.instant()?.day() ?: LocalDate.of(1900, 1, 1)
                require(date in maxOf(birthday, today.minusYears(40))..today ||
                    date == history.number("joinedOn")?.instant()?.day()) { "Choose a joining date within the last 40 years." }
                val previousRows = history.list("training").associateBy { it.text("id") }
                val values = milestones.toList()
                require(values.isNotEmpty() && values.filter { it.start == values.first().start }.any { it.fleet == fleet }) {
                    "Add the first training milestone on your joining fleet."
                }
                val keys = values.map { it.fleet to it.start }
                require(keys.distinct().size == keys.size) { "Training on the same fleet needs different start dates." }
                val rows = values.mapIndexed { index, event ->
                    val start = LocalDate.parse(event.start)
                    val previous = values.getOrNull(index - 1)?.let { dateOrNull(it.checked) ?: LocalDate.parse(it.start) }
                    val original = previousRows[event.id]
                    val originalStart = original?.number("startedOn")?.instant()?.day()
                    require(previous == null || start > previous || start == originalStart) {
                        "Each training milestone must follow the preceding milestone."
                    }
                    require(start in date..today) { "Training must start between your joining date and today." }
                    require(event.role != "Second Officer" || event.fleet in listOf("Airbus A330", "Boeing")) {
                        "Second Officer training is available on the A330 and 787."
                    }
                    val row = json("id" to event.id, "fleet" to event.fleet, "role" to event.role, "startedOn" to start.apple())
                    if (event.checked.isNotBlank()) {
                        val checked = LocalDate.parse(event.checked)
                        val later = values.drop(index + 1).firstOrNull { it.fleet == event.fleet }?.start?.let(LocalDate::parse)
                        require(event.role == "Captain" &&
                            (checked in start.plusDays(1)..today && (later == null || checked < later) ||
                                checked == original?.number("checkedToLineOn")?.instant()?.day() && start == originalStart)) {
                            "Check to line must be between this training milestone and the next."
                        }
                        row.put("checkedToLineOn", checked.apple())
                    }
                    row
                }
                next.put("companyHistory", json("joinedOn" to date.apple(), "joinedFleet" to fleet,
                    "training" to JSONArray(rows), "confirmedComplete" to markComplete))
            }
            state.saveProfile(next, close)
        } catch (error: Exception) {
            state.showError("Pilot profile", if (error is java.time.DateTimeException)
                IllegalArgumentException("Enter all required dates as YYYY-MM-DD.") else error)
        }
    }

    SheetPage(if (company) "Edit company history" else "Edit pilot details", if (company) "calendar" else "profile",
        close, back = "Cancel", footer = { ButtonTile("Save", "check") { save() } }) {
        if (!company) Panel {
            PanelTitle("Pilot details", "profile")
            Input("Full name", name, { name = it })
            Txt("Date of birth", 13, bold = true, color = p.muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val next = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next)
                Input("Day", birthDay, { birthDay = it.filter { digit -> digit in '0'..'9' }.take(2) },
                    Modifier.weight(1f), keyboard = next)
                Input("Month", birthMonth, { birthMonth = it.filter { digit -> digit in '0'..'9' }.take(2) },
                    Modifier.weight(1f), keyboard = next)
                Input("Year", birthYear, { birthYear = it.filter { digit -> digit in '0'..'9' }.take(4) },
                    Modifier.weight(1.2f), keyboard = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done))
            }
            ButtonTile("Choose date of birth", "calendar", Modifier, primary = false) { chooseBirth = true }
            if (birthComplete && validBirth == null) Txt(birthError, 13, color = p.red)
        } else {
            Panel {
                PanelTitle("Company history", "calendar")
                DateInput("Company joining date", joined, earliest = maxOf(savedBirth ?: earliestBirth, today.minusYears(40)), latest = today) { joined = it; confirmed = false }
                Pick("Joining fleet", fleets[fleet].orEmpty(), fleets.values.toList()) {
                    fleet = fleets.entries.first { item -> item.value == it }.key
                    confirmed = false
                }
            }
            Panel(edge = if (confirmed) p.border else p.warning.copy(alpha = 0.7f)) {
                CareerStatus(confirmed)
                milestones.forEachIndexed { index, event ->
                    OpenRow("${fleets[event.fleet]} · ${event.role}", event.start.ifBlank { "Set training start date" }, "plane") {
                        expanded = if (expanded == event.id) null else event.id
                    }
                    if (expanded == event.id) {
                        Pick("Fleet", fleets[event.fleet].orEmpty(), fleets.values.toList()) { value ->
                            val selected = fleets.entries.first { it.value == value }.key
                            val role = if (event.role == "Second Officer" && selected !in listOf("Airbus A330", "Boeing")) "First Officer" else event.role
                            milestones[index] = event.copy(fleet = selected, role = role)
                            confirmed = false
                        }
                        val roles = (if (event.fleet in listOf("Airbus A330", "Boeing")) listOf("Second Officer") else emptyList()) +
                            listOf("First Officer", "Captain")
                        Pick("Rank", event.role, roles) {
                            milestones[index] = event.copy(role = it, checked = event.checked.takeIf { _ -> it == "Captain" }.orEmpty())
                            confirmed = false
                        }
                        val previous = milestones.getOrNull(index - 1)?.let { dateOrNull(it.checked) ?: dateOrNull(it.start) }
                        val minimum = maxOf(dateOrNull(joined) ?: earliestBirth, previous?.plusDays(1) ?: earliestBirth)
                        val next = milestones.getOrNull(index + 1)?.let { dateOrNull(it.start) }?.minusDays(1) ?: today
                        if (minimum <= next) DateInput("Training started", event.start, earliest = minimum, latest = next) {
                            milestones[index] = event.copy(start = it, checked = event.checked.takeIf { check ->
                                dateOrNull(check)?.let { day -> day > LocalDate.parse(it) } == true
                            }.orEmpty())
                            confirmed = false
                        }
                        val checkMinimum = dateOrNull(event.start)?.plusDays(1)
                        if (event.role == "Captain" && checkMinimum != null && checkMinimum <= next)
                            DateInput("Check to line (optional)", event.checked, earliest = checkMinimum, latest = next) {
                            milestones[index] = event.copy(checked = it); confirmed = false
                        }
                        ButtonTile("Remove milestone", modifier = Modifier.fillMaxWidth(), primary = false,
                            foreground = p.red) {
                            state.message = Message("Remove training milestone?", "This removes the milestone from the draft.", "calendar",
                                "Remove", "Cancel", { milestones.removeAll { it.id == event.id }; expanded = null; confirmed = false }, true)
                        }
                    }
                }
            }
            val last = milestones.lastOrNull()
            val start = if (last == null) dateOrNull(joined)
                else (dateOrNull(last.checked) ?: dateOrNull(last.start))?.plusDays(1)
            ButtonTile("Add training", "plus", primary = false, enabled = start != null && start <= today) {
                val item = TrainingDraft(uuid(), fleet, "First Officer", start.toString(), "")
                milestones.add(item)
                expanded = item.id
                confirmed = false
            }
            if (!confirmed) ButtonTile("Mark career progression complete", "check") {
                state.message = Message("Mark career progression complete?", "Confirm that your fleet and rank history is ready for roster sync.",
                    "profile", "Mark complete", "Cancel", { save(true) })
            }
        }
    }
}

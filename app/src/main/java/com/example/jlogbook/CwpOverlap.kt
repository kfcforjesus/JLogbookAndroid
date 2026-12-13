package com.example.jlogbook

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import kotlin.math.abs

internal data class RosterLink(val savedID: String, val source: Entry)

// Proposes a uniquely identified CWP sector while preserving the saved record until acceptance.
internal data class RosterReplacement(val saved: Entry, val source: Entry) {
    fun replacement(): Entry {
        val details = source.details.copy()
        val raw = source.raw.copy().put("id", saved.id)
        if (saved.id != source.id) details.put("cwpSourceFlightID", source.id)
        saved.details.opt("remarks")?.let { details.put("remarks", it) }
        if (source.registration.isBlank() && source.type == saved.type && saved.registration.isNotBlank()) {
            raw.put("registration", saved.registration)
            saved.details.opt("literalRegistration")?.let { details.put("literalRegistration", it) }
        }
        return saved.copy(raw = raw.put("details", details))
    }
}

internal fun reconcileRosterImports(review: ImportReview, existing: List<Entry>, airport: (String) -> String): ImportReview {
    val flights = existing.filterNot(Entry::simulator)
    val matches = review.entries.filterNot(Entry::simulator).associate { source ->
        val scores = flights.mapNotNull { saved -> rosterMatchScore(source, saved, airport)?.let { saved.id to it } }
        source.id to scores
    }
    val bestBySaved = matches.values.flatten().groupBy({ it.first }, { it.second }).mapValues { (_, scores) ->
        val best = scores.max()
        best to scores.count { it == best }
    }
    val links = mutableListOf<RosterLink>()
    val retained = review.entries.filter { source ->
        val candidates = matches[source.id].orEmpty()
        if (candidates.isEmpty()) true
        else {
            val score = candidates.maxOf { it.second }
            val matched = candidates.filter { it.second == score }.singleOrNull()
            if (matched != null && bestBySaved[matched.first] == (score to 1)) links += RosterLink(matched.first, source)
            false
        }
    }
    val ambiguous = review.entries.size - retained.size - links.size
    val warnings = if (ambiguous == 0) review.warnings else
        review.warnings + "$ambiguous roster sectors had more than one possible match. Check those sectors in Logbook."
    return review.copy(entries = retained, warnings = warnings, duplicates = review.duplicates + links.size, links = links)
}

private fun rosterMatchScore(source: Entry, saved: Entry, airport: (String) -> String): Int? {
    if (source.id == saved.id) return 100
    val prior = saved.details.text("cwpSourceFlightID")
    if (prior.isNotBlank()) return if (source.id == prior) 99 else null

    if (saved.block <= 0 || saved.segments.size != 1 ||
        (abs(saved.block - source.block) > 12 && !nearbyFlightBlocks(source, saved))) return null
    val sameNumber = flightNumber(source.number) == flightNumber(saved.number)
    if (saved.number.isNotBlank() && !sameNumber) return null
    if (airport(saved.origin) != airport(source.origin) || airport(saved.destination) != airport(source.destination)) return null
    val oldOff = saved.off
    val oldOn = saved.on
    if (oldOff != null && oldOn != null) {
        val off = source.off ?: return null
        val on = source.on ?: return null
        val distance = maxOf(abs(oldOff.epochSecond - off.epochSecond), abs(oldOn.epochSecond - on.epochSecond))
        if (distance > 10 * 60 && !(sameNumber && nearbyFlightBlocks(source, saved))) return null
        return (if (sameNumber) 80 else 50) - (distance / 60).toInt()
    }
    val printedDay = source.id.substringBefore('|').toLongOrNull()?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() }
    return if (sameNumber && saved.block == source.block && saved.date in listOf(source.date, printedDay)) 20 else null
}

internal fun applyRosterLink(saved: Entry, source: Entry, airport: (String) -> String): Entry {
    if (rosterMatchScore(source, saved, airport) == null) return saved
    val raw = saved.raw.copy()
    val details = saved.details.copy()
    if (saved.id != source.id) details.put("cwpSourceFlightID", source.id)
    listOf("number", "aircraftType", "registration").forEach { key ->
        val incoming = source.raw.text(key)
        if (raw.text(key).isBlank() && incoming.isNotBlank()) raw.put(key, incoming)
    }
    listOf("engineClass", "copilotName", "picName", "rosterInstructors", "rosterPilotIsInstructor").forEach { key ->
        val incoming = source.details.opt(key)
        if (details.isNull(key) && incoming != null) details.put(key, incoming)
    }
    if (saved.crew.isEmpty()) source.details.optJSONArray("operatingCrew")?.let { details.put("operatingCrew", it) }

    if (raw.optJSONObject("loggedBlock") != null && saved.block == source.block && source.off != null && source.on != null) {
        raw.remove("loggedBlock")
        raw.put("offBlock", source.off!!.apple()).put("onBlock", source.on!!.apple())
    }
    if (saved.block == source.block && saved.conditions.isBlank() && saved.night == null &&
        saved.allocations.values.all { it.isNull("nightMinutes") }) {
        listOf("conditions", "blockLight").forEach { key ->
            source.details.opt(key)?.let { details.put(key, it) }
        }
    }
    val automatic = saved.details.text("automaticCWPCapacity")
    val assigned = source.details.text("automaticCWPCapacity")
    val previous = saved.allocations[automatic]
    if (saved.block == source.block && assigned.isNotBlank() && !details.optBoolean("manuallyAssignedCWPCapacity") &&
        (saved.allocations.isEmpty() && saved.instructor == 0 && saved.examiner == 0 ||
            saved.allocations.size == 1 && previous?.whole("minutes") == saved.block)) {
        val times = if (previous == null) source.times.copy() else saved.times.copy()
        if (previous != null) times.put("capacities", JSONArray().put(assigned).put(previous))
        details.put("pilotTimes", times).put("automaticCWPCapacity", assigned)
        if (details.isNull("instrumentMinutes")) source.details.opt("instrumentMinutes")?.let { details.put("instrumentMinutes", it) }
        if (previous != null) {
            val other = source.copilot
            details.put("copilotName", other.takeIf(String::isNotBlank))
            details.put("picName", source.pic.takeIf(String::isNotBlank))
        }
    }
    raw.put("details", details)
    val current = saved.copy(raw = raw)
    return if (saved.registration.isBlank() && current.registration.isNotBlank()) setRegistration(current, current.registration) else current
}

internal fun mergeRosterDays(previous: List<JSONObject>, incoming: List<JSONObject>): List<JSONObject> {
    val days = previous.associateBy { it.number("date") }.toMutableMap()
    for (day in incoming) {
        val date = day.number("date")
        val old = days[date]
        if (old == null) {
            days[date] = day
            continue
        }
        if ((old.number("importedAt") ?: 0.0) > (day.number("importedAt") ?: 0.0)) continue
        val printed = old.list("activities").mapNotNull { it.optJSONObject("flight") }.filter { it.optBoolean("crewInPrintedOrder") }
            .associateBy { it.text("id") }
        val activities = day.list("activities").map { activity ->
            val current = activity.optJSONObject("flight")
            val saved = current?.let { printed[it.text("id")] }
            if (current == null || saved == null || current.optBoolean("crewInPrintedOrder")) activity
            else activity.copy().put("flight", current.copy().apply {
                for (key in listOf("crewInPrintedOrder", "operatingCrew", "rosterInstructors")) saved.opt(key)?.let { put(key, it) }
            })
        }
        days[date] = day.copy().put("activities", JSONArray(activities))
    }
    return days.values.sortedBy { it.number("date") }
}

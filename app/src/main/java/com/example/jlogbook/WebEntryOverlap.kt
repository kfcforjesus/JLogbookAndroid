package com.example.jlogbook

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneOffset

private sealed interface SyncEvidence {
    data class Roster(val id: String) : SyncEvidence
    data class TimedFlight(val route: List<String>, val off: Long, val on: Long) : SyncEvidence
    data class OverlappingFlight(val route: List<String>, val day: LocalDate) : SyncEvidence
    data class DatedFlight(val route: List<String>, val day: LocalDate, val number: String, val minutes: Int) : SyncEvidence
    data class TimedSimulator(val start: Long, val type: String, val minutes: Int) : SyncEvidence
}

private fun rosterDay(id: String): LocalDate? {
    val fields = id.split('|')
    if (fields.size != 5 || !fields[1].matches(Regex("JQ[0-9]{1,4}[A-Z]?")) ||
        (fields[4].toIntOrNull() ?: -1) < 0) return null
    return fields[0].toLongOrNull()?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() }
}

private fun syncNumber(value: String): String {
    val number = flightNumber(value.uppercase(java.util.Locale.ROOT).filter { it in 'A'..'Z' || it in '0'..'9' })
    val digits = when {
        number.startsWith("JST") -> number.drop(3)
        number.startsWith("JQ") -> number.drop(2)
        else -> number
    }
    return digits.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        ?.let { "JQ" + (it.toIntOrNull()?.toString() ?: it) } ?: number
}

private fun Entry.syncEvidence(airport: (String) -> String): Set<SyncEvidence> = buildSet {
    if (simulator) {
        val source = raw.text("cwpSourceSessionID").ifBlank { id.takeIf { it.startsWith("roster-simulator/") }.orEmpty() }
        if (source.isNotEmpty()) add(SyncEvidence.Roster(source))
        val start = off
        if (!raw.optBoolean("dateOnly") && start != null && block > 0 && type.isNotBlank() &&
            (raw.opt("dateOnly") == false || start != start.day().atStartOfDay().toInstant(ZoneOffset.UTC))) {
            add(SyncEvidence.TimedSimulator(Math.floorDiv(start.epochSecond, 60L), type, block))
        }
        return@buildSet
    }

    val printedDay = rosterDay(id)
    val source = details.text("cwpSourceFlightID").ifBlank { if (printedDay != null) id else "" }
    if (source.isNotEmpty()) add(SyncEvidence.Roster(source))
    val route = segments.flatMap { (origin, destination) -> listOf(airport(origin), airport(destination)) }
    if (block <= 0 || route.isEmpty() || route.any(String::isBlank)) return@buildSet
    val start = off
    val arrival = on
    if (start != null && arrival != null) {
        add(SyncEvidence.TimedFlight(route, Math.floorDiv(start.epochSecond, 60L), Math.floorDiv(arrival.epochSecond, 60L)))
        add(SyncEvidence.OverlappingFlight(route, start.minusSeconds(1200).day()))
        add(SyncEvidence.OverlappingFlight(route, start.plusSeconds(1200).day()))
    }
    val number = syncNumber(number)
    if (number.isNotEmpty()) {
        for (day in listOfNotNull(date, printedDay)) add(SyncEvidence.DatedFlight(route, day, number, block))
    }
}

internal fun webEntryAliases(
    local: List<JSONObject>, remote: List<JSONObject>, simulator: Boolean, airport: (String) -> String
): Map<String, String> {
    val localIDs = local.map { it.text("id") }.toSet()
    val remoteIDs = remote.map { it.text("id") }.toSet()
    fun index(records: List<JSONObject>) =
        records.map { Entry(simulator, it) }.flatMap { entry ->
            entry.syncEvidence(airport).map { key -> key to entry }
        }.groupBy({ it.first }, { it.second })

    val remoteIndex = index(remote)
    val targets = mutableMapOf<String, MutableSet<String>>()
    val sources = mutableMapOf<String, MutableSet<String>>()
    for ((evidence, indexedCandidates) in index(local)) {
        val candidates = indexedCandidates.filter { it.id !in remoteIDs }
        val matches = remoteIndex[evidence]?.filter { it.id !in localIDs } ?: continue
        if (evidence !is SyncEvidence.OverlappingFlight && (candidates.size != 1 || matches.size != 1)) continue
        for (lhs in candidates) for (rhs in matches) {
            if (!compatibleFlightEvidence(evidence, lhs, rhs)) continue
            targets.getOrPut(lhs.id) { mutableSetOf() } += rhs.id
            sources.getOrPut(rhs.id) { mutableSetOf() } += lhs.id
        }
    }
    return targets.mapNotNull { (source, matches) ->
        val target = matches.singleOrNull()?.takeIf { sources[it]?.size == 1 } ?: return@mapNotNull null
        source to target
    }.toMap()
}

private fun compatibleFlightEvidence(evidence: SyncEvidence, lhs: Entry, rhs: Entry): Boolean {
    if (evidence is SyncEvidence.DatedFlight) return lhs.off == null || rhs.off == null
    if (evidence !is SyncEvidence.TimedFlight && evidence !is SyncEvidence.OverlappingFlight) return true
    val number = syncNumber(lhs.number)
    val other = syncNumber(rhs.number)
    return (number.isEmpty() || other.isEmpty() || number == other) &&
        (evidence !is SyncEvidence.OverlappingFlight || nearbyFlightBlocks(lhs, rhs))
}

internal data class DuplicateFlightPair(val first: Entry, val second: Entry) {
    val ids get() = listOf(first.id, second.id).sorted()
}

internal fun duplicateFlights(entries: List<Entry>, airport: (String) -> String): List<DuplicateFlightPair> {
    val index = entries.filter { !it.simulator }.flatMap { entry ->
        entry.syncEvidence(airport).map { evidence -> evidence to entry }
    }.groupBy({ it.first }, { it.second })
    return buildMap {
        for ((evidence, candidates) in index) {
            for (offset in candidates.indices) {
                val first = candidates[offset]
                for (second in candidates.subList(offset + 1, candidates.size)) {
                    if (compatibleFlightEvidence(evidence, first, second)) {
                        val pair = DuplicateFlightPair(first, second)
                        put(pair.ids, pair)
                    }
                }
            }
        }
    }.values.sortedByDescending { it.first.off ?: it.first.date?.atStartOfDay()?.toInstant(ZoneOffset.UTC) }
}

private fun syncFlightAliases(
    local: List<JSONObject>, remote: List<JSONObject>, deleted: Set<String>, airport: (String) -> String
): Map<String, String> {
    if (deleted.isEmpty()) return webEntryAliases(local, remote, false, airport)
    val live = webEntryAliases(local.filter { it.text("id") !in deleted },
        remote.filter { it.text("id") !in deleted }, false, airport)
    val localIDs = local.map { it.text("id") }.toSet()
    val remoteIDs = remote.map { it.text("id") }.toSet()
    val targets = live.values.toSet()
    val matched = live.filter { (source, target) -> source !in remoteIDs && target !in localIDs }
    return matched + webEntryAliases(local, remote, false, airport)
        .filter { (source, target) -> source !in matched && target !in targets }
}

internal fun reidentifyWebEntries(local: JSONObject, remote: JSONObject, airport: (String) -> String):
    Pair<JSONObject, Map<String, String>> {
    val aligned = local.copy()
    var flightAliases = emptyMap<String, String>()
    for (simulator in listOf(false, true)) {
        val collection = if (simulator) "simulatorFlights" else "flights"
        val corrections = if (simulator) "simulatorCorrections" else "flightCorrections"
        val entries = local.list(collection)
        val aliases = if (simulator) webEntryAliases(entries, remote.list(collection), true, airport)
        else syncFlightAliases(entries, remote.list(collection), local.excludedFlightIDs() + remote.excludedFlightIDs(), airport)
        if (!simulator) flightAliases = aliases
        if (aliases.isEmpty()) continue
        fun reidentify(entry: JSONObject) = aliases[entry.text("id")]?.let { entry.copy().put("id", it) } ?: entry
        aligned.put(collection, JSONArray(entries.map(::reidentify)))
        aligned.put(corrections, JSONArray(local.list(corrections).map { version ->
            version.copy().put("replacement", reidentify(version.objectValue("replacement")))
        }))
    }
    return aligned to flightAliases
}

internal fun sameWebEntry(left: JSONObject, right: JSONObject): Boolean {
    fun comparable(entry: JSONObject) = entry.copy().apply {
        remove("recordedAt")
        optJSONObject("details")?.let { details ->
            if (details.has("segments")) details.put("segments", JSONArray(details.list("segments").map {
                it.copy().apply { remove("id") }
            }))
        }
    }
    return comparable(left).same(comparable(right))
}

internal fun blockIntervalsOverlap(first: Entry, second: Entry): Boolean {
    val off = first.off ?: return false
    val on = first.on ?: return false
    val otherOff = second.off ?: return false
    val otherOn = second.on ?: return false
    return maxOf(off, otherOff) < minOf(on, otherOn)
}

internal fun nearbyFlightBlocks(first: Entry, second: Entry): Boolean {
    val off = first.off?.epochSecond ?: return false
    val on = first.on?.epochSecond ?: return false
    val otherOff = second.off?.epochSecond ?: return false
    val otherOn = second.on?.epochSecond ?: return false
    val shortest = minOf(on - off, otherOn - otherOff)
    val overlap = minOf(on, otherOn) - maxOf(off, otherOff)
    return shortest > 0 && overlap >= shortest * 0.75 &&
        kotlin.math.abs(off - otherOff) <= 1200 && kotlin.math.abs(on - otherOn) <= 1200
}

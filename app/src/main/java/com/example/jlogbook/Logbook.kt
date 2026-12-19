package com.example.jlogbook

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset.UTC
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

internal val recordKeys = listOf("flights", "simulatorFlights", "flightCorrections", "simulatorCorrections")
internal val capacities = linkedMapOf("pic" to "PIC", "copilot" to "Co-pilot", "picus" to "PICUS", "dual" to "Dual")
internal const val backupFormat = "jLog Logbook Backup"
private const val appleEpoch = 978307200.0

internal fun json(vararg values: Pair<String, Any?>) =
    JSONObject().apply { values.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) } }
internal fun JSONObject.copy() = JSONObject(toString())
internal fun JSONObject.objectValue(key: String) = optJSONObject(key) ?: JSONObject()
internal fun JSONObject.list(key: String) = optJSONArray(key)?.objects().orEmpty()
internal fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key)
internal fun JSONObject.number(key: String) = opt(key)?.let { it as? Number }?.toDouble()
internal fun JSONObject.whole(key: String) = number(key)?.roundToInt() ?: 0
internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONArray.strings() = (0 until length()).mapNotNull { opt(it) as? String }
internal fun JSONArray.items() = (0 until length()).map { opt(it) }
internal fun Any?.canonical(): String = when (this) {
    is JSONObject -> keys().asSequence().filterNot { isNull(it) }.sorted().joinToString(prefix = "{", postfix = "}") {
        val value = opt(it)
        val normalized = if (it == "capacities" && value is JSONArray) {
            val items = value.items()
            if (items.size % 2 == 0 && items.chunked(2).all { pair -> pair[0] is String && pair[1] is JSONObject }) {
                JSONObject().apply { items.chunked(2).forEach { pair -> put(pair[0] as String, pair[1]) } }
            } else value
        } else value
        JSONObject.quote(it) + ":" + normalized.canonical()
    }
    is JSONArray -> items().joinToString(prefix = "[", postfix = "]") { it.canonical() }
    is String -> JSONObject.quote(this)
    is Number -> JSONObject.numberToString(this)
    else -> toString()
}
internal fun Any?.same(other: Any?) = canonical() == other.canonical()
internal fun uuid() = UUID.randomUUID().toString().uppercase(Locale.ROOT)
internal fun Instant.apple() = epochSecond - appleEpoch + nano / 1_000_000_000.0
internal fun Double.instant() = Instant.ofEpochMilli(((this + appleEpoch) * 1000).toLong())
internal fun LocalDate.apple() = atStartOfDay().toInstant(UTC).apple()
internal fun LocalDate.atClock(value: String) = atTime(LocalTime.parse(value)).toInstant(UTC)
internal fun Instant.day() = atOffset(UTC).toLocalDate()
internal fun LocalDate.label() = format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK))
internal fun Instant.clock() = atOffset(UTC).format(DateTimeFormatter.ofPattern("HH:mm"))
internal fun hours(minutes: Int) = String.format(Locale.ROOT, "%.1f", minutes / 60.0)
internal fun minutes(value: String): Int? {
    val parts = value.trim().split(':')
    if (parts.size == 2) {
        val hours = parts[0].toIntOrNull() ?: return null
        val mins = parts[1].toIntOrNull() ?: return null
        return if (hours in 0..24 && mins in 0..59) hours * 60 + mins else null
    }
    return value.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..24.0 }?.let { (it * 60).roundToInt() }
}
internal fun aircraftName(value: String) = when (value.trim().uppercase(Locale.ROOT).replace(" ", "")) {
    "320", "A320", "A320CEO" -> "A320 CEO"
    "321", "A321", "A321CEO" -> "A321 CEO"
    "32N", "A32N", "A20N", "A320NEO" -> "A320 NEO"
    "32Q", "A32Q", "A21N", "A321NEO" -> "A321 NEO"
    "788", "B788", "787-8", "BOEING787-8" -> "Boeing 787-8"
    else -> value.trim()
}
internal fun registration(value: String, literal: Boolean = false): String {
    val cleaned = value.trim().uppercase(Locale.ROOT)
    if (literal) return cleaned
    val vh = cleaned.replace("-", "").replace(" ", "")
    return if (Regex("VH[A-Z]{3}").matches(vh)) "VH-" + vh.takeLast(3) else cleaned
}
internal fun crewKey(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
    .trim().split(Regex("\\s+")).joinToString(" ").lowercase(Locale.ROOT)
internal fun crewIdentity(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKD)
    .lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
internal fun flightNumber(value: String) = value.trim().uppercase(Locale.ROOT).replace(Regex("(?<=\\d)[A-Z]$"), "")

internal data class Entry(val simulator: Boolean, val raw: JSONObject, val history: List<JSONObject> = emptyList()) {
    val id get() = raw.text("id")
    val key get() = (if (simulator) "simulator/" else "flight/") + id
    val details get() = raw.objectValue("details")
    val times get() = (if (simulator) raw else details).objectValue("pilotTimes")
    val allocations: Map<String, JSONObject> get() {
        val items = times.optJSONArray("capacities")?.items().orEmpty()
        return items.chunked(2).mapNotNull { pair ->
            val name = pair.firstOrNull() as? String
            val value = pair.getOrNull(1) as? JSONObject
            if (name == null || value == null) null else name to value
        }.toMap()
    }
    val type get() = aircraftName(raw.text("aircraftType"))
    val registration get() = registration(raw.text("registration"), details.optBoolean("literalRegistration"))
    val number get() = raw.text("number")
    val activity get() = raw.text("activity")
    val title get() = if (simulator) activity.ifBlank { "Simulator session" } else number.ifBlank { type.ifBlank { "Flight" } }
    val origin get() = raw.text("origin")
    val destination get() = raw.text("destination")
    val segments get() = details.list("segments").map { it.text("origin") to it.text("destination") }
        .ifEmpty { if (origin.isNotBlank() || destination.isNotBlank()) listOf(origin to destination) else emptyList() }
    val route get() = segments.joinToString(" · ") { (a, b) -> "${a.ifBlank { "—" }} → ${b.ifBlank { "—" }}" }
    val off get() = raw.number(if (simulator) "start" else "offBlock")?.instant()
    val on get() = raw.number("onBlock")?.instant()
    val date get() = (off ?: raw.objectValue("loggedBlock").number("date")?.instant())?.day()
    val block get() = if (simulator) raw.number("loggedMinutes")?.roundToInt() ?: maxOf(
        allocations.values.sumOf { it.whole("minutes") }, instructor, examiner, instrument)
        else raw.objectValue("loggedBlock").number("minutes")?.roundToInt()
            ?: (off?.let { start -> on?.let { ((it.epochSecond - start.epochSecond) / 60.0).roundToInt() } } ?: 0)
    val conditions get() = (if (simulator) raw else details).text("conditions")
    val night get() = details.objectValue("blockLight").number("nightMinutes")?.roundToInt()
        ?: when (conditions) { "day" -> 0; "night" -> block; else -> null }
    val instrument get() = (if (simulator) raw else details).whole(if (simulator) "instrumentGroundMinutes" else "instrumentMinutes")
    val instructor get() = times.whole("instructorMinutes")
    val examiner get() = times.whole("examinerMinutes")
    val crew get() = details.optJSONArray("operatingCrew")?.strings().orEmpty()
    val pic get() = details.text("picName")
    val copilot get() = details.text("copilotName")
    val engine get() = details.text("engineClass")
    val edited get() = !simulator && history.any(JSONObject::isManualFlightEdit)
    val review get() = if (simulator) id.startsWith("simulator-import/") &&
        (type.isBlank() || off == null || block !in 1..1440 ||
            maxOf(allocations.values.sumOf { it.whole("minutes") }, instructor, examiner) > block)
        else raw.optBoolean("reviewPending") || raw.optJSONObject("details") == null
    val searchable get() = listOf(title, type, registration, route, pic, copilot, crew.joinToString(), date?.label(), details.text("remarks"))
        .joinToString(" ")
}

internal fun JSONObject.deletedFlightIDs(): Set<String> =
    optJSONArray("deletedFlightIDs")?.strings().orEmpty().toSet()

// Carries reversible roster actions in the same history as corrections on linked devices.
internal enum class FlightRosterAction(val reason: String) {
    EXCLUDED("Excluded from logbook."),
    CONVERTED("Converted to simulator."),
    RESTORED("Restored excluded flight."),
    REQUESTED("Requested replacement from roster."),
    REPLACED("Replaced from roster."),
    CANCELLED("Cancelled roster replacement.")
}

internal fun Entry.rosterSourceID(): String? = details.text("cwpSourceFlightID").takeIf(String::isNotBlank)
    ?: id.takeIf { it.split('|').let { parts -> parts.size == 5 && parts.first().toLongOrNull() != null } }

private val rosterActions = FlightRosterAction.entries.associateBy(FlightRosterAction::reason)
private val rosterActionOrder = compareBy<JSONObject> { it.number("recordedAt") }.thenBy { it.text("id").uppercase() }

internal fun JSONObject.excludedFlightIDs(): Set<String> = deletedFlightIDs().toMutableSet().apply {
    val converted = mutableSetOf<String>()
    val actions = list("flightCorrections").filter {
        it.text("discardedDuplicateID").isNotBlank() ||
            rosterActions[it.text("reason")] in setOf(FlightRosterAction.EXCLUDED, FlightRosterAction.RESTORED, FlightRosterAction.CONVERTED)
    }
    for (change in actions.sortedWith(rosterActionOrder)) {
        change.text("discardedDuplicateID").takeIf(String::isNotBlank)?.let { add(it) }
        val entry = Entry(false, change.objectValue("replacement"))
        val ids = listOfNotNull(entry.id, entry.rosterSourceID())
        when (rosterActions[change.text("reason")]) {
            FlightRosterAction.EXCLUDED -> addAll(ids)
            FlightRosterAction.CONVERTED -> converted.addAll(ids)
            FlightRosterAction.RESTORED -> removeAll(ids.toSet())
            else -> Unit
        }
    }
    addAll(converted)
}

internal fun JSONObject.pendingRosterReplacementIDs(): Set<String> {
    val actions = list("flightCorrections").filter { it.text("reason") in rosterActions }.sortedWith(rosterActionOrder)
        .associateBy { it.objectValue("replacement").text("id") }
    return actions.filterValues { it.text("reason") == FlightRosterAction.REQUESTED.reason }.keys - excludedFlightIDs()
}

internal fun recordFlightRosterAction(book: JSONObject, flight: Entry, action: FlightRosterAction): JSONObject =
    book.copy().apply {
        if (action == FlightRosterAction.EXCLUDED) {
            put("deletedFlightIDs", JSONArray((book.deletedFlightIDs() + listOfNotNull(flight.id, flight.rosterSourceID())).sorted()))
        }
        getJSONArray("flightCorrections").put(correction(flight.raw, action.reason, userEdited = true))
    }

internal fun JSONObject.isRosterControl(): Boolean =
    rosterActions[text("reason")]?.let { it != FlightRosterAction.REPLACED } == true

internal fun JSONObject.isManualFlightEdit(): Boolean = optBoolean("userEdited", isNull("reason") ||
    text("reason") in setOf("Edited in JLogbook Web.", "Restored an earlier version in JLogbook Web."))

internal fun effectiveEntries(book: JSONObject, includeDeleted: Boolean = false): List<Entry> = listOf(false, true).flatMap { sim ->
    val kind = if (sim) "simulator" else "flight"
    val histories = book.list(kind + "Corrections").groupBy { it.objectValue("replacement").text("id") }
    val deleted = when {
        sim -> book.deletedFlightIDs()
        includeDeleted -> emptySet()
        else -> book.excludedFlightIDs()
    }
    book.list(if (sim) "simulatorFlights" else "flights").filter { it.text("id") !in deleted }.map { original ->
        val history = histories[original.text("id")].orEmpty()
        val changes = if (sim) history else history.filterNot(JSONObject::isRosterControl)
        val current = if (sim) changes.lastOrNull() else changes.lastOrNull { it.isManualFlightEdit() } ?: changes.lastOrNull()
        Entry(sim, current?.getJSONObject("replacement") ?: original, changes)
    }
}.sortedWith(compareByDescending<Entry> { it.off ?: it.date?.atStartOfDay()?.toInstant(UTC) }.thenBy { it.id })

internal fun clearedLogbookEntries(book: JSONObject, isSimulatorDuty: (String) -> Boolean): JSONObject =
    book.copy().apply {
        listOf("flights", "simulatorFlights", "flightCorrections", "simulatorCorrections").forEach { put(it, JSONArray()) }
        listOf("openingBalance", "deletedFlightIDs", "registrationMatches", "literalRegistrationIDs",
            "mainPortRegistrationMatches", "jRosterCaptureDates", "connectedRosterCaptureDates").forEach { remove(it) }
        optJSONObject("roster")?.let { roster ->
            val days = roster.list("days")
            days.forEach { day ->
                val remaining = day.list("activities").filterNot {
                    operatingRosterFlight(it) || isSimulatorDuty(it.text("code"))
                }
                day.put("activities", JSONArray(remaining))
            }
        }
    }

internal fun emptyBook(identifier: String = uuid()) = json("identifier" to identifier).apply {
    recordKeys.forEach { put(it, JSONArray()) }
}

internal fun validateBook(book: JSONObject, requireCollections: Boolean = true) {
    require(book.text("identifier").let { it.isBlank() && !requireCollections || runCatching { UUID.fromString(it) }.isSuccess }) {
        "The logbook identifier is invalid."
    }
    book.optJSONArray("deletedFlightIDs")?.let { ids ->
        require(ids.length() <= 100000 && ids.strings().size == ids.length() &&
            ids.strings().all { it.isNotBlank() && it.toByteArray().size <= 1024 }) { "Invalid deleted flight identity." }
    }
    for ((originals, history) in listOf("flights" to "flightCorrections", "simulatorFlights" to "simulatorCorrections")) {
        val entries = book.list(originals)
        val versions = book.list(history)
        if (requireCollections || book.has(originals)) require(book.getJSONArray(originals).length() == entries.size)
        if (requireCollections || book.has(history)) require(book.getJSONArray(history).length() == versions.size)
        val ids = entries.map { it.text("id") }.toSet()
        require(ids.size == entries.size && ids.all { it.isNotBlank() && it.length <= 1024 }) { "A logbook entry is invalid or duplicated." }
        require(versions.map { it.text("id").lowercase() }.toSet().size == versions.size)
        require(versions.all {
            runCatching { UUID.fromString(it.text("id")) }.isSuccess && it.objectValue("replacement").text("id") in ids &&
                it.number("recordedAt")?.isFinite() == true
        }) { "An entry correction is invalid." }
    }
}

internal fun snapshot(book: JSONObject) = json("identifier" to book.text("identifier")).apply {
    recordKeys.forEach { put(it, book.getJSONArray(it)) }
    book.optJSONObject("openingBalance")?.let { put("openingBalance", it) }
    book.optJSONObject("roster")?.let { put("roster", it) }
    book.optJSONArray("deletedFlightIDs")?.let { put("deletedFlightIDs", it) }
}

internal fun applyWebRecords(
    local: JSONObject, records: JSONObject, flightAliases: Map<String, String> = emptyMap()
) = local.copy().apply {
    recordKeys.forEach { put(it, records.getJSONArray(it)) }
    records.optJSONObject("openingBalance")?.let { put("openingBalance", it) }
    records.optJSONObject("roster")?.let { put("roster", it) }
    val deleted = local.deletedFlightIDs() + records.deletedFlightIDs()
    if (deleted.isNotEmpty()) put("deletedFlightIDs", JSONArray(deleted.sorted()))
    if (flightAliases.isNotEmpty()) {
        val literalIDs = optJSONArray("literalRegistrationIDs")?.strings().orEmpty().toMutableSet()
        val registrationMatches = optJSONObject("registrationMatches")
        val mainPortMatches = optJSONObject("mainPortRegistrationMatches")
        for ((old, shared) in flightAliases) {
            val oldRegistration = registrationMatches?.remove(old)
            if (oldRegistration != null && registrationMatches?.isNull(shared) == true) {
                registrationMatches.put(shared, oldRegistration)
                if (old in literalIDs) literalIDs += shared
            }
            literalIDs -= old
            val oldMainPortMatch = mainPortMatches?.remove(old)
            if (oldMainPortMatch != null && mainPortMatches?.isNull(shared) == true) {
                mainPortMatches.put(shared, oldMainPortMatch)
            }
        }
        if (has("literalRegistrationIDs")) put("literalRegistrationIDs", JSONArray(literalIDs.toList()))
    }
}

internal fun reconcileWebRecords(
    local: JSONObject, remote: JSONObject, choices: Map<String, Boolean> = emptyMap(), airport: (String) -> String = { it }
): Reconciliation {
    validateBook(local)
    validateBook(remote)
    val saved = local.optJSONObject("openingBalance")
    val incoming = remote.optJSONObject("openingBalance")
    val opening = reconcileOpeningTotals(saved, incoming)
    val (aligned, aliases) = reidentifyWebEntries(local, remote, airport)
    val deleted = local.deletedFlightIDs() + remote.deletedFlightIDs()
    val combined = deleted + deleted.mapNotNull(aliases::get)
    if (combined.isNotEmpty()) aligned.put("deletedFlightIDs", JSONArray(combined.sorted()))
    val result = reconcile(aligned, remote, choices, sameOriginal = ::sameWebEntry, protectManual = true)
    if (opening != null) result.book.put("openingBalance", opening)
    val roster = local.optJSONObject("roster")
    val sharedRoster = remote.optJSONObject("roster")
    if (roster != null && sharedRoster != null) {
        val days = mergeRosterDays(roster.list("days"), sharedRoster.list("days"))
        result.book.put("roster", json("days" to JSONArray(days)))
    } else {
        (sharedRoster ?: roster)?.let { result.book.put("roster", it) }
    }
    return result.copy(flightAliases = aliases)
}
internal fun resolveDuplicateFlight(book: JSONObject, pair: DuplicateFlightPair, keepID: String): JSONObject {
    require(keepID in pair.ids && pair.first.id != pair.second.id)
    val active = effectiveEntries(book).associateBy(Entry::key)
    require(listOf(pair.first, pair.second).all { active[it.key]?.raw.same(it.raw) }) {
        "One of these flights changed. Reopen duplicate review to see the latest versions."
    }
    val winner = if (pair.first.id == keepID) pair.first else pair.second
    val loser = if (pair.first.id == keepID) pair.second else pair.first
    val updated = book.copy()
    updated.getJSONArray("flightCorrections").put(
        correction(winner.raw, "Kept after duplicate flight review.", userEdited = true)
            .put("discardedDuplicateID", loser.id)
    )
    return updated.put("deletedFlightIDs", JSONArray((book.deletedFlightIDs() + loser.id).sorted()))
}

private fun checkDuplicateChoices(local: JSONObject, remote: JSONObject) {
    val saved = local.list("flightCorrections").mapNotNull { change ->
        val discarded = change.text("discardedDuplicateID").takeIf(String::isNotBlank) ?: return@mapNotNull null
        change.objectValue("replacement").text("id") to discarded
    }.toSet()
    require(remote.list("flightCorrections").none { change ->
        (change.text("discardedDuplicateID") to change.objectValue("replacement").text("id")) in saved
    }) { "Two copies of the logbook kept different flights from the same duplicate pair. Both logbooks were kept." }
}

internal fun correction(entry: JSONObject, reason: String? = null, userEdited: Boolean? = null) = json(
    "id" to uuid(), "replacement" to entry, "recordedAt" to Instant.now().apple()
).apply {
    if (reason != null) put("reason", reason)
    if (userEdited != null) put("userEdited", userEdited)
}

internal data class EntryConflict(val local: Entry, val remote: Entry) {
    val key get() = local.key
}
internal data class Reconciliation(
    val book: JSONObject, val conflicts: List<EntryConflict>, val flightAliases: Map<String, String> = emptyMap()
)

internal fun reconcile(
    local: JSONObject, remote: JSONObject, choices: Map<String, Boolean> = emptyMap(),
    sameOriginal: (JSONObject, JSONObject) -> Boolean = { left, right -> left.same(right) },
    protectManual: Boolean = false
): Reconciliation {
    validateBook(local)
    validateBook(remote)
    require(local.text("identifier").equals(remote.text("identifier"), ignoreCase = true)) {
        "This device is connected to a different logbook."
    }
    checkDuplicateChoices(local, remote)
    val result = emptyBook(local.text("identifier"))
    val conflicts = mutableListOf<EntryConflict>()
    val deleted = local.deletedFlightIDs() + remote.deletedFlightIDs()
    if (deleted.isNotEmpty()) result.put("deletedFlightIDs", JSONArray(deleted.sorted()))
    listOf(false, true).forEach { simulator ->
        val collection = if (simulator) "simulatorFlights" else "flights"
        val corrections = if (simulator) "simulatorCorrections" else "flightCorrections"
        val localOriginals = local.list(collection).associateBy { it.text("id") }
        val remoteOriginals = remote.list(collection).associateBy { it.text("id") }
        val left = local.list(corrections).groupBy { it.objectValue("replacement").text("id") }
        val right = remote.list(corrections).groupBy { it.objectValue("replacement").text("id") }
        val originals = (remoteOriginals.values + localOriginals.values.filter { it.text("id") !in remoteOriginals })
        val versions = mutableListOf<JSONObject>()
        for (original in originals) {
            val id = original.text("id")
            val l = left[id].orEmpty()
            val r = right[id].orEmpty()
            val localOriginal = localOriginals[id]
            if (localOriginal == null || id !in remoteOriginals) {
                versions += l + r
                continue
            }
            val lById = l.associateBy { it.text("id").lowercase() }
            val rIds = r.map { it.text("id").lowercase() }.toSet()
            require(r.all { revision ->
                val prior = lById[revision.text("id").lowercase()] ?: return@all true
                if (prior.same(revision)) return@all true
                val compatibleMarkers = listOf("userEdited", "discardedDuplicateID").all { key ->
                    prior.isNull(key) || revision.isNull(key) || prior.opt(key) == revision.opt(key)
                }
                fun revisionContents(item: JSONObject) = item.copy().apply {
                    // The lookup already matched the UUID case-insensitively.
                    remove("id")
                    remove("userEdited")
                    remove("discardedDuplicateID")
                }
                compatibleMarkers && revisionContents(prior).same(revisionContents(revision))
            }) {
                "Two corrections share an ID and have different contents."
            }
            if (!simulator && id in deleted) {
                versions += r + l.filterNot { it.text("id").lowercase() in rIds }
                continue
            }
            val sameRecord = sameOriginal(localOriginal, original)
            if (sameRecord && (lById.keys.containsAll(rIds) || rIds.containsAll(lById.keys))) {
                versions += if (l.size > r.size) l else r
                continue
            }
            val leftChanges = if (simulator) l else l.filterNot(JSONObject::isRosterControl)
            val rightChanges = if (simulator) r else r.filterNot(JSONObject::isRosterControl)
            val leftEdit = if (protectManual && !simulator) leftChanges.lastOrNull { it.isManualFlightEdit() } else null
            val rightEdit = if (protectManual && !simulator) rightChanges.lastOrNull { it.isManualFlightEdit() } else null
            val leftCurrent = (leftEdit ?: leftChanges.lastOrNull())?.getJSONObject("replacement") ?: localOriginal
            val rightCurrent = (rightEdit ?: rightChanges.lastOrNull())?.getJSONObject("replacement") ?: original
            val conflict = EntryConflict(Entry(simulator, leftCurrent, l), Entry(simulator, rightCurrent, r))
            val keepLocal = choices[conflict.key] ?: when {
                leftEdit != null && rightEdit == null -> true
                rightEdit != null && leftEdit == null -> false
                protectManual && sameOriginal(leftCurrent, rightCurrent) -> false
                else -> null
            }
            if (keepLocal == null) {
                conflicts += conflict
                versions += r
                continue
            }
            if (!sameRecord) versions += correction(localOriginal, "Original from Android retained during web sync.")
            val common = l.zip(r).takeWhile { (a, b) -> a.text("id").equals(b.text("id"), true) }.map { it.first }
            val commonIDs = common.map { it.text("id").lowercase() }.toSet()
            versions += common + (l.filter { it.text("id").lowercase() !in commonIDs } +
                r.filter { it.text("id").lowercase() !in lById }).sortedWith(
                compareBy<JSONObject> { it.number("recordedAt") }.thenBy { it.text("id") }
            )
            versions += correction(if (keepLocal) conflict.local.raw else conflict.remote.raw, "Resolved web sync conflict.",
                !simulator && (leftEdit != null || rightEdit != null || conflict.key in choices))
        }
        result.put(collection, JSONArray(originals))
        result.put(corrections, JSONArray(versions))
    }
    validateBook(result)
    return Reconciliation(result, conflicts)
}

internal class BookStore(context: Context) {
    private val storage = AtomicFile(File(context.filesDir, "Logbook$subscriptionSandboxSuffix.json"))
    var loadError: String? = null
        private set
    var current = try {
        JSONObject(storage.openRead().use { it.readBounded(32 * 1024 * 1024) }.toString(Charsets.UTF_8)).also { validateBook(it) }
    } catch (_: FileNotFoundException) {
        emptyBook()
    } catch (_: Exception) {
        loadError = "JLogbook couldn’t open this logbook. Restore from a backup to continue."
        emptyBook()
    }
        private set

    fun commit(book: JSONObject, restoring: Boolean = false) {
        check(restoring || loadError == null) { loadError.orEmpty() }
        validateBook(book)
        val bytes = book.toString().toByteArray()
        require(bytes.size <= 32 * 1024 * 1024) { "The logbook exceeds the device storage limit." }
        val output = storage.startWrite()
        try {
            output.write(bytes)
            storage.finishWrite(output)
        } catch (failure: Exception) {
            storage.failWrite(output)
            throw failure
        }
        current = book
        loadError = null
    }
}

internal fun backup(book: JSONObject) = json("format" to backupFormat, "version" to 1,
    "createdAt" to Instant.now().apple(), "contents" to book)
internal fun validatedBackup(document: JSONObject): JSONObject {
    require(document.text("format") == backupFormat && document.optInt("version") == 1) { "Choose a JLogbook backup." }
    require(document.number("createdAt")?.isFinite() == true) { "The backup creation date is invalid." }
    return document.getJSONObject("contents").copy().apply {
        validateBook(this, requireCollections = false)
        if (text("identifier").isBlank()) put("identifier", uuid())
        recordKeys.filterNot { has(it) }.forEach { put(it, JSONArray()) }
        validateBook(this)
    }
}

internal fun editBook(book: JSONObject, entries: List<Entry>, updateExisting: Boolean, userEdited: Boolean = false): JSONObject {
    val updated = book.copy()
    entries.groupBy { it.simulator }.forEach { (simulator, items) ->
        val originals = updated.getJSONArray(if (simulator) "simulatorFlights" else "flights")
        val versions = updated.getJSONArray(if (simulator) "simulatorCorrections" else "flightCorrections")
        val known = originals.objects().map { it.text("id") }.toMutableSet()
        val correctionsByEntry = versions.objects().groupBy { it.objectValue("replacement").text("id") }
        val latest = correctionsByEntry.mapValues { (_, history) ->
            val changes = if (simulator) history else history.filterNot(JSONObject::isRosterControl)
            val current = if (simulator) changes.lastOrNull() else changes.lastOrNull { it.isManualFlightEdit() } ?: changes.lastOrNull()
            current?.objectValue("replacement")
        }
        val previous = originals.objects().associateBy { it.text("id") }.toMutableMap()
        val deleted = if (simulator) book.deletedFlightIDs() else book.excludedFlightIDs()
        val protected = if (simulator || userEdited) emptySet() else versions.objects().filter { it.isManualFlightEdit() && !it.isRosterControl() }
            .map { it.objectValue("replacement").text("id") }.toSet()
        items.filterNot { it.id in deleted || it.id in protected }.forEach { entry ->
            if (known.add(entry.id)) {
                originals.put(entry.raw)
                previous[entry.id] = entry.raw
            } else if (updateExisting) {
                val current = latest[entry.id] ?: previous.getValue(entry.id)
                val unchanged = if (userEdited) sameWebEntry(current, entry.raw) else current.same(entry.raw)
                if (!unchanged) versions.put(correction(entry.raw, userEdited = userEdited))
            }
        }
    }
    return updated
}

internal fun java.io.InputStream.readBounded(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16_384)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= limit) { "This file is larger than JLogbook can open." }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}


// Uses the same deterministic replacement identity as iOS and syncs the deletion with the new entry.
internal fun conversionID(source: Entry): String {
    val bytes = digest("jlogbook-entry-conversion/${source.key}".toByteArray()).copyOf(16)
    bytes[6] = ((bytes[6].toInt() and 15) or 128).toByte()
    bytes[8] = ((bytes[8].toInt() and 63) or 128).toByte()
    val value = java.nio.ByteBuffer.wrap(bytes)
    return UUID(value.long, value.long).toString().uppercase(Locale.ROOT)
}

internal fun conversionDraft(source: Entry): Entry {
    val times = json("instructorMinutes" to source.instructor.takeIf { it > 0 },
        "capacities" to JSONArray(source.allocations.flatMap { (key, value) ->
            listOf(key, json("minutes" to value.whole("minutes")))
        }))
    val id = conversionID(source)
    val date = source.date ?: LocalDate.now(UTC)
    val start = source.off
    val raw = json("id" to id, "aircraftType" to source.type, "recordedAt" to Instant.now().apple())
    if (!source.simulator) {
        val location = source.origin.takeIf { source.segments.size == 1 && it == source.destination }
        return Entry(true, raw.put("start", (start ?: date.atStartOfDay().toInstant(UTC)).apple())
            .put("dateOnly", start == null).put("loggedMinutes", source.block)
            .put("activity", listOf(source.number, source.details.text("remarks")).filter(String::isNotBlank).joinToString(" · "))
            .put("location", location).put("pilotTimes", times)
            .put("conditions", source.conditions.takeUnless { source.details.objectValue("blockLight").optBoolean("isEstimated") }))
    }
    if (start != null && !source.raw.optBoolean("dateOnly")) {
        raw.put("offBlock", start.apple()).put("onBlock", start.plusSeconds(source.block * 60L).apple())
    } else raw.put("loggedBlock", json("date" to date.apple(), "minutes" to source.block))
    return Entry(false, raw.put("details", json("pilotTimes" to times,
        "remarks" to listOf(source.activity, source.raw.text("location")).filter(String::isNotBlank).joinToString(" · "))))
}

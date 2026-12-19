package com.example.jlogbook

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset.UTC
import java.time.temporal.ChronoUnit
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal data class Movement(val number: String, val registration: String, val departure: Instant, val arrival: Instant?,
                             val origin: String, val destination: String, val requiresArrival: Boolean = false,
                             val from: TrackPoint? = null, val to: TrackPoint? = null,
                             val partialTrack: Boolean = false, val movementReport: Boolean = false)

internal data class TrackPoint(val coordinates: List<Double>) {
    fun near(airport: JSONObject, radius: Double): Boolean {
        val (longitude, latitude, altitude) = coordinates.takeIf { it.size >= 3 } ?: return false
        val lat = airport.number("latitude") ?: return false
        val lon = airport.number("longitude") ?: return false
        if (altitude !in -1000.0..6000.0 || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return false
        val latitudeDelta = Math.toRadians(lat - latitude) / 2
        val longitudeDelta = Math.toRadians(lon - longitude) / 2
        val square = sin(latitudeDelta) * sin(latitudeDelta) +
            cos(Math.toRadians(latitude)) * cos(Math.toRadians(lat)) * sin(longitudeDelta) * sin(longitudeDelta)
        return 6880.13 * asin(sqrt(square.coerceIn(0.0, 1.0))) <= radius
    }
}

internal fun validateRegistrationBackup(data: ByteArray) {
    require(data.size in 2..64_000_000) { "The backed-up registration archive is empty or too large." }
    val rows = registrationRows(data.toString(Charsets.UTF_8))
    if (rows.length() > 0) require(indexedMovements(rows).isNotEmpty()) { "No dated aircraft registrations were found." }
}

private fun registrationRows(content: String): JSONArray {
    val file = JSONObject(content)
    require(file.text("format") in listOf("jlog-adsb-archive-v1", "jlog-adsb-archive-v2")) { "The archive format is not supported." }
    return file.getJSONArray("flights")
}

private val numberedFlight = Regex("""([A-Z]{2})([0-9]{1,4})([A-Z]?)""")

internal fun archiveNumber(value: String): String {
    val raw = value.trim().uppercase().replace(" ", "").replaceFirst(Regex("^JST"), "JQ")
    val match = numberedFlight.matchEntire(raw) ?: return raw
    val (airline, digits, suffix) = match.destructured
    return airline + digits.toInt() + suffix
}

internal fun normalizeNumber(value: String) = flightNumber(archiveNumber(value))

internal fun isReturnToGate(value: String): Boolean = archiveNumber(value).matches(Regex("JQ[0-9]{1,4}[A-Z]"))

internal fun registrationCallsignMatches(requested: String, observed: String): Boolean =
    if (isReturnToGate(requested)) normalizeNumber(requested) == archiveNumber(observed)
    else normalizeNumber(requested) == normalizeNumber(observed)

internal enum class RegistrationStage(val detail: String) {
    LOCAL("Checking registrations already on this device."),
    ADSB("Searching historical ADS-B tracks."),
    SYDNEY("Checking Australian movement and tracking records."),
    RADIO("Checking historical radio reports."),
    RAW("Matching raw ADS-B departures and official aircraft addresses."),
    SUBSCRIPTIONS("Checking enabled flight history subscriptions.")
}

internal data class RegistrationProgress(val stage: RegistrationStage, val matches: List<Entry>,
                                         val completed: Int = 0, val total: Int = 0)

private fun indexedMovements(rows: JSONArray, wanted: Set<String>? = null): List<Movement> = rows.objects().mapNotNull { row ->
    val number = archiveNumber(row.text("callsign"))
    val registration = registration(row.text("registration"))
    if (number.isBlank() || registration.isBlank() || wanted?.contains(flightNumber(number)) == false) return@mapNotNull null
    val start = parseMovementInstant(row.opt("start_ts") ?: row.opt("startTs")) ?: return@mapNotNull null
    fun point(key: String, legacy: String): TrackPoint? {
        val value = row.optJSONObject(key) ?: row.optJSONObject(legacy) ?: return null
        val coordinates = value.optJSONArray("coordinates")?.items()?.mapNotNull { (it as? Number)?.toDouble() }.orEmpty()
        return TrackPoint(coordinates).takeIf { coordinates.size >= 3 }
    }
    Movement(number, registration, start, parseMovementInstant(row.opt("end_ts") ?: row.opt("endTs")),
        row.text("start_airport_ident").ifBlank { row.text("startAirportIdent") }.uppercase(),
        row.text("end_airport_ident").ifBlank { row.text("endAirportIdent") }.uppercase(),
        row.optBoolean("requires_arrival_match") || row.optBoolean("requiresArrivalMatch"),
        point("start_point", "startPoint"), point("end_point", "endPoint"),
        movementReport = row.optBoolean("is_movement_report") || row.optBoolean("isMovementReport"))
}

internal fun readMovements(bytes: ByteArray): List<Movement> {
    val text = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF')
    val indexed = if (text.trimStart().startsWith("{")) {
        val rows = registrationRows(text)
        if (rows.length() == 0) return emptyList()
        indexedMovements(rows)
    } else {
        val lines = text.lineSequence().filter(String::isNotBlank).iterator()
        require(lines.hasNext()) { "The archive has no movements." }
        val first = lines.next()
        val separator = if ('\t' in first) '\t' else ','
        fun columns(line: String) = line.split(separator).map { it.trim().trim('"') }
        val headers = columns(first).map { it.lowercase().filter(Char::isLetterOrDigit) }
        fun find(vararg keys: String) = headers.indexOfFirst { it in keys }
        val startIndex = find("startts", "departure", "offblock", "actualdeparture", "starttime", "timestamp")
        val numberIndex = find("callsign", "flight", "flightnumber", "ident")
        val regIndex = find("registration", "rego", "tailnumber", "aircraftregistration")
        require(startIndex >= 0 && numberIndex >= 0 && regIndex >= 0) {
            "Choose a JLogbook archive index or a movements CSV with flight, registration, and departure columns."
        }
        val origin = find("origin", "from", "startairportident", "departureairport")
        val destination = find("destination", "to", "endairportident", "arrivalairport")
        val end = find("endts", "arrival", "onblock", "actualarrival", "endtime")
        lines.asSequence().mapNotNull { line ->
            val row = columns(line)
            val start = parseMovementInstant(row.getOrNull(startIndex)) ?: return@mapNotNull null
            Movement(archiveNumber(row.getOrNull(numberIndex).orEmpty()), registration(row.getOrNull(regIndex).orEmpty()),
                start, parseMovementInstant(row.getOrNull(end)), row.getOrNull(origin).orEmpty().uppercase(),
                row.getOrNull(destination).orEmpty().uppercase())
        }.take(400_000).toList()
    }
    return indexed.filter { it.number.isNotBlank() && it.registration.isNotBlank() }.also {
        require(it.isNotEmpty()) { "No dated aircraft registrations were found." }
    }
}

private fun parseMovementInstant(stamp: Any?): Instant? = when (stamp) {
    is Number -> stamp.toDouble().takeIf(Double::isFinite)?.instant()
    is String -> runCatching { Instant.parse(stamp.trim()) }.getOrNull()
        ?: stamp.toDoubleOrNull()?.takeIf(Double::isFinite)?.let { number ->
            if (number >= 1_200_000_000) Instant.ofEpochSecond(number.toLong()) else number.instant()
        }
    else -> null
}

internal class RegistrationLookup(context: Context, private val transport: Transport = Transport()) {
    private val airportLocations = JSONObject(context.assets.open("airport-locations.json").bufferedReader().use { it.readText() })
    private val zones = JSONObject(context.assets.open("airport-zones.json").bufferedReader().use { it.readText() })
    private val iataByICAO = airportLocations.keys().asSequence()
        .associateBy { airportLocations.getJSONObject(it).text("icao") }
    private val assets = context.assets
    private val publicSources = OpenRegistrationHistory(context, transport)
    private val rawHistory = RawRegistrationHistory(context, transport)
    private val archiveFiles by lazy { assets.list("registration-history").orEmpty().toSet() }
    fun airport(code: String) = airportLocations.objectValue(code).text("icao").ifBlank { code }
    private fun position(code: String) = airportLocations.objectValue(iataByICAO[code] ?: code)

    fun historical(entries: List<Entry>, archive: List<Movement>, missing: List<Entry> = entries): List<Entry> =
        local(entries, archive + bundledEvidence(missing))

    // Uses the printed CWP date when available and the departure port’s civil date for other entries.
    fun rosterDate(entry: Entry): LocalDate? {
        val source = entry.rosterSourceID() ?: entry.id
        if (source.count { it == '|' } == 4) {
            source.substringBefore('|').toLongOrNull()?.let {
                runCatching { LocalDate.ofEpochDay(it) }.getOrNull()?.let { day -> return day }
            }
        }
        val zone = zones.text(iataByICAO[entry.origin] ?: entry.origin)
            .takeIf(String::isNotBlank)?.let(ZoneId::of) ?: ZoneId.of("Australia/Melbourne")
        return entry.off?.atZone(zone)?.toLocalDate() ?: entry.date
    }

    // Checks new sectors and retries saved sectors inside the roster dates being downloaded.
    fun rosterImport(saved: List<Entry>, archive: List<Movement>, incoming: List<Entry>, coveredDays: Set<LocalDate>,
                     now: Instant = Instant.now(), providers: Map<Provider, ProviderAccess> = emptyMap(),
                     onProgress: (RegistrationProgress) -> Unit = {}): List<Entry> {
        val incomingIDs = incoming.map(Entry::id).toSet()
        val savedInScope = saved.filter { !it.simulator &&
            (rosterDate(it) in coveredDays || (it.rosterSourceID() ?: it.id) in incomingIDs) }
        val savedIDs = saved.flatMap { listOfNotNull(it.id, it.rosterSourceID()) }.toSet()
        val newFlights = incoming.filterNot { it.id in savedIDs }
        return matchArchives(saved + newFlights, archive, newFlights + savedInScope, automatic = true,
            now = now, onProgress = onProgress, providers = providers)
    }

    private fun bundledEvidence(entries: List<Entry>): List<Movement> {
        val candidates = entries.filter { !it.simulator && it.registration.isBlank() && it.on != null && it.off != null }
        val numbers = candidates.map { normalizeNumber(it.number) }.toSet()
        val months = candidates.flatMap { entry ->
            val start = requireNotNull(entry.off)
            val end = requireNotNull(entry.on)
            listOf(start.minusSeconds(1800), start.plusSeconds(1800), end.minusSeconds(1800), end.plusSeconds(1800))
                .map { YearMonth.from(it.atOffset(UTC)).toString() }
        }.distinct()
        return months.flatMap { month ->
            listOf("JetstarHistory", "JetstarOpenHistory", "JetstarOpenFragments", "JetstarTraceHistory").flatMap source@{ prefix ->
                val name = "$prefix-$month.zlib"
                if (name !in archiveFiles) return@source emptyList()
                val inflater = Inflater(true)
                try {
                    val payload = assets.open("registration-history/$name").use { raw ->
                        InflaterInputStream(raw, inflater).use { it.readBounded(16_000_000) }
                    }
                    indexedMovements(registrationRows(payload.toString(Charsets.UTF_8)), numbers)
                } finally { inflater.end() }
            }
        }
    }

    private fun matches(sector: Entry, movement: Movement): Boolean {
        val start = sector.off ?: return false
        val end = sector.on
        val origin = airport(sector.origin)
        val destination = airport(sector.destination)
        if (!registrationCallsignMatches(sector.number, movement.number)) return false
        if (isReturnToGate(sector.number)) {
            return !movement.movementReport && movement.origin.isNotBlank() && airport(movement.origin) == origin &&
                movementDay(sector, movement) == rosterDate(sector)
        }
        if (movement.partialTrack) {
            val last = movement.arrival ?: return false
            if (end == null || last <= movement.departure || last > Instant.now() ||
                movement.departure > end || last < start || origin == destination ||
                airport(movement.origin) != origin) return false

            // A receiver can first hear an inbound aircraft long after off-block.
            val heardNearDeparture = movement.departure.epochSecond - start.epochSecond in -600..1800
            val heardNearArrival = last.epochSecond - end.epochSecond in -1800..600
            return heardNearDeparture || (heardNearArrival && airport(movement.destination) == destination)
        }
        val startsOnTime = movement.departure.epochSecond - start.epochSecond in -300..1800
        val endsOnTime = end != null && movement.arrival?.let { it > movement.departure &&
            it.epochSecond - end.epochSecond in -1800..600 } == true
        if (!startsOnTime || origin.isBlank() || movement.arrival?.isAfter(Instant.now()) == true) return false
        if (origin == destination && (end == null || movement.departure >= end)) return false
        val sameDestination = movement.destination.isNotBlank() && airport(movement.destination) == destination
        if (movement.origin.isNotBlank()) {
            if (airport(movement.origin) != origin) return false
            if (movement.requiresArrival) return sameDestination && endsOnTime && origin != destination
            return true
        }
        if (!endsOnTime || movement.from?.near(position(sector.origin), 10.0) != true) return false
        return sameDestination || movement.to?.near(position(sector.destination), 7.0) == true
    }

    private fun movementDay(sector: Entry, movement: Movement): LocalDate {
        val zone = zones.text(iataByICAO[sector.origin] ?: sector.origin)
            .takeIf(String::isNotBlank)?.let(ZoneId::of) ?: ZoneId.of("Australia/Melbourne")
        return movement.departure.atZone(zone).toLocalDate()
    }

    private fun sameSector(first: Entry, second: Entry): Boolean {
        if (airport(first.origin) != airport(second.origin) || airport(first.destination) != airport(second.destination)) return false
        val start = first.off ?: return false
        val other = second.off ?: return false
        return abs(start.epochSecond - other.epochSecond) <= 10 * 60 &&
            (first.on == null || second.on == null || abs(first.on!!.epochSecond - second.on!!.epochSecond) <= 10 * 60)
    }

    private fun directlyMatched(entries: List<Entry>, archive: List<Movement>, ambiguous: MutableSet<String>? = null): List<Entry> {
        val index = archive.groupBy { normalizeNumber(it.number) }
        val sectors = entries.filterNot(Entry::simulator)
        val byNumber = sectors.groupBy { normalizeNumber(it.number) }
        return sectors.filter { it.registration.isBlank() }.mapNotNull { flight ->
            val number = normalizeNumber(flight.number)
            val gate = isReturnToGate(flight.number)
            val peers = byNumber[number].orEmpty().filterNot { isReturnToGate(it.number) }
            val indexed = index[number].orEmpty()
            val eligible = indexed.filter { movement -> matches(flight, movement) }
            val sameDayOperating = peers.filter { airport(it.origin) == airport(flight.origin) && rosterDate(it) == rosterDate(flight) }
            val candidates = if (gate) {
                if (sameDayOperating.isEmpty()) eligible else eligible.filter { movement ->
                    sameDayOperating.any { matches(it, movement) }
                }
            } else if (sameDayOperating.all { it.id == flight.id || sameSector(it, flight) }) {
                val direct = indexed.filter { movement ->
                    archiveNumber(movement.number) == archiveNumber(flight.number) && !movement.partialTrack &&
                        !movement.requiresArrival && movement.origin.isNotBlank() &&
                        airport(movement.origin) == airport(flight.origin) && movementDay(flight, movement) == rosterDate(flight)
                }
                direct.ifEmpty { eligible }
            } else eligible.filter { movement ->
                peers.none { other ->
                    other.id != flight.id && matches(other, movement) && !sameSector(other, flight) &&
                        (airport(movement.destination) != airport(flight.destination) ||
                            airport(other.destination) == airport(flight.destination))
                }
            }
            val exact = candidates.filter { archiveNumber(it.number) == archiveNumber(flight.number) }
            val registrations = exact.ifEmpty { candidates }.map(Movement::registration).distinct()
            if (registrations.size > 1) ambiguous?.add(flight.id)
            registrations.singleOrNull()?.let { setRegistration(flight, it) }
        }
    }

    fun local(entries: List<Entry>, archive: List<Movement>): List<Entry> {
        val directs = directlyMatched(entries, archive).associateBy(Entry::id)
        val updated = entries.filterNot(Entry::simulator).map { directs[it.id] ?: it }
        val missing = entries.filter { it.registration.isBlank() }.map(Entry::id).toSet()
        return inferRegistrations(updated, emptyList()).filter { it.registration.isNotBlank() && it.id in missing }
            .map { setRegistration(it, it.registration) }
    }

    fun openArchive(entries: List<Entry>, localArchive: List<Movement>, wanted: List<Entry> = entries,
                    onProgress: (RegistrationProgress) -> Unit = {}): List<Entry> =
        matchArchives(entries, localArchive, wanted, automatic = false, now = Instant.now(), onProgress)

    // Applies the same archive stages for a roster sync and for a manual registration sync.
    private fun matchArchives(entries: List<Entry>, localArchive: List<Movement>, wanted: List<Entry>,
                              automatic: Boolean, now: Instant, onProgress: (RegistrationProgress) -> Unit = {},
                              providers: Map<Provider, ProviderAccess> = emptyMap()): List<Entry> {
        val original = entries.filterNot(Entry::simulator).distinctBy(Entry::id)
        val flights = original.associateBy(Entry::id).toMutableMap()
        val byNumber = original.groupBy { normalizeNumber(it.number) }
        val targetIDs = wanted.map(Entry::id).toSet()
        val blocked = mutableSetOf<String>()
        fun missing() = flights.values.filter {
            it.id in targetIDs && it.id !in blocked && it.registration.isBlank() && it.off != null && it.on?.let { end -> end <= now } == true
        }
        val found = linkedMapOf<String, Entry>()
        fun mark(matches: List<Entry>) {
            matches.forEach {
                if (it.id in targetIDs && it.id !in blocked && flights[it.id]?.registration.isNullOrBlank()) {
                    flights[it.id] = it
                    found[it.id] = it
                }
            }
        }
        fun update(stage: RegistrationStage, completed: Int = 0, total: Int = 0) {
            onProgress(RegistrationProgress(stage, found.values.toList(), completed, total))
        }
        val candidates = missing()
        if (candidates.isEmpty()) return emptyList()
        update(RegistrationStage.LOCAL)
        val known = flights.values.filterNot { isReturnToGate(it.number) }
            .groupBy { Triple(normalizeNumber(it.number), airport(it.origin), rosterDate(it)) }
        mark(candidates.filter { isReturnToGate(it.number) }.mapNotNull { gate ->
            val operating = known[Triple(normalizeNumber(gate.number), airport(gate.origin), rosterDate(gate))].orEmpty()
            val first = operating.firstOrNull() ?: return@mapNotNull null
            if (!operating.all { sameSector(first, it) }) return@mapNotNull null
            operating.map(Entry::registration).filter(String::isNotBlank).distinct().singleOrNull()?.let { setRegistration(gate, it) }
        })
        mark(directlyMatched(flights.values.toList(), localArchive + bundledEvidence(candidates)))
        val bundledStart = Instant.parse("2023-02-16T00:00:00Z")
        val coverage by lazy { trackCoverage(now) }
        fun checkTracks(targets: List<Entry>) {
            if (targets.isEmpty()) return
            update(RegistrationStage.ADSB)
            val dates = coverage ?: return
            val tracks = mutableListOf<Movement>()
            trackEvidence(targets, dates) { batch, records, completed, total ->
                tracks.addAll(records)
                val relatedNumbers = batch.map { normalizeNumber(it.number) }.toSet()
                val batchIDs = batch.map(Entry::id).toSet()
                val cohort = relatedNumbers.flatMap { number -> byNumber[number].orEmpty().map { flights.getValue(it.id) } }
                val unresolved = mutableSetOf<String>()
                val matches = directlyMatched(cohort, records, unresolved).filter { it.id in batchIDs }
                blocked.addAll(unresolved.intersect(batchIDs))
                mark(matches)
                update(RegistrationStage.ADSB, completed, total)
            }
            if (tracks.isNotEmpty()) mark(directlyMatched(flights.values.toList(), tracks))
        }
        checkTracks(missing().filter { it.off!! >= bundledStart })
        val radio = missing().filter { it.off!! < bundledStart && !isReturnToGate(it.number) }
        if (radio.isNotEmpty()) {
            update(RegistrationStage.RADIO)
            val reports = publicSources.acars(radio, ::airport, competing = flights.values.toList()) { matches, completed, total ->
                mark(matches)
                update(RegistrationStage.RADIO, completed, total)
            }
            mark(reports)
        }
        checkTracks(missing().filter { it.off!! < bundledStart })
        update(RegistrationStage.SYDNEY)
        val regional = missing().filter { airport(it.origin) == "YSSY" || airport(it.destination) == "YSSY" }
        val sydney = publicSources.sixteenRight(regional) { completed, total ->
            update(RegistrationStage.SYDNEY, completed, total)
        }
        mark(directlyMatched(flights.values.toList(), sydney, blocked))
        rawHistory.lookup(missing(), flights.values.toList(), ::position, ::airport, ::rosterDate, now) { matches, completed, total ->
            mark(matches)
            update(RegistrationStage.RAW, completed, total)
        }
        val history = ProviderMovements(transport)
        for ((provider, access) in providers) {
            val targets = missing()
            val plan = providerPlan(provider, targets).sortedByDescending(ProviderQuery::date)
            if (plan.isEmpty()) continue
            val cohorts = flights.values.groupBy { normalizeNumber(it.number) }
            update(RegistrationStage.SUBSCRIPTIONS, 0, plan.size)
            for ((index, query) in plan.withIndex()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val evidence = try {
                    history.read(provider, query, access)
                } catch (_: ServiceError) {
                    break
                } catch (_: IOException) {
                    break
                } catch (_: IllegalArgumentException) {
                    break
                } catch (_: org.json.JSONException) {
                    break
                }
                val candidatesForNumber = cohorts[query.number].orEmpty().map { flights.getValue(it.id) }
                mark(directlyMatched(candidatesForNumber, evidence.map {
                    it.copy(requiresArrival = it.arrival != null && it.destination.isNotBlank())
                }, blocked))
                update(RegistrationStage.SUBSCRIPTIONS, index + 1, plan.size)
            }
        }
        if (!automatic) mark(inferRegistrations(flights.values.toList(), emptyList()).filter { it.registration.isNotBlank() })
        return found.values.toList()
    }

    private val adsbRoot = "https://adsb.aero/api/v1"
    private val adsbHeaders = mapOf("Accept" to "application/json", "Content-Type" to "application/json")

    private fun trackCoverage(now: Instant): Pair<Instant, Instant>? = try {
        val reply = transport.call("$adsbRoot/data-range", "GET", adsbHeaders, limit = 1_000_000, timeout = 10_000)
        if (reply.status != 200) null else {
            val body = reply.document()
            val first = LocalDate.parse(body.text("first_date")).atStartOfDay(UTC).toInstant()
            val afterLast = LocalDate.parse(body.text("last_date")).plusDays(1).atStartOfDay(UTC).toInstant()
            first to minOf(afterLast, now)
        }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.time.DateTimeException) {
        null
    } catch (_: java.io.IOException) {
        null
    } catch (_: org.json.JSONException) {
        null
    }

    private fun trackEvidence(entries: List<Entry>, coverage: Pair<Instant, Instant>,
                              deliver: (List<Entry>, List<Movement>, Int, Int) -> Unit) {
        val candidates = entries.filter { !it.simulator && it.registration.isBlank() && it.on != null &&
            it.off != null && normalizeNumber(it.number).matches(Regex("JQ[0-9]{1,4}")) }
        if (candidates.isEmpty()) return
        val (first, last) = coverage
        val inRange = candidates.filter { it.off!! < last && it.on!! > first }
        val batches = inRange.groupBy { it.off!!.atOffset(UTC).toLocalDate() }.toSortedMap(reverseOrder()).values.flatMap { day ->
            day.groupBy { normalizeNumber(it.number) }.values.chunked(12).map { it.flatten() }
        }
        val executor = Executors.newFixedThreadPool(3)
        try {
            var completed = 0
            var consecutiveFailures = 0
            for (group in batches.chunked(3)) {
                if (Thread.currentThread().isInterrupted) throw kotlinx.coroutines.CancellationException()
                val responses = group.map { batch ->
                    executor.submit(Callable {
                        val from = maxOf(first, batch.minOf { it.off!! }.minusSeconds(16 * 3600))
                        val end = batch.maxOf { flight ->
                            if (isReturnToGate(flight.number)) {
                                val zone = zones.text(iataByICAO[flight.origin] ?: flight.origin)
                                    .takeIf(String::isNotBlank)?.let(ZoneId::of) ?: ZoneId.of("Australia/Melbourne")
                                (rosterDate(flight) ?: flight.off!!.atZone(zone).toLocalDate()).plusDays(1).atStartOfDay(zone).toInstant()
                            } else flight.on!!.plusSeconds(3600)
                        }
                        val until = minOf(last, end)
                        val numbers = batch.map { normalizeNumber(it.number) }.toSet()
                        val filters = numbers.flatMap { number ->
                            val digits = number.drop(2)
                            (digits.length..4).flatMap { width ->
                                listOf("JQ", "JST").map { prefix -> json("callsign_prefix" to (prefix + digits.padStart(width, '0'))) }
                            }
                        }
                        val request = json("match" to json("or" to JSONArray(filters)), "start_from" to from.toString(),
                            "end_date" to until.toString(), "window_days" to 7, "limit" to 160, "include_path" to false)
                        archivePages(adsbRoot, adsbHeaders, request, numbers)
                    })
                }
                for ((batch, response) in group.zip(responses)) {
                    val records = try { response.get() } catch (error: ExecutionException) {
                        consecutiveFailures++
                        deliver(batch, emptyList(), ++completed, batches.size)
                        continue
                    }
                    consecutiveFailures = 0
                    deliver(batch, records, ++completed, batches.size)
                }
                if (consecutiveFailures >= 3) break
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun archivePages(root: String, headers: Map<String, String>, query: JSONObject,
                             numbers: Set<String>): List<Movement> {
        val records = mutableListOf<Movement>()
        val cursors = mutableSetOf<String>()
        repeat(20) {
            if (Thread.currentThread().isInterrupted) throw kotlinx.coroutines.CancellationException()
            val response = transport.call("$root/query", "POST", headers, query.toString().toByteArray(),
                limit = 1_000_000, timeout = 10_000)
            check(response.status == 200)
            val page = response.document()
            records += indexedMovements(page.getJSONArray("flights"), numbers)
            val cursor = page.text("cursor")
            if (cursor.isBlank()) return records
            check(cursor.length < 2048 && cursors.add(cursor))
            query.put("cursor", cursor)
        }
        error("The registration archive returned too many pages.")
    }

    fun providerPlan(provider: Provider, entries: List<Entry>): List<ProviderQuery> = entries.filter {
        !it.simulator && it.registration.isBlank() && it.off != null && normalizeNumber(it.number).matches(Regex("JQ[0-9]{1,4}"))
    }.mapNotNull { entry ->
        val zone = zones.text(iataByICAO[entry.origin] ?: entry.origin)
            .takeIf(String::isNotBlank)?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: UTC
        val date = entry.off?.atZone(zone)?.toLocalDate() ?: return@mapNotNull null
        ProviderQuery(normalizeNumber(entry.number), date, zone).takeIf { date >= provider.firstDate }
    }.distinct()

    fun provider(provider: Provider, access: ProviderAccess, plan: List<ProviderQuery>, entries: List<Entry>): List<Entry> {
        val reader = ProviderMovements(transport)
        val evidence = plan.flatMap { reader.read(provider, it, access) }
        return local(entries, evidence)
    }

    fun quote(entries: List<Entry>): Int = queries(entries).size

    fun followUp(entries: List<Entry>, now: Instant = Instant.now()): FlightAwareFollowUp? {
        val cutoff = now.minus(2, ChronoUnit.DAYS)
        val missing = entries.filter { flight ->
            flight.registration.isBlank() && completed(flight, now) &&
                (flight.on ?: flight.date?.atStartOfDay(UTC)?.toInstant())?.let { it <= cutoff } == true
        }.distinctBy(Entry::id)
        if (missing.size <= 50) return null
        return FlightAwareFollowUp(missing.size, queries(missing, now).values.flatten().distinctBy(Entry::id).size)
    }

    private fun completed(entry: Entry, now: Instant) =
        !entry.simulator && entry.block > 0 && if (entry.off != null) entry.on?.let { it <= now } == true
        else entry.date?.let { it < now.atOffset(UTC).toLocalDate() } == true

    private fun queries(entries: List<Entry>, now: Instant = Instant.now()) = entries.asSequence().mapNotNull { entry ->
        if (!completed(entry, now)) return@mapNotNull null
        val number = normalizeNumber(entry.number)
        if (!number.matches(Regex("[A-Z]{2}[0-9]{1,4}"))) return@mapNotNull null
        val zone = zones.text(iataByICAO[entry.origin] ?: entry.origin)
            .takeIf(String::isNotBlank)?.let(ZoneId::of) ?: return@mapNotNull null
        val earliest = LocalDate.of(2011, 1, 1)
        val day = entry.off?.atZone(zone)?.toLocalDate() ?: entry.date ?: return@mapNotNull null
        if (day < earliest) return@mapNotNull null
        Triple(number, day.atStartOfDay(zone).toInstant(), day.plusDays(1).atStartOfDay(zone).toInstant()) to entry
    }.groupBy({ it.first }, { it.second }).filterValues { items -> items.any { it.registration.isBlank() } }

    fun flightAware(entries: List<Entry>, key: String): List<Entry> {
        require(key.isNotBlank()) { "Enter a FlightAware AeroAPI key." }
        val results = mutableListOf<Entry>()
        for ((query, flights) in queries(entries)) {
            val (number, start, end) = query
            val identifier = if (number.startsWith("JQ")) "JST" + number.drop(2) else number
            val url = "https://aeroapi.flightaware.com/aeroapi/history/flights/$identifier" +
                "?start=${urlEncode(start.truncatedTo(ChronoUnit.SECONDS).toString())}&end=${urlEncode(end.truncatedTo(ChronoUnit.SECONDS).toString())}&max_pages=1"
            val reply = transport.call(url, "GET", mapOf("x-apikey" to key.trim(), "Accept" to "application/json"), limit = 2_000_000)
            if (reply.status == 404) continue
            if (reply.status != 200) throw CwpError(when (reply.status) {
                401, 403 -> "FlightAware refused access. Check your key and subscription."
                429 -> "FlightAware reached a request or usage limit."
                else -> "FlightAware is unavailable (HTTP ${reply.status})."
            })
            val body = reply.document()
            if (body.objectValue("links").text("next").isNotBlank()) continue
            val since = body.list("flights").filterNot { it.optBoolean("cancelled") }
            for (flight in flights.filter { it.registration.isBlank() }) {
                val registrations = since.filter { result ->
                    listOf("ident", "ident_icao", "ident_iata").any { registrationCallsignMatches(flight.number, result.text(it)) } &&
                        listOf("code", "code_icao", "code_iata").any { airport(result.objectValue("origin").text(it)) == airport(flight.origin) } &&
                        listOf("actual_out", "actual_off").mapNotNull { parseMovementInstant(result.opt(it)) }
                            .firstOrNull()?.let { actual ->
                                actual >= start && actual < end && (isReturnToGate(flight.number) ||
                                    flight.off?.let { abs(actual.epochSecond - it.epochSecond) <= 45 * 60 } != false)
                            } == true
                }.map { registration(it.text("registration")) }.filter(String::isNotBlank).distinct()
                if (registrations.size == 1) results += setRegistration(flight, registrations.single())
            }
        }
        return results
    }
}

// Applies a match only to the same current sector and keeps any existing pilot correction authoritative.
internal fun applyRegistrationMatches(book: JSONObject, matches: List<Entry>): Pair<JSONObject, Int> {
    if (matches.isEmpty()) return book to 0
    val byID = matches.filter { !it.simulator && it.registration.isNotBlank() }.groupBy(Entry::id)
    val amended = book.copy()
    val corrections = amended.getJSONArray("flightCorrections")
    var count = 0
    for (flight in effectiveEntries(book)) {
        if (flight.simulator || flight.registration.isNotBlank()) continue
        val candidates = byID[flight.id].orEmpty().filter { match -> sameRegistrationSector(flight, match) }
        val registration = candidates.map(Entry::registration).distinct().singleOrNull() ?: continue
        val replacement = setRegistration(flight, registration)
        corrections.put(correction(replacement.raw, "Matched aircraft registration.", userEdited = flight.edited))
        count++
    }
    return amended to count
}

// Distinguishes the exact saved sector from a changed draft or another use of the same flight number.
internal fun sameRegistrationSector(first: Entry, second: Entry): Boolean =
    !first.simulator && !second.simulator && first.id == second.id &&
        normalizeNumber(first.number) == normalizeNumber(second.number) && first.origin == second.origin &&
        first.destination == second.destination && first.off == second.off && first.on == second.on &&
        first.type == second.type

internal fun setRegistration(entry: Entry, value: String): Entry {
    val raw = entry.raw.copy().put("registration", value)
    val detail = raw.objectValue("details")
    if (entry.type.isNotBlank() && entry.origin.isNotBlank() && entry.destination.isNotBlank() &&
        detail.text("conditions").isNotBlank() && entry.allocations.isNotEmpty()) raw.remove("reviewPending")
    return entry.copy(raw = raw)
}

@Composable internal fun RegistrationScreen(state: LogbookState, activity: MainActivity, close: () -> Unit) {
    val lookup = remember { RegistrationLookup(activity) }
    val p = PaletteNow.current
    var matches by remember { mutableStateOf(emptyList<Entry>()) }
    var archive by remember { mutableStateOf<List<Movement>>(emptyList()) }
    var freeMatches by remember { mutableStateOf<Int?>(null) }
    var paidMatches by remember { mutableStateOf<Int?>(null) }
    var savedKey by remember(state.flightAwareFollowUp) { mutableStateOf(state.hasFlightAwareKey()) }
    val count = state.entries.count { !it.simulator && it.registration.isBlank() && it.block > 0 }
    LaunchedEffect(Unit) { archive = state.io { state.registrationArchive() } }
    SheetPage("Rego Sync", "plane", close) {
        Panel {
            PanelTitle("Aircraft registration lookup", "plane")
            ValueRow("Completed flights without a registration", count.toString())
            ButtonTile("Find missing registrations", "search", enabled = count > 0) {
                state.work("Looking up registrations…", cancellable = true) {
                    val found = state.io { lookup.openArchive(state.entries, archive) }
                    matches = emptyList()
                    freeMatches = state.applyRegistrationSync(found, offerFlightAware = true)
                    if (freeMatches == 0) state.toast = "No new registrations found"
                }
            }
            freeMatches?.let { ValueRow("Registrations saved", it.toString()) }
        }
        Panel {
            PanelTitle("Archive files", "backup")
            if (archive.isNotEmpty()) ValueRow("Dated aircraft movements", archive.size.toString())
            ButtonTile("Import archive index or movements CSV", "import", primary = false) {
                activity.choose(arrayOf("*/*")) { uri ->
                    state.work("Reading movement archive…") {
                        archive = state.io { state.addRegistrationArchive(readMovements(activity.read(uri, 64_000_000))) }
                        matches = state.io { lookup.historical(state.entries, archive) }
                        if (matches.isEmpty()) state.toast = "No matching registrations found"
                    }
                }
            }
        }
        Panel {
            PanelTitle("FlightAware AeroAPI", "globe")
            key(savedKey) { FlightAwareSetup(state, activity) { savedKey = true } }
            paidMatches?.let { ValueRow("FlightAware registrations saved", it.toString()) }
            ButtonTile("Run paid FlightAware lookup", "search", primary = false, enabled = savedKey && count > 0) {
                val entries = state.entries
                val requests = lookup.quote(entries)
                if (requests == 0) state.toast = "No eligible FlightAware requests"
                else state.message = Message("Run FlightAware lookup?", "FlightAware may bill up to $requests result pages to your AeroAPI account.",
                    "plane", "Run paid lookup", "Cancel", {
                        state.work("Matching flights with FlightAware…") {
                            check(state.entries == entries) { "Your logbook changed. Review the updated lookup estimate and try again." }
                            val key = state.flightAwareKey()
                            val found = state.io { lookup.flightAware(entries, key) }
                            matches = emptyList()
                            paidMatches = state.applyRegistrationSync(found, offerFlightAware = false)
                            if (paidMatches == 0) state.toast = "No matching registrations found"
                        }
                    })
            }
        }
        Provider.entries.forEach { provider ->
            ProviderPanel(provider, state) { access ->
                val plan = lookup.providerPlan(provider, state.entries).take(12)
                if (plan.isEmpty()) state.toast = "No eligible flights for ${provider.title}"
                else state.message = Message("Check ${provider.title} coverage?", "Check ${plan.size} flight-date queries. Your provider may count the requests toward your subscription limits.",
                    "plane", "Check coverage", "Cancel", {
                        state.work("Checking historical coverage…") {
                            matches = state.io { lookup.provider(provider, access, plan, state.entries) }
                            if (matches.isEmpty()) state.toast = "No matching registrations found"
                        }
                    })
            }
        }
        if (matches.isNotEmpty()) Panel {
            PanelTitle("Registration matches", "check", p.green)
            matches.take(35).forEach { ValueRow("${it.title} · ${it.date?.label().orEmpty()}", it.registration, inset = true) }
            ButtonTile("Apply ${matches.size} matches", "check") {
                state.saveRegistrations(matches)
                matches = emptyList()
            }
        }
    }
}


@Composable private fun ProviderPanel(provider: Provider, state: LogbookState, check: (ProviderAccess) -> Unit) {
    var saved by remember { mutableStateOf(state.providerAccess(provider)) }
    var useInSync by remember { mutableStateOf(state.providerEnabledForSync(provider)) }
    var key by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    Panel {
        PanelTitle(provider.title, "globe")
        if (saved != null) ValueRow("Historical access", "Connected")
        if (provider == Provider.CIRIUM) Input("FlightStats application ID (optional)", id, { id = it })
        Input(if (provider == Provider.CIRIUM) "Sky token or FlightStats key" else "Subscription key", key, { key = it }, secret = true)
        if (key.isNotBlank()) ButtonTile("Save connection", primary = false) {
            val access = ProviderAccess(key.trim(), id.trim())
            state.saveProviderAccess(provider, access)
            saved = state.providerAccess(provider)
            key = ""
        }
        saved?.let { access ->
            ToggleRow("Use during roster sync", useInSync, "Checks missing registrations and may count toward your provider’s usage limits.") {
                state.setProviderEnabledForSync(provider, it)
                useInSync = state.providerEnabledForSync(provider)
            }
            ButtonTile("Check historical coverage", "search", primary = false) { check(access) }
            ButtonTile("Disconnect", primary = false) {
                state.saveProviderAccess(provider, null)
                saved = state.providerAccess(provider)
                useInSync = state.providerEnabledForSync(provider)
            }
        }
    }
}

package com.example.jlogbook

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.jsoup.Jsoup
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset.UTC
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class RadioReport(val number: String, val registration: String, val received: Instant,
                                val origin: String, val destination: String)

internal class OpenRegistrationHistory(context: Context, private val transport: Transport) {
    private val cache = File(context.cacheDir, "public-registration-history")
    private val sydney = ZoneId.of("Australia/Sydney")
    private val localDate = DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT)
    private val localStamp = DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val legacyStamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val acceptedNumber = Regex("(?:JQ|JST)\\s*[0-9]{1,4}[A-Z]?")
    private val firstRightAdsb = LocalDate.of(2012, 12, 8)
    private val firstRadio = LocalDate.of(2006, 1, 1)
    private val lastLegacyRight = LocalDate.of(2016, 12, 31)
    private var lastNetworkRequest = 0L
    private val bundledStart = Instant.parse("2023-02-16T00:00:00Z")

    fun acars(entries: List<Entry>, airport: (String) -> String, competing: List<Entry> = entries,
              progress: (List<Entry>, Int, Int) -> Unit = { _, _, _ -> }): List<Entry> {
        val pool = entries.filter { entry -> entry.registration.isBlank() && entry.off != null && entry.on != null &&
            entry.origin != entry.destination && entry.off!! < bundledStart && entry.off!!.atOffset(UTC).toLocalDate() >= firstRadio &&
            normalizeNumber(entry.number).matches(Regex("JQ[0-9]{1,4}")) && normalizeNumber(entry.number) == archiveNumber(entry.number) }
        val batches = pool.groupBy { normalizeNumber(it.number) to Math.floorDiv(it.off!!.atOffset(UTC).toLocalDate().toEpochDay(), 90) }
        val related = competing.groupBy { normalizeNumber(it.number) }
        val sorted = batches.entries.sortedByDescending { (_, sectors) -> sectors.maxOf { it.on!! } }
        return searchRadioBatches(sorted, progress) { (pair, sectors) ->
            val (code, bucket) = pair
            val first = LocalDate.ofEpochDay(bucket * 90)
            val last = maxOf(first.plusDays(89), sectors.maxOf { it.on!!.atOffset(UTC).toLocalDate() })
            val neededFrom = sectors.minOf { it.off!!.atOffset(UTC).toLocalDate() }
            val neededThrough = sectors.maxOf { it.on!!.atOffset(UTC).toLocalDate() }
            val number = "JQ" + code.drop(2).padStart(4, '0')
            val reports = readAcarsWindow(number, first, last, neededFrom, neededThrough)
            sectors.mapNotNull { sector ->
                val start = sector.off!!
                val end = sector.on!!
                val observed = reports.filter { it.received in start..end }
                val tail = observed.map(RadioReport::registration).filter(String::isNotBlank).distinct().singleOrNull()
                    ?: return@mapNotNull null
                val verified = observed.filter { row ->
                    row.registration == tail && row.received >= start.plusSeconds(7 * 60) &&
                        row.received <= end.minusSeconds(7 * 60) && row.origin.isNotBlank() && row.destination.isNotBlank() &&
                        related[code].orEmpty().none { other ->
                            other.id != sector.id && other.off != sector.off && overlaps(other, row.received, row.received)
                        }
                }
                if (verified.isEmpty() || verified.any {
                    airport(it.origin) != airport(sector.origin)
                }) null else setRegistration(sector, tail)
            }
        }
    }

    // Reuses the cached full range or requests the days spanned by the pilot's flights.
    private fun readAcarsWindow(number: String, first: LocalDate, last: LocalDate,
                                neededFrom: LocalDate, neededThrough: LocalDate): List<RadioReport> {
        if (first == neededFrom && last == neededThrough) return readAcars(number, first, last)
        try {
            return readAcars(number, first, last, cacheOnly = true)
        } catch (_: CacheMiss) {
            // Fetch the shorter range when any page of the full range is absent.
        } catch (_: IllegalStateException) {
            // A malformed full-range cache should not prevent a new narrow search.
        }
        return try {
            readAcars(number, neededFrom, neededThrough)
        } catch (_: IllegalStateException) {
            readAcars(number, first, last)
        }
    }

    private fun readAcars(number: String, first: LocalDate, last: LocalDate, cacheOnly: Boolean = false): List<RadioReport> {
        val form = "https://www.acarsd.org/database-search.php?search=1&flight=$number&from=$first&to=$last"
        val seen = mutableSetOf<String>()
        val rows = mutableListOf<RadioReport>()
        var pageURL = form
        repeat(61) {
            val raw = read(pageURL, "GET", mapOf("Accept" to "text/html"), null, 300_000, ttl = 30 * 86_400_000L,
                cacheOnly = cacheOnly)
            val html = Jsoup.parse(raw.toString(Charsets.UTF_8))
            val tags = html.select("span").map { it.text() }.toSet()
            val heading = html.select("h2").map { it.text() }.firstNotNullOfOrNull {
                Regex("(\\d+) messages? on this page(?: • more available)?").matchEntire(it)
            } ?: error("ACARSd returned an unexpected page.")
            val count = heading.groupValues[1].toInt()
            check(count in 0..50 && setOf("FLT $number", "FROM $first", "TO $last").all(tags::contains))
            if (count == 0 && !heading.value.endsWith("more available")) return rows
            val records = html.select("tbody tr")
            check(count == records.size)
            var lastID = ""
            for (record in records) {
                val cells = record.select("td")
                check(cells.size == 7 && cells[2].text() == number)
                val link = cells[0].selectFirst("a[href]") ?: error("ACARSd returned an invalid row.")
                lastID = parameters(link.attr("href"))["id"] ?: error("ACARSd returned an invalid message identifier.")
                val received = LocalDateTime.parse(link.text(), legacyStamp).atOffset(UTC).toInstant()
                val tail = registration(cells[1].text().substringBefore(' '))
                val route = Regex("^([A-Z0-9]{3,4})-([A-Z0-9]{3,4})").find(cells[5].text())
                rows += RadioReport(number, tail, received, route?.groupValues?.get(1).orEmpty(), route?.groupValues?.get(2).orEmpty())
            }
            val next = html.selectFirst("a.search-next") ?: run {
                check(!heading.value.endsWith("more available"))
                return rows
            }
            val pagination = parameters(next.attr("href"))
            val identifier = pagination["before_id"]
            val time = pagination["before_time"]
            check(identifier != null && identifier == lastID && seen.add(identifier) && !time.isNullOrBlank())
            pageURL = "$form&before_id=${urlEncode(identifier)}&before_time=${urlEncode(time)}"
        }
        error("ACARSd returned too many result pages.")
    }

    fun sixteenRight(entries: List<Entry>, progress: (Int, Int) -> Unit = { _, _ -> }): List<Movement> {
        val days = entries.filter { !it.simulator && it.registration.isBlank() && it.off != null && it.on != null &&
            normalizeNumber(it.number).matches(Regex("JQ[0-9]{1,4}")) }.flatMap { flight ->
                val from = flight.off!!.atZone(sydney).toLocalDate()
                val through = flight.on!!.atZone(sydney).toLocalDate()
                generateSequence(from) { it.plusDays(1).takeIf { next -> next <= through } }.take(3).toList()
            }.distinct().sortedDescending()
        val adsb = days.filter { it >= firstRightAdsb }
        val acars = days.filter { it in firstRadio..lastLegacyRight }
        val total = adsb.size + acars.size
        return searchBatches(adsb, { _, done, _ -> progress(done, total) }) { day -> rightAdsb(day) } +
            searchBatches(acars, { _, done, _ -> progress(adsb.size + done, total) }) { day -> rightAcars(day) }
    }

    private fun rightAdsb(day: LocalDate): List<Movement> {
        val values = mapOf("type" to "date", "value[date]" to day.format(localDate)) +
            listOf(0, 1, 2, 4, 5, 6, 7, 8).associate { "value[categories][$it]" to if (it == 0) "1" else "0" }
        val form = values.entries.joinToString("&") { (key, value) -> "${urlEncode(key)}=${urlEncode(value)}" }
        val bytes = read("https://adsb.16right.com/data/logsData.php?station=ALL", "POST",
            mapOf("Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                "Referer" to "https://adsb.16right.com/logs", "X-Requested-With" to "XMLHttpRequest"),
            form.toByteArray(), 2_000_000, freshness(day))
        return JSONArray(bytes.toString(Charsets.UTF_8)).items().mapNotNull { item ->
            val row = item as? JSONArray ?: error("16Right returned an unexpected row.")
            check(row.length() == 11)
            val number = row.optString(4, "").trim().uppercase(Locale.ROOT)
            if (!acceptedNumber.matches(number)) return@mapNotNull null
            val ports = Jsoup.parseBodyFragment(row.optString(10, "")).select("span").map { it.text() }
            val validAirport = Regex("[A-Z0-9]{3,4}")
            val origin = ports.firstOrNull()?.takeIf(validAirport::matches) ?: return@mapNotNull null
            val destination = ports.getOrNull(1)?.takeIf(validAirport::matches).orEmpty()
            val first = runCatching { LocalDateTime.parse(row.getString(2), localStamp).atZone(sydney) }.getOrNull()
                ?: return@mapNotNull null
            val last = runCatching { LocalDateTime.parse(row.getString(3), localStamp).atZone(sydney) }.getOrNull()
                ?: return@mapNotNull null
            if (first.toLocalDate() != day || last < first) return@mapNotNull null
            val tail = registration(row.optString(1, ""))
            if (tail.isBlank() || tail.equals("null", true)) return@mapNotNull null
            Movement(archiveNumber(number), tail, first.toInstant(), last.toInstant(), origin, destination,
                partialTrack = destination.isNotBlank())
        }
    }

    private fun rightAcars(day: LocalDate): List<Movement> {
        val raw = read("https://16right.com/spotting/acars?ACARSdate=$day", "GET", mapOf("Accept" to "text/html"),
            null, 2_000_000, freshness(day))
        val html = Jsoup.parse(raw.toString(Charsets.ISO_8859_1))
        check(html.text().contains("Historical ACARS Search") && html.select("input").any { it.attr("value") == day.toString() })
        if (html.text().contains("No Records Match the Search Criteria")) return emptyList()
        val records = html.select("tr").map { it.select("td").map { cell -> cell.text() } }.filter { it.isNotEmpty() }
        check(records.isNotEmpty() && records.all { it.size == 8 })
        return records.mapNotNull { cells ->
            if (cells[1] != day.toString() || !acceptedNumber.matches(cells[5])) return@mapNotNull null
            val origin = routeAirports[cells[7].substringBefore('-').trim().lowercase(Locale.ROOT)] ?: return@mapNotNull null
            val timestamp = runCatching { LocalDateTime.parse("$day ${cells[2]}", legacyStamp).atZone(sydney).toInstant() }.getOrNull()
                ?: return@mapNotNull null
            val tail = registration(cells[3])
            if (tail.isBlank()) return@mapNotNull null
            Movement(archiveNumber(cells[5]), tail, timestamp, timestamp, origin, "", movementReport = true)
        }
    }

    private fun overlaps(entry: Entry, first: Instant, last: Instant): Boolean =
        entry.off?.let { it <= last } == true && entry.on?.let { it >= first } == true

    private fun freshness(day: LocalDate): Long = if (day >= LocalDate.now(sydney).minusDays(2)) 900_000 else 30 * 86_400_000L

    // Keeps up to three radio searches in flight and publishes each result as it completes.
    private fun <T> searchRadioBatches(batches: List<T>, progress: (List<Entry>, Int, Int) -> Unit,
                                       load: (T) -> List<Entry>): List<Entry> {
        if (batches.isEmpty()) return emptyList()
        val executor = Executors.newFixedThreadPool(minOf(3, batches.size))
        val jobs = ExecutorCompletionService<Result<List<Entry>>>(executor)
        val pending = batches.iterator()
        val matches = mutableListOf<Entry>()
        fun startNext() {
            if (pending.hasNext()) {
                val query = pending.next()
                jobs.submit { runCatching { load(query) } }
            }
        }
        return try {
            repeat(minOf(3, batches.size)) { startNext() }
            var failures = 0
            for (completed in 1..batches.size) {
                val completedQuery = jobs.take().get()
                val error = completedQuery.exceptionOrNull()
                if (error is CancellationException || error is InterruptedException) throw error
                if (error is ArchiveUnavailable) break
                val found = completedQuery.getOrNull()
                if (found != null) {
                    matches += found
                    failures = 0
                } else if (++failures >= 2) break
                progress(found.orEmpty(), completed, batches.size)
                startNext()
            }
            matches
        } finally {
            executor.shutdownNow()
        }
    }

    private fun <T, R> searchBatches(batches: Collection<T>, progress: (List<R>, Int, Int) -> Unit = { _, _, _ -> },
                                     load: (T) -> List<R>): List<R> {
        val results = mutableListOf<R>()
        var failures = 0
        for ((index, batch) in batches.withIndex()) {
            if (Thread.currentThread().isInterrupted) throw CancellationException()
            try {
                val found = load(batch)
                results += found
                progress(found, index + 1, batches.size)
                failures = 0
            } catch (error: CancellationException) {
                throw error
            } catch (_: ArchiveUnavailable) {
                break
            } catch (_: Exception) {
                if (++failures >= 2) break
            }
        }
        return results
    }

    private fun parameters(href: String): Map<String, String> = URI(href).rawQuery.orEmpty().split('&').mapNotNull { part ->
        val (key, value) = part.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
        key to URLDecoder.decode(value, "UTF-8")
    }.toMap()

    // Paces outbound requests while allowing cached archive pages to be read immediately.
    @Synchronized private fun paceNetwork() {
        val wait = TimeUnit.MILLISECONDS.toNanos(350) - (System.nanoTime() - lastNetworkRequest)
        if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
        lastNetworkRequest = System.nanoTime()
    }

    private fun read(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                     limit: Int, ttl: Long, cacheOnly: Boolean = false): ByteArray {
        val cacheKey = digest(url.toByteArray() + (body ?: ByteArray(0))).hex()
        val file = AtomicFile(File(cache, cacheKey))
        if (file.baseFile.exists() && System.currentTimeMillis() - file.baseFile.lastModified() < ttl) {
            runCatching { file.openRead().use { it.readBounded(limit) } }.getOrNull()?.let { return it }
        }
        if (cacheOnly) throw CacheMiss()
        paceNetwork()
        val response = transport.call(url, method, headers, body, limit, timeout = 12_000)
        if (response.status in setOf(403, 429, 503)) throw ArchiveUnavailable()
        check(response.status == 200)
        runCatching {
            cache.mkdirs()
            val output = file.startWrite()
            try {
                output.write(response.bytes)
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
        }
        return response.bytes
    }

    private class ArchiveUnavailable : Exception()
    private class CacheMiss : Exception()
}

private val routeAirports = mapOf(
    "adelaide" to "ADL", "alice springs" to "ASP", "avalon" to "AVV", "ayers rock" to "AYQ",
    "ballina" to "BNK", "brisbane" to "BNE", "cairns" to "CNS", "canberra" to "CBR", "coffs harbour" to "CFS",
    "darwin" to "DRW", "denpasar" to "DPS", "gold coast" to "OOL", "hamilton island" to "HTI", "hervey bay" to "HVB",
    "hobart" to "HBA", "honolulu" to "HNL", "launceston" to "LST", "mackay" to "MKY", "maroochydore" to "MCY",
    "melbourne" to "MEL", "newcastle" to "NTL", "perth" to "PER", "phuket" to "HKT", "proserpine" to "PPP",
    "sunshine coast" to "MCY", "sydney" to "SYD", "townsville" to "TSV", "auckland" to "AKL", "christchurch" to "CHC",
    "queenstown" to "ZQN", "wellington" to "WLG", "nadi" to "NAN", "rarotonga" to "RAR", "singapore" to "SIN",
    "tokyo narita" to "NRT"
)

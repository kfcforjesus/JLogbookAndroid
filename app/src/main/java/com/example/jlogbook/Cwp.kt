package com.example.jlogbook

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import org.jsoup.Jsoup
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset.UTC
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class CwpTimeMode(val label: String) {
    LOCAL("Local"), UTC("UTC");

    companion object {
        fun parse(value: String): CwpTimeMode? = when (value.trim().uppercase(Locale.ROOT)) {
            "LOCAL", "LT" -> LOCAL
            "UTC", "GMT" -> UTC
            else -> null
        }
    }
}

internal class CwpPdfTimeModeRequired : Exception()

internal fun cwpSettingsTimeMode(html: String): CwpTimeMode? =
    Jsoup.parse(html).select("td").firstNotNullOfOrNull { cell ->
        if (cell.text().equals("Roster time mode", ignoreCase = true)) {
            cell.nextElementSibling()?.text()?.let(CwpTimeMode::parse)
        } else null
    }

private val rosterTimeLabel = Regex(
    """(?im)^[ \t]*(?:(?:roster[ \t]+)?time[ \t]+mode[ \t]*:|(?:all[ \t]+)?times[ \t]+(?:are[ \t]+)?(?:shown[ \t]+)?(?:in[ \t]+|:[ \t]*))[ \t\r\n]*(UTC|GMT|Local|LT)\b"""
)

internal enum class CwpRange(val label: String) { LATEST("Latest"), FROM("From month"), ALL("All history") }
internal open class CwpError(message: String) : Exception(message)
private class CwpReportFailure(val reason: String) : CwpError(reason)

internal fun <T> awaitCombinedRosterPdf(minuteMillis: Long = 60_000, waiting: (Int) -> Unit, request: () -> T): T {
    val executor = Executors.newSingleThreadExecutor()
    val started = System.nanoTime()
    val download = executor.submit<T> { request() }
    try {
        waiting(0)
        for (minute in 2..5) {
            val remaining = TimeUnit.MILLISECONDS.toNanos(minuteMillis * minute) - (System.nanoTime() - started)
            try {
                return download.get(remaining.coerceAtLeast(0), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                if (minute < 5) waiting(minute)
            } catch (error: ExecutionException) {
                val failure = error.cause ?: error
                if (failure !is SocketTimeoutException) throw failure
                break
            }
        }
        throw CwpReportFailure("CWP did not return the roster PDF within five minutes.")
    } finally {
        download.cancel(true)
        executor.shutdownNow()
    }
}
internal class CwpRevisionRequired(val revision: CwpRevision) : Exception("A roster revision requires acknowledgment.")
internal data class CwpRevision(val changes: List<RosterChange>?, val timeMode: String?)
internal data class RosterChange(val old: RosterActivitySnapshot?, val new: RosterActivitySnapshot?) {
    val entry get() = new ?: requireNotNull(old)
    val label get() = when { old == null -> "Added"; new == null -> "Removed"; else -> "Changed" }
    val fields get() = if (old == null || new == null) emptyList() else revisionColumns.filter { old.values[it] != new.values[it] }
}
internal data class RosterActivitySnapshot(val values: Map<String, String>) {
    val code get() = values["Activity"].orEmpty()
    val start get() = rosterDateTime(values["Start"].orEmpty())
    val day get() = start?.toLocalDate()
    val route get() = listOf(values["Dep"].orEmpty(), values["Arr"].orEmpty()).filter(String::isNotBlank).joinToString(" → ")
}
private val revisionColumns = listOf("Activity", "Checkin", "Start", "Dep", "Arr", "End", "Checkout", "AcType",
    "AcVersion", "DD", "Cat", "Activity Note")
private val rosterDateFormat = DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("ddMMMyy").toFormatter(Locale.US)
private val rosterDateTimeFormat = DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("ddMMMyy HH:mm").toFormatter(Locale.US)
internal fun rosterDateTime(value: String) = runCatching { java.time.LocalDateTime.parse(value, rosterDateTimeFormat) }.getOrNull()

internal fun parseRevision(html: String): CwpRevision {
    val before = mutableListOf<RosterActivitySnapshot>()
    val after = mutableListOf<RosterActivitySnapshot>()
    val sections = mutableSetOf<String>()
    var section = ""
    var headers = emptyMap<String, Int>()
    var invalid = false
    val document = Jsoup.parse(html)
    for (row in document.select("tr")) {
        if (row.selectFirst("table") != null) continue
        val cells = row.children().filter { it.normalName() == "td" || it.normalName() == "th" }.map { it.text() }
        val newSection = cells.firstOrNull { it.equals("Previous Roster", true) || it.equals("New Roster", true) }
        if (newSection != null) {
            section = newSection.lowercase(Locale.ROOT)
            headers = emptyMap()
            continue
        }
        if (section.isEmpty()) continue
        if (cells.contains("Activity") && cells.contains("Start") && cells.contains("DD")) {
            headers = revisionColumns.associateWith { cells.indexOf(it) }
            if (headers.values.any { it == -1 }) invalid = true else sections += section
            continue
        }
        if (headers.isEmpty()) continue
        val code = cells.getOrNull(headers.getValue("Activity")).orEmpty()
        if (code.isBlank() || cells.size <= 2) continue
        val activity = RosterActivitySnapshot(headers.mapValues { (key, index) ->
            val value = cells.getOrNull(index).orEmpty()
            if (key == "Activity Note") value else value.uppercase(Locale.ROOT)
        })
        if (activity.start == null || cells.size <= headers.values.max()) { invalid = true; continue }
        (if (section == "previous roster") before else after).add(activity)
    }
    val timeMode = Regex("Time mode:\\s*(?:</[^>]+>\\s*)?([^<\\r\\n]+)", RegexOption.IGNORE_CASE)
        .find(html)?.groupValues?.get(1)?.trim()?.ifBlank { null }
    if (invalid || sections.size != 2 || before.isEmpty() && after.isEmpty()) return CwpRevision(null, timeMode)
    return CwpRevision(compareRevisions(before, after), timeMode)
}

internal fun compareRevisions(before: List<RosterActivitySnapshot>, after: List<RosterActivitySnapshot>): List<RosterChange> {
    val left = before.indices.toMutableSet()
    val right = after.indices.toMutableSet()
    val changes = mutableListOf<RosterChange>()
    before.indices.forEach { i ->
        right.firstOrNull { before[i] == after[it] }?.let { j -> left.remove(i); right.remove(j) }
    }
    fun pair(i: Int, j: Int) {
        left.remove(i)
        right.remove(j)
        changes += RosterChange(before[i], after[j])
    }
    fun interval(a: RosterActivitySnapshot, b: RosterActivitySnapshot) =
        abs(java.time.Duration.between(a.start ?: java.time.LocalDateTime.MIN, b.start ?: java.time.LocalDateTime.MIN).seconds)
    left.flatMap { i ->
        right.mapNotNull { j ->
            val a = before[i]
            val b = after[j]
            if (a.code == b.code && a.day == b.day)
                Triple(i, j, interval(a, b) + if (a.route == b.route) 0 else 86400)
            else null
        }
    }.sortedBy { it.third }.forEach { (i, j) -> if (i in left && j in right) pair(i, j) }
    fun related(a: RosterActivitySnapshot, b: RosterActivitySnapshot) = a.route == b.route &&
        (a.code == b.code && interval(a, b) <= 12 * 3600 || a.code.any(Char::isDigit) && b.code.any(Char::isDigit) && a.start == b.start)
    left.toList().forEach { i ->
        val j = right.filter { related(before[i], after[it]) }.singleOrNull()
        if (j != null && left.count { related(before[it], after[j]) } == 1) pair(i, j)
    }
    changes += left.map { RosterChange(before[it], null) }
    changes += right.map { RosterChange(null, after[it]) }
    return changes.sortedWith(compareBy<RosterChange> { it.entry.start }.thenBy { it.entry.code })
}

private val htmlOptions = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
private fun plain(html: String) = Jsoup.parse(html).text()

private fun attributes(tag: String): Map<String, String> = Regex("""([\w:$-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
    .findAll(tag).associate { hit -> hit.groupValues[1].lowercase() to plain(hit.groupValues.drop(2).firstOrNull(String::isNotEmpty).orEmpty()) }

internal fun operatingRosterFlight(activity: JSONObject): Boolean =
    activity.text("code").matches(Regex("JQ[0-9]{1,4}[A-Z]?")) &&
        activity.text("designator").split(Regex("[^A-Z]+")).none { it in setOf("P", "D", "U") }

internal class CwpService(private val context: Context, private val transport: Transport = Transport()) {
    private val login = "/CWP_WA/CWPLogin.aspx"
    private val reports = "/CWP_WA/CWP_Reports.aspx"
    private val settings = "/CWP_WA/CWP_MySettings.aspx"
    private val revisionPath = "/CWP_WA/CWP_Revision.aspx"
    private val roster = "/CWP_WA/CWP_RosterTW.aspx"
    private val perma = "/CWP_WA/CWP_Perma.aspx"
    private val pdf = "/CWP_WA/CWP_WindowRosterPDF.aspx"
    private val daylight = FlightLight(context)
    private val zones by lazy { JSONObject(context.assets.open("airport-zones.json").bufferedReader().use { it.readText() }) }
    private val simCodes by lazy { JSONObject(context.assets.open("simulator-codes.json").bufferedReader().use { it.readText() }) }

    private inner class Session {
        private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)

        fun read(url: String, fields: Map<String, String>? = null, limit: Int = 2_000_000, prefix: Boolean = false,
                 timeout: Int = if (limit > 10_000_000 || prefix) 120_000 else 45_000): Pair<URI, Reply> {
            var next = URI(url)
            var post = fields
            repeat(5) {
                require(permits(next, post != null)) { "CWP tried to open an unexpected address." }
                val headers = cookies.get(next, emptyMap()).mapValues { it.value.joinToString("; ") }.toMutableMap()
                headers["User-Agent"] = "Mozilla/5.0"
                val bytes = post?.entries?.joinToString("&") { urlEncode(it.key) + "=" + urlEncode(it.value) }?.toByteArray()
                if (bytes != null) headers["Content-Type"] = "application/x-www-form-urlencoded"
                val response = transport.call(next.toString(), if (bytes == null) "GET" else "POST", headers, bytes, limit, timeout, prefix)
                if (response.cookies.isNotEmpty()) cookies.put(next, mapOf("Set-Cookie" to response.cookies))
                if (response.status in listOf(301, 302, 303) && response.location != null) {
                    next = next.resolve(response.location)
                    post = null
                } else return next to response
            }
            throw CwpError("CWP redirected repeatedly. Open the portal and try again.")
        }

        fun report(url: String, limit: Int = 2_000_000, prefix: Boolean = false, expectsPdf: Boolean = false,
                   timeout: Int = if (limit > 10_000_000 || prefix) 120_000 else 45_000, retry: Boolean = true): Reply {
            val first = checked(read(url, limit = limit, prefix = prefix, timeout = timeout))
            if (retry && (first.status == 408 || first.status >= 500 || expectsPdf && first.status == 200 && !isPdf(first.bytes))) {
                Thread.sleep(600)
                return checked(read(url, limit = limit, prefix = prefix, timeout = timeout))
            }
            return first
        }

        fun checked(pair: Pair<URI, Reply>, signingIn: Boolean = false): Reply {
            val (url, response) = pair
            if (isPdf(response.bytes)) return response
            val html = response.bytes.toString(Charsets.UTF_8)
            val path = url.path.lowercase()
            val body = plain(html).lowercase()
            if (path == revisionPath.lowercase() || listOf("revision", "previous roster", "new roster").all { it in body }) {
                val preview = parseRevision(html)
                val displayed = if (preview.changes == null && path != revisionPath.lowercase()) runCatching {
                    parseRevision(read(cwpOrigin + revisionPath).second.bytes.toString(Charsets.UTF_8))
                }.getOrDefault(preview) else preview
                throw CwpRevisionRequired(displayed)
            }
            if (response.status == 401 || (!signingIn && path == login.lowercase()) || html.contains("_login:ctrlPassword", true) ||
                "login failed" in body || "invalid credentials" in body) {
                if (signingIn) throw CwpError("CWP refused the login. Check your staff number and password.")
                throw CwpReportFailure("CWP ended the session while preparing the roster.")
            }
            if (response.status == 429) throw CwpError("CWP is limiting requests. Wait a moment and try again.")
            return response
        }
    }

    private fun permits(url: URI, posting: Boolean): Boolean {
        if (url.scheme != "https" || !url.host.equals("roc.jetstar.com", true) || url.port !in listOf(-1, 443) ||
            url.userInfo != null || url.fragment != null) return false
        val path = url.path.lowercase()
        if (posting && path != login.lowercase()) return false
        if (path == login.lowercase()) return url.query == null || url.query.equals("ReturnUrl=$reports", true)
        if (path in listOf(reports, revisionPath, roster, settings, "/CWP_WA/Default.aspx", "/CWP_WA/CWP_Default.aspx", "/CWP_WA/CWP_MyInfo.aspx",
                "/CWP_WA/CWP_LogOut.aspx").map { it.lowercase() }) return url.query == null
        if (path == perma.lowercase()) return url.query?.matches(Regex("perm=per&rosterperiod=[0-9]{8}-[0-9]{8}")) == true
        if (path != pdf.lowercase()) return false
        val values = url.query.orEmpty().split('&').map { it.split('=', limit = 2) }
        if (values.any { it.size != 2 } || values.map { it[0] }.toSet().size != values.size) return false
        val parameters = values.associate { it[0] to it[1] }
        if (parameters["rosttype"] != "detailed" || parameters["ts"]?.matches(Regex("tsRM[0-9]{17}")) != true) return false
        return when (parameters["apage"]) {
            "perma" -> parameters.size == 6 && parameters["rosterTypeMode"] == "perm" && parameters["getdate"] == "query" &&
                parameters["RosterDate"]?.matches(Regex("[0-9]{8}-[0-9]{8}")) == true
            "roster" -> parameters.size == 4 && parameters["sysemp"]?.matches(Regex("[A-Za-z0-9_-]{1,32}")) == true
            else -> false
        }
    }

    fun download(user: String, password: String, range: CwpRange, from: LocalDate?, individually: Boolean,
                 profile: JSONObject, recorded: List<Entry>, progress: (RosterSyncProgress) -> Unit = {}): ImportReview {
        var session = signIn(user, password)
        val list = session.report(cwpOrigin + reports)
        if (list.status != 200) throw CwpError("CWP couldn’t open Reports (HTTP ${list.status}).")
        val reportsHtml = list.bytes.toString(Charsets.UTF_8)
        val selectors = Regex("<select\\b([^>]*)>(.*?)</select>", htmlOptions).findAll(reportsHtml).filter {
            val attrs = attributes(it.groupValues[1])
            listOf(attrs["name"], attrs["id"]).any { name -> name?.lowercase()?.endsWith("dropperma") == true }
        }.toList()
        if (selectors.isEmpty()) throw CwpError("CWP didn’t show any roster report options.")
        val preferences = session.report(cwpOrigin + settings)
        val timeMode = cwpSettingsTimeMode(preferences.bytes.toString(Charsets.UTF_8)).takeIf { preferences.status == 200 }
            ?: throw CwpError("CWP’s roster time mode could not be read from My settings. Try Sync again, or import a roster PDF and choose Local or UTC.")
        val date = DateTimeFormatter.BASIC_ISO_DATE
        val periods = selectors.flatMap { selector ->
            Regex("<option\\b([^>]*)>(.*?)</option>", htmlOptions).findAll(selector.groupValues[2]).mapNotNull { item ->
                val value = attributes(item.groupValues[1])["value"] ?: return@mapNotNull null
                val parts = value.split('-')
                if (parts.size != 2 || !value.matches(Regex("[0-9]{8}-[0-9]{8}"))) return@mapNotNull null
                runCatching { LocalDate.parse(parts[0], date) to LocalDate.parse(parts[1], date) }.getOrNull()
                    ?.takeIf { it.first <= it.second }
            }.toList()
        }.distinct().sortedBy { it.second }
        if (periods.isEmpty()) {
            val current = session.report(cwpOrigin + roster)
            val employee = Regex("<input\\b[^>]*>", htmlOptions).findAll(current.bytes.toString(Charsets.UTF_8))
                .map { attributes(it.value) }.firstOrNull { it["name"].equals("thissysemp", true) }?.get("value")
                ?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,32}")) } ?: throw CwpError("CWP didn’t offer a current roster.")
            progress(RosterSyncProgress.downloading())
            val responsePdf = session.report(cwpOrigin + pdf + "?apage=roster&rosttype=detailed&sysemp=$employee&ts=" + stamp(),
                limit = 10_000_000, expectsPdf = true)
            progress(RosterSyncProgress.Importing)
            val review = readPdf(responsePdf.bytes, profile, recorded, timeMode)
            if (range != CwpRange.FROM || from == null) return review
            return review.copy(entries = review.entries.filter { review.reportDates[it.id]?.let { day -> day >= from } == true },
                days = review.days.filter { it.number("date")?.instant()?.day()?.let { day -> day >= from } == true },
                coveredRosterDates = review.coveredRosterDates.filterTo(mutableSetOf()) { it >= from })
        }
        val eligible = when (range) {
            CwpRange.LATEST -> periods.takeLast(1)
            CwpRange.ALL -> periods
            CwpRange.FROM -> periods.filter { from == null || it.second >= from }
        }
        if (eligible.isEmpty()) throw CwpError("There are no published roster periods from the selected month.")
        val result = mutableListOf<ImportReview>()
        fun readBatch(periods: List<Pair<LocalDate, LocalDate>>, combined: Boolean,
                      update: (RosterSyncProgress) -> Unit): ImportReview {
            val first = periods.minOf { it.first }
            val last = periods.maxOf { it.second }
            val start = if (range == CwpRange.FROM && from != null) maxOf(first, from) else first
            val period = start.format(date) + "-" + last.format(date)
            if (combined) update(RosterSyncProgress.combined(periods.size))
            val selection = try {
                session.report("$cwpOrigin$perma?perm=per&rosterperiod=$period", prefix = combined)
            } catch (error: SocketTimeoutException) {
                if (!combined) throw error
                throw CwpReportFailure("CWP timed out while selecting the combined roster.")
            }
            if (selection.status !in 200..299) {
                val message = "CWP couldn’t select roster period $period (HTTP ${selection.status})."
                if (combined) throw CwpReportFailure(message) else throw CwpError(message)
            }
            val url = "$cwpOrigin$pdf?apage=perma&rosterTypeMode=perm&RosterDate=$period&getdate=query&rosttype=detailed&ts=" + stamp()
            val activeSession = session
            val report = if (combined) awaitCombinedRosterPdf(waiting = { minutes ->
                update(RosterSyncProgress.waiting(periods.size, minutes))
            }) {
                activeSession.report(url, limit = 64_000_000, expectsPdf = true, timeout = 300_000, retry = false)
            } else session.report(url, limit = 10_000_000, expectsPdf = true)
            if (report.status !in 200..299 || !isPdf(report.bytes)) {
                if (combined) throw CwpReportFailure("CWP did not supply the combined roster PDF.")
                throw CwpError("CWP couldn’t supply the roster PDF.")
            }
            update(RosterSyncProgress.Importing)
            val review = try {
                readPdf(report.bytes, profile, recorded, timeMode)
            } catch (error: Exception) {
                if (!combined || error !is CwpError && error !is java.io.IOException && error !is IllegalArgumentException) throw error
                throw CwpReportFailure("CWP returned an unreadable combined roster PDF.")
            }
            return review.copy(
                entries = review.entries.filter { review.reportDates[it.id]?.let { day -> day in start..last } == true },
                days = review.days.filter { it.number("date")?.instant()?.day()?.let { day -> day in start..last } == true },
                coveredRosterDates = review.coveredRosterDates.filterTo(mutableSetOf()) { it in start..last }
            )
        }

        val missing = mutableListOf<Pair<LocalDate, LocalDate>>()
        var recovered = 0
        var attempted = 0
        var reason = "Downloading the missing roster periods."
        var reconnect = false

        fun fetch(batch: List<Pair<LocalDate, LocalDate>>, overall: Boolean, combined: Boolean) {
            val section = RosterSection(attempted + 1, attempted + (eligible.size - recovered - missing.size +
                batch.size - 1) / batch.size, recovered, eligible.size, batch.size, reason)
            val update: (RosterSyncProgress) -> Unit = { value ->
                progress(if (overall) value.copy(section = section) else value)
            }
            val unresolved = try {
                if (reconnect) {
                    update(RosterSyncProgress.Connecting.copy(title = "Reconnecting to CWP"))
                    session = signIn(user, password)
                    reconnect = false
                }
                if (!combined) update(RosterSyncProgress.downloading(attempted + 1, eligible.size))
                attempted++
                val review = readBatch(batch, combined, update)
                val absent = batch.filter { (first, last) ->
                    val start = if (range == CwpRange.FROM && from != null) maxOf(first, from) else first
                    review.coveredRosterDates.none { it in start..last }
                }
                recovered += batch.size - absent.size
                if (absent.size < batch.size) result += review
                if (absent.isNotEmpty()) reason = "CWP supplied ${batch.size - absent.size} of ${batch.size} roster periods."
                if (overall) progress(RosterSyncProgress.Importing.copy(section = section.copy(verified = recovered),
                    title = "Verifying roster coverage", detail = "$recovered of ${eligible.size} periods downloaded."))
                absent
            } catch (error: Exception) {
                if (error !is CwpReportFailure && error !is CwpError && error !is java.io.IOException &&
                    error !is IllegalArgumentException) throw error
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                reason = error.message ?: "CWP couldn’t provide the roster."
                reconnect = true
                batch
            }
            if (unresolved.isEmpty()) return
            if (batch.size == 1 && !combined) {
                missing += unresolved
            } else {
                val limit = when {
                    unresolved.size < batch.size -> 1
                    !overall && batch.size > 72 -> 72
                    batch.size > 24 -> 24
                    else -> 1
                }
                unresolved.chunked(limit).forEach { fetch(it, overall = true, combined = it.size > 1) }
            }
        }

        if (individually) eligible.forEach { fetch(listOf(it), overall = true, combined = false) }
        else fetch(eligible, overall = false, combined = eligible.size > 1)
        if (result.isEmpty()) throw CwpError(reason)
        return ImportReview(result.flatMap { it.entries }.distinctBy { it.key }, result.flatMap { it.warnings },
            result.sumOf { it.duplicates }, result.flatMap { it.days }.distinctBy { it.number("date") }, roster = true,
            coveredRosterDates = result.flatMap { it.coveredRosterDates }.toSet(),
            reportDates = result.flatMap { it.reportDates.entries }.associate { it.key to it.value },
            missingRosterPeriods = missing)
    }

    private fun signIn(user: String, password: String): Session {
        val session = Session()
        val loginURL = cwpOrigin + login + "?ReturnUrl=" + urlEncode(reports)
        val response = session.read(loginURL).second
        if (response.status != 200) throw CwpError("CWP couldn’t load its sign-in page (HTTP ${response.status}).")
        val html = response.bytes.toString(Charsets.UTF_8)
        val form = Regex("<form\\b[^>]*>(.*?)</form>", htmlOptions).findAll(html).map { it.groupValues[1] }
            .firstOrNull { it.contains("_login:ctrlPassword") } ?: throw CwpError("CWP’s sign-in form is unavailable.")
        val formFields = Regex("<input\\b[^>]*>", htmlOptions).findAll(form).map { attributes(it.value) }.toList()
        val required = setOf("__VIEWSTATE", "_login:ctrlUserName", "_login:ctrlPassword", "_login:btnLogin")
        require(required.all { key -> formFields.any { it["name"] == key } }) { "CWP’s sign-in form has changed." }
        val fields = formFields.filter { it["type"].equals("hidden", true) || it["name"] == "_login:btnLogin" }
            .mapNotNull { input -> input["name"]?.let { it to input["value"].orEmpty() } }.toMap() +
            mapOf("_login:ctrlUserName" to user, "_login:ctrlPassword" to password)
        session.checked(session.read(loginURL, fields), signingIn = true)
        return session
    }

    private fun stamp() = "tsRM" + java.time.ZonedDateTime.now(ZoneId.of("Australia/Melbourne"))
        .format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + (100..999).random()
    private fun isPdf(bytes: ByteArray) = bytes.size > 4 && bytes[0] == 37.toByte() && bytes[1] == 80.toByte() &&
        bytes[2] == 68.toByte() && bytes[3] == 70.toByte()

    fun readPdf(bytes: ByteArray, profile: JSONObject, recorded: List<Entry>, timeMode: CwpTimeMode? = null): ImportReview {
        require(isPdf(bytes)) { "Choose a detailed CWP roster PDF." }
        val pages = extractPages(bytes)
        val printedMode = pages.firstOrNull()?.lines?.joinToString("\n", transform = PrintedLine::text)
            ?.let { rosterTimeLabel.find(it)?.groupValues?.get(1) }?.let(CwpTimeMode::parse)
        val mode = printedMode ?: timeMode ?: throw CwpPdfTimeModeRequired()
        val rowsByDay = linkedMapOf<LocalDate, MutableList<PrintedActivity>>()
        val bases = linkedMapOf<LocalDate, String>()
        val documentLines = pages.flatMap { it.lines.map(PrintedLine::text) }
        val crew = parseCrew(documentLines)
        val now = Instant.now()
        val coveredRosterDates = mutableSetOf<LocalDate>()
        var periodStart: LocalDate? = null
        var printedDay: LocalDate? = null
        var inAppendix = false
        var base = ""
        for (page in pages) {
            // The left header date is when the PDF was printed. The central date is the roster period start.
            val header = page.lines.filter { it.y < 115f }
            val pageStart = header.firstNotNullOfOrNull { parseRosterPeriodStart(it.cell(260, 306)) }
            if (pageStart != null && pageStart != periodStart) {
                periodStart = pageStart
                printedDay = null
                inAppendix = false
            }
            val anchor = periodStart ?: continue
            val grid = page.lines.filter { it.y in 120f..768f }
            if (grid.any { it.dayMarker != null }) inAppendix = false
            if (inAppendix) continue
            val baseCode = header.asSequence().flatMap { it.spans.asSequence() }
                .firstOrNull { it.x in 38f..58f && (zone(it.text.trim()) != null || it.text.trim() in rosterBaseAliases) }
                ?.text?.trim()
            if (baseCode != null) base = if (baseCode in rosterBaseAliases) "BNE" else baseCode
            for (line in grid) {
                if (line.isRosterAppendix) {
                    inAppendix = true
                    break
                }
                line.dayMarker?.let { marker ->
                    printedDay = resolveRosterDay(marker, printedDay ?: anchor, allowCarryIn = printedDay == null)
                        ?: throw CwpError("CWP printed a roster date that doesn’t match its period. No roster data was imported.")
                    coveredRosterDates.add(requireNotNull(printedDay))
                }
                val day = printedDay ?: continue
                val activity = parseLine(line, day, base) ?: continue
                rowsByDay.getOrPut(day) { mutableListOf() }.add(activity)
                if (base.isNotBlank()) bases[day] = base
            }
        }
        if (rowsByDay.isEmpty()) throw CwpError("The PDF doesn’t contain a readable detailed CWP roster grid.")
        val hotels = parseHotels(documentLines, rowsByDay.keys.min(), rowsByDay.keys.max())
        val known = recorded.associateBy { it.id }
        val imported = mutableListOf<Entry>()
        val days = mutableListOf<JSONObject>()
        val reportDates = mutableMapOf<String, LocalDate>()
        val flightOccurrences = mutableMapOf<String, Int>()
        val simulatorOccurrences = mutableMapOf<String, Int>()
        val activitiesByDay = combineRows(rowsByDay.values.flatten()).groupBy(PrintedActivity::day)
        var duplicates = 0
        var omitted = 0
        for (day in rowsByDay.keys) {
            val allActivities = JSONArray()
            for (row in activitiesByDay[day].orEmpty()) {
                val start = wall(row.day, row.origin, row.departure, row.base, mode)
                val end = arrival(row.day, row.destination, row.arrival, row.base, mode, start)
                val checkIn = wall(row.day, row.origin, row.checkIn, row.base, mode)?.let {
                    if (start != null && it > start) wall(row.day.minusDays(1), row.origin, row.checkIn, row.base, mode) else it
                }
                val checkOut = arrival(row.day, row.destination, row.checkOut, row.base, mode, end ?: start ?: checkIn, allowEqual = true)
                val archive = json("code" to row.code, "designator" to row.designator, "origin" to row.origin,
                    "destination" to row.destination, "printedCheckIn" to row.checkIn, "printedCheckOut" to row.checkOut,
                    "printedDeparture" to row.departure, "printedArrival" to row.arrival)
                if (mode == CwpTimeMode.UTC) archive.put("cwpTimeMode", "utc")
                listOf("departure" to start, "arrival" to end, "checkIn" to checkIn, "checkOut" to checkOut).forEach { (key, value) ->
                    value?.let { archive.put(key, it.apple()) }
                }
                if (row.aircraft.isNotBlank()) archive.put("aircraftType", aircraftName(row.aircraft))
                val flags = row.designator.split(Regex("[^A-Z]+")).toSet()
                val completed = (checkOut ?: end)?.let { it <= now } ?: (day < now.atZone(zone(row.base) ?: ZoneId.of("Australia/Melbourne")).toLocalDate())
                if (simCodes.has(row.code) && completed) {
                    val localZone = zone(row.origin) ?: zone(row.destination) ?: zone(row.base)
                    val localDay = if (mode == CwpTimeMode.UTC && localZone != null)
                        (checkIn ?: start)?.atZone(localZone)?.toLocalDate() ?: day else day
                    val key = localDay.toEpochDay().toString() + "/" + row.code
                    val index = simulatorOccurrences.merge(key, 1, Int::plus)!! - 1
                    val id = "roster-simulator/$key/$index"
                    if (id in known) duplicates++ else {
                        reportDates[id] = day
                        val type = row.aircraft.takeIf(String::isNotBlank)?.let(::aircraftName)
                            ?: if (row.code == "ETS") "" else fleetType(profile, localDay)
                        val title = simCodes.text(row.code)
                        val location = listOf(row.origin, row.destination).filter { zone(it) != null }.distinct().singleOrNull()
                        val credits = JSONArray()
                        val trainee = flags.any { it in listOf("T", "TR", "TRN", "TRAINEE") }
                        if (trainee) credits.put("dual").put(json("minutes" to 240))
                        val time = json("capacities" to credits)
                        if (!trainee && flags.any { it in listOf("I", "SI", "AI") }) time.put("instructorMinutes", 240)
                        imported += Entry(true, json("id" to id, "start" to localDay.apple(), "dateOnly" to true, "loggedMinutes" to 240,
                            "aircraftType" to type, "activity" to title, "location" to location, "pilotTimes" to time, "rosterDutyCode" to row.code))
                    }
                } else if (operatingRosterFlight(archive)) {
                    val localZone = zone(row.origin)
                    val localDay = if (mode == CwpTimeMode.UTC && localZone != null)
                        start?.atZone(localZone)?.toLocalDate() ?: day else day
                    val key = listOf(localDay.toEpochDay(), row.code, row.origin, row.destination).joinToString("|")
                    val id = "$key|${flightOccurrences.merge(key, 1, Int::plus)!! - 1}"
                    reportDates[id] = day
                    val listing = crew[day.format(rosterDateFormat).uppercase(Locale.ROOT) + "/" + row.code]?.distinct()?.singleOrNull()
                    val other = otherPilot(profile.text("fullName"), listing?.first.orEmpty())
                    val instructor = listing?.second?.any { crewKey(it) == crewKey(other.orEmpty()) } == true
                    val type = aircraftName(row.aircraft)
                    val air = json("id" to id, "date" to localDay.apple(), "aircraftType" to type, "rosterPilotIsInstructor" to ("I" in flags))
                    listing?.let { air.put("operatingCrew", JSONArray(it.first)).put("rosterInstructors", JSONArray(it.second)).put("crewInPrintedOrder", true) }
                    archive.put("flight", air)
                    if (completed && start != null && end != null) {
                        val block = durationMinutes(start, end)
                        val capacity = companyCapacity(profile, type, localDay, instructor)
                        val night = daylight.nightMinutes(listOf(row.origin to row.destination), start, end)
                        val times = JSONArray()
                        if (capacity != null) times.put(capacity).put(json("minutes" to block, "nightMinutes" to night,
                            "crossCountryMinutes" to block.takeIf { row.origin != row.destination }))
                        val detail = json("segments" to JSONArray(listOf(json("id" to uuid(), "origin" to row.origin, "destination" to row.destination))),
                            "engineClass" to "multi", "approachProcedures" to JSONArray(),
                            "blockLight" to night?.let { json("nightMinutes" to it, "isEstimated" to true) },
                            "conditions" to night?.let { FlightLight.condition(it, block) },
                            "pilotTimes" to json("capacities" to times).apply { if ("I" in flags) put("instructorMinutes", block) },
                            "picName" to if (capacity == "pic") profile.text("fullName") else other,
                            "copilotName" to other, "rosterPilotIsInstructor" to ("I" in flags),
                            "automaticCWPCapacity" to capacity, "instrumentMinutes" to minOf(30, block).takeIf { capacity != null })
                        listing?.let { detail.put("operatingCrew", JSONArray(it.first)).put("rosterInstructors", JSONArray(it.second)) }
                        imported += Entry(false, json("id" to id, "number" to row.code, "origin" to row.origin, "destination" to row.destination,
                            "offBlock" to start.apple(), "onBlock" to end.apple(), "registration" to "", "aircraftType" to type,
                            "recordedAt" to now.apple(), "reviewPending" to true, "details" to detail))
                    } else if (completed) omitted++
                }
                allActivities.put(archive)
            }
            days += json("date" to day.apple(), "base" to (bases[day] ?: ""), "activities" to allActivities,
                "hotels" to JSONArray(hotels[day].orEmpty()), "importedAt" to now.apple())
        }
        val warnings = if (omitted > 0) listOf("$omitted completed sectors couldn’t be read from the PDF.") else emptyList()
        return ImportReview(imported, warnings, duplicates, days, roster = true, coveredRosterDates = coveredRosterDates, reportDates = reportDates)
    }

    fun isSimulatorDuty(code: String) = simCodes.has(code)

    internal fun rosterAirportZone(airport: String) = zone(airport)

    private fun zone(airport: String) = zones.text(airport).takeIf(String::isNotBlank)?.let { runCatching { ZoneId.of(it) }.getOrNull() }

    private fun wall(day: LocalDate, port: String, printed: String, base: String, mode: CwpTimeMode): Instant? {
        val value = printed.trim().uppercase(Locale.ROOT)
        val match = Regex("^([0-2][0-9]):?([0-5][0-9])(?:\\s*([+-][0-9]))?[A-Z]?$").matchEntire(value) ?: return null
        val (hour, minute, offset) = match.destructured
        val parsed = runCatching {
            if (hour == "24" && minute == "00") day.plusDays(1).atStartOfDay()
            else day.atTime(LocalTime.of(hour.toInt(), minute.toInt()))
        }.getOrNull() ?: return null
        val clockZone = if (mode == CwpTimeMode.UTC) UTC else zone(port) ?: zone(base) ?: return null
        return parsed.plusDays(offset.toLongOrNull() ?: 0).atZone(clockZone).toInstant()
    }

    // Resolves the reported clock across midnight and allows checkout at the activity's exact end.
    private fun arrival(day: LocalDate, port: String, printed: String, base: String, mode: CwpTimeMode, after: Instant?,
                        allowEqual: Boolean = false): Instant? {
        if (after == null) return wall(day, port, printed, base, mode)
        return (-1L..2L).asSequence().mapNotNull { wall(day.plusDays(it), port, printed, base, mode) }
            .firstOrNull { it.epochSecond - after.epochSecond in (if (allowEqual) 0L else 60L) until 86_400L }
    }

    private fun extractPages(data: ByteArray): List<PrintedPage> {
        PDFBoxResourceLoader.init(context)
        val pages = mutableListOf<PrintedPage>()
        val scratch = File.createTempFile("cwp-", ".pdf", context.cacheDir)
        try {
            scratch.writeBytes(data)
            PDDocument.load(scratch, com.tom_roush.pdfbox.io.MemoryUsageSetting.setupMixed(8_000_000)).use { document ->
                require(document.numberOfPages <= 1500) { "The roster PDF has too many pages." }
                val reader = object : PDFTextStripper() {
                    private val glyphs = mutableListOf<PrintedSpan>()

                    override fun startPage(page: PDPage) { glyphs.clear() }

                    override fun writeString(text: String, positions: MutableList<TextPosition>) {
                        positions.forEach { position ->
                            val value = position.unicode.orEmpty()
                            if (value.isNotBlank()) glyphs += PrintedSpan(position.xDirAdj, position.yDirAdj, value, position.widthDirAdj)
                        }
                    }

                    override fun endPage(page: PDPage) {
                        val lines = mutableListOf<MutableList<PrintedSpan>>()
                        glyphs.sortedBy { it.y }.forEach { span ->
                            if (lines.lastOrNull()?.firstOrNull()?.let { abs(it.y - span.y) <= 3.25 } == true) lines.last().add(span)
                            else lines += mutableListOf(span)
                        }
                        val words = lines.map { line ->
                            val merged = mutableListOf<PrintedSpan>()
                            line.sortedBy(PrintedSpan::x).forEach { glyph ->
                                val word = merged.lastOrNull()
                                val gap = word?.let { glyph.x - it.x - it.width } ?: Float.MAX_VALUE
                                if (word != null && gap in -0.7f..1.7f) {
                                    merged[merged.lastIndex] = word.copy(text = word.text + glyph.text, width = glyph.x + glyph.width - word.x)
                                } else merged += glyph
                            }
                            PrintedLine(merged)
                        }
                        pages += PrintedPage(words)
                    }
                }
                reader.sortByPosition = true
                reader.writeText(document, object : java.io.Writer() {
                    override fun write(buffer: CharArray, offset: Int, length: Int) {}
                    override fun flush() {}
                    override fun close() {}
                })
            }
        } finally { scratch.delete() }
        return pages
    }
}

private val rosterBaseAliases = setOf("SQ1", "SQ2", "SEQ")
private val rosterDayPattern = Regex("[0-3][0-9](MON|TUE|WED|THU|FRI|SAT|SUN)")
private val rosterPeriodPattern = Regex("[0-3][0-9][A-Z]{3}[0-9]{2}")
private val rosterDayFormat = DateTimeFormatter.ofPattern("ddEEE", Locale.UK)
private val rosterAppendixHeadings = listOf("CREWONBOARD", "HOTELS", "PICKUP", "DAYNOTES")

// Accepts only a complete period date from the roster's central header column.
private fun parseRosterPeriodStart(value: String): LocalDate? {
    val date = value.substringBefore('-').replace(" ", "")
    if (!rosterPeriodPattern.matches(date)) return null
    return runCatching { LocalDate.parse(date, rosterDateFormat) }.getOrNull()
        ?.takeIf { it.format(rosterDateFormat).equals(date, ignoreCase = true) }
}

// Moves through the printed civil dates while permitting carry-in rows at the start of a period.
private fun resolveRosterDay(marker: String, anchor: LocalDate, allowCarryIn: Boolean): LocalDate? {
    for (offset in 0L..45L) {
        val next = anchor.plusDays(offset)
        if (next.format(rosterDayFormat).equals(marker, ignoreCase = true)) return next
        if (allowCarryIn && offset in 1L..31L) {
            val previous = anchor.minusDays(offset)
            if (previous.format(rosterDayFormat).equals(marker, ignoreCase = true)) return previous
        }
    }
    return null
}

private data class PrintedPage(val lines: List<PrintedLine>)
private data class PrintedSpan(val x: Float, val y: Float, val text: String, val width: Float)
private data class PrintedLine(val spans: List<PrintedSpan>) {
    val text get() = spans.joinToString(" ") { it.text }
    val y get() = spans.first().y
    val dayMarker get() = cell(30, 67).replace(" ", "").takeIf(rosterDayPattern::matches)
    val isRosterAppendix get() = cell(30, 120).replace(" ", "").let { title -> rosterAppendixHeadings.any(title::startsWith) }

    fun cell(from: Int, to: Int) = spans.filter { it.x >= from && it.x < to }.joinToString(" ") { it.text }.uppercase(Locale.ROOT)
}
private data class PrintedActivity(val day: LocalDate, val base: String, val code: String, val designator: String,
    val checkIn: String, val origin: String, val departure: String, val destination: String, val arrival: String,
    val checkOut: String, val aircraft: String)

private fun parseLine(line: PrintedLine, day: LocalDate, base: String): PrintedActivity? {
    val token = line.cell(101, 150).replace(" ", "")
    val code = token.takeIf { it.matches(Regex("(?:[A-Z]{2}[0-9]{1,4}[A-Z]?|[A-Z][A-Z0-9/-]{1,11}|-{2,})")) &&
        it !in listOf("ACTIVITY", "CREW", "ROSTER", "CHECK", "FLIGHT", "ARRIVAL") } ?: return null
    val origin = line.cell(176, 208).takeIf { it.matches(Regex("[A-Z]{3}")) }.orEmpty()
    val destination = line.cell(244, 278).takeIf { it.matches(Regex("[A-Z]{3}")) }.orEmpty()
    return PrintedActivity(day, base, code, line.cell(70, 99), line.cell(151, 175), origin, line.cell(208, 243),
        destination, line.cell(278, 307), line.cell(307, 335), line.cell(335, 372))
}

private fun combineRows(rows: List<PrintedActivity>): List<PrintedActivity> {
    val result = mutableListOf<PrintedActivity>()
    for (row in rows.distinct()) {
        val previous = result.lastOrNull()
        if (previous != null && row.day <= previous.day.plusDays(1) &&
            previous.code.startsWith("JQ") && previous.code == row.code &&
            previous.origin.isNotBlank() && previous.destination.isBlank() && row.destination.isNotBlank() &&
            (row.origin.isBlank() || row.origin == previous.origin)) {
            result[result.lastIndex] = previous.copy(destination = row.destination, arrival = row.arrival,
                checkOut = row.checkOut.ifBlank { previous.checkOut }, aircraft = previous.aircraft.ifBlank { row.aircraft })
        } else result += row
    }
    return result
}

private fun parseCrew(lines: List<String>): Map<String, List<Pair<List<String>, List<String>>>> {
    val rows = mutableMapOf<String, MutableList<Pair<List<String>, List<String>>>>()
    val start = Regex("^([0-9]{2}[A-Z]{3}[0-9]{2})\\s+(JQ\\s*[0-9]{1,4}[A-Z]?)\\s+(.+)$", RegexOption.IGNORE_CASE)
    val initials = Regex("\\b\\p{L}\\.\\s*")
    var active = false
    var key: String? = null
    var content = ""
    fun finish() {
        val id = key ?: return
        val matches = initials.findAll(content).toList()
        val members = matches.mapIndexedNotNull { index, initial ->
            val member = content.substring(initial.range.first, matches.getOrNull(index + 1)?.range?.first ?: content.length)
            val codes = Regex("\\(([^)]*)\\)").findAll(member).flatMap { it.groupValues[1].split(',').map { flag -> flag.trim().uppercase() } }.toSet()
            if ("MF" !in codes && ("P" in codes || "U" in codes)) return@mapIndexedNotNull null
            val surname = member.substringAfter('.').substringBefore('(').trim(' ', ',', ';', '/')
            if (surname.none(Char::isLetter)) return@mapIndexedNotNull null
            initial.value.trim() + " " + surname to ("I" in codes)
        }
        if (members.isNotEmpty()) rows.getOrPut(id) { mutableListOf() }.add(members.map { it.first } to members.filter { it.second }.map { it.first })
        key = null
    }
    for (raw in lines) {
        val line = raw.trim()
        if (line.startsWith("crew onboard", true)) { active = true; continue }
        if (line.startsWith("hotels", true)) { finish(); active = false }
        if (!active) continue
        val match = start.matchEntire(line)
        if (match != null) {
            finish()
            key = match.groupValues[1].uppercase() + "/" + match.groupValues[2].replace(" ", "").uppercase()
            content = match.groupValues[3]
        } else if (initials.find(line)?.range?.first == 0 && key != null) content += " " + line
    }
    finish()
    return rows
}

private fun parseHotels(lines: List<String>, start: LocalDate, end: LocalDate): Map<LocalDate, List<JSONObject>> {
    val bookings = Regex("""^([0-9]{2}[A-Z]{3}[0-9]{2})\s*[-–]\s*([0-9]{2}[A-Z]{3}[0-9]{2})\s+([A-Z0-9]{3})\s*[-–]\s*(.+?)\s+\3(?:\s|$)""", RegexOption.IGNORE_CASE)
    val nights = mutableMapOf<LocalDate, MutableList<JSONObject>>()
    var reading = false
    lines.forEach { raw ->
        val line = raw.trim()
        if (line.startsWith("Hotels", true)) { reading = true; return@forEach }
        if (line.startsWith("Crew onboard", true) || line.startsWith("Pickup", true)) reading = false
        if (!reading) return@forEach
        val match = bookings.find(line) ?: return@forEach
        val (inDate, outDate, port, name) = match.destructured
        val checkIn = runCatching { LocalDate.parse(inDate, rosterDateFormat) }.getOrNull() ?: return@forEach
        val checkOut = runCatching { LocalDate.parse(outDate, rosterDateFormat) }.getOrNull() ?: return@forEach
        if (checkOut <= checkIn || checkOut > checkIn.plusDays(366)) return@forEach
        val hotel = json("port" to port.uppercase(), "hotel" to name.trim(), "checkOutDay" to checkOut.apple())
        var day = maxOf(start, checkIn)
        while (day < checkOut && day <= end) {
            val list = nights.getOrPut(day) { mutableListOf() }
            if (list.none { it.same(hotel) }) list.add(hotel)
            day = day.plusDays(1)
        }
    }
    return nights
}

internal fun otherPilot(self: String, crew: List<String>): String? {
    val words = self.trim().split(Regex("\\s+"))
    val keys = setOf(crewIdentity(self), crewIdentity((words.firstOrNull()?.take(1) ?: "") + (words.lastOrNull() ?: "")))
    val flightDeck = crew.filter(String::isNotBlank).take(2)
    return if (flightDeck.any { crewIdentity(it) in keys }) flightDeck.firstOrNull { crewIdentity(it) !in keys } else flightDeck.firstOrNull()
}

internal fun companyCapacity(profile: JSONObject, type: String, date: LocalDate, otherInstructor: Boolean): String? {
    val history = profile.objectValue("companyHistory")
    if (!history.optBoolean("confirmedComplete") || history.number("joinedOn")?.instant()?.day()?.let { it > date } != false) return null
    val fleet = when {
        type.startsWith("A320") || type.startsWith("A321") -> "Airbus"
        type.contains("330") -> "Airbus A330"
        type.contains("717") -> "Boeing 717"
        type.contains("787") -> "Boeing"
        type.contains("1900") -> "Beechcraft 1900"
        else -> return null
    }
    val training = history.list("training").filter { it.text("fleet") == fleet }
    val event = training.filter { it.number("startedOn")?.instant()?.day()?.let { stamp -> stamp <= date } == true }
        .maxByOrNull { it.number("startedOn") ?: 0.0 }
    if (event == null) return if (history.text("joinedFleet") == fleet && training.isNotEmpty()) "copilot" else null
    return if (event.text("role") == "Captain" && !otherInstructor) "pic" else "copilot"
}

internal fun fleetType(profile: JSONObject, day: LocalDate): String {
    val history = profile.objectValue("companyHistory")
    if (!history.optBoolean("confirmedComplete") || history.number("joinedOn")?.instant()?.day()?.let { day >= it } != true) return ""
    val training = history.list("training").filter { it.number("startedOn")?.instant()?.day()?.let { date -> date <= day } == true }
    val latest = training.mapNotNull { it.number("startedOn") }.maxOrNull()
    val fleet = if (latest == null) history.text("joinedFleet") else training.filter { it.number("startedOn") == latest }
        .map { it.text("fleet") }.distinct().singleOrNull().orEmpty()
    return when (fleet) {
        "Airbus" -> "A320"
        "Airbus A330" -> "A330"
        "Boeing" -> "B787"
        "Boeing 717" -> "B717"
        "Beechcraft 1900" -> "B1900"
        else -> ""
    }
}

internal fun inferRegistrations(incoming: List<Entry>, saved: List<Entry>): List<Entry> {
    val hubs = setOf("CNS", "BNE", "OOL", "SYD", "MEL", "PER", "ADL", "YBCS", "YBBN", "YBCG", "YSSY", "YMML", "YPPH", "YPAD")
    val rows = (saved + incoming).filter { !it.simulator && !isReturnToGate(it.number) && it.off != null && it.on != null }
        .distinctBy { it.id }.groupBy { it.id.substringBefore('|').toLongOrNull() ?: it.date?.toEpochDay() }
    val inferred = mutableMapOf<String, String>()
    for (group in rows.values) {
        val ordered = group.sortedBy { it.off }
        val neighbors = ordered.zipWithNext().filter { (left, right) ->
            val layover = requireNotNull(right.off).epochSecond - requireNotNull(left.on).epochSecond
            layover in 0..6 * 3600 && left.destination == right.origin && left.destination.isNotBlank() &&
                (left.destination !in hubs || left.origin == right.destination && left.type.isNotBlank() && left.type == right.type)
        }
        val components = mutableListOf<MutableList<Entry>>()
        neighbors.forEach { (left, right) ->
            if (components.lastOrNull()?.lastOrNull()?.id == left.id) components.last().add(right)
            else components += mutableListOf(left, right)
        }
        for (component in components) {
            val reg = component.map(Entry::registration).filter(String::isNotBlank).distinct().singleOrNull() ?: continue
            component.filter { it.registration.isBlank() }.forEach { inferred[it.id] = reg }
        }
    }
    return incoming.map { item ->
        inferred[item.id]?.let { item.copy(raw = item.raw.copy().put("registration", it)) } ?: item
    }
}

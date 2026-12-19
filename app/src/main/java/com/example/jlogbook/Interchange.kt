package com.example.jlogbook

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.coroutines.resume

internal data class ImportReview(
    val entries: List<Entry>, val warnings: List<String> = emptyList(), val duplicates: Int = 0,
    val days: List<JSONObject> = emptyList(), val opening: JSONObject? = null, val roster: Boolean = false,
    val links: List<RosterLink> = emptyList(),
    val rosterReplacements: List<RosterReplacement> = emptyList(),
    val registrationMatches: List<Entry> = emptyList(),
    val coveredRosterDates: Set<LocalDate> = emptySet(),
    val rosterFlightCount: Int = 0,
    val rosterRegistrationsMatched: Int = 0,
    val reportDates: Map<String, LocalDate> = emptyMap(),
    val fromRosterSync: Boolean = false,
    val missingRosterPeriods: List<Pair<LocalDate, LocalDate>> = emptyList(),
    val sourceFormat: String = "Logbook file",
    val externalLinks: List<RosterLink> = emptyList()
)

internal class LocalInterchange(private val context: Context) {
    private val origin = "https://jlogbook.local"
    private var view: WebView? = null
    private var loaded = false

    @SuppressLint("SetJavaScriptEnabled")
    private fun browser(): WebView = view ?: WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val resource = request.url.lastPathSegment
                if (request.url.scheme == "https" && request.url.host == "jlogbook.local" &&
                    resource in listOf("engine.html", "flight-data.js", "logbook-export.js", "report-data.js")) {
                    return WebResourceResponse(if (resource == "engine.html") "text/html" else "application/javascript",
                        "UTF-8", context.assets.open(requireNotNull(resource)))
                }
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url == "$origin/engine.html") loaded = true
            }
        }
        loadUrl("$origin/engine.html")
        view = this
    }

    private suspend fun WebView.evaluate(script: String): String = suspendCancellableCoroutine { pending ->
        evaluateJavascript(script) { result -> if (pending.isActive) pending.resume(result ?: "null") }
    }

    private suspend fun execute(expression: String): Any? = withTimeout(90_000L) {
        val webView = browser()
        while (!loaded) delay(50)
        val name = "task_" + uuid().replace("-", "")
        webView.evaluate("""
            (() => { window.$name = null;
                Promise.resolve().then(() => ($expression)).then(
                    value => { window.$name = JSON.stringify({value}); },
                    error => { window.$name = JSON.stringify({error: String(error.message || error)}); }
                ); })()
        """.trimIndent())
        try {
            while (true) {
                val value = JSONTokener(webView.evaluate("window.$name")).nextValue() as? String
                if (value != null) {
                    val result = JSONObject(value)
                    require(result.isNull("error")) { result.text("error") }
                    return@withTimeout result.opt("value")
                }
                delay(45)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } finally {
            webView.evaluateJavascript("delete window.$name", null)
        }
    }

    suspend fun import(bytes: ByteArray, existing: List<Entry>, dateOrder: String = "Automatic", clockZone: String = "Automatic"): ImportReview {
        val sheet = if (bytes.take(2) == listOf(0x50.toByte(), 0x4b.toByte())) readSpreadsheet(bytes) else null
        val utf16 = bytes.size >= 2 && (bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() ||
            bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte())
        val text = sheet?.csv ?: bytes.toString(if (utf16) Charsets.UTF_16 else Charsets.UTF_8).trimStart('\uFEFF')
        require(!text.trimStart().startsWith("BEGIN:VCALENDAR", true)) {
            "Choose LogTen Export Flights (Tab). Calendar files don’t include complete logbook details."
        }
        val options = json("dateOrder" to dateOrder, "clockZone" to clockZone)
        val parsed = try {
            execute("FlightData.importRows(${JSONObject.quote(text)}, ${JSONArray(existing.map(Entry::web))}, $options)") as JSONArray
        } catch (error: IllegalArgumentException) {
            if (sheet?.opening != null) return ImportReview(emptyList(), listOf(error.message.orEmpty()), opening = sheet.opening)
            throw error
        }
        val accepted = mutableListOf<Entry>()
        val warnings = mutableListOf<String>()
        var duplicates = 0
        val existingFlightIDs = existing.filterNot(Entry::simulator).map(Entry::id).toSet()
        for (row in parsed.objects()) {
            when {
                row.optBoolean("duplicate") && row.optJSONObject("entry")?.text("id") !in existingFlightIDs -> duplicates++
                !row.isNull("error") -> warnings += "Row ${row.whole("line")} · ${row.text("error")}"
                else -> runCatching { row.getJSONObject("entry").apply { if (text("source").isBlank()) put("source", "spreadsheet") }.asNative() }
                    .onSuccess(accepted::add)
                    .onFailure { warnings += "Row ${row.whole("line")} · ${it.localizedMessage ?: "Invalid entry"}" }
            }
        }
        if (accepted.isEmpty() && sheet?.opening == null && duplicates == 0) {
            throw IllegalArgumentException(warnings.firstOrNull() ?: "No logbook entries were found.")
        }
        return ImportReview(accepted, warnings, duplicates, opening = sheet?.opening,
            sourceFormat = parsed.objects().firstNotNullOfOrNull { it.optJSONObject("entry")?.text("sourceFormat")?.takeIf(String::isNotBlank) }
                ?: "Logbook file")
    }

    suspend fun export(entries: List<Entry>, logTen: Boolean): ByteArray {
        val values = JSONArray(entries.map(Entry::web)).toString()
        val command = if (logTen) "LogbookExport.logTen($values)" else
            "FlightData.csvLines(FlightData.exportRows($values))"
        return (execute(command) as String).toByteArray()
    }

    fun close() {
        view?.destroy()
        view = null
        loaded = false
    }
}

internal fun Entry.web(): JSONObject {
    val allocations = JSONObject()
    val credits = JSONObject()
    this.allocations.forEach { (key, value) ->
        allocations.put(key, value)
        credits.put(key, value.whole("minutes"))
    }
    val resolvedDate = off?.takeUnless { simulator && raw.optBoolean("dateOnly") }?.toString()
        ?: date?.toString()?.plus("T00:00:00Z")
    return json(
        "id" to id, "kind" to if (simulator) "simulator" else "flight", "date" to resolvedDate,
        "onBlock" to on?.toString(), "hasBlockTimes" to (!simulator && off != null && on != null),
        "dateOnly" to raw.optBoolean("dateOnly"), "aircraftType" to type, "minutes" to block,
        "activity" to activity, "location" to raw.text("location"), "dutyCode" to raw.text("rosterDutyCode"),
        "number" to number, "origin" to origin, "destination" to destination, "registration" to registration,
        "literalRegistration" to details.optBoolean("literalRegistration"), "conditions" to conditions,
        "nightMinutes" to night, "instrumentMinutes" to instrument, "allocation" to allocations, "credits" to credits,
        "instructorMinutes" to times.number("instructorMinutes"), "examinerMinutes" to times.number("examinerMinutes"),
        "logTen" to details.optJSONObject("logTen"), "engineClass" to engine, "pic" to pic, "copilot" to copilot,
        "remarks" to details.text("remarks"), "crew" to JSONArray(crew), "approaches" to details.optJSONArray("approachProcedures"),
        "approachConducted" to details.optBoolean("instrumentApproachConducted"),
        "route" to JSONArray(segments.map { (a, b) -> JSONArray(listOf(a, b)) })
    )
}

internal fun flightOnBlock(off: Instant, clock: String, original: Entry? = null): Instant {
    val on = off.day().atClock(clock)
    return if (on < off || on == off && original?.block == 1440) on.plus(1, ChronoUnit.DAYS) else on
}

internal fun JSONObject.asNative(original: Entry? = null): Entry {
    val sim = text("kind") == "simulator"
    val date = LocalDate.parse(text("date").take(10))
    val timing = text("timing") == "times"
    val start = if (timing) date.atClock(text("offTime")) else date.atStartOfDay().toInstant(UTC)
    val on = if (timing && !sim) {
        val clock = text("onTime")
        val arrivalDate = text("arrivalDate")
        if (arrivalDate.isBlank()) flightOnBlock(start, clock, original)
        else LocalDate.parse(arrivalDate.take(10)).atClock(clock)
    } else null
    val duration = on?.let { durationMinutes(start, it) } ?: whole("minutes")
    require(duration in 1..1440) { "Enter a duration between 1 minute and 24 hours." }
    require((on ?: start) <= Instant.now()) { "The entry cannot be in the future." }
    val imported = text("source").isNotBlank()
    val converted = text("source") == "jlogbook"
    val importedSimulator = sim && (imported || original?.id?.startsWith("simulator-import/") == true)
    val mode = text("conditions").ifBlank {
        if ((importedSimulator || converted) && number("nightMinutes") == null) return@ifBlank ""
        val night = number("nightMinutes")
        when { night == null || night == 0.0 -> "day"; night >= duration -> "night"; else -> "both" }
    }
    require(mode in listOf("day", "night", "both") || (importedSimulator || converted) && mode.isEmpty()) {
        "Choose Day, Night, or Day and night."
    }
    val missingLight = !sim && (converted && mode.isEmpty() || optJSONObject("logTen")?.optBoolean("unreportedNightTime") == true)
    val darkMinutes = if (sim || missingLight) null else when (mode) {
        "night" -> duration
        "day" -> 0
        else -> number("nightMinutes")?.toInt()?.also {
            require(it in 1 until duration) { "Enter the night portion of block time." }
        } ?: error("Enter the night portion of block time.")
    }
    val allocation = optJSONObject("allocation") ?: optJSONObject("credits")
    val selected = text("capacity")
    val time = JSONObject()
    val flat = JSONArray()
    for (key in capacities.keys) {
        val originalCredit = allocation?.optJSONObject(key)
        val numericCredit = allocation?.number(key)?.toInt()
        val credit = originalCredit?.copy() ?: (numericCredit ?: duration.takeIf { selected == key })?.let { total ->
            json("minutes" to total).apply {
                val night = when { darkMinutes == 0 -> 0; darkMinutes == duration -> total; total == duration -> darkMinutes; else -> null }
                if (night != null) put("nightMinutes", night)
            }
        } ?: continue
        val amount = credit.whole("minutes")
        if (amount == 0) continue
        require(amount in 1..duration && credit.whole("nightMinutes") in 0..amount && credit.whole("crossCountryMinutes") in 0..amount) {
            "Pilot credit must be within the duration of the entry."
        }
        flat.put(key).put(credit)
    }
    require(flat.objects().sumOf { it.whole("minutes") } <= duration ||
        text("source") == "logten") { "Total pilot credit exceeds the duration." }
    time.put("capacities", flat)
    listOf("instructorMinutes", "examinerMinutes").forEach { field ->
        number(field)?.toInt()?.takeIf { it > 0 }?.let {
            require(it <= duration) { "Instructor and examiner time must be within the duration." }
            time.put(field, it)
        }
    }
    val logged = maxOf(flat.objects().sumOf { it.whole("minutes") }, time.whole("instructorMinutes"), time.whole("examinerMinutes"))
    require(imported || importedSimulator || logged > 0) { "Enter time by capacity, instructor time, or examiner time." }
    val item = original?.raw?.copy() ?: json("id" to text("id").ifBlank { uuid() }, "recordedAt" to Instant.now().apple())
    val type = aircraftName(text("aircraftType")).uppercase(Locale.ROOT)
    require(type.isNotBlank() || imported) { "Enter an aircraft type." }
    fun set(target: JSONObject, key: String, value: Any?) {
        if (value == null || value == "") target.remove(key) else target.put(key, value)
    }
    item.put("aircraftType", type)
    val instrument = number("instrumentMinutes")?.toInt()
    require(instrument == null || instrument in 0..if (imported) 1440 else logged) {
        "Instrument time must be within the duration."
    }
    if (sim) {
        require(text("activity").isNotBlank() || importedSimulator) { "Enter the simulator activity." }
        item.put("start", start.apple()).put("dateOnly", !timing).put("loggedMinutes", duration)
            .put("activity", text("activity").trim()).put("pilotTimes", time)
        set(item, "conditions", mode)
        set(item, "location", text("location").trim())
        set(item, "instrumentGroundMinutes", instrument)
        return Entry(true, item)
    }

    val detail = original?.details?.copy() ?: JSONObject()
    val oldSegments = original?.details?.list("segments").orEmpty()
    val segments = optJSONArray("route")?.items().orEmpty().mapNotNull {
        (it as? JSONArray)?.let { leg -> leg.optString(0) to leg.optString(1) }
    }.ifEmpty { listOf(text("origin") to text("destination")) }
    require(segments.size <= 24)
    val normalized = segments.mapIndexed { index, (from, to) ->
        val a = from.trim().uppercase(Locale.ROOT)
        val b = to.trim().uppercase(Locale.ROOT)
        require(imported || a.matches(Regex("[A-Z0-9]{2,8}")) && b.matches(Regex("[A-Z0-9]{2,8}"))) {
            "Enter a departure and arrival airport for every leg."
        }
        json("id" to (oldSegments.getOrNull(index)?.text("id")?.ifBlank { null } ?: uuid()), "origin" to a, "destination" to b)
    }
    val literal = optBoolean("literalRegistration")
    val rego = registration(text("registration"), literal)
    val engine = text("engineClass").takeIf { it in setOf("single", "multi") }
    require(imported || engine != null && rego.isNotBlank()) { "Enter the aircraft registration and engine class." }
    item.put("number", text("number").trim().uppercase(Locale.ROOT))
        .put("registration", rego)
        .put("origin", normalized.first().text("origin")).put("destination", normalized.last().text("destination"))
    if (on != null) {
        item.put("offBlock", original?.off?.takeIf { it.epochSecond / 60 == start.epochSecond / 60 }?.apple() ?: start.apple())
        item.put("onBlock", original?.on?.takeIf { it.epochSecond / 60 == on.epochSecond / 60 }?.apple() ?: on.apple())
        item.remove("loggedBlock")
    } else {
        item.remove("offBlock")
        item.remove("onBlock")
        item.put("loggedBlock", json("date" to date.apple(), "minutes" to duration))
    }
    detail.put("segments", JSONArray(normalized)).put("pilotTimes", time).put("conditions", mode)
    if (missingLight) {
        detail.remove("conditions")
        detail.remove("blockLight")
    } else if (original?.night != darkMinutes || original?.block != duration || has("nightEstimated")) {
        detail.put("blockLight", json("nightMinutes" to darkMinutes, "isEstimated" to optBoolean("nightEstimated")))
    }
    if (literal) detail.put("literalRegistration", true) else detail.remove("literalRegistration")
    set(detail, "engineClass", engine)
    set(detail, "instrumentMinutes", instrument)
    listOf("picName" to "pic", "copilotName" to "copilot", "remarks" to "remarks").forEach { (field, source) ->
        set(detail, field, text(source).trim())
    }
    if (has("crew")) set(detail, "operatingCrew", optJSONArray("crew"))
    detail.put("instrumentApproachConducted", optBoolean("approachConducted"))
    detail.put("approachProcedures", optJSONArray("approaches") ?: JSONArray())
    if (!isNull("logTen")) detail.put("logTen", get("logTen"))
    if (original != null && original.id.contains("|") && !original.times.same(time)) detail.put("manuallyAssignedCWPCapacity", true)
    if (imported && (missingLight || type.isBlank() || rego.isBlank() || engine == null || item.text("origin").isBlank() ||
            item.text("destination").isBlank() || time.getJSONArray("capacities").length() == 0 && time.whole("instructorMinutes") == 0)) {
        item.put("reviewPending", true)
    } else item.remove("reviewPending")
    item.put("details", detail)
    return Entry(false, item)
}

internal fun durationMinutes(start: Instant, end: Instant) = ((end.epochSecond - start.epochSecond) / 60.0).let {
    kotlin.math.round(it).toInt()
}


package com.example.jlogbook

import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

internal data class SheetImport(val csv: String, val opening: JSONObject?)

internal fun readSpreadsheet(bytes: ByteArray): SheetImport {
    val sheets = mutableListOf<ByteArray>()
    val formats = mutableSetOf<Int>()
    val dateStyles = mutableSetOf<Int>()
    var shared = emptyList<String>()
    var xmlSize = 0
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        var count = 0
        while (true) {
            val entry = zip.nextEntry ?: break
            require(++count <= 3500) { "The spreadsheet package contains too many files." }
            if (entry.name == "xl/sharedStrings.xml" || entry.name == "xl/styles.xml" ||
                entry.name.matches(Regex("xl/worksheets/sheet[0-9]+\\.xml"))) {
                val data = zip.readBounded(32 * 1024 * 1024 - xmlSize)
                xmlSize += data.size
                when (entry.name) {
                    "xl/sharedStrings.xml" -> shared = sharedStrings(data)
                    "xl/styles.xml" -> spreadsheetStyles(data, formats, dateStyles)
                    else -> sheets.add(data)
                }
            }
            zip.closeEntry()
        }
    }
    require(sheets.isNotEmpty()) { "This workbook doesn’t contain a readable XLSX or XLSM worksheet." }
    val grids = sheets.map { readGrid(it, shared, dateStyles) }
    val opening = grids.mapNotNull(::readOpening).firstOrNull()
    val flights = grids.mapNotNull(::readFlightSheet).maxByOrNull { it.size }
    if (flights == null) {
        require(opening != null) { "The spreadsheet needs a Date column and a flight or simulator duration column." }
        return SheetImport("", opening)
    }
    return SheetImport(flights.joinToString("\n") { row ->
        row.joinToString(",") { value -> "\"" + value.replace("\"", "\"\"") + "\"" }
    }, opening)
}

private fun xml(data: ByteArray) = Xml.newPullParser().apply {
    setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    setInput(ByteArrayInputStream(data), null)
}

private fun sharedStrings(data: ByteArray): List<String> {
    val values = mutableListOf<String>()
    val reader = xml(data)
    var collecting = false
    var text = StringBuilder()
    while (reader.next() != XmlPullParser.END_DOCUMENT) {
        if (reader.eventType == XmlPullParser.START_TAG && reader.name == "si") { collecting = true; text = StringBuilder() }
        if (reader.eventType == XmlPullParser.START_TAG && reader.name == "t" && collecting) text.append(reader.nextText())
        if (reader.eventType == XmlPullParser.END_TAG && reader.name == "si") {
            collecting = false
            values += text.toString()
        }
        require(values.size <= 250_000) { "The workbook contains too many shared values." }
    }
    return values
}

private fun spreadsheetStyles(data: ByteArray, formats: MutableSet<Int>, dates: MutableSet<Int>) {
    val reader = xml(data)
    var xf = false
    var index = 0
    while (reader.next() != XmlPullParser.END_DOCUMENT) {
        if (reader.eventType == XmlPullParser.START_TAG && reader.name == "numFmt") {
            val id = reader.getAttributeValue(null, "numFmtId")?.toIntOrNull()
            val format = reader.getAttributeValue(null, "formatCode").orEmpty().lowercase()
            if (id != null && 'd' in format && ('y' in format || 'm' in format)) formats += id
        } else if (reader.eventType == XmlPullParser.START_TAG && reader.name == "cellXfs") xf = true
        else if (reader.eventType == XmlPullParser.END_TAG && reader.name == "cellXfs") xf = false
        else if (reader.eventType == XmlPullParser.START_TAG && reader.name == "xf" && xf) {
            val format = reader.getAttributeValue(null, "numFmtId")?.toIntOrNull()
            if (format in 14..17 || format in 22..22 || format in formats) dates += index
            index++
        }
    }
}

private fun readGrid(data: ByteArray, shared: List<String>, dateStyles: Set<Int>): List<List<String>> {
    val reader = xml(data)
    val rows = mutableListOf<List<String>>()
    var row = mutableMapOf<Int, String>()
    var column = -1
    var category = ""
    var style = -1
    var text = ""
    while (reader.next() != XmlPullParser.END_DOCUMENT) {
        when (reader.eventType) {
            XmlPullParser.START_TAG -> when (reader.name) {
                "row" -> row = mutableMapOf()
                "c" -> {
                    val letters = reader.getAttributeValue(null, "r").orEmpty().takeWhile { it in 'A'..'Z' }.take(3)
                    column = if (letters.isEmpty()) (row.keys.maxOrNull() ?: -1) + 1 else
                        letters.fold(0) { acc, letter -> acc * 26 + (letter - 'A' + 1) } - 1
                    category = reader.getAttributeValue(null, "t").orEmpty()
                    style = reader.getAttributeValue(null, "s")?.toIntOrNull() ?: -1
                    text = ""
                }
                "v", "t" -> if (column >= 0) text += reader.nextText()
            }
            XmlPullParser.END_TAG -> when (reader.name) {
                "c" -> {
                    if (column in 0..199 && text.isNotBlank()) row[column] = when {
                        category == "s" -> text.toIntOrNull()?.let(shared::getOrNull).orEmpty()
                        style in dateStyles -> excelDate(text) ?: text
                        else -> text
                    }
                    column = -1
                }
                "row" -> if (row.isNotEmpty()) {
                    require(rows.size < 18_000) { "The workbook contains too many rows." }
                    rows += (0..row.keys.max()).map { row[it].orEmpty() }
                }
            }
        }
    }
    return rows
}

private fun excelDate(value: String): String? {
    val serial = value.toDoubleOrNull()?.takeIf { it in 2.0..100000.0 } ?: return null
    return LocalDate.of(1899, 12, 30).plusDays(serial.toLong()).toString()
}
private fun clean(value: String) = value.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
private fun readFlightSheet(rows: List<List<String>>): List<List<String>>? {
    val dateFields = listOf("date", "flightdate", "dateutc")
    val duration = listOf("totaltime", "total", "minutes", "totalflighttime", "blocktime", "duration", "flighttime", "simulatortime", "simulator")
    val headings = rows.indexOfFirst { items ->
        val fields = items.map(::clean)
        fields.any { it in dateFields } && fields.any { it in duration }
    }
    if (headings < 0) return null
    val header = rows[headings]
    val date = header.indexOfFirst { clean(it) in dateFields }
    val result = mutableListOf(header)
    rows.drop(headings + 1).forEach { row ->
        val original = row.getOrNull(date).orEmpty().trim()
        if (original.isBlank()) return@forEach
        val normalized = excelDate(original) ?: original
        if (!normalized.any(Char::isDigit)) return@forEach
        result += row.toMutableList().apply { this[date] = normalized }
    }
    return result.takeIf { it.size > 1 }
}

private fun readOpening(rows: List<List<String>>): JSONObject? {
    val marker = rows.indexOfFirst { row -> row.any { clean(it) in listOf("carryforward", "carriedforward", "broughtforward", "openingbalance") } }
    if (marker < 0) return null
    val headings = rows.subList(marker, minOf(marker + 5, rows.size)).lastOrNull { row ->
        row.any { clean(it) in listOf("aircraft", "aircrafttype", "type", "model") } &&
            row.any { clean(it).contains("pic") || clean(it).contains("command") || clean(it).contains("sim") }
    } ?: return null
    val header = rows.indexOf(headings)
    val typeIndex = headings.indexOfFirst { clean(it) in listOf("aircraft", "aircrafttype", "type", "model") }
    val engineIndex = headings.indexOfFirst { clean(it) in listOf("engines", "engine", "engineclass", "class") }
    fun credit(row: List<String>, index: Int) = row.getOrNull(index)?.trim()?.let { value ->
        if (':' in value) {
            val parts = value.split(':')
            val hours = parts.firstOrNull()?.toIntOrNull() ?: 0
            val mins = parts.getOrNull(1)?.toIntOrNull() ?: 0
            hours * 60 + mins
        } else (value.toDoubleOrNull()?.times(60))?.roundToInt() ?: 0
    }?.takeIf { it in 0..6_000_000 } ?: 0
    val aircraft = JSONArray()
    val simulators = JSONArray()
    for (row in rows.drop(header + 1).take(1000)) {
        val type = row.getOrNull(typeIndex).orEmpty().trim()
        if (type.isBlank() || clean(type) in listOf("total", "totals") || row.any { clean(it) == "flightdate" }) break
        val values = JSONArray()
        for (name in capacities.keys) {
            val aliases = when (name) {
                "pic" -> listOf("pic", "command")
                "copilot" -> listOf("copilot", "sic")
                "picus" -> listOf("picus", "icus")
                else -> listOf("dual")
            }
            val dayIndex = headings.indexOfFirst { clean(it) in aliases + aliases.map { alias -> alias + "day" } }
            val nightIndex = headings.indexOfFirst { clean(it) in aliases.map { alias -> alias + "night" } }
            val day = credit(row, dayIndex)
            val night = credit(row, nightIndex)
            if (day + night > 0) values.put(json("capacity" to name, "dayMinutes" to day, "nightMinutes" to night))
        }
        val total = values.objects().sumOf { it.whole("dayMinutes") + it.whole("nightMinutes") }
        val sim = credit(row, headings.indexOfFirst { clean(it) in listOf("sim", "simulator", "instrumentsimulator") })
        val instrument = credit(row, headings.indexOfFirst { clean(it) in listOf("instrument", "instrumentflight", "inflightinstrument") })
        if (total > 0) aircraft.put(json("type" to type, "credits" to values,
            "engine" to if (row.getOrNull(engineIndex).orEmpty().contains("multi", true)) "multi" else "single",
            "instrumentMinutes" to instrument.coerceAtMost(total)))
        if (sim > 0) simulators.put(json("type" to type, "minutes" to sim))
    }
    if (aircraft.length() + simulators.length() == 0) return null
    return json("source" to "Spreadsheet logbook opening balance", "aircraft" to aircraft, "simulators" to simulators)
}

internal fun mergeOpeningBalances(existing: JSONObject?, incoming: JSONObject): JSONObject {
    if (existing == null) return incoming
    if (existing.optJSONArray("aircraft").same(incoming.optJSONArray("aircraft")) &&
        existing.optJSONArray("simulators").same(incoming.optJSONArray("simulators"))) {
        return if (existing.optLong("updatedAt") > incoming.optLong("updatedAt")) existing else incoming
    }
    throw IllegalArgumentException("This logbook already contains a different opening balance.")
}

internal fun reconcileOpeningTotals(local: JSONObject?, remote: JSONObject?): JSONObject? {
    if (local == null || remote == null) return remote ?: local
    val localVersion = local.optLong("updatedAt")
    val remoteVersion = remote.optLong("updatedAt")
    return when {
        localVersion > remoteVersion -> local
        remoteVersion > localVersion -> remote
        else -> mergeOpeningBalances(local, remote)
    }
}

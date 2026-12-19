package com.example.jlogbook

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val PAGE_TITLE = "JLogbook Pilot Record"
private val pdfDate = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.UK)
private val titles = listOf("Date", "Type", "Registration", "From", "To", "PIC", "Other pilot", "Details", "Total") +
    listOf("ICUS", "Dual", "PIC", "ICUS", "Dual", "PIC", "Co-pilot").flatMap { listOf("$it D", "$it N") } +
    listOf("Unsplit", "Flight", "Sim", "Instructor", "XC", "Day", "Night", "Day", "Night", "Hours")
private val bands = listOf("Flight details · UTC" to 8, "Block" to 1, "Single-engine" to 6, "Multi-engine" to 8,
    "Credit" to 1, "Instrument" to 2, "Specialist" to 2, "Take-offs" to 2, "Landings" to 2, "Simulator" to 1)
private val weights = listOf(49, 48, 47, 30, 30, 51, 53, 83, 29) + List(14) { 21 } +
    listOf(26, 24, 24, 25, 22, 17, 17, 17, 17, 28)
private val widths = weights.map { it * (842f - 44) / weights.sum() }
private const val textCount = 8
private data class PrintRow(val labels: List<String>, val values: IntArray = IntArray(25))

internal fun pilotSeats(entry: Entry, name: String): Pair<String, String> {
    val words = name.trim().split(Regex("\\s+")).filter(String::isNotBlank)
    val owned = setOf(crewIdentity(name), "self",
        crewIdentity((words.firstOrNull()?.take(1) ?: "") + (words.lastOrNull() ?: "")),
        crewIdentity((words.firstOrNull()?.take(1) ?: "") + words.drop(1).joinToString(""))) - ""
    val pic = entry.pic
    val other = (listOf(entry.copilot) + entry.crew).firstOrNull { it.isNotBlank() && crewIdentity(it) !in owned && crewKey(it) != crewKey(pic) }
        ?: entry.copilot.takeUnless { crewIdentity(it) in owned }.orEmpty()
    val ownPic = crewIdentity(pic) in owned
    val ownOther = crewIdentity(entry.copilot) in owned
    val hasPic = (entry.allocations["pic"]?.whole("minutes") ?: 0) > 0
    val credited = entry.allocations.values.any { it.whole("minutes") > 0 } || entry.instructor > 0 || entry.examiner > 0
    val keepsSeats = entry.id.startsWith("logbook-import/") &&
        (entry.details.optJSONObject("logTen") != null || pic.isNotBlank() || entry.copilot.isNotBlank())
    return if (keepsSeats) (if (ownPic) "Self" else pic) to (if (ownOther) "Self" else entry.copilot)
    else if (hasPic || (!credited && ownPic)) "Self" to other
    else if (credited || ownOther) (pic.takeUnless { ownPic }.orEmpty().ifBlank { other }) to "Self"
    else pic to other
}

private fun roleIndex(role: String, engine: String) = when (engine to role) {
    "single" to "picus" -> 1
    "single" to "dual" -> 3
    "single" to "pic" -> 5
    "multi" to "picus" -> 7
    "multi" to "dual" -> 9
    "multi" to "pic" -> 11
    "multi" to "copilot" -> 13
    else -> null
}

private fun makeRow(entry: Entry, name: String): PrintRow {
    val values = IntArray(25)
    val date = entry.date?.format(pdfDate).orEmpty()
    if (entry.simulator) {
        values[17] = entry.instrument
        values[18] = entry.instructor
        values[24] = entry.block
        return PrintRow(listOf(date, entry.type, "SIM", "", "", "", "",
            listOf(entry.activity, entry.raw.text("location")).filter(String::isNotBlank).joinToString(" · ")), values)
    }
    val notes = mutableListOf(entry.number, entry.details.text("remarks")).filter(String::isNotBlank).toMutableList()
    if (entry.segments.size > 1) notes.add(0, entry.route.replace(" → ", "-"))
    val procedures = entry.details.optJSONArray("approachProcedures")?.strings().orEmpty()
    if (procedures.isNotEmpty()) notes += procedures.joinToString(", ")
    values[0] = entry.block
    entry.allocations.forEach { (key, credit) ->
        val minutes = credit.whole("minutes")
        val night = when (entry.conditions) {
            "day" -> 0
            "night" -> minutes
            else -> credit.number("nightMinutes")?.toInt() ?: entry.night.takeIf { minutes == entry.block }
        }
        val index = roleIndex(key, entry.engine)
        if (index != null && night != null && night in 0..minutes) {
            values[index] += minutes - night
            values[index + 1] += night
        } else if (minutes > 0) {
            values[15] += minutes
            notes += "${capacities[key] ?: key} ${hours(minutes)} h"
        }
        values[19] += credit.whole("crossCountryMinutes")
    }
    values[16] = entry.instrument
    values[18] = entry.instructor
    val source = entry.details.objectValue("logTen")
    listOf("dayTakeoffs", "nightTakeoffs", "dayLandings", "nightLandings", "simulatorMinutes").forEachIndexed { i, key ->
        values[20 + i] = source.whole(key)
    }
    val (pic, other) = pilotSeats(entry, name)
    return PrintRow(listOf(date, entry.type, entry.registration, entry.origin, entry.destination, pic, other, notes.joinToString(" · ")), values)
}

private fun openingRow(balance: JSONObject): PrintRow {
    val values = IntArray(25)
    for (aircraft in balance.list("aircraft")) {
        values[16] += aircraft.whole("instrumentMinutes")
        aircraft.list("credits").forEach { credit ->
            val day = credit.whole("dayMinutes")
            val dark = credit.whole("nightMinutes")
            values[0] += day + dark
            val index = roleIndex(credit.text("capacity"), aircraft.text("engine"))
            if (index != null) { values[index] += day; values[index + 1] += dark } else values[15] += day + dark
        }
    }
    values[17] = balance.list("simulators").sumOf(::openingSimulatorInstrument)
    values[24] = balance.list("simulators").sumOf { it.whole("minutes") }
    return PrintRow(List(7) { "" } + ("Opening balance · " + balance.text("source")), values)
}

internal fun pdfExport(entries: List<Entry>, profile: JSONObject, opening: JSONObject?): ByteArray {
    val rows = listOfNotNull(opening?.let(::openingRow)) + entries.sortedBy { it.date }.map { makeRow(it, profile.text("fullName")) }
    val document = PdfDocument()
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var page = 0
    var paper = document.startPage(PdfDocument.PageInfo.Builder(842, 595, ++page).create())
    var y = 22f
    var previous = IntArray(25)
    var totals = IntArray(25)

    fun write(value: String, x: Float, top: Float, width: Float, size: Float = 7f, bold: Boolean = false, centered: Boolean = false) {
        if (value.isBlank()) return
        paint.textSize = size
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        paint.color = Color.BLACK
        paint.style = Paint.Style.FILL
        paint.textScaleX = 1f
        val measured = paint.measureText(value).coerceAtLeast(1f)
        val scale = (width / measured).coerceAtMost(1f)
        paint.textScaleX = scale
        val left = if (centered) x + (width - measured * scale) / 2 else x
        paper.canvas.drawText(value, left, top + size, paint)
        paint.textScaleX = 1f
    }

    fun box(left: Float, width: Float, height: Float, shade: Boolean = false) {
        if (shade) {
            paint.style = Paint.Style.FILL
            paint.color = 0xffededed.toInt()
            paper.canvas.drawRect(left, y, left + width, y + height, paint)
        }
        paint.style = Paint.Style.STROKE
        paint.color = 0xffaaaaaa.toInt()
        paint.strokeWidth = 0.38f
        paper.canvas.drawRect(left, y, left + width, y + height, paint)
    }

    fun band(cells: List<Pair<String, Int>>, height: Float) {
        var col = 0
        var x = 22f
        cells.forEach { (text, size) ->
            val width = widths.subList(col, col + size).sum()
            box(x, width, height, true)
            write(text, x + 1, y + 2, width - 2, bold = true, centered = true)
            x += width
            col += size
        }
        y += height
    }

    fun begin() {
        paper.canvas.drawColor(Color.WHITE)
        y = 22f
        write(PAGE_TITLE, 22f, y, 260f, 15f, bold = true)
        val birth = profile.number("dateOfBirth")?.instant()?.day()?.format(pdfDate)?.let { "  ·  DOB $it" }.orEmpty()
        write(profile.text("fullName") + birth, 291f, y + 2, 530f, 10f, bold = true)
        y = 46f
        band(bands, 13f)
        band(titles.map { it to 1 }, 15f)
    }

    fun formatted(value: Int, index: Int) = if (value == 0) "" else if (index in 20..23) value.toString() else hours(value)
    fun end() {
        val running = IntArray(25) { i -> previous[i] + totals[i] }
        listOf("Totals this page" to totals, "Brought forward" to previous, "Totals to date" to running).forEach { (title, numbers) ->
            band(listOf(title to textCount) + numbers.mapIndexed { i, number -> formatted(number, i) to 1 }, 13f)
        }
        write("I certify this page is a true copy of my logbook records.  Signature __________________________    Date ____________",
            22f, 561f, 635f, 8f)
        write("Page $page  ·  ${LocalDate.now().format(pdfDate)}", 690f, 561f, 130f, 8f, centered = true)
        document.finishPage(paper)
        previous = running
        totals = IntArray(25)
    }

    fun wrap(text: String, width: Float): List<String> {
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 7f
        val normalized = text.trim().replace(Regex("\\s+"), " ")
        if (normalized.isEmpty()) return listOf("")
        val lines = mutableListOf<String>()
        var index = 0
        while (index < normalized.length) {
            val length = paint.breakText(normalized, index, normalized.length, true, width, null).coerceAtLeast(1)
            val end = index + length
            val lastSpace = if (end < normalized.length) normalized.lastIndexOf(' ', end - 1).takeIf { it > index } ?: end else end
            lines += normalized.substring(index, lastSpace).trim()
            index = lastSpace
            while (index < normalized.length && normalized[index] == ' ') index++
        }
        return lines
    }

    begin()
    rows.ifEmpty { listOf(PrintRow(listOf("No entries"))) }.forEach { row ->
        val cells = (0 until textCount).map { col ->
            val text = row.labels.getOrElse(col) { "" }
            if (col == 0) listOf(text) else wrap(text, (widths[col] - 5) / if (col in 5..6) 0.8f else 1f)
        }
        val count = cells.maxOf { it.size }
        var offset = 0
        while (offset < count) {
            if (y + 14 > 512) {
                end()
                paper = document.startPage(PdfDocument.PageInfo.Builder(842, 595, ++page).create())
                begin()
            }
            val lines = minOf(((512 - y - 4) / 9).toInt().coerceAtLeast(1), count - offset)
            val height = maxOf(14f, lines * 9f + 4f)
            var x = 22f
            widths.forEachIndexed { col, width ->
                box(x, width, height)
                if (col < textCount) {
                    (0 until lines).forEach { index -> cells[col].getOrNull(offset + index)?.let { write(it, x + 2, y + 2 + 9 * index, width - 4) } }
                } else if (offset == 0) write(formatted(row.values[col - textCount], col - textCount), x + 1, y + 2, width - 2, centered = true)
                x += width
            }
            if (offset == 0) row.values.forEachIndexed { i, value -> totals[i] += value }
            y += height
            offset += lines
        }
    }
    end()
    return ByteArrayOutputStream().also { document.writeTo(it); document.close() }.toByteArray()
}

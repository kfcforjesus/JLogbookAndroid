package com.example.jlogbook

import android.content.Context
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset.UTC
import kotlin.math.*

internal class FlightLight(context: Context) {
    private val positions: Map<String, Position> by lazy {
        val list = JSONObject(context.assets.open("airport-locations.json").bufferedReader().use { it.readText() })
        buildMap {
            list.keys().forEach { code ->
                val airport = list.objectValue(code)
                val latitude = airport.number("latitude")
                val longitude = airport.number("longitude")
                if (latitude != null && longitude != null && latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
                    (latitude != 0.0 || longitude != 0.0)) {
                    val point = Position(latitude * RAD, longitude * RAD)
                    put(code, point)
                    airport.text("icao").takeIf(String::isNotBlank)?.let { put(it, point) }
                }
            }
        }
    }

    private val icaoPrefixes by lazy { positions.keys.filter { it.length == 4 }.map { it.take(3) }.toSet() }

    fun completeAirportCode(code: String) = when (code.length) {
        3 -> code in positions && code !in icaoPrefixes
        4 -> code in positions
        else -> false
    }

    fun nightMinutes(route: List<Pair<String, String>>, departure: Instant, arrival: Instant): Int? {
        val duration = (arrival.toEpochMilli() - departure.toEpochMilli()) / 1000.0
        if (duration < 60 || duration >= 86_400 || route.isEmpty()) return null
        fun position(code: String) = positions[code.trim().uppercase(java.util.Locale.ROOT)]
        val legs = route.map { (a, b) ->
            val start = position(a) ?: return null
            val end = position(b) ?: return null
            val dot = start.x * end.x + start.y * end.y + start.z * end.z
            if (dot < -0.999999999) return null
            Leg(start, end, if (start == end) 0.0 else acos(dot.coerceAtMost(1.0)))
        }
        if (legs.size > 1 && (legs.any { it.angle <= 0 } || legs.zipWithNext().any { (a, b) -> a.end != b.start })) return null
        val total = legs.sumOf { it.angle }
        var clock = 0.0
        var night = 0.0
        for (leg in legs) {
            val seconds = if (legs.size == 1) duration else duration * leg.angle / total
            night += nightSeconds(leg, departure.plusMillis((1000 * clock).roundToLong()), seconds)
            clock += seconds
        }
        return (night / 60).roundToInt().coerceIn(0, (duration / 60).roundToInt())
    }

    private fun nightSeconds(leg: Leg, start: Instant, elapsed: Double): Double {
        fun night(offset: Double): Boolean = solarElevation(start.plusMillis((offset * 1000).roundToLong()),
            leg.position(offset / elapsed)) < sin(-6 * RAD)
        var lower = 0.0
        var first = night(lower)
        var amount = 0.0
        while (lower < elapsed) {
            val upper = min(lower + 60, elapsed)
            val last = night(upper)
            if (first == last) {
                if (first) amount += upper - lower
            } else {
                var before = lower
                var after = upper
                while (after - before > 1) {
                    val middle = (before + after) / 2
                    if (night(middle) == first) before = middle else after = middle
                }
                val crossing = (before + after) / 2
                amount += if (first) crossing - lower else upper - crossing
            }
            lower = upper
            first = last
        }
        return amount
    }

    private fun solarElevation(time: Instant, position: Position): Double {
        val utc = time.atOffset(UTC)
        val utcMinutes = utc.toLocalTime().toSecondOfDay() / 60.0
        val angle = 2 * PI / utc.toLocalDate().lengthOfYear() * (utc.dayOfYear - 1 + utcMinutes / 1440 - 0.5)
        val c1 = cos(angle)
        val s1 = sin(angle)
        val c2 = cos(2 * angle)
        val s2 = sin(2 * angle)
        val equation = 229.18 * (0.000075 + 0.001868 * c1 - 0.032077 * s1 - 0.014615 * c2 - 0.040849 * s2)
        val declination = 0.006918 - 0.399912 * c1 + 0.070257 * s1 - 0.006758 * c2 + 0.000907 * s2 -
            0.002697 * cos(3 * angle) + 0.00148 * sin(3 * angle)
        val hour = ((utcMinutes + equation) / 4 - 180) * RAD + position.longitude
        return sin(position.latitude) * sin(declination) + cos(position.latitude) * cos(declination) * cos(hour)
    }

    private data class Position(val latitude: Double, val longitude: Double) {
        val x get() = cos(latitude) * cos(longitude)
        val y get() = cos(latitude) * sin(longitude)
        val z get() = sin(latitude)
    }

    private data class Leg(val start: Position, val end: Position, val angle: Double) {
        fun position(fraction: Double): Position {
            if (angle <= 0.00000001) return start
            val first = sin((1 - fraction) * angle)
            val last = sin(fraction * angle)
            val x = start.x * first + end.x * last
            val y = start.y * first + end.y * last
            val z = start.z * first + end.z * last
            return Position(atan2(z, hypot(x, y)), atan2(y, x))
        }
    }

    companion object {
        private const val RAD = PI / 180
        fun condition(night: Int, block: Int) = when (night) { 0 -> "day"; block -> "night"; else -> "both" }
    }
}

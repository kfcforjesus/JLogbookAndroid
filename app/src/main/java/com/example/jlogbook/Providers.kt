package com.example.jlogbook

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset.UTC
import java.util.Locale

internal enum class Provider(val title: String, val firstDate: LocalDate) {
    OAG("OAG Historical Flight Data", LocalDate.of(2006, 1, 1)),
    CIRIUM("Cirium", LocalDate.of(2006, 2, 7)),
    PLANE_FINDER("Plane Finder", LocalDate.of(2011, 1, 1))
}
internal data class ProviderQuery(val number: String, val date: LocalDate, val zone: ZoneId)
internal data class ProviderAccess(val key: String, val appId: String = "")

internal class ProviderMovements(private val transport: Transport = Transport()) {
    fun read(provider: Provider, query: ProviderQuery, credential: ProviderAccess): List<Movement> {
        require(query.number.matches(Regex("JQ[0-9]{1,4}")) && query.date >= provider.firstDate)
        return when (provider) {
            Provider.OAG -> oag(query, credential)
            Provider.CIRIUM -> cirium(query, credential)
            Provider.PLANE_FINDER -> planeFinder(query, credential)
        }
    }

    private fun oag(query: ProviderQuery, access: ProviderAccess): List<Movement> {
        val base = "https://api.oag.com/flight-instances/?CarrierCode=JQ&FlightNumber=${query.number.drop(2)}" +
            "&DepartureDateTime=${query.date}&CodeType=IATA&Content=Status&Codeshare=Operating&Limit=100&version=v2"
        val output = mutableListOf<Movement>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(20) {
            val reply = read(base + (cursor?.let { "&After=" + urlEncode(it) } ?: ""), Provider.OAG,
                mapOf("Subscription-Key" to access.key))
            reply.list("data").filter { item -> item.whole("flightNumber").toString() == query.number.drop(2) &&
                (item.objectValue("carrier").text("iata") == "JQ" || item.objectValue("carrier").text("icao") == "JST") }
                .forEach { flight ->
                    val plannedDep = code(flight.objectValue("departure").objectValue("airport"))
                    val plannedArr = code(flight.objectValue("arrival").objectValue("airport"))
                    flight.list("statusDetails").forEach statusLoop@ { status ->
                        if (status.text("state").lowercase() in listOf("canceled", "cancelled")) return@statusLoop
                        val reg = status.objectValue("equipment").text("aircraftRegistrationNumber")
                        val departure = status.objectValue("departure")
                        val arrival = status.objectValue("arrival")
                        val origin = code(departure.objectValue("airport")).ifBlank { plannedDep }
                        val diversion = (status.opt("diversionAirport") as? String).orEmpty()
                            .ifBlank { code(status.objectValue("diversionAirport")) }
                        val destination = diversion.ifBlank { code(arrival.objectValue("airport")).ifBlank { plannedArr } }
                        if (status.text("irregularOperationType").equals("diversion", true) && destination == plannedArr) return@statusLoop
                        val offTimes = departure.objectValue("actualTime")
                        val onTimes = arrival.objectValue("actualTime")
                        val start = utc(offTimes.objectValue("outGate").text("utc")) ?: utc(offTimes.objectValue("offGround").text("utc"))
                        val end = utc(onTimes.objectValue("inGate").text("utc")) ?: utc(onTimes.objectValue("onGround").text("utc"))
                        if (reg.isNotBlank() && origin.isNotBlank() && destination.isNotBlank() && start != null && end != null && start < end)
                            output += Movement(query.number, registration(reg), start, end, origin, destination)
                    }
                }
            val next = reply.objectValue("paging").text("next")
            if (next.isBlank()) return output
            cursor = runCatching { URI(next).rawQuery.orEmpty().split('&').firstNotNullOfOrNull { param ->
                val parts = param.split('=', limit = 2)
                if (parts.size == 2 && parts[0].equals("after", true)) URLDecoder.decode(parts[1], "UTF-8") else null
            } }.getOrNull()
            require(!cursor.isNullOrBlank() && cursors.add(cursor!!)) { "OAG returned incomplete flight results." }
        }
        throw IllegalArgumentException("OAG returned too many flight result pages.")
    }

    private fun cirium(query: ProviderQuery, access: ProviderAccess): List<Movement> {
        val flight = query.number.drop(2)
        val date = query.date.toString()
        val reply = if (access.appId.isNotBlank()) read(
            "https://api.flightstats.com/flex/flightstatus/historical/rest/v3/json/flight/status/JQ/$flight/dep/" +
                date.replace('-', '/') + "?utc=false&codeType=IATA&extendedOptions=useHttpErrors",
            Provider.CIRIUM, mapOf("appId" to access.appId, "appKey" to access.key), allowMissing = true
        ) else read("https://api.sky.cirium.com/v1/flights/historical-status/airline/JQ/flight-number/$flight/departure-date/$date?codeType=IATA",
            Provider.CIRIUM, mapOf("Authorization" to access.key, "Accept" to "application/json"))
        val codes = reply.objectValue("appendix").list("airports").associate { it.text("fs") to code(it) }
        return reply.list("flightStatuses").mapNotNull { item ->
            val carrier = item.text("carrierFsCode")
            val operator = item.text("operatingCarrierFsCode").ifBlank { carrier }
            val actualDestination = item.text("divertedAirportFsCode")
            if (carrier !in listOf("JQ", "JST") || operator !in listOf("JQ", "JST") || item.text("flightNumber") != flight ||
                !(item.text("status") == "L" || item.text("status") == "D" && actualDestination.isNotBlank())) return@mapNotNull null
            val rego = item.objectValue("flightEquipment").text("tailNumber").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val times = item.objectValue("operationalTimes")
            val start = utc(times.objectValue("actualGateDeparture").text("dateUtc")) ?: utc(times.objectValue("actualRunwayDeparture").text("dateUtc"))
            val end = utc(times.objectValue("actualGateArrival").text("dateUtc")) ?: utc(times.objectValue("actualRunwayArrival").text("dateUtc"))
            if (start == null || end == null || start >= end) return@mapNotNull null
            val from = item.text("departureAirportFsCode")
            val to = actualDestination.ifBlank { item.text("arrivalAirportFsCode") }
            Movement(query.number, registration(rego), start, end, codes[from]?.ifBlank { from } ?: from, codes[to]?.ifBlank { to } ?: to)
        }
    }

    private fun planeFinder(query: ProviderQuery, access: ProviderAccess): List<Movement> {
        val from = query.date.atStartOfDay(query.zone).toEpochSecond()
        val to = query.date.plusDays(1).atStartOfDay(query.zone).toEpochSecond() - 1
        val base = "https://api.planefinder.net/api/v1/historic/flights?flight_number=${query.number}&from=$from&to=$to"
        var cursor = ""
        val cursors = mutableSetOf<String>()
        val output = mutableListOf<Movement>()
        repeat(8) {
            val result = read(base + if (cursor.isBlank()) "" else "&cursor=" + urlEncode(cursor),
                Provider.PLANE_FINDER, mapOf("Authorization" to "Bearer ${access.key}"))
            result.list("data").filterNot { it.optBoolean("blocked") }.forEach { item ->
                val number = flightNumber(item.text("flight_number").ifBlank { item.text("callsign") }
                    .replace(" ", "").replaceFirst(Regex("^JST", RegexOption.IGNORE_CASE), "JQ"))
                val stamp = item.number("first_seen")?.takeIf(Double::isFinite)?.toLong()
                val origin = item.text("departure_airport")
                val rego = item.text("reg")
                if (number == query.number && stamp != null && stamp in from..to && origin.isNotBlank() && rego.isNotBlank()) {
                    output += Movement(number, registration(rego), Instant.ofEpochSecond(stamp), null, origin, item.text("arrival_airport"))
                }
            }
            cursor = result.objectValue("meta").text("next_cursor").ifBlank { result.objectValue("meta").text("nextCursor") }
            if (cursor.isBlank()) return output
            require(cursors.add(cursor)) { "Plane Finder returned incomplete flight results." }
        }
        throw IllegalArgumentException("Plane Finder returned too many flight result pages.")
    }

    private fun read(address: String, provider: Provider, headers: Map<String, String>, allowMissing: Boolean = false): JSONObject {
        val reply = transport.call(address, "GET", headers, limit = 8_000_000, timeout = 45_000)
        if (reply.status == 404 && allowMissing) return JSONObject()
        if (reply.status != 200) throw ServiceError(reply.status, "", when (reply.status) {
            401, 402, 403 -> "${provider.title} refused access. Check the key and subscription."
            429 -> "${provider.title} reached a request or usage limit."
            else -> "${provider.title} didn’t return historical flights (HTTP ${reply.status})."
        })
        return reply.document()
    }

    private fun code(airport: JSONObject) = airport.text("icao").ifBlank { airport.text("iata") }
    private fun utc(value: String): Instant? {
        if (value.isBlank()) return null
        return runCatching { Instant.parse(value) }.recoverCatching { Instant.parse(value + "Z") }.getOrNull()
    }
}

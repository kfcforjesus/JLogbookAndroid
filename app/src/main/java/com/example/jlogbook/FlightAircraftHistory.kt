package com.example.jlogbook

import java.time.LocalDate

internal class FlightAircraftHistory(entries: List<Entry>) {
    private data class Observation(val callsign: String?, val registration: String?, val date: LocalDate, val type: String)

    private val byCallsign: Map<String?, List<Observation>>
    private val byRegistration: Map<String?, List<Observation>>

    init {
        val observations = entries.asSequence().filterNot(Entry::simulator).mapNotNull { entry ->
            val date = entry.date ?: return@mapNotNull null
            val type = entry.type.takeIf(String::isNotBlank) ?: return@mapNotNull null
            Observation(key(entry.number), registrationKey(entry.registration), date, type)
        }.sortedByDescending(Observation::date).toList()
        byCallsign = observations.groupBy(Observation::callsign)
        byRegistration = observations.groupBy(Observation::registration)
    }

    fun type(callsign: String, date: LocalDate): String? =
        key(callsign)?.let { byCallsign[it] }?.firstOrNull { it.date <= date }?.type

    fun typeForRegistration(registration: String, date: LocalDate): String? =
        registrationKey(registration)?.let { byRegistration[it] }?.firstOrNull { it.date <= date }?.type

    companion object {
        private fun registrationKey(marks: String): String? =
            registration(marks).filterNot { it == '-' || it.isWhitespace() }.takeIf { it.isNotBlank() && it != "VH" }

        fun key(callsign: String): String? {
            val base = flightNumber(callsign.filterNot(Char::isWhitespace)).takeIf(String::isNotBlank) ?: return null
            val digits = when {
                base.startsWith("JST") -> base.removePrefix("JST")
                base.startsWith("JQ") -> base.removePrefix("JQ")
                else -> base
            }
            return digits.takeIf { it.all { digit -> digit in '0'..'9' } }?.toIntOrNull()
                ?.takeIf { it > 0 }?.let { "JQ$it" } ?: base
        }
    }
}

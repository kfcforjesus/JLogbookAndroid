package com.example.jlogbook

import java.time.LocalDate

internal class FlightAircraftHistory(entries: List<Entry>) {
    private data class Observation(val registration: String, val date: LocalDate, val type: String)

    private val byRegistration: Map<String, List<Observation>> = entries.asSequence()
        .filterNot(Entry::simulator)
        .mapNotNull { entry ->
            val date = entry.date ?: return@mapNotNull null
            val type = entry.type.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val marks = registrationKey(entry.registration) ?: return@mapNotNull null
            Observation(marks, date, type)
        }
        .sortedByDescending(Observation::date)
        .groupBy(Observation::registration)

    fun typeForRegistration(registration: String, date: LocalDate): String? =
        registrationKey(registration)?.let { byRegistration[it] }?.firstOrNull { it.date <= date }?.type

    private fun registrationKey(marks: String): String? =
        registration(marks).filterNot { it == '-' || it.isWhitespace() }.takeIf { it.isNotBlank() && it != "VH" }
}

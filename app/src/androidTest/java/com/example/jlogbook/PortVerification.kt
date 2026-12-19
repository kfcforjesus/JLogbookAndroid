package com.example.jlogbook

import android.content.ContextWrapper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class PortVerification {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sample(number: String = "JQ520"): Entry = json(
        "kind" to "flight", "date" to "2025-09-13", "minutes" to 100, "number" to number,
        "origin" to "SYD", "destination" to "MEL", "aircraftType" to "A320", "registration" to "VH-ABC",
        "engineClass" to "multi", "conditions" to "both", "nightMinutes" to 25, "capacity" to "copilot"
    ).asNative()

    @Test fun populatedDevicePairingKeepsBothCopiesWithoutCountingAnOverlapTwice() {
        val iphoneFlight = sample().raw
        val ipadFlight = sample().raw
        val iphoneOnly = sample("JQ521").raw
        val ipadOnly = sample("JQ522").raw
        val local = emptyBook().put("flights", JSONArray(listOf(iphoneFlight, iphoneOnly)))
        val remote = emptyBook(local.text("identifier")).put("flights", JSONArray(listOf(ipadFlight, ipadOnly)))
        val correction = correction(iphoneFlight.copy().put("registration", "VH-XYZ"))
        local.put("flightCorrections", JSONArray(listOf(correction)))
        val result = reconcileWebRecords(local, remote)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(mapOf(iphoneFlight.text("id") to ipadFlight.text("id")), result.flightAliases)
        val entries = effectiveEntries(result.book)
        assertEquals(setOf(ipadFlight.text("id"), iphoneOnly.text("id"), ipadOnly.text("id")), entries.map(Entry::id).toSet())
        assertEquals(300, entries.sumOf(Entry::block))
        assertEquals("VH-XYZ", entries.single { it.id == ipadFlight.text("id") }.registration)
        assertEquals(correction.text("id"), result.book.list("flightCorrections").single().text("id"))
        assertTrue(reconcileWebRecords(result.book, result.book).book.same(result.book))
    }

    @Test fun populatedDevicePairingSeparatesTimedRepeatSectorsAndReviewsDifferentDetails() {
        val day = LocalDate.of(2025, 9, 13).apple()
        fun sector(offset: Long) = sample().raw.apply {
            remove("loggedBlock")
            put("offBlock", day + offset).put("onBlock", day + offset + 6000)
        }
        val local = emptyBook().put("flights", JSONArray(listOf(sector(0))))
        val repeat = sector(7200)
        val remote = emptyBook(local.text("identifier")).put("flights", JSONArray(listOf(repeat)))
        assertEquals(2, reconcileWebRecords(local, remote).book.list("flights").size)

        val matched = sector(0).put("registration", "VH-XYZ")
        remote.put("flights", JSONArray(listOf(matched, repeat)))
        val review = reconcileWebRecords(local, remote)
        val difference = review.conflicts.single()
        assertEquals(matched.text("id"), difference.remote.id)
        val resolved = reconcileWebRecords(local, remote, mapOf(difference.key to true))
        assertTrue(resolved.conflicts.isEmpty())
        assertEquals(2, resolved.book.list("flights").size)
        assertEquals("VH-ABC", effectiveEntries(resolved.book).single { it.id == matched.text("id") }.registration)
    }

    @Test fun followsNewerEditWhenSharedCorrectionUUIDUsesDifferentCase() {
        val original = sample().raw
        val filled = original.copy().put("registration", "VH-XYZ")
        val shared = correction(filled, userEdited = true)
            .put("id", "e7b47910-12fe-4b7d-8e63-712d0dd1dc4b")
            .put("recordedAt", 812345600)
        val canonicalShared = shared.copy().put("id", "E7B47910-12FE-4B7D-8E63-712D0DD1DC4B")
        val newer = correction(filled.copy().put("number", "JQ522"), userEdited = true)
            .put("recordedAt", 812345601)
        val local = emptyBook().put("flights", JSONArray(listOf(original)))
            .put("flightCorrections", JSONArray(listOf(shared)))
        val remote = local.copy().put("flightCorrections", JSONArray(listOf(canonicalShared, newer)))

        val result = reconcileWebRecords(local, remote)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(2, result.book.list("flightCorrections").size)
        val current = effectiveEntries(result.book).single()
        assertEquals("JQ522", current.number)
        assertEquals("VH-XYZ", current.registration)

        val collision = canonicalShared.copy().put("replacement", filled.copy().put("registration", "VH-DEF"))
        val inconsistent = remote.copy().put("flightCorrections", JSONArray(listOf(collision, newer)))
        assertThrows(IllegalArgumentException::class.java) { reconcileWebRecords(local, inconsistent) }
    }

    @Test fun flightEditAndDeletionSurviveOlderCopiesAndShiftedClocks() {
        val start = LocalDate.of(2025, 9, 13).apple()
        fun timedSector(offset: Long) = sample().raw.apply {
            remove("loggedBlock")
            put("offBlock", start + offset)
            put("onBlock", start + offset + 6000)
        }
        val original = timedSector(0)
        val id = original.text("id")
        val book = emptyBook().put("flights", JSONArray(listOf(original)))
        val manual = original.copy().put("registration", "VH-XYZ").put("onBlock", start + 6300)
        val edited = editBook(book, listOf(Entry(false, manual)), updateExisting = true, userEdited = true)
        val roster = original.copy().put("registration", "VH-OLD")
        assertTrue(editBook(edited, listOf(Entry(false, roster)), updateExisting = true).same(edited))

        val stale = editBook(book, listOf(Entry(false, roster)), updateExisting = true)
        val saved = reconcileWebRecords(stale, edited)
        assertTrue(saved.conflicts.isEmpty())
        val entry = effectiveEntries(saved.book).single()
        assertEquals("VH-XYZ", entry.registration)
        assertEquals(105, entry.block)
        assertTrue(entry.edited)

        val deleted = saved.book.copy().put("deletedFlightIDs", JSONArray(listOf(id)))
        val overlapping = timedSector(360)
        val linkedCopy = emptyBook(book.text("identifier")).put("flights", JSONArray(listOf(overlapping)))
        for ((local, remote) in listOf(deleted to linkedCopy, linkedCopy to deleted)) {
            val merged = reconcileWebRecords(local, remote)
            assertTrue(merged.conflicts.isEmpty())
            assertTrue(effectiveEntries(merged.book).isEmpty())
            assertTrue(merged.book.deletedFlightIDs().isNotEmpty())
        }
        assertTrue(effectiveEntries(editBook(deleted, listOf(Entry(false, original)), true)).isEmpty())
    }

    @Test fun restoringBackupKeepsPilotCorrectionsAndDeletedFlightsThroughSync() {
        val flight = sample().raw
        val removed = sample("JQ521").raw
        val originals = emptyBook().put("flights", JSONArray(listOf(flight, removed)))
        val rosterCopy = editBook(originals, listOf(Entry(false, flight.copy().put("registration", "VH-OLD"))),
            updateExisting = true)
        val manual = flight.copy().put("registration", "VH-XYZ")
        manual.getJSONObject("loggedBlock").put("minutes", 110)
        val saved = editBook(originals, listOf(Entry(false, manual)), updateExisting = true, userEdited = true)
            .put("deletedFlightIDs", JSONArray(listOf(removed.text("id"))))
        val backupFile = JSONObject(backup(saved).toString())
        val cloudFile = CloudKey.fresh().let { key ->
            key.open(key.seal(json("version" to 1, "logbook" to backupFile))).getJSONObject("logbook")
        }

        for (file in listOf(backupFile, cloudFile)) {
            val restoredCopy = validatedBackup(file)
            val restored = reconcile(snapshot(rosterCopy), snapshot(restoredCopy), protectManual = true)
            assertTrue(restored.conflicts.isEmpty())
            val synced = reconcileWebRecords(snapshot(restored.book), snapshot(rosterCopy))
            assertTrue(synced.conflicts.isEmpty())
            val displayed = effectiveEntries(synced.book).single()
            assertEquals("VH-XYZ", displayed.registration)
            assertEquals(110, displayed.block)
            assertTrue(displayed.edited)
            assertEquals(setOf(removed.text("id")), synced.book.deletedFlightIDs())
        }
    }

    @Test fun reviewingDuplicateFlightsKeepsTheChosenRecordAcrossBackupAndSync() {
        val start = LocalDate.of(2025, 9, 13).apple()
        fun sector(number: String, offset: Long, registration: String) = sample(number).raw.apply {
            remove("loggedBlock")
            put("offBlock", start + offset).put("onBlock", start + offset + 6000)
            put("registration", registration)
        }
        val original = sector("JQ526", 0, "VH-ABC")
        val preferred = sector("JQ526H", 420, "VH-XYZ")
        val separate = sector("JQ526", 8100, "VH-ABC")
        val stale = emptyBook().put("flights", JSONArray(listOf(original, preferred, separate)))

        val duplicates = duplicateFlights(effectiveEntries(stale)) { it }
        val pair = duplicates.single()
        val resolved = resolveDuplicateFlight(stale, pair, preferred.text("id"))
        val restored = validatedBackup(JSONObject(backup(resolved).toString()))
        val preEdit = preferred.copy().put("registration", "VH-OLD")
        val roster = editBook(stale, listOf(Entry(false, preEdit)), updateExisting = true)
        val synced = reconcileWebRecords(restored, roster)
        assertTrue(synced.conflicts.isEmpty())
        val current = effectiveEntries(synced.book)
        assertEquals(setOf(preferred.text("id"), separate.text("id")), current.map(Entry::id).toSet())
        assertEquals("VH-XYZ", current.first { it.id == preferred.text("id") }.registration)
        assertTrue(duplicateFlights(current) { it }.isEmpty())
        assertTrue(synced.book.list("flightCorrections").any { it.text("discardedDuplicateID") == original.text("id") })

        val opposite = resolveDuplicateFlight(stale, pair, original.text("id"))
        assertTrue(runCatching { reconcileWebRecords(resolved, opposite) }.isFailure)
    }

    @Test fun rosterReplacementAndExclusionKeepTheOriginalAndSurviveLinkedSync() {
        val initial = sample("JQ526")
        val sourceID = "20344|JQ526|SYD|MEL|0"
        val saved = initial.copy(raw = initial.raw.copy().put("details", initial.details.copy()
            .put("cwpSourceFlightID", sourceID).put("remarks", "Recorded by pilot")))
        val stale = editBook(emptyBook(), listOf(saved), updateExisting = false)
        val queued = recordFlightRosterAction(stale, saved, FlightRosterAction.REQUESTED)
        assertEquals(setOf(saved.id), queued.pendingRosterReplacementIDs())
        assertTrue(effectiveEntries(queued).single().raw.same(saved.raw))

        val source = saved.copy(raw = saved.raw.copy().put("id", sourceID).put("aircraftType", "A321 NEO"))
        val replaced = RosterReplacement(saved, source).replacement()
        val corrected = recordFlightRosterAction(queued, replaced, FlightRosterAction.REPLACED)
        assertTrue(corrected.pendingRosterReplacementIDs().isEmpty())
        assertEquals("A321 NEO", effectiveEntries(corrected).single().type)
        assertEquals("Recorded by pilot", effectiveEntries(corrected).single().details.text("remarks"))
        assertTrue(corrected.list("flights").single().same(saved.raw))

        val excluded = recordFlightRosterAction(corrected, replaced, FlightRosterAction.EXCLUDED)
        assertEquals(setOf(saved.id, sourceID), excluded.excludedFlightIDs())
        assertTrue(effectiveEntries(excluded).isEmpty())
        val restored = recordFlightRosterAction(excluded, replaced, FlightRosterAction.RESTORED)
        assertTrue(restored.excludedFlightIDs().isEmpty())
        val result = reconcileWebRecords(snapshot(restored), snapshot(excluded))
        assertTrue(result.conflicts.isEmpty())
        assertEquals("A321 NEO", effectiveEntries(result.book).single().type)
        assertTrue(result.book.excludedFlightIDs().isEmpty())
    }

    @Test fun aircraftHistoryDoesNotMatchFlightNumbers() {
        val flight = sample("JQ526H")
        val unregistered = flight.copy(raw = flight.raw.copy().apply { remove("registration") })
        val date = LocalDate.of(2025, 9, 16)
        val history = FlightAircraftHistory(listOf(flight, unregistered))

        assertEquals(flight.type, history.typeForRegistration("VH-ABC", date))
        assertNull(history.typeForRegistration("JQ526H", date))
        assertNull(history.typeForRegistration("JQ526", date))
        assertNull(history.typeForRegistration("JST0526", date))
        assertNull(history.typeForRegistration("", date))
    }

    @Test fun registrationAircraftHistoryFindsTheLatestRecordedType() {
        val earlier = sample("").let { entry -> entry.copy(raw = entry.raw.copy().put("registration", "VH-ABC")) }
        val later = earlier.copy(raw = earlier.raw.copy().put("registration", "VHVBC").put("aircraftType", "A321 NEO")
            .put("loggedBlock", json("date" to LocalDate.of(2025, 9, 17).apple(), "minutes" to 100)))
        val newer = earlier.copy(raw = earlier.raw.copy().put("registration", "VHABC").put("aircraftType", "A320 NEO")
            .put("loggedBlock", json("date" to LocalDate.of(2025, 9, 18).apple(), "minutes" to 100)))
        val history = FlightAircraftHistory(listOf(earlier, later, newer))
        assertEquals("A320 CEO", history.typeForRegistration(" vh abc ", LocalDate.of(2025, 9, 17)))
        assertEquals("A320 NEO", history.typeForRegistration("vh-abc", LocalDate.of(2025, 9, 18)))
        assertEquals("A321 NEO", history.typeForRegistration("VH-VBC", LocalDate.of(2025, 9, 18)))
        assertNull(history.typeForRegistration("VH-ZQZ", LocalDate.of(2025, 9, 18)))
        assertNull(history.typeForRegistration("VH-", LocalDate.of(2025, 9, 18)))
    }

    @Test fun flightEditorInfersArrivalFromBlockTimes() {
        val flight = sample().web().put("date", "2025-12-31").put("timing", "times")
            .put("offTime", "21:00").put("onTime", "23:00")
        val day = LocalDate.of(2025, 12, 31)
        val sameDay = flight.asNative()
        assertEquals(day.atClock("23:00"), sameDay.on)
        assertEquals(120, sameDay.block)

        flight.put("offTime", "23:00").put("onTime", "01:00")
        val overnight = flight.asNative()
        val nextDay = day.plusDays(1)
        assertEquals(nextDay.atClock("01:00"), overnight.on)
        assertEquals(120, overnight.block)

        val existing = flight.put("onTime", "23:00").put("arrivalDate", nextDay.toString()).asNative()
        flight.remove("arrivalDate")
        assertEquals(existing.on, flight.asNative(existing).on)
        assertTrue(runCatching { flight.asNative() }.isFailure)
    }

    @Test fun sharedCareerAppliesOnlyToUneditedProgression() {
        val joined = LocalDate.of(2014, 1, 1)
        val birthday = LocalDate.of(1980, 1, 1).apple()
        val book = emptyBook().put("profile", json("fullName" to "Local Pilot", "dateOfBirth" to birthday))
        val remote = json("career" to json("fullName" to "Shared Pilot", "dateOfBirth" to "1981-02-01T00:00:00Z",
            "companyHistory" to json("joinedOn" to "2014-01-01T00:00:00Z", "joinedFleet" to "Boeing",
                "training" to JSONArray(), "confirmedComplete" to true)))
        val initial = applyLinkedCareer(book, remote)
        val profile = initial.getJSONObject("profile")
        assertEquals("Local Pilot", profile.text("fullName"))
        assertEquals(birthday, profile.getDouble("dateOfBirth"), 0.0)
        assertEquals(joined.apple(), profile.objectValue("companyHistory").getDouble("joinedOn"), 0.0)
        assertTrue(profile.objectValue("companyHistory").getBoolean("confirmedComplete"))
        assertEquals("1980-01-01T00:00:00Z", linkedCareerPayload(profile)!!.text("dateOfBirth"))
        val update = remote.copy()
        update.objectValue("career").objectValue("companyHistory").put("confirmedComplete", false)
        val refreshed = applyLinkedCareer(initial, update)
        assertFalse(refreshed.objectValue("profile").objectValue("companyHistory").getBoolean("confirmedComplete"))
        val manual = initial.copy()
        manual.objectValue("profile").objectValue("companyHistory").put("joinedFleet", "Airbus")
        assertTrue(applyLinkedCareer(manual, update).same(manual))
    }

    @Test fun approvedProfileFillsMissingBirthDateWithoutRequiringCareerHistory() {
        val shared = json("career" to json("fullName" to "Fixture Pilot", "dateOfBirth" to "1984-02-29T00:00:00Z"))
        val book = emptyBook().put("profile", json("fullName" to "Local Pilot"))
        val filled = applyLinkedCareer(book, shared).getJSONObject("profile")
        assertEquals("Local Pilot", filled.text("fullName"))
        assertEquals(LocalDate.of(1984, 2, 29).apple(), filled.getDouble("dateOfBirth"), 0.0)
        assertTrue(filled.isNull("companyHistory"))
        val received = applyLinkedCareer(emptyBook(), shared).getJSONObject("profile")
        assertEquals("Fixture Pilot", received.text("fullName"))
        assertEquals("1984-02-29T00:00:00Z", linkedCareerPayload(received)!!.text("dateOfBirth"))
    }

    @Test fun linkedOpeningTotalsAreAppliedOnceAndExcludedFromTheRollingPeriod() {
        val local = emptyBook()
        val opening = json("source" to "Previous logbook", "aircraft" to JSONArray(listOf(
            json("type" to "C152", "engine" to "single", "instrumentMinutes" to 12, "credits" to JSONArray(listOf(
                json("capacity" to "pic", "dayMinutes" to 600, "nightMinutes" to 30)
            )))
        )), "simulators" to JSONArray(listOf(json("type" to "Training simulator", "minutes" to 90))))
        val remote = snapshot(local).put("openingBalance", opening)
        val first = applyWebRecords(local, reconcileWebRecords(snapshot(local), remote).book)
        val repeated = applyWebRecords(first, reconcileWebRecords(snapshot(first), remote).book)
        assertEquals(600, balance(repeated, Period()).day)
        assertEquals(30, balance(repeated, Period()).night)
        assertEquals(90, balance(repeated, Period()).sim)
        assertTrue(reconcileWebRecords(snapshot(first), snapshot(local)).book.optJSONObject("openingBalance").same(opening))
        val different = remote.copy()
        different.getJSONObject("openingBalance").getJSONArray("simulators").getJSONObject(0).put("minutes", 100)
        assertTrue(runCatching { reconcileWebRecords(snapshot(first), different) }.isFailure)

        val period = Period("Last 6 months")
        val today = LocalDate.of(2026, 12, 9)
        assertTrue(period.accepts(LocalDate.of(2026, 6, 9), today))
        assertTrue(period.accepts(today, today))
        assertFalse(period.accepts(LocalDate.of(2026, 6, 8), today))
        assertFalse(period.accepts(today.plusDays(1), today))
        assertFalse(period.accepts(null, today))
        assertEquals(0, balance(repeated, period).day)
        assertEquals(0, balance(repeated, period).sim)
    }

    @Test fun nativeFormatPreservesCorrectionsAndResolvesConflicts() {
        val original = sample()
        val baseline = editBook(emptyBook(), listOf(original), false)
        val local = editBook(baseline, listOf(original.copy(raw = original.raw.copy().put("number", "JQ521"))), true)
        val remote = editBook(baseline, listOf(original.copy(raw = original.raw.copy().put("number", "JQ522"))), true)
        val conflict = reconcile(snapshot(local), snapshot(remote))
        assertEquals(1, conflict.conflicts.size)
        assertEquals(100, conflict.conflicts.first().local.block)
        assertEquals(25, conflict.conflicts.first().local.night)
        val selected = reconcile(snapshot(local), snapshot(remote), mapOf(original.key to true))
        assertTrue(selected.conflicts.isEmpty())
        assertEquals("JQ521", effectiveEntries(selected.book).single().number)
        assertEquals(3, selected.book.list("flightCorrections").size)
        assertTrue(validatedBackup(backup(selected.book)).same(selected.book))
        val serverShape = baseline.copy()
        val item = serverShape.list("flights").first()
        item.put("onBlock", JSONObject.NULL)
        assertTrue(reconcile(snapshot(baseline), snapshot(serverShape)).conflicts.isEmpty())
    }

    @Test fun cloudEnvelopeRoundTripsAndRejectsWrongKey() {
        val book = editBook(emptyBook(), listOf(sample()), false)
        val key = CloudKey.fresh()
        val payload = json("version" to 1, "logbook" to backup(book), "preferences" to json("nightMode" to true, "usesCirium" to false))
        val encrypted = key.seal(payload)
        assertTrue(encrypted.size < payload.toString().toByteArray().size)
        assertTrue(CloudKey.read(key.code).open(encrypted).same(payload))
        assertFalse(runCatching { CloudKey.fresh().open(encrypted) }.isSuccess)
    }

    @Test fun backupCooldownCarriesServerRetryTime() {
        val retryAt = java.time.Instant.parse("2026-12-20T08:00:00Z")
        val transport = object : Transport() {
            override fun call(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                              limit: Int, timeout: Int, prefixOnly: Boolean): Reply =
                Reply(429, json("error" to "backup_interval", "retryAt" to retryAt.toString()).toString().toByteArray())
        }
        val error = runCatching { CloudApi(transport).upload(CloudKey.fresh(), json("version" to 1)) }.exceptionOrNull()
        assertTrue(error is CloudBackupLimit)
        assertEquals(retryAt, (error as CloudBackupLimit).retryAt)
    }

    @Test fun opensSwiftCryptoKitBackupAndReadsRegistrationArchive() {
        // Deterministic fixture produced by Swift CryptoKit with the same labels and envelope as iOS.
        val recovery = "JL1-00010203-04050607-08090A0B-0C0D0E0F-10111213-14151617-18191A1B-1C1D1E1F"
        val legacyKey = CloudKey.read(recovery)
        val compact = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        assertEquals(compact, legacyKey.code)
        val key = CloudKey.read(compact.chunked(15).joinToString("\n"))
        assertEquals(legacyKey.bearer, key.bearer)
        assertEquals(compact, CloudKey.read(key.storedCode).code)
        assertFalse(runCatching { CloudKey.read(compact.take(10)) }.isSuccess)
        assertFalse(runCatching { CloudKey.read(compact.dropLast(1) + "9") }.isSuccess)
        assertEquals("1f520f17c044d400a91090bbb2793590e8b417ca58df1825a31a85c5a993cff8", key.bearer)
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val encrypted = testContext.assets.open("swift-cloud-backup.bin").use { it.readBytes() }
        val snapshot = key.open(encrypted)
        val compressed = testContext.assets.open("swift-compressed-cloud-backup.bin").use { it.readBytes() }
        assertTrue(compressed.size < encrypted.size)
        assertTrue(key.open(compressed).same(snapshot))
        val androidBackup = key.seal(snapshot)
        assertTrue(androidBackup.size < encrypted.size)
        assertTrue(key.open(androidBackup).same(snapshot))
        assertTrue(snapshot.getJSONObject("preferences").getBoolean("nightMode"))
        val archive = android.util.Base64.decode(snapshot.getString("registrationArchive"), android.util.Base64.DEFAULT)
        validateRegistrationBackup(archive)
        val flight = readMovements(archive).single()
        assertEquals("JQ520", flight.number)
        assertEquals("VH-ABC", flight.registration)
    }

    @Test fun matchesBundledTimedHistoryAndDiversionSuffix() {
        fun sector(id: String, number: String, origin: String, destination: String, off: String, on: String) =
            sample(number).let { entry ->
                entry.copy(raw = entry.raw.copy().put("id", id).put("origin", origin).put("destination", destination)
                    .put("offBlock", java.time.Instant.parse(off).apple()).put("onBlock", java.time.Instant.parse(on).apple())
                    .put("registration", "").apply { remove("loggedBlock") })
            }
        val dated = sector("first", "JQ0564", "MEL", "BNE", "2023-02-16T00:25:00Z", "2023-02-16T02:35:00Z")
        val wrongRoute = sector("second", "JQ564", "MEL", "SYD", "2023-02-16T00:25:00Z", "2023-02-16T02:35:00Z")
        val lookup = RegistrationLookup(context)
        assertEquals("VH-VQE", lookup.historical(listOf(dated, wrongRoute), emptyList()).single().registration)
        val diverted = sector("third", "JQ526H", "MEL", "MEL", "2026-07-02T11:59:00Z", "2026-07-02T12:10:00Z")
        val domestic = Movement("JQ526", "VH-VQE", java.time.Instant.parse("2026-07-02T12:02:00Z"), null, "YMML", "YSSY")
        assertEquals("VH-VQE", lookup.local(listOf(diverted), listOf(domestic)).single().registration)
        val afterTheDiversion = domestic.copy(departure = java.time.Instant.parse("2026-07-02T12:19:00Z"))
        assertEquals("VH-VQE", lookup.local(listOf(diverted), listOf(afterTheDiversion)).single().registration)
        assertTrue(lookup.local(listOf(diverted), listOf(domestic.copy(number = "JST526H"))).isEmpty())
        assertTrue(lookup.local(listOf(diverted), listOf(domestic.copy(origin = "YSSY"))).isEmpty())
        assertTrue(lookup.local(listOf(diverted), listOf(domestic.copy(departure = domestic.departure.plusSeconds(86400)))).isEmpty())
        assertTrue(lookup.local(listOf(diverted), listOf(domestic, domestic.copy(registration = "VH-XYZ"))).isEmpty())
    }

    @Test fun publicArchiveChecksPaginationAndMatchesBaseNumberAndDeparture() {
        val start = java.time.Instant.parse("2026-11-22T00:10:00Z")
        val flight = sample("JQ526H").let { entry -> entry.copy(raw = entry.raw.copy().put("registration", "")
            .put("offBlock", start.apple()).put("onBlock", start.plusSeconds(6000).apple()).apply { remove("loggedBlock") }) }
        var pages = 0
        val stub = object : Transport() {
            override fun call(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                              limit: Int, timeout: Int, prefixOnly: Boolean): Reply {
                val uri = java.net.URI(url)
                assertEquals("adsb.aero", uri.host)
                if (method == "GET") {
                    assertEquals("/api/v1/data-range", uri.path)
                    return Reply(200, """{"first_date":"2023-02-16","last_date":"2026-11-28"}""".toByteArray())
                }
                assertEquals("/api/v1/query", uri.path)
                val query = JSONObject(requireNotNull(body).toString(Charsets.UTF_8))
                assertTrue(query.objectValue("match").list("or").any { it.text("callsign_prefix") == "JST526" })
                val row = json("callsign" to "JST526", "registration" to "VH-ABC", "start_ts" to "2026-11-22T00:22:00Z",
                    "end_ts" to "2026-11-22T01:46:00Z", "start_airport_ident" to "YSSY",
                    "end_airport_ident" to "YMML", "requires_arrival_match" to true)
                val page = if (pages++ == 0) {
                    assertTrue(query.isNull("cursor"))
                    json("flights" to JSONArray(listOf(row.copy().put("end_airport_ident", "YBBN"))), "cursor" to "next-fixture-page")
                } else {
                    assertEquals("next-fixture-page", query.text("cursor"))
                    json("flights" to JSONArray(listOf(row)))
                }
                return Reply(200, page.toString().toByteArray())
            }
        }
        val result = RegistrationLookup(context, stub).openArchive(listOf(flight), emptyList())
        assertEquals(2, pages)
        assertEquals("VH-ABC", result.single().registration)
    }

    @Test fun newRosterImportChecksPublicTracksForRecentMissingRegistrations() {
        val start = java.time.Instant.parse("2026-11-22T00:10:00Z")
        fun sector(number: String, time: java.time.Instant) = sample(number).let { entry ->
            entry.copy(raw = entry.raw.copy().put("registration", "").put("offBlock", time.apple())
                .put("onBlock", time.plusSeconds(6000).apple()).apply { remove("loggedBlock") })
        }
        val recent = sector("JQ526H", start)
        val older = sector("JQ518", java.time.Instant.parse("2024-11-06T00:10:00Z")).let {
            it.copy(raw = it.raw.copy().put("origin", "PER"))
        }
        var queries = 0
        val transport = object : Transport() {
            override fun call(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                              limit: Int, timeout: Int, prefixOnly: Boolean): Reply {
                if (method == "GET") {
                    return Reply(200, """{"first_date":"2025-06-11","last_date":"2026-11-28"}""".toByteArray())
                }
                queries++
                val prefixes = JSONObject(requireNotNull(body).toString(Charsets.UTF_8))
                    .objectValue("match").list("or").map { it.text("callsign_prefix") }
                assertTrue("JST526" in prefixes)
                assertFalse(prefixes.any { it.endsWith("518") })
                val actual = json("callsign" to "JST526", "registration" to "VH-ABC", "start_ts" to "2026-11-22T00:22:00Z",
                    "end_ts" to "2026-11-22T01:46:00Z", "start_airport_ident" to "YSSY",
                    "end_airport_ident" to "YMML", "requires_arrival_match" to true)
                val other = actual.copy().put("registration", "VH-XYZ").put("start_airport_ident", "YBBN")
                return Reply(200, json("flights" to JSONArray(listOf(other, actual))).toString().toByteArray())
            }
        }
        val lookup = RegistrationLookup(context, transport)
        val flights = listOf(recent, older)
        assertTrue(lookup.historical(flights, emptyList()).isEmpty())
        val matched = lookup.rosterImport(emptyList(), emptyList(), flights, setOf(start.day()), now = start.plusSeconds(86_400))
        assertEquals(1, queries)
        assertEquals(recent.id, matched.single().id)
        assertEquals("VH-ABC", matched.single().registration)
    }

    @Test fun rosterRegistrationRetriesSavedFlightsAndUsesArrivalForARegionalTrack() {
        val off = java.time.Instant.parse("2026-12-12T05:52:00Z")
        val on = java.time.Instant.parse("2026-12-12T07:00:00Z")
        val template = sample("JQ524")
        val flight = template.copy(raw = template.raw.copy().put("origin", "MEL").put("destination", "SYD")
            .put("registration", "").put("offBlock", off.apple()).put("onBlock", on.apple()).apply { remove("loggedBlock") })
        var sydneyRequests = 0
        val publicTracks = object : Transport() {
            override fun call(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                              limit: Int, timeout: Int, prefixOnly: Boolean): Reply {
                if (java.net.URI(url).host == "adsb.aero") return Reply(503, ByteArray(0))
                assertEquals("adsb.16right.com", java.net.URI(url).host)
                sydneyRequests++
                fun track(marks: String, destination: String) = listOf("", marks,
                    "12/12/2026 17:25:16", "12/12/2026 18:00:45", "JST524", "", "", "", "", "",
                    "<span>YMML</span> - <span>$destination</span>")
                return Reply(200, JSONArray(listOf(track("VH-ABC", "YSSY"), track("VH-XYZ", "YBBN")))
                    .toString().toByteArray())
            }
        }
        val fixtureCache = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "roster-registration").toFile()
        val fixtureContext = object : ContextWrapper(context) {
            override fun getCacheDir() = fixtureCache
        }
        val lookup = RegistrationLookup(fixtureContext, publicTracks)
        val aucklandDeparture = java.time.Instant.parse("2026-12-11T12:30:00Z")
        val earlyFlight = flight.copy(raw = flight.raw.copy().put("origin", "NZAA").put("offBlock", aucklandDeparture.apple()))
        assertEquals(off.day(), lookup.rosterDate(earlyFlight))
        val previousDay = off.minusSeconds(86_400)
        val boundary = flight.copy(raw = flight.raw.copy().put("id", "outside-roster-day")
            .put("offBlock", previousDay.apple()).put("onBlock", on.minusSeconds(86_400).apple()))
        val outsideEvidence = Movement("JQ524", "VH-OUT", previousDay, on.minusSeconds(86_400), "YMML", "YSSY")
        val sourceWithDifferentTimes = flight.copy(raw = flight.raw.copy()
            .put("offBlock", off.minusSeconds(3600).apple()).put("onBlock", on.minusSeconds(3600).apple()))
        val matches = try {
            lookup.rosterImport(listOf(flight, boundary), listOf(outsideEvidence),
                listOf(sourceWithDifferentTimes), setOf(off.day()), now = on.plusSeconds(20 * 86_400))
        } finally {
            fixtureCache.deleteRecursively()
        }
        assertEquals(1, sydneyRequests)
        assertEquals("VH-ABC", matches.single().registration)

        val original = editBook(emptyBook(), listOf(flight), updateExisting = false)
        val pilotEdit = flight.copy(raw = flight.raw.copy().put("details", flight.details.copy().put("remarks", "Keep this note")))
        val corrected = editBook(original, listOf(pilotEdit), updateExisting = true, userEdited = true)
        val (updated, count) = applyRegistrationMatches(corrected, matches)
        val saved = effectiveEntries(updated).single()
        assertEquals(1, count)
        assertEquals("VH-ABC", saved.registration)
        assertEquals("Keep this note", saved.details.text("remarks"))
        assertEquals(off, saved.off)
        assertEquals(on, saved.on)
        assertEquals(0, applyRegistrationMatches(updated, matches).second)
        val changed = corrected.copy().apply {
            getJSONArray("flightCorrections").put(correction(pilotEdit.raw.copy().put("offBlock", off.plusSeconds(60).apple()),
                userEdited = true))
        }
        assertEquals(0, applyRegistrationMatches(changed, matches).second)
    }

    @Test fun usesLegacyHistoricalSourcesOnlyWithCorroboratedEvidence() {
        val testCache = java.io.File.createTempFile("jlogbook-history", ".cache", context.cacheDir)
        assertTrue(testCache.delete() && testCache.mkdir())
        try {
            val localContext = object : android.content.ContextWrapper(context) {
                override fun getCacheDir() = testCache
            }
            var calls = 0
            val stub = object : Transport() {
                override fun call(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                                  limit: Int, timeout: Int, prefixOnly: Boolean): Reply {
                    calls++
                    val request = java.net.URI(url)
                    val payload = when (request.host) {
                        "www.acarsd.org" -> {
                            assertEquals("GET", method)
                            val filters = request.query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                            assertEquals("JQ0520", filters["flight"])
                            """<span>FLT JQ0520</span><span>FROM ${filters["from"]}</span><span>TO ${filters["to"]}</span>
                                <h2>1 message on this page</h2><table><tbody><tr>
                                <td><a href="database-search.php?id=4">2021-08-03 02:41:00</a></td>
                                <td>VH-ABC</td><td>JQ0520</td><td></td><td></td><td>YSSY-YMML</td><td>3L</td>
                                </tr></tbody></table>""".trimIndent()
                        }
                        "adsb.16right.com" -> {
                            assertEquals("POST", method)
                            assertTrue(requireNotNull(body).toString(Charsets.UTF_8).contains("03%2F08%2F2021"))
                            JSONArray(listOf(JSONArray(listOf("", "VH-XYZ", "03/08/2021 12:37:00", "03/08/2021 13:44:00",
                                "JST520", "", "", "", "", "", "<span>YSSY</span> - <span>YMML</span>")))).toString()
                        }
                        else -> throw AssertionError("Unexpected live archive in instrumented test.")
                    }
                    return Reply(200, payload.toByteArray())
                }
            }
            val start = java.time.Instant.parse("2021-08-03T02:30:00Z")
            val flight = sample().let { entry -> entry.copy(raw = entry.raw.copy().put("registration", "")
                .put("offBlock", start.apple()).put("onBlock", start.plusSeconds(6000).apple()).apply { remove("loggedBlock") }) }
            val source = OpenRegistrationHistory(localContext, stub)
            val lookup = RegistrationLookup(localContext)
            assertEquals("VH-ABC", source.acars(listOf(flight), lookup::airport).single().registration)
            val otherRoute = flight.copy(raw = flight.raw.copy().put("destination", "BNE"))
            assertEquals("VH-ABC", source.acars(listOf(otherRoute), lookup::airport).single().registration)
            val wrongDeparture = flight.copy(raw = flight.raw.copy().put("origin", "BNE"))
            assertTrue(source.acars(listOf(wrongDeparture), lookup::airport).isEmpty())
            assertEquals("VH-XYZ", lookup.local(listOf(flight), source.sixteenRight(listOf(flight))).single().registration)
            assertEquals(2, calls)
        } finally { testCache.deleteRecursively() }
    }

    @Test fun infersTheSameAircraftInEitherDirectionAtAnOutportAndOnAMatchingMainPortReturn() {
        val originTime = java.time.Instant.parse("2026-01-06T02:00:00Z")
        fun sector(id: String, origin: String, destination: String, hours: Long, registration: String, type: String = "A320 CEO") =
            sample().let { entry -> entry.copy(raw = entry.raw.copy().put("id", id).put("registration", registration)
                .put("aircraftType", type).put("origin", origin).put("destination", destination)
                .put("offBlock", originTime.plusSeconds(hours * 3600).apple())
                .put("onBlock", originTime.plusSeconds((hours + 1) * 3600).apple())) }
        val outbound = sector("out", "SYD", "AYE", 0, "")
        val inbound = sector("in", "AYE", "SYD", 2, "VH-VFO")
        assertEquals("VH-VFO", inferRegistrations(listOf(outbound, inbound), emptyList()).first().registration)
        val mainOutbound = sector("main-out", "SYD", "MEL", 0, "VH-VFO")
        val mainInbound = sector("main-in", "MEL", "SYD", 2, "")
        assertEquals("VH-VFO", inferRegistrations(listOf(mainOutbound, mainInbound), emptyList()).last().registration)
        val differentType = sector("main-in", "MEL", "SYD", 2, "", "A320 NEO")
        assertEquals("", inferRegistrations(listOf(mainOutbound, differentType), emptyList()).last().registration)
    }

    @Test fun rendersMultipagePaperLogbook() {
        val rows = List(48) { i -> sample("JQ${500 + i}") }
        val bytes = pdfExport(rows, json("fullName" to "Test Pilot"), null)
        val paper = java.io.File.createTempFile("jlogbook-print", ".pdf", context.cacheDir)
        try {
            paper.writeBytes(bytes)
            android.os.ParcelFileDescriptor.open(paper, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                android.graphics.pdf.PdfRenderer(descriptor).use { renderer ->
                    assertTrue(renderer.pageCount > 1)
                    renderer.openPage(0).use { page ->
                        assertEquals(842, page.width)
                        assertEquals(595, page.height)
                        val bitmap = android.graphics.Bitmap.createBitmap(page.width, page.height, android.graphics.Bitmap.Config.ARGB_8888)
                        try {
                            page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            assertNotEquals(bitmap.getPixel(0, 0), bitmap.getPixel(45, 50))
                        } finally { bitmap.recycle() }
                    }
                }
            }
        } finally { paper.delete() }
    }

    @Test fun parsesRevisionAcrossMidnightWithSameFlight() {
        val columns = listOf("Activity", "Checkin", "Start", "Dep", "Arr", "End", "Checkout", "AcType", "AcVersion", "DD", "Cat", "Activity Note")
        val previous = listOf("JQ520", "", "13SEP26 23:45", "SYD", "MEL", "14SEP26 00:30", "", "320", "32N", "I", "FO", "")
        val revised = previous.toMutableList().apply { this[2] = "14SEP26 00:15"; this[9] = "MF" }
        fun row(cells: List<String>) = cells.joinToString(separator = "", prefix = "<tr>", postfix = "</tr>") { "<td>$it</td>" }
        val html = "<h1>Roster revision</h1><p>Time mode: Local</p><table>" + row(listOf("Previous Roster")) +
            row(columns) + row(previous) + row(listOf("New Roster")) + row(listOf("") + columns) + row(listOf("") + revised) + "</table>"
        val preview = parseRevision(html)
        assertEquals("Local", preview.timeMode)
        val change = requireNotNull(preview.changes).single()
        assertEquals(listOf("Start", "DD"), change.fields)
        assertEquals(LocalDate.of(2026, 9, 14), change.new?.day)
    }

    @Test fun cwpDirectSyncShowsRevisionBeforeRequestingReports() {
        val loginPath = "/CWP_WA/CWPLogin.aspx"
        val revisionPath = "/CWP_WA/CWP_Revision.aspx"
        val requests = mutableListOf<Pair<String, String>>()
        val stub = object : Transport() {
            override fun call(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                              limit: Int, timeout: Int, prefixOnly: Boolean): Reply {
                val request = java.net.URI(url)
                assertEquals("roc.jetstar.com", request.host)
                assertEquals("https", request.scheme)
                requests += method to request.path
                return when (method to request.path) {
                    "GET" to loginPath -> Reply(200, """
                        <form><input name="__VIEWSTATE" type="hidden" value="synthetic"/>
                        <input name="_login:ctrlUserName"/><input name="_login:ctrlPassword"/>
                        <input name="_login:btnLogin" type="submit" value="Login"/></form>
                    """.trimIndent().toByteArray(), cookies = listOf("session=fixture; Path=/CWP_WA; Secure"))
                    "POST" to loginPath -> {
                        assertTrue(headers.values.any { it.contains("session=fixture") })
                        assertTrue(requireNotNull(body).toString(Charsets.UTF_8).contains("_login%3ActrlPassword=only-fixture"))
                        Reply(302, ByteArray(0), revisionPath)
                    }
                    "GET" to revisionPath -> Reply(200, "<h1>Roster revision</h1><p>Previous roster · New roster</p>".toByteArray())
                    else -> throw AssertionError("A roster report was requested while a revision was pending.")
                }
            }
        }
        val error = runCatching { CwpService(context, stub).download("fixture", "only-fixture", CwpRange.LATEST,
            null, false, JSONObject(), emptyList()) }.exceptionOrNull()
        assertTrue(error is CwpRevisionRequired)
        assertEquals(listOf("GET" to loginPath, "POST" to loginPath, "GET" to revisionPath), requests)
    }

    @Test fun combinedRosterRetriesSeventyTwoThenTwentyFourPeriodsAndKeepsVerifiedCoverage() {
        verifyCombinedRoster(partial = false)
    }

    @Test fun partialRosterRetriesOnlyTheMissingPeriodAndKeepsTwentyThree() {
        verifyCombinedRoster(partial = true)
    }

    private fun verifyCombinedRoster(partial: Boolean) {
        val firstMonth = LocalDate.of(2016, 1, 1)
        val periods = (0L until if (partial) 24L else 100L).map { firstMonth.plusMonths(it) }
        val basic = java.time.format.DateTimeFormatter.BASIC_ISO_DATE
        val printed = java.time.format.DateTimeFormatter.ofPattern("ddMMMyy", java.util.Locale.US)
        val requested = mutableListOf<Int>()
        val verified = mutableListOf<Int>()
        var logins = 0
        fun pdf(months: List<LocalDate>): ByteArray {
            val document = android.graphics.pdf.PdfDocument()
            val ink = android.graphics.Paint().apply { textSize = 8f }
            months.forEachIndexed { index, month ->
                val page = document.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(612, 792, index + 1).create())
                page.canvas.drawText("SYD", 40f, 57f, ink)
                page.canvas.drawText(month.format(printed).uppercase(java.util.Locale.US), 267f, 57f, ink)
                page.canvas.drawText("01" + month.dayOfWeek.name.take(3), 42f, 134f, ink)
                page.canvas.drawText("OFF", 114f, 134f, ink)
                document.finishPage(page)
            }
            return java.io.ByteArrayOutputStream().also { document.writeTo(it); document.close() }.toByteArray()
        }
        val login = "/CWP_WA/CWPLogin.aspx"
        val reports = "/CWP_WA/CWP_Reports.aspx"
        val form = """<form><input name="__VIEWSTATE" type="hidden" value="test"/>
            <input name="_login:ctrlUserName"/><input name="_login:ctrlPassword"/>
            <input name="_login:btnLogin" type="submit" value="Login"/></form>"""
        val selector = periods.joinToString("", "<select name='dropPerma'>", "</select>") {
            "<option value='${it.format(basic)}-${it.plusMonths(1).minusDays(1).format(basic)}'>Month</option>"
        }
        val transport = object : Transport() {
            override fun call(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                              limit: Int, timeout: Int, prefixOnly: Boolean): Reply {
                val request = java.net.URI(url)
                return when (request.path) {
                    login -> if (method == "POST") {
                        logins++
                        Reply(302, byteArrayOf(), reports)
                    } else Reply(200, form.toByteArray())
                    reports -> Reply(200, selector.toByteArray())
                    "/CWP_WA/CWP_MySettings.aspx" ->
                        Reply(200, "<table><tr><td>Roster time mode</td><td>UTC</td></tr></table>".toByteArray())
                    "/CWP_WA/CWP_Perma.aspx" -> Reply(200, byteArrayOf())
                    "/CWP_WA/CWP_WindowRosterPDF.aspx" -> {
                        val dates = request.query.substringAfter("RosterDate=").substringBefore('&').split('-')
                        val start = LocalDate.parse(dates.first(), basic)
                        val end = LocalDate.parse(dates.last(), basic)
                        val selected = periods.filter { it in start..end }
                        requested += selected.size
                        if (selected.size > 1) assertEquals(300_000, timeout)
                        when {
                            partial && selected.size == 1 -> Reply(404, byteArrayOf())
                            partial -> Reply(200, pdf(selected.filterNot { it == periods[10] }))
                            selected.size in listOf(100, 28) -> Reply(302, byteArrayOf(), login)
                            else -> Reply(200, pdf(selected))
                        }
                    }
                    else -> throw AssertionError("Unexpected fixture request")
                }
            }
        }
        val review = CwpService(context, transport).download("fixture", "test", CwpRange.ALL, null, false,
            JSONObject(), emptyList()) { it.section?.let { section -> verified += section.verified } }
        if (partial) {
            assertEquals(listOf(24, 1), requested)
            assertEquals((periods - periods[10]).toSet(), review.coveredRosterDates)
            assertEquals(listOf(periods[10] to periods[10].plusMonths(1).minusDays(1)), review.missingRosterPeriods)
        } else {
            assertEquals(listOf(100, 72, 28, 24, 4), requested)
            assertEquals(3, logins)
            assertEquals(periods.toSet(), review.coveredRosterDates)
            assertEquals(listOf(0, 72, 96, 100), verified.distinct())
            assertTrue(review.missingRosterPeriods.isEmpty())
        }
    }

    @Test fun combinedPdfReportsWaitsAndStopsAtTheDeadline() {
        val minutes = mutableListOf<Int>()
        val error = assertThrows(CwpError::class.java) {
            awaitCombinedRosterPdf(minuteMillis = 30, waiting = { minutes += it }) {
                Thread.sleep(5000)
            }
        }
        assertTrue(error.message.orEmpty().contains("five minutes"))
        assertEquals(listOf(0, 2, 3, 4), minutes)
    }

    @Test fun flightAwareFollowUpCountsOnlyEligibleSavedFlightDates() {
        val now = java.time.Instant.parse("2026-01-05T00:00:00Z")
        fun missing(id: String, date: String) = Entry(false, sample().raw.copy()
            .put("id", id).put("registration", "").put("loggedBlock", json("date" to LocalDate.parse(date).apple(), "minutes" to 60)))
        val older = (1..50).map { missing("older-$it", "2010-01-05") }
        val eligible = missing("eligible", "2017-09-30")
        val recent = missing("recent", "2026-01-04")
        val future = missing("future", "2026-01-06")
        val lookup = RegistrationLookup(context)
        assertNull(lookup.followUp(older + listOf(recent, future), now))
        assertEquals(FlightAwareFollowUp(51, 1), lookup.followUp(older + listOf(eligible, recent, future), now))
        assertEquals(FlightAwareFollowUp(51, 0), lookup.followUp(older + missing("older-51", "2006-01-05"), now))
    }

    @Test fun rosterOverlapKeepsImportedCreditAndAddsCrewWithoutDuplicatingEntry() {
        val existing = sample()
        val start = java.time.Instant.parse("2025-09-13T02:30:00Z")
        val source = existing.copy(raw = existing.raw.copy().put("id", "test-cwp-sector").put("origin", "YSSY")
            .put("destination", "YMML").put("registration", "VH-XYZ")
            .put("offBlock", start.apple()).put("onBlock", start.plusSeconds(6000).apple()).apply {
                remove("loggedBlock")
                put("details", existing.details.copy().put("operatingCrew", JSONArray(listOf("P. TEST", "S. TEST")))
                    .put("automaticCWPCapacity", "pic").put("pilotTimes",
                        json("capacities" to JSONArray().put("pic").put(json("minutes" to 100)))))
            })
        val positions = RegistrationLookup(context)
        val review = reconcileRosterImports(ImportReview(listOf(source), roster = true), listOf(existing), positions::airport)
        assertTrue(review.entries.isEmpty())
        val linked = applyRosterLink(existing, review.links.single().source, positions::airport)
        assertEquals(existing.id, linked.id)
        assertEquals("VH-ABC", linked.registration)
        assertEquals(100, linked.allocations.getValue("copilot").whole("minutes"))
        assertEquals(25, linked.night)
        assertEquals("test-cwp-sector", linked.details.text("cwpSourceFlightID"))
        assertEquals(listOf("P. TEST", "S. TEST"), linked.crew)
        assertEquals(start, linked.off)
        val duplicate = existing.copy(raw = existing.raw.copy().put("id", "other-existing-flight"))
        val ambiguous = reconcileRosterImports(ImportReview(listOf(source), roster = true), listOf(existing, duplicate), positions::airport)
        assertTrue(ambiguous.entries.isEmpty())
        assertTrue(ambiguous.links.isEmpty())
        assertEquals(1, ambiguous.warnings.size)
    }

    @Test fun externalImportAfterCwpFillsOnlyBlanksAndKeepsOneSector() {
        val start = Instant.parse("2025-03-04T11:00:00Z")
        val saved = Entry(false, sample().raw.copy().put("id", "20151|JQ520|SYD|MEL|0")
            .put("origin", "SYD").put("destination", "MEL")
            .put("offBlock", start.apple()).put("onBlock", start.plusSeconds(3600).apple())
            .put("details", json("picName" to "Saved Pilot", "remarks" to "Saved note")).put("registration", ""))
        val imported = saved.copy(raw = saved.raw.copy().put("id", uuid())
            .put("registration", "VH-VQG").put("details", json("picName" to "Export Pilot",
                "copilotName" to "New Copilot", "remarks" to "Export note")))
        val review = reconcileExternalImports(ImportReview(listOf(imported)), listOf(saved)) { it }
        assertTrue(review.entries.isEmpty())
        val link = review.externalLinks.single()
        val merged = saved.fillingImportedBlanks(link.source)
        assertEquals(saved.id, merged.id)
        assertEquals("VH-VQG", merged.registration)
        assertEquals("Saved Pilot", merged.pic)
        assertEquals("New Copilot", merged.copilot)
        assertEquals("Saved note", merged.details.text("remarks"))
    }

    @Test fun dynamicLogTenOffersDayNightAndCreditWithoutOverwritingRecordedFields() = runBlocking {
        val engine = withContext(Dispatchers.Main) { LocalInterchange(context) }
        val csv = """
            Date,Total Time,Night,PIC/P1 Crew,SIC/P2 Crew,Flight Number,From,To,Out,In,Aircraft ID,Aircraft Type
            2025-03-04,1:00,,Another Pilot,S. Jones,JQ501,SYD,MEL,1100,1200,VWQ,A321 NEO
            2025-03-05,1:00,0:00,S. Jones,Another Pilot,JQ502,MEL,SYD,1100,1200,VWQ,A321 NEO
        """.trimIndent()
        try {
            val review = withContext(Dispatchers.Main) { engine.import(csv.toByteArray(), emptyList()) }
            assertEquals("LogTen Dynamic Export", review.sourceFormat)
            assertEquals(2, review.entries.size)
            val first = review.entries[0]
            assertEquals(null, first.night)
            assertEquals(null, first.off)
            val proposal = requireNotNull(importCorrection(first, "Sam Jones", FlightLight(context)))
            assertTrue(proposal.needsUtc)
            assertEquals("copilot", proposal.credit)
            val corrected = requireNotNull(proposal.apply(aircraft = true, daylight = true, capacity = true, utc = true))
            assertEquals("A321 CEO", corrected.type)
            assertEquals("VH-VWQ", corrected.registration)
            assertEquals(60, corrected.allocations.getValue("copilot").whole("minutes"))
            assertEquals(60, corrected.night)
            assertEquals(Instant.parse("2025-03-04T11:00:00Z"), corrected.off)
            assertEquals(0, review.entries[1].night)
        } finally { withContext(Dispatchers.Main) { engine.close() } }
    }

    @Test fun logTenMixedRowPreservesBothFlightAndSimTime() = runBlocking {
        val data = ("flight_flightDate\taircraftType_type\tflight_from\tflight_to\tflight_totalTime\tflight_pic\tflight_night\tflight_simulator\tflight_key\n" +
            "2025-09-13\tA320\tSYD\tMEL\t1.5\t1.5\t0.5\t0.75\tfixture-1\n").toByteArray()
        withContext(Dispatchers.Main) {
            val engine = LocalInterchange(context)
            try {
                val review = engine.import(data, emptyList())
                val entry = review.entries.single()
                assertEquals(90, entry.block)
                assertEquals(30, entry.night)
                assertEquals(45, entry.details.objectValue("logTen").whole("simulatorMinutes"))
                val exported = engine.export(listOf(entry), true).toString(Charsets.UTF_8)
                assertTrue(exported.contains("flight_simulator"))
                assertTrue(exported.contains("0.750000"))
            } finally { engine.close() }
        }
    }

    @Test fun rosterPdfUsesPrintedDutyDatesAndIgnoresTheReportAppendix() {
        val pdf = android.graphics.pdf.PdfDocument()
        val ink = android.graphics.Paint().apply { textSize = 8f }

        fun page(pageNumber: Int, from: String, until: String, body: (android.graphics.Canvas) -> Unit) {
            val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(612, 792, pageNumber).create())
            val canvas = page.canvas
            canvas.drawText("12DEC25", 40f, 34f, ink)
            canvas.drawText("SYD", 40f, 57f, ink)
            canvas.drawText(from, 267f, 57f, ink)
            canvas.drawText("-", 303f, 57f, ink)
            canvas.drawText(until, 308f, 57f, ink)
            canvas.drawText("PILOT", 114f, 81f, ink)
            body(canvas)
            pdf.finishPage(page)
        }

        fun android.graphics.Canvas.row(y: Float, vararg cells: Pair<Float, String>) =
            cells.forEach { (x, value) -> drawText(value, x, y, ink) }

        page(1, "01DEC25", "31DEC25") { canvas ->
            canvas.row(134f, 42f to "30SUN", 114f to "OFF")
            canvas.row(150f, 42f to "01MON", 114f to "JQ764", 154f to "11:25", 181f to "SYD",
                216f to "12:32", 250f to "ADL", 282f to "14:09", 343f to "320")
            canvas.row(166f, 42f to "06SAT", 114f to "JQ766", 181f to "SYD", 216f to "17:21",
                250f to "ADL", 282f to "18:51", 343f to "320")
        }
        page(2, "01DEC25", "31DEC25") { canvas ->
            canvas.row(134f, 114f to "JQ769", 181f to "ADL", 216f to "19:34", 250f to "SYD", 282f to "21:55")
            canvas.row(150f, 42f to "12FRI", 114f to "JQ458", 181f to "SYD", 216f to "10:20",
                250f to "BNK", 282f to "11:36", 343f to "320")
            canvas.row(166f, 42f to "16TUE", 114f to "ADM", 154f to "09:00", 181f to "SYD",
                216f to "09:00", 250f to "SYD", 282f to "17:00", 312f to "17:00")
        }
        page(3, "01DEC25", "31DEC25") { canvas ->
            canvas.row(132f, 41f to "Crew onboard")
            canvas.row(148f, 114f to "JQ600", 181f to "SYD", 216f to "12:32", 250f to "MEL", 282f to "14:09")
        }
        page(4, "01DEC25", "31DEC25") { canvas ->
            canvas.row(134f, 114f to "JQ601", 181f to "SYD", 216f to "12:32", 250f to "MEL", 282f to "14:09")
        }
        page(5, "01JAN26", "31JAN26") { canvas ->
            canvas.row(134f, 42f to "01THU", 114f to "OFF")
        }

        val data = java.io.ByteArrayOutputStream().also { pdf.writeTo(it); pdf.close() }.toByteArray()
        val review = CwpService(context).readPdf(data, JSONObject(), emptyList(), CwpTimeMode.LOCAL)
        val expectedDays = listOf("2025-11-30", "2025-12-01", "2025-12-06", "2025-12-12", "2025-12-16", "2026-01-01")
        assertEquals(expectedDays, review.days.map { it.number("date")?.instant()?.day().toString() })
        val december = LocalDate.of(2025, 12, 1)
        val dates = mapOf("JQ764" to december, "JQ766" to december.plusDays(5),
            "JQ769" to december.plusDays(5), "JQ458" to december.plusDays(11))
        assertEquals(dates, review.entries.associate {
            it.number to LocalDate.ofEpochDay(it.id.substringBefore('|').toLong())
        })
        val earlySector = review.entries.single { it.number == "JQ458" }
        assertEquals(december.plusDays(10).atClock("23:20"), earlySector.off)
        val archiveActivities = review.days.flatMap { it.list("activities") }
        assertEquals(setOf("OFF", "JQ764", "JQ766", "JQ769", "JQ458", "ADM"),
            archiveActivities.map { it.text("code") }.toSet())
        val admin = archiveActivities.single { it.text("code") == "ADM" }
        assertEquals(admin.number("arrival"), admin.number("checkOut"))
        assertEquals(8 * 3600.0, requireNotNull(admin.number("checkOut")) - requireNotNull(admin.number("checkIn")), 0.0)
    }

    @Test fun utcClockModePreservesInstantsAndFlightIdentityAcrossLocalMidnight() {
        fun report(utc: Boolean, label: String? = null): ByteArray {
            val pdf = android.graphics.pdf.PdfDocument()
            val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(612, 792, 1).create())
            val ink = android.graphics.Paint().apply { textSize = 8f }
            fun row(y: Float, vararg cells: Pair<Float, String>) {
                cells.forEach { (x, value) -> page.canvas.drawText(value, x, y, ink) }
            }
            row(57f, 40f to "SYD", 267f to "01DEC25")
            label?.let { row(85f, 44f to it) }
            row(140f, 42f to if (utc) "12FRI" else "13SAT", 114f to "JQ612", 154f to if (utc) "20:00" else "07:00",
                181f to "AVV", 216f to if (utc) "21:00" else "08:00", 250f to "SYD", 282f to if (utc) "22:30" else "09:30",
                311f to if (utc) "23:00" else "10:00", 343f to "320")
            pdf.finishPage(page)
            return java.io.ByteArrayOutputStream().also { pdf.writeTo(it); pdf.close() }.toByteArray()
        }

        val service = CwpService(context)
        val profile = JSONObject()
        assertEquals(CwpTimeMode.UTC, cwpSettingsTimeMode(
            "<table><tr><td>Roster time mode</td><td>UTC</td><td>Edit</td></tr></table>"))
        assertEquals(CwpTimeMode.LOCAL, cwpSettingsTimeMode(
            "<table><tr><td><span>Roster time mode</span></td><td>Local</td></tr></table>"))
        assertNull(cwpSettingsTimeMode("<table><tr><td>Previous time mode</td><td>UTC</td></tr></table>"))
        assertThrows(CwpPdfTimeModeRequired::class.java) { service.readPdf(report(true), profile, emptyList()) }
        val utc = service.readPdf(report(true), profile, emptyList(), CwpTimeMode.UTC)
        val labeledUTC = service.readPdf(report(true, "Roster time mode: UTC"), profile, emptyList())
        val local = service.readPdf(report(false), profile, emptyList(), CwpTimeMode.LOCAL)
        val flight = utc.entries.single()
        assertEquals(java.time.Instant.parse("2025-12-12T21:00:00Z"), flight.off)
        assertEquals(java.time.Instant.parse("2025-12-12T22:30:00Z"), flight.on)
        assertEquals(flight.off, labeledUTC.entries.single().off)
        assertEquals(flight.off, local.entries.single().off)
        assertEquals(flight.id, local.entries.single().id)
        assertEquals(LocalDate.of(2025, 12, 12), utc.reportDates[flight.id])
        val row = utc.days.single().list("activities").single()
        assertEquals("utc", row.text("cwpTimeMode"))
        assertEquals(java.time.Instant.parse("2025-12-12T20:00:00Z"), row.number("checkIn")?.instant())
        assertEquals(java.time.Instant.parse("2025-12-12T23:00:00Z"), row.number("checkOut")?.instant())
    }

    @Test fun pdfReportImportsAnOperatingSectorAndSimulator() {
        val pdf = android.graphics.pdf.PdfDocument()
        val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(595, 842, 1).create())
        val ink = android.graphics.Paint().apply { textSize = 8f }
        listOf(40f to "SYD", 264f to "13SEP25").forEach { (x, value) -> page.canvas.drawText(value, x, 100f, ink) }
        fun draw(y: Float, vararg fields: Pair<Float, String>) = fields.forEach { (x, value) -> page.canvas.drawText(value, x, y, ink) }
        draw(140f, 34f to "13SAT", 108f to "JQ520", 154f to "0600", 179f to "SYD", 212f to "0700", 245f to "MEL",
            281f to "0830", 308f to "0900", 339f to "320")
        draw(159f, 34f to "14SUN", 72f to "T", 108f to "ETS", 179f to "MEL", 212f to "0700", 245f to "MEL", 281f to "1100")
        draw(178f, 34f to "15MON", 72f to "T", 108f to "A06", 179f to "MEL", 212f to "0700", 245f to "MEL", 281f to "1100")
        pdf.finishPage(page)
        val bytes = java.io.ByteArrayOutputStream().also { pdf.writeTo(it); pdf.close() }.toByteArray()
        val profile = json("fullName" to "Test Pilot", "companyHistory" to json("confirmedComplete" to true, "joinedFleet" to "Airbus",
            "joinedOn" to LocalDate.of(2019, 1, 1).apple(), "training" to JSONArray(listOf(json(
                "fleet" to "Airbus", "role" to "First Officer", "startedOn" to LocalDate.of(2019, 1, 1).apple())))))
        val review = CwpService(context).readPdf(bytes, profile, emptyList(), CwpTimeMode.LOCAL)
        assertEquals(3, review.days.size)
        val sector = review.entries.single { !it.simulator }
        assertEquals("JQ520", sector.number)
        assertEquals(90, sector.block)
        assertEquals(90, sector.allocations.getValue("copilot").whole("minutes"))
        val simulators = review.entries.filter { it.simulator }.associateBy { it.raw.text("rosterDutyCode") }
        assertEquals(240, simulators.getValue("ETS").block)
        assertEquals("", simulators.getValue("ETS").type)
        assertEquals(240, simulators.getValue("A06").block)
        assertEquals("A320 CEO", simulators.getValue("A06").type)
    }
}

@RunWith(AndroidJUnit4::class)
class PhoneScreens {
    @get:Rule val phone = createAndroidComposeRule<MainActivity>()

    @Test fun phoneNavigationAndPairingEntryPoint() {
        phone.onNodeWithText("JLogbook").assertIsDisplayed()
        phone.onNodeWithText("Add Flight").assertIsDisplayed()
        phone.onNodeWithText("Sync").performClick()
        phone.onNodeWithText("Finish setup to sync").assertIsDisplayed()
        phone.onNodeWithText("Cancel").performClick()
        phone.onNodeWithText("Graphs").performClick()
        phone.onNodeWithText("Aircraft").assertIsDisplayed()
        phone.onNodeWithText("Routes").performClick()
        phone.onNodeWithText("Find a route").assertIsDisplayed()
        phone.onNodeWithText("Settings").performClick()
        phone.onNodeWithText("Backup & Export").performClick()
        phone.onNodeWithText("Logbook backups").assertIsDisplayed()
        phone.onNodeWithText("Logbook export").assertIsDisplayed()
        phone.onNodeWithText("Connect iPad").performClick()
        phone.onNodeWithText("Start Sync from This Phone").assertIsDisplayed()
        phone.onNodeWithText("Connect to iPad Logbook").performClick()
        phone.onNodeWithText("Generate Linking Code").assertIsDisplayed()
    }
}

@RunWith(AndroidJUnit4::class)
class PairingIntegration {
    @Test fun androidClaimsOnlyApprovedBookAndExchangesRecordsWithPairedIpad() {
        val arguments = InstrumentationRegistry.getArguments()
        val port = arguments.getString("fixtureServerPort")?.toIntOrNull()
        val live = arguments.getString("livePairingSmoke") == "true"
        org.junit.Assume.assumeTrue("Enable an explicit disposable pairing fixture", (port != null) != live)
        val local = object : Transport() {
            override fun call(url: String, method: String, headers: Map<String, String>, body: ByteArray?,
                              limit: Int, timeout: Int, prefixOnly: Boolean): Reply {
                val root = java.net.URI(url)
                require(root.scheme == "https" && root.host == "jtools.com.au" && root.path == "/JLogbook/api.php")
                // Test-only bridge to the PHP fixture server. The production transport continues to require HTTPS.
                java.net.Socket("127.0.0.1", requireNotNull(port)).use { socket ->
                    socket.soTimeout = 8000
                    val output = socket.getOutputStream()
                    val request = buildString {
                        append("$method ${root.rawPath}?${root.rawQuery} HTTP/1.0\r\n")
                        append("Host: localhost\r\nConnection: close\r\n")
                        headers.forEach { (name, value) -> append("$name: $value\r\n") }
                        if (body != null) append("Content-Length: ${body.size}\r\n")
                        append("\r\n")
                    }
                    output.write(request.toByteArray())
                    body?.let { output.write(it) }
                    output.flush()
                    val response = socket.getInputStream().readBounded(limit + 16384).toString(Charsets.UTF_8)
                    val status = response.lineSequence().first().split(' ')[1].toInt()
                    return Reply(status, response.substringAfter("\r\n\r\n").toByteArray())
                }
            }
        }
        val web = if (live) WebApi() else WebApi(local)
        val owner = token()
        val android = token()
        val book = emptyBook()
        web.call("enable", owner, json("contents" to book))
        try {
            val draft = web.call("device-link-start", android, json("label" to "Android"))
            assertTrue(draft.text("code").matches(Regex("[0-9]{4}")))
            assertTrue(web.call("device-link-status", android).isNull("identifier"))
            assertEquals(409, (runCatching {
                web.call("device-link-finish", android, json("identifier" to book.text("identifier")))
            }.exceptionOrNull() as ServiceError).status)
            val request = web.call("device-link-preview", owner, json("code" to draft.text("code")))
            assertEquals("Android", request.text("label"))
            web.call("device-link-approve", owner, json("id" to request.text("id"), "label" to "iPad"))
            val status = web.call("device-link-status", android)
            assertEquals(book.text("identifier"), status.text("identifier"))
            assertTrue(web.call("device-link-finish", android, json("identifier" to status.text("identifier"))).optBoolean("linked"))
            val history = json("joinedOn" to "2014-01-01T00:00:00Z", "joinedFleet" to "Boeing", "confirmedComplete" to true,
                "training" to JSONArray(listOf(
                    json("id" to uuid(), "fleet" to "Boeing", "role" to "First Officer", "startedOn" to "2014-03-01T00:00:00Z"),
                    json("id" to uuid(), "fleet" to "Boeing", "role" to "Captain", "startedOn" to "2020-01-01T00:00:00Z",
                        "checkedToLineOn" to "2020-04-01T00:00:00Z"))))
            web.call("career-sync", owner, json("careerVersion" to 0, "career" to json("fullName" to "Fixture Pilot", "dateOfBirth" to "1984-02-29T00:00:00Z", "companyHistory" to history)))
            val receivedCareer = web.call("career-sync", android)
            val receivedProfile = applyLinkedCareer(book, receivedCareer).getJSONObject("profile")
            assertEquals("Fixture Pilot", receivedProfile.text("fullName"))
            assertEquals(LocalDate.of(1984, 2, 29).apple(), receivedProfile.getDouble("dateOfBirth"), 0.0)
            assertTrue(receivedProfile.objectValue("companyHistory").getBoolean("confirmedComplete"))
            assertEquals("Captain", receivedProfile.objectValue("companyHistory").list("training").last().text("role"))
            assertEquals(LocalDate.of(2020, 4, 1).apple(),
                receivedProfile.objectValue("companyHistory").list("training").last().getDouble("checkedToLineOn"), 0.0)
            val linked = web.call("download", android)
            val flight = json("kind" to "flight", "date" to "2025-09-13", "minutes" to 100, "number" to "JQ520",
                "origin" to "SYD", "destination" to "MEL", "aircraftType" to "A320", "registration" to "VH-ABC",
                "engineClass" to "multi", "conditions" to "day", "capacity" to "copilot").asNative()
            val updated = editBook(linked.getJSONObject("contents"), listOf(flight), false)
            web.call("publish", android, json("revision" to linked.getInt("revision"), "contents" to updated))
            val iPadBook = web.call("download", owner).getJSONObject("contents")
            assertEquals("JQ520", effectiveEntries(iPadBook).single().number)
            assertEquals(listOf("iPad", "Android"), web.call("devices-native", owner).list("devices").map { it.text("label") })
            val other = editBook(iPadBook, listOf(flight.copy(raw = flight.raw.copy().put("registration", "VH-XYZ"))), true)
            val revision = web.call("status", owner).getInt("revision")
            web.call("publish", owner, json("revision" to revision, "contents" to other))
            val received = web.call("download", android).getJSONObject("contents")
            val merge = reconcile(snapshot(updated), received)
            assertTrue(merge.conflicts.isEmpty())
            assertEquals("VH-XYZ", effectiveEntries(merge.book).single().registration)
        } finally {
            val status = web.call("status", owner)
            web.call("disable", owner, json("revision" to status.getInt("revision")))
        }
    }
}

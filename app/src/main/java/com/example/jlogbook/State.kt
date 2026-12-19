package com.example.jlogbook

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

internal data class Message(
    val title: String, val text: String, val symbol: String = "!", val primary: String = "OK",
    val cancel: String? = null, val action: (() -> Unit)? = null, val destructive: Boolean = false,
    val cancelAction: (() -> Unit)? = null
)

internal data class IPadCloudBackupSettings(val connected: Boolean, val automatic: Boolean)

internal data class IPadJRosterStatus(val logbookID: String, val syncedAt: Instant?)

internal data class PairDraft(val token: String, val code: String, val expires: Instant, val identifier: String? = null)
internal data class PendingSync(val local: JSONObject, val remote: JSONObject, val revision: Int, val conflicts: List<EntryConflict>)

internal class LogbookState(application: Application) : AndroidViewModel(application) {
    private val store = BookStore(application)
    private val preferences = application.getSharedPreferences("logbook-preferences$subscriptionSandboxSuffix", Context.MODE_PRIVATE)
    private val secrets = DeviceSecrets(application)
    private val web = WebApi()
    private val jRosterRelayApi = JRosterRelayApi()
    private val cloud = CloudApi()
    private val cwp = CwpService(application)
    private val regoLookup by lazy { RegistrationLookup(application) }
    private val archiveFile = android.util.AtomicFile(java.io.File(application.filesDir, "RegistrationArchive$subscriptionSandboxSuffix.json"))
    private val recoveryFile = android.util.AtomicFile(java.io.File(application.filesDir, "CloudRestoreRecovery$subscriptionSandboxSuffix.json"))
    private var credential = loadSecret("web")
    private var lastSharedReport: String? = null
    private var activeWork: Job? = null
    private var matchingJob: Deferred<List<Entry>>? = null
    private var earlyReview: CompletableDeferred<Unit>? = null
    private val webSyncMutex = Mutex()
    private val cloudBackupMutex = Mutex()
    private var cloudKey = loadSecret("cloud")?.text("key")?.let { runCatching { CloudKey.read(it) }.getOrNull() }

    var book by mutableStateOf(store.current)
        private set
    var entries by mutableStateOf(effectiveEntries(book))
        private set
    var introductionStep by mutableIntStateOf(preferences.getInt("introductionStep",
        if (store.loadError != null || book.has("profile") || book.has("roster") || entries.isNotEmpty() ||
            book.has("openingBalance") || credential != null || cloudKey != null) completedIntroductionStep else 0))
        private set

    fun advanceIntroduction(step: Int) {
        introductionStep = step.coerceIn(0, completedIntroductionStep)
        preferences.edit().putInt("introductionStep", introductionStep).apply()
    }

    var night by mutableStateOf(preferences.getBoolean("night", true))
        private set
    var busy by mutableStateOf<String?>(null)
        private set
    var rosterSyncProgress by mutableStateOf<RosterSyncProgress?>(null)
        private set
    private var pendingRosterPdf: ByteArray? = null
    var choosingRosterTimeMode by mutableStateOf(false)
        private set
    var canStopWork by mutableStateOf(false)
        private set
    var message by mutableStateOf<Message?>(store.loadError?.let { Message("Logbook unavailable", it) })
    var toast by mutableStateOf<String?>(null)
    var webEnabled by mutableStateOf(credential != null)
        private set
    var pairedIPad by mutableStateOf(credential != null && preferences.getBoolean("pairedIPad", false))
        private set
    var iPadCloudBackupSettings by mutableStateOf<IPadCloudBackupSettings?>(null)
        private set
    var lastSync by mutableStateOf<Instant?>(null)
        private set
    var automaticSync by mutableStateOf(preferences.getBoolean("automaticSync", false))
        private set
    var automaticCloud by mutableStateOf(preferences.getBoolean("automaticCloud", false))
        private set
    var shareReports by mutableStateOf(preferences.getBoolean("shareReports", false))
        private set
    var cloudConnected by mutableStateOf(cloudKey != null)
        private set
    var signInCode by mutableStateOf<JSONObject?>(null)
        private set
    var pair by mutableStateOf(loadSecret("pair")?.let(::decodePair))
        private set
    var pendingSync by mutableStateOf<PendingSync?>(null)
        private set
    var customAircraft by mutableStateOf(runCatching { JSONArray(preferences.getString("aircraftTypes", "[]")).strings() }.getOrDefault(emptyList()))
        private set
    var groups by mutableStateOf(runCatching { JSONArray(preferences.getString("groups", "[]")).objects() }.getOrDefault(emptyList()))
        private set
    var crewRoles by mutableStateOf(book.objectValue("crewRoleOverrides"))
        private set
    var cwpAccount by mutableStateOf(loadSecret("cwp")?.text("username"))
        private set
    var importSelection by mutableStateOf<Set<String>?>(null)
    var importReview by mutableStateOf<ImportReview?>(null)
    var flightAwareFollowUp by mutableStateOf<FlightAwareFollowUp?>(null)
    var revision by mutableStateOf<CwpRevision?>(null)
        private set
    val hasProfile get() = profile.text("fullName").isNotBlank()
    val hasPilotDetails get() = hasProfile && profile.number("dateOfBirth") != null
    val profile get() = book.objectValue("profile")
    val history get() = profile.objectValue("companyHistory")
    val canSyncRoster get() = hasProfile && history.optBoolean("confirmedComplete")
    val cloudRecoveryCode get() = cloudKey?.code

    private val jRosterResolver = application.contentResolver
    private val jRosterDaylight by lazy { FlightLight(application) }
    private var jRosterLink = readJRosterPreference(JRosterConnection.linkKey)
    private var jRosterRelay by mutableStateOf(loadSecret("jroster-relay"))
    private var jRosterApproved by mutableStateOf(jRosterRelay == null)
    var jRosterRequest by mutableStateOf(jRosterRelay?.text("request") ?: jRosterLink?.text("request"))
        private set
    val jRosterRelayed get() = jRosterRelay != null
    val jRosterConnected get() = jRosterRequest != null && jRosterApproved && !jRosterEnded
    private var iPadJRosterStatus by mutableStateOf<IPadJRosterStatus?>(null)
    val managedJRosterOnIPad get() = iPadJRosterStatus?.takeIf {
        webEnabled && !jRosterConnected && it.logbookID == book.text("identifier")
    }
    val jRosterAwaitingApproval get() = jRosterRelayed && !jRosterApproved && !jRosterEnded
    private val jRosterPairingCode = Regex("[2-9A-HJ-NP-Z]{4}")
    val jRosterPhoneCode get() = jRosterRelay?.text("code")
        ?.takeIf { jRosterPairingCode.matches(it) && jRosterAwaitingApproval }
    var jRosterEnded by mutableStateOf(false)
        private set
    var automaticJRosterImport by mutableStateOf(!preferences.getBoolean(JRosterConnection.pausedKey, false))
        private set
    var lastJRosterSync by mutableStateOf<Instant?>(null)
        private set
    var checkingJRoster by mutableStateOf(false)
        private set
    var jRosterFeedback by mutableStateOf<String?>(null)
        private set

    private fun readJRosterPreference(key: String): JSONObject? =
        preferences.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun beginJRosterApproval(): Intent? {
        if (!canSyncRoster || busy != null) return null
        val request = java.util.UUID.randomUUID().toString()
        preferences.edit().putString(JRosterConnection.pendingKey,
            json("request" to request, "book" to book.text("identifier")).toString()).apply()
        jRosterFeedback = null
        return JRosterConnection.approvalIntent(request)
    }

    fun beginJRosterPhoneLink() = work("Connecting JRoster…") {
        check(canSyncRoster) { "Complete career progression before connecting JRoster." }
        val identifier = book.text("identifier")
        check(UUIDCheck(identifier)) { "Open a valid logbook before connecting JRoster." }
        val previous = jRosterRelay?.text("token")
        if (previous != null) io { jRosterRelayApi.disconnect(previous) }
        val key = token()
        val invite = io { jRosterRelayApi.start(key) }
        val request = invite.text("id")
        val code = invite.text("code")
        try {
            check(book.text("identifier") == identifier && UUIDCheck(request) && jRosterPairingCode.matches(code)) {
                "JRoster couldn’t provide a valid linking code."
            }
            val relay = json("book" to identifier, "request" to request, "code" to code, "token" to key)
            secrets.write("jroster-relay", relay)
            jRosterLink?.text("request")?.let { JRosterConnection.release(jRosterResolver, it) }
            preferences.edit().remove(JRosterConnection.linkKey).remove(JRosterConnection.pendingKey)
                .remove(JRosterConnection.revisionKey).remove(JRosterConnection.pausedKey).apply()
            jRosterLink = null
            jRosterRelay = relay
            jRosterApproved = false
            jRosterRequest = request
            jRosterEnded = false
            lastJRosterSync = null
            automaticJRosterImport = true
            jRosterFeedback = null
        } catch (error: Exception) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                runCatching { jRosterRelayApi.disconnect(key) }
            }
            throw error
        }
    }

    fun finishJRosterApproval(uri: Uri?, couldOpen: Boolean = true) {
        val pending = readJRosterPreference(JRosterConnection.pendingKey)
        preferences.edit().remove(JRosterConnection.pendingKey).apply()
        if (!couldOpen) {
            jRosterFeedback = "Install or update JRoster on this device to connect."
            return
        }
        if (pending == null || uri == null || !canSyncRoster || pending.text("book") != book.text("identifier")) return
        val request = pending.text("request")
        if (uri != JRosterConnection.snapshotUri(request)) {
            jRosterFeedback = "JRoster returned an invalid approval. Try connecting again."
            return
        }
        try {
            jRosterResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            jRosterFeedback = "JLogbook couldn’t keep access to JRoster. Try connecting again."
            return
        }
        forgetJRosterConnection(revokeRelay = true)
        jRosterLink = pending
        preferences.edit().putString(JRosterConnection.linkKey, pending.toString())
            .remove(JRosterConnection.revisionKey).remove(JRosterConnection.pausedKey).apply()
        jRosterRequest = request
        jRosterEnded = false
        lastJRosterSync = null
        automaticJRosterImport = true
        jRosterFeedback = null
    }

    fun updateAutomaticJRosterImport(value: Boolean) {
        automaticJRosterImport = value
        preferences.edit().putBoolean(JRosterConnection.pausedKey, !value).apply()
        jRosterFeedback = null
    }

    fun disconnectJRoster() {
        val relay = jRosterRelay
        if (relay == null) {
            forgetJRosterConnection()
        } else {
            work("Disconnecting JRoster…") {
                io { jRosterRelayApi.disconnect(relay.text("token")) }
                if (jRosterRelay === relay) forgetJRosterConnection()
            }
        }
    }

    private fun forgetJRosterConnection(revokeRelay: Boolean = false) {
        jRosterLink?.text("request")?.let { JRosterConnection.release(jRosterResolver, it) }
        val relayKey = jRosterRelay?.text("token")
        if (revokeRelay && relayKey != null) viewModelScope.launch(Dispatchers.IO) {
            runCatching { jRosterRelayApi.disconnect(relayKey) }
        }
        secrets.write("jroster-relay", null)
        preferences.edit().remove(JRosterConnection.linkKey).remove(JRosterConnection.pendingKey)
            .remove(JRosterConnection.revisionKey).remove(JRosterConnection.pausedKey).apply()
        jRosterLink = null
        jRosterRelay = null
        jRosterApproved = true
        jRosterRequest = null
        jRosterEnded = false
        lastJRosterSync = null
        automaticJRosterImport = true
        jRosterFeedback = null
    }

    fun checkJRosterNow() {
        viewModelScope.launch { checkJRoster(automatic = false) }
    }

    suspend fun checkJRoster(automatic: Boolean = true) {
        val request = jRosterRequest ?: return
        val relay = jRosterRelay
        if (checkingJRoster || jRosterEnded || !canSyncRoster || busy != null || webSyncMutex.isLocked ||
            importReview != null) return
        if ((relay ?: jRosterLink)?.text("book") != book.text("identifier")) {
            forgetJRosterConnection(revokeRelay = true)
            return
        }
        checkingJRoster = true
        if (!automatic) jRosterFeedback = null
        try {
            val previousRevision = preferences.getString(JRosterConnection.revisionKey, null)
            val snapshot = if (relay == null) {
                try {
                    io { JRosterConnection.read(jRosterResolver, request) }
                } catch (_: SecurityException) {
                    endJRosterConnection(request)
                    return
                } catch (_: java.io.FileNotFoundException) {
                    endJRosterConnection(request)
                    return
                }
            } else {
                val remote = try {
                    io { jRosterRelayApi.pull(relay.text("token"), previousRevision, automatic && !automaticJRosterImport) }
                } catch (error: ServiceError) {
                    if (error.code != "roster_link_expired") throw error
                    endJRosterConnection(request)
                    return
                }
                if (jRosterRequest != request || jRosterRelay !== relay) return
                jRosterApproved = remote.optBoolean("approved")
                lastJRosterSync = remote.number("syncedAt")?.instant()
                if (!jRosterApproved) return
                val incoming = remote.optJSONObject("snapshot")
                if (incoming == null) {
                    if (!automatic) jRosterFeedback = if (lastJRosterSync == null) "Sync in JRoster to share completed flights."
                        else "Logbook is up to date."
                    return
                }
                JRosterConnection.relaySnapshot(incoming, request)
            }
            if (jRosterRequest != request) return
            val syncedAt = snapshot.number("syncedAt")?.toLong()?.let(Instant::ofEpochSecond)
            if (syncedAt != lastJRosterSync) jRosterFeedback = null
            lastJRosterSync = syncedAt
            if (syncedAt == null || automatic && !automaticJRosterImport) return
            val revision = snapshot.text("revision")
            check(revision.isNotBlank()) { "JRoster returned an invalid roster version." }
            if (previousRevision == revision) {
                if (!automatic) jRosterFeedback = "Logbook is up to date."
                return
            }

            val currentBook = book
            val currentEntries = entries
            val currentProfile = profile
            val next = withContext(Dispatchers.Default) {
                val drafts = JRosterConnection.drafts(snapshot, currentProfile, cwp, jRosterDaylight, Instant.now())
                val (currentDrafts, captureDates) = JRosterConnection.filterByFreshness(currentBook, drafts, syncedAt)
                if (currentDrafts.isEmpty()) currentBook else {
                    val review = reconcileRosterImports(ImportReview(currentDrafts, roster = true), currentEntries, regoLookup::airport)
                    mergeImportedFlights(currentBook, review.entries, review.links, currentEntries.associateBy(Entry::id))
                        .put("jRosterCaptureDates", captureDates)
                }
            }
            if (jRosterRequest != request || (automatic && !automaticJRosterImport)) return
            if (book !== currentBook || busy != null || importReview != null || webSyncMutex.isLocked) {
                if (!automatic) jRosterFeedback = "The logbook is updating. Check again when it finishes."
                return
            }
            val added = next.list("flights").size - currentBook.list("flights").size
            val updated = next.list("flightCorrections").size - currentBook.list("flightCorrections").size
            if (next !== currentBook) commit(next)
            preferences.edit().putString(JRosterConnection.revisionKey, revision).apply()
            val result = when {
                updated > 0 -> "$added new flights · $updated flights updated"
                added == 1 -> "1 flight added from JRoster."
                added > 1 -> "$added flights added from JRoster."
                else -> "Logbook is up to date."
            }
            if (!automatic || added > 0 || updated > 0) jRosterFeedback = result
            if (automatic && (added > 0 || updated > 0)) toast = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (jRosterRequest == request) jRosterFeedback = "JLogbook couldn’t import the shared roster. Try checking again."
        } finally {
            checkingJRoster = false
        }
    }

    private fun endJRosterConnection(request: String) {
        if (jRosterRequest != request) return
        if (jRosterRelay == null) JRosterConnection.release(jRosterResolver, request)
        jRosterEnded = true
        lastJRosterSync = null
        jRosterFeedback = null
    }

    private fun loadSecret(name: String) = runCatching { secrets.read(name) }.getOrNull()

    fun setNight() {
        night = !night
        preferences.edit().putBoolean("night", night).apply()
    }

    fun setAutoSync(value: Boolean) {
        automaticSync = value
        preferences.edit().putBoolean("automaticSync", value).apply()
    }

    fun setAutoCloud(value: Boolean) {
        automaticCloud = value
        preferences.edit().putBoolean("automaticCloud", value).apply()
    }

    fun updateReportSharing(value: Boolean) = work("Updating report sharing…") {
        val key = boundToken()
        val projection = if (value) reportProjection(book, entries) else null
        io { web.call("reports", key, json("reports" to projection)) }
        lastSharedReport = projection?.let { digest(it.canonical().toByteArray()).hex() }
        shareReports = value
        preferences.edit().putBoolean("shareReports", value).apply()
    }

    fun rememberAircraft(type: String) {
        val name = aircraftName(type)
        if (name.isBlank() || customAircraft.any { it.equals(name, true) }) return
        customAircraft = (customAircraft + name).sorted()
        preferences.edit().putString("aircraftTypes", JSONArray(customAircraft).toString()).apply()
    }

    fun lastRosterMonth() = preferences.getString("rosterMonth", null) ?: java.time.YearMonth.now().minusMonths(6).toString()

    fun rememberRosterMonth(month: String) {
        preferences.edit().putString("rosterMonth", month).apply()
    }

    fun saveGroup(group: JSONObject, removing: Boolean = false) {
        val updated = groups.filterNot { it.text("id") == group.text("id") } + if (removing) emptyList() else listOf(group)
        preferences.edit().putString("groups", JSONArray(updated).toString()).apply()
        groups = updated
    }

    fun saveCrewRole(name: String, role: String?) {
        save("Crew role") {
            val changed = book.copy()
            val roles = changed.objectValue("crewRoleOverrides")
            if (role == null) roles.remove(crewKey(name)) else roles.put(crewKey(name), role)
            changed.put("crewRoleOverrides", roles)
            commit(changed)
        }
    }

    private fun save(title: String, block: () -> Unit) {
        if (busy != null) return
        try { block() } catch (error: Exception) {
            message = Message(title, error.localizedMessage ?: "JLogbook couldn’t save your changes.")
        }
    }

    fun showError(title: String, error: Throwable) {
        if (error is CancellationException) return
        message = Message(title, when (error) {
            is javax.crypto.AEADBadTagException -> "This backup couldn’t be decrypted with that recovery code."
            is java.net.UnknownHostException, is java.net.ConnectException -> "The service is unreachable. Check your connection and try again."
            is java.net.SocketTimeoutException -> "The service took too long to respond. Try again."
            is CwpError, is ServiceError, is IllegalArgumentException, is IllegalStateException ->
                error.localizedMessage ?: "JLogbook couldn’t complete the request."
            else -> "JLogbook couldn’t complete the request."
        })
    }

    fun work(title: String, cancellable: Boolean = false, task: suspend () -> Unit) {
        if (busy != null) return
        busy = title
        canStopWork = cancellable
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try { task() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { showError(title.trimEnd('…', '.'), error) }
            finally {
                canStopWork = false
                busy = null
                activeWork = null
            }
        }
        activeWork = job
        job.start()
    }

    fun stopWork() {
        if (!canStopWork) return
        canStopWork = false
        busy = "Stopping…"
        activeWork?.cancel()
    }

    internal suspend fun <T> io(task: () -> T): T = runInterruptible(Dispatchers.IO, task)

    private fun commit(next: JSONObject, restore: Boolean = false) {
        store.commit(next, restore)
        if (jRosterRequest != null && jRosterLink?.text("book") != next.text("identifier")) disconnectJRoster()
        book = next
        entries = effectiveEntries(next)
        crewRoles = next.objectValue("crewRoleOverrides")
    }

    fun saveOpeningTotals(draft: JSONObject, expected: JSONObject?, onDone: () -> Unit) = save("Opening totals") {
        val current = book.optJSONObject("openingBalance")
        require(current.same(expected)) { "The opening totals changed while you were editing. Open the latest totals and try again." }
        require(store.loadError == null) { "JLogbook couldn’t read your logbook." }
        val minutes = draft.list("aircraft").sumOf { openingFlightMinutes(it).toLong() } +
            draft.list("simulators").sumOf { it.whole("minutes").toLong() }
        require(draft.list("aircraft").size <= 1000 && draft.list("simulators").size <= 1000 && minutes in 1L..Int.MAX_VALUE.toLong()) {
            "Check the previous flying totals before saving."
        }
        val previous = current?.copy()?.apply { remove("updatedAt") }
        if (!previous.same(draft)) {
            val version = maxOf(Instant.now().toEpochMilli(), (current?.optLong("updatedAt") ?: 0L) + 1)
            val next = book.copy()
            if (next.text("identifier").isBlank()) next.put("identifier", uuid())
            commit(next.put("openingBalance", draft.copy().put("updatedAt", version)))
        }
        toast = "Opening totals saved"
        onDone()
    }

    fun saveEntry(entry: Entry, onDone: () -> Unit) = save("Save entry") {
        require(entry.simulator || entry.id !in book.excludedFlightIDs()) { "This flight was deleted on another device." }
        commit(editBook(book, listOf(entry), updateExisting = true, userEdited = true))
        toast = if (entry.simulator) "Simulator session saved" else "Flight saved"
        onDone()
    }

    fun convertEntry(source: Entry, replacement: Entry, onDone: () -> Unit) = save("Convert entry") {
        require(source.simulator != replacement.simulator && replacement.id == conversionID(source) &&
            entries.any { it.key == source.key && it.raw.same(source.raw) } &&
            replacement.id !in book.deletedFlightIDs() &&
            entries.none { it.key == replacement.key }) { "This entry changed. Reopen it to continue." }
        val next = if (source.simulator) book.copy() else recordFlightRosterAction(book, source, FlightRosterAction.CONVERTED)
        val sourceID = if (source.simulator) source.raw.text("cwpSourceSessionID").takeIf(String::isNotBlank)
            else source.rosterSourceID()
        next.put("deletedFlightIDs", JSONArray((next.deletedFlightIDs() + listOfNotNull(source.id, sourceID)).sorted()))
        commit(editBook(next, listOf(replacement), updateExisting = false, userEdited = true))
        toast = if (replacement.simulator) "Converted to simulator session" else "Converted to flight"
        onDone()
    }

    fun duplicateFlightPairs() = duplicateFlights(entries, regoLookup::airport)

    fun resolveDuplicate(pair: DuplicateFlightPair, keepID: String, onDone: () -> Unit) = save("Review duplicates") {
        commit(resolveDuplicateFlight(book, pair, keepID))
        toast = "Duplicate resolved"
        onDone()
    }

    fun setFlightRosterAction(entry: Entry, action: FlightRosterAction, onDone: () -> Unit = {}) = save("Flight actions") {
        require(!entry.simulator && entries.any { it.id == entry.id && it.raw.same(entry.raw) }) {
            "This flight changed. Reopen it to continue."
        }
        require(action != FlightRosterAction.REQUESTED || entry.rosterSourceID() != null)
        commit(recordFlightRosterAction(book, entry, action))
        toast = action.reason
        onDone()
    }

    fun acceptRosterReplacement(candidate: RosterReplacement) = save("Replace from roster") {
        require(candidate.saved.id in book.pendingRosterReplacementIDs() &&
            entries.any { it.id == candidate.saved.id && it.raw.same(candidate.saved.raw) }) {
            "This flight changed. Download the roster again."
        }
        commit(recordFlightRosterAction(book, candidate.replacement(), FlightRosterAction.REPLACED))
        toast = "Flight replaced from roster"
    }

    fun saveProfile(details: JSONObject, onDone: () -> Unit) = save("Pilot profile") {
        commit(book.copy().put("profile", details))
        onDone()
    }

    fun restoreBackup(document: JSONObject, cloudSnapshot: JSONObject? = null, onDone: () -> Unit = {}) = save("Restore backup") {
        val restored = validatedBackup(document)
        val local = book
        val noSavedEntries = local.list("flights").isEmpty() && local.list("simulatorFlights").isEmpty() &&
            local.deletedFlightIDs().isEmpty()
        val adopt = noSavedEntries && credential == null && !hasProfile && local.isNull("openingBalance") && local.isNull("roster")
        val next = if (store.loadError != null || adopt) restored else {
            val incoming = restored.copy().put("identifier", local.text("identifier"))
            val merged = reconcile(snapshot(local), snapshot(incoming), protectManual = true)
            require(merged.conflicts.isEmpty()) { "This backup contains a different version of an entry. Review the logbook before restoring." }
            val result = local.copy()
            recordKeys.forEach { result.put(it, merged.book.getJSONArray(it)) }
            merged.book.optJSONArray("deletedFlightIDs")?.let { result.put("deletedFlightIDs", it) }
            if (result.isNull("profile")) restored.optJSONObject("profile")?.let { result.put("profile", it) }
            restored.optJSONObject("openingBalance")?.let {
                val saved = result.optJSONObject("openingBalance")
                val sameBook = local.text("identifier").isNotBlank() && local.text("identifier").equals(restored.text("identifier"), true)
                val mergedOpening = if (sameBook && (saved?.has("updatedAt") == true || it.has("updatedAt"))) {
                    reconcileOpeningTotals(saved, it)
                } else mergeOpeningBalances(saved, it)
                result.put("openingBalance", mergedOpening)
            }
            listOf("registrationMatches", "mainPortRegistrationMatches", "crewRoleOverrides").forEach { key ->
                restored.optJSONObject(key)?.let { imported ->
                    val retained = result.objectValue(key)
                    imported.keys().forEach { field -> if (retained.isNull(field)) retained.put(field, imported.get(field)) }
                    result.put(key, retained)
                }
            }
            val literal = (result.optJSONArray("literalRegistrationIDs")?.strings().orEmpty() +
                restored.optJSONArray("literalRegistrationIDs")?.strings().orEmpty()).distinct()
            if (literal.isNotEmpty()) result.put("literalRegistrationIDs", JSONArray(literal))
            restored.optJSONObject("roster")?.let { roster ->
                val days = mergeRosterDays(result.objectValue("roster").list("days"), roster.list("days"))
                result.put("roster", json("days" to JSONArray(days)))
            }
            result
        }
        val incomingArchive = cloudSnapshot?.takeUnless { it.isNull("registrationArchive") }?.let {
            val encoded = it.getString("registrationArchive")
            require(encoded.length <= 85_333_336) { "The registration archive exceeds 64 MB." }
            android.util.Base64.decode(encoded, android.util.Base64.DEFAULT).also(::validateRegistrationBackup)
        }
        val priorArchive = if (cloudSnapshot != null) readArchiveBytes() else null
        if (cloudSnapshot != null) {
            val recovery = json("version" to 1, "logbook" to backup(local), "preferences" to backupPreferences())
            if (priorArchive != null) recovery.put("registrationArchive",
                android.util.Base64.encodeToString(priorArchive, android.util.Base64.NO_WRAP))
            writeAtomic(recoveryFile, recovery.toString().toByteArray())
        }
        if (incomingArchive != null) writeAtomic(archiveFile, incomingArchive)
        try {
            commit(next, restore = true)
        } catch (error: Exception) {
            if (incomingArchive != null) {
                try {
                    if (priorArchive == null) archiveFile.delete() else writeAtomic(archiveFile, priorArchive)
                } catch (rollback: Exception) {
                    error.addSuppressed(rollback)
                }
            }
            throw error
        }
        cloudSnapshot?.optJSONObject("preferences")?.let(::restorePreferences)
        toast = "Backup restored"
        onDone()
    }

    fun webCheck(onResult: (JSONObject) -> Unit) = webAction("Checking Web access…", "status", onResult = onResult)

    private fun boundToken(): String {
        val saved = credential ?: error("Connect Web access first.")
        check(saved.text("identifier").equals(book.text("identifier"), ignoreCase = true)) {
            "This device is connected to a different logbook."
        }
        return saved.text("token")
    }

    fun enableWeb(forDeviceSync: Boolean = false, onDone: () -> Unit) =
        work(if (forDeviceSync) "Setting up device sync…" else "Enabling Web access…") {
            check(credential == null) { "Web access is already connected." }
            commit(book.copy())
            val current = snapshot(book)
            val identity = current.text("identifier")
            val enrollment = loadSecret("web-enrollment")?.takeIf { it.text("identifier") == identity }
                ?: json("token" to token(), "identifier" to identity).also { secrets.write("web-enrollment", it) }
            io { web.call("enable", enrollment.text("token"), json("contents" to current)) }
            secrets.write("web", enrollment)
            credential = enrollment
            webEnabled = true
            secrets.write("web-enrollment", null)
            lastSync = Instant.now()
            onDone()
        }

    private fun rememberPairedIPad(value: Boolean) {
        pairedIPad = value
        preferences.edit().putBoolean("pairedIPad", value).apply()
    }

    suspend fun refreshIPadConnection(): Boolean {
        val key = boundToken()
        val devices = io { web.call("devices-native", key) }.list("devices")
        if (credential?.text("token") == key) {
            rememberPairedIPad(devices.any { !it.optBoolean("current") && it.text("label") == "iPad" })
        }
        return pairedIPad
    }

    suspend fun refreshIPadCloudBackupSettings() {
        val key = runCatching { boundToken() }.getOrNull() ?: return
        try {
            val reply = io { web.call("device-backup-settings", key) }
            if (credential?.text("token") != key) return
            iPadCloudBackupSettings = reply.optJSONObject("settings")?.let { settings ->
                IPadCloudBackupSettings(settings.getBoolean("connected"), settings.getBoolean("automatic"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ServiceError) {
            if (error.status in listOf(401, 404) && credential?.text("token") == key) iPadCloudBackupSettings = null
        } catch (_: Exception) {
            // Keep the last confirmed settings during a temporary network failure.
        }
    }

    suspend fun refreshIPadJRosterStatus() {
        val key = runCatching { boundToken() }.getOrNull() ?: return
        val logbook = book.text("identifier")
        try {
            val connection = io { web.call("device-jroster-status", key) }.optJSONObject("connection")
            if (credential?.text("token") == key && book.text("identifier") == logbook) {
                iPadJRosterStatus = connection?.let { IPadJRosterStatus(logbook, it.number("syncedAt")?.instant()) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ServiceError) {
            if (error.status in listOf(401, 404) && credential?.text("token") == key) iPadJRosterStatus = null
        } catch (_: Exception) {
            // Keep the last confirmed status during a temporary network failure.
        }
    }

    fun disconnectWeb(onDone: () -> Unit) = save("Disconnect Web access") {
        clearWebConnection()
        onDone()
    }

    fun disconnectIPad(onDone: () -> Unit) = work("Disconnecting this phone…") {
        val key = boundToken()
        try {
            io { web.call("device-unlink", key, json("self" to true)) }
        } catch (error: ServiceError) {
            // Older servers do not support removing this device from the account list.
            if (error.code !in setOf("invalid_device", "web_access_off")) throw error
        }
        clearWebConnection()
        onDone()
    }

    private fun clearWebConnection() {
        secrets.write("web", null)
        secrets.write("web-enrollment", null)
        savePair(null)
        credential = null
        webEnabled = false
        rememberPairedIPad(false)
        iPadJRosterStatus = null
        iPadCloudBackupSettings = null
        signInCode = null
        lastSync = null
        pendingSync = null
        lastSharedReport = null
        setAutoSync(false)
    }

    fun disableWeb(onDone: () -> Unit) = work("Disabling Web access…") {
        val key = boundToken()
        io {
            val status = web.call("status", key)
            web.call("disable", key, json("revision" to status.getInt("revision")))
        }
        clearWebConnection()
        onDone()
    }

    fun browserCode() = webAction("Generating sign-in code…", "code", json()) { signInCode = it }

    fun startPair() = work("Generating linking code…") {
        check(credential == null) { "This device is already connected." }
        val privateToken = token()
        val response = io { web.call("device-link-start", privateToken, json("label" to "Android")) }
        val draft = PairDraft(privateToken, response.getString("code"), Instant.now().plusSeconds(response.getLong("expiresIn")))
        savePair(draft)
    }

    private fun decodePair(value: JSONObject) = PairDraft(value.getString("token"), value.getString("code"),
        Instant.ofEpochSecond(value.getLong("expires")), value.text("identifier").ifBlank { null })

    private fun savePair(draft: PairDraft?) {
        secrets.write("pair", draft?.let { json("token" to it.token, "code" to it.code, "expires" to it.expires.epochSecond, "identifier" to it.identifier) })
        pair = draft
    }

    suspend fun pollPair() {
        val draft = pair?.takeIf { it.identifier == null } ?: return
        try {
            val result = io { web.call("device-link-status", draft.token) }
            if (pair != draft) return
            val identifier = result.text("identifier")
            if (identifier.isNotEmpty()) savePair(draft.copy(identifier = identifier))
        } catch (error: ServiceError) {
            if (error.code == "device_link_expired" && pair == draft) {
                savePair(null)
                showError("Link another device", error)
            }
        }
    }

    fun finishPair(onDone: () -> Unit) = work("Linking this device…") {
        val draft = pair ?: error("Generate a linking code first.")
        val identifier = draft.identifier ?: error("Approve this device on your iPad first.")
        require(UUIDCheck(identifier))
        check(credential == null || credential?.text("token") == draft.token) { "This device is already connected." }
        val download = io {
            web.call("device-link-finish", draft.token, json("identifier" to identifier))
            web.call("download", draft.token)
        }
        val remote = download.getJSONObject("contents")
        val original = book.copy().put("identifier", identifier)
        val merged = reconcileWebRecords(snapshot(original), remote, airport = regoLookup::airport)
        val next = if (merged.conflicts.isEmpty()) applyWebRecords(original, merged.book, merged.flightAliases) else original
        commit(syncLinkedCareer(next, draft.token))
        val saved = json("identifier" to identifier, "token" to draft.token)
        secrets.write("web", saved)
        credential = saved
        webEnabled = true
        savePair(null)
        pendingSync = if (merged.conflicts.isEmpty()) null else PendingSync(snapshot(original), remote, download.getInt("revision"), merged.conflicts)
        try {
            refreshIPadConnection()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The completed link remains usable; Settings can refresh its status.
        }
        if (merged.conflicts.isEmpty()) {
            try {
                exchange()
                toast = "Device linked. Logbook synced."
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast = "Device linked. Use Sync now to finish the first sync."
            }
        }
        if (pendingSync != null) toast = "Device linked. Review sync changes in Settings."
        setAutoSync(true)
        onDone()
    }

    fun sync(choices: Map<String, Boolean>? = null) = work("Syncing logbook…") {
        webSyncMutex.withLock { syncWithRetry(choices) }
        if (pendingSync == null) toast = "Logbook is up to date"
    }

    fun syncAutomatically() {
        viewModelScope.launch {
            if (!automaticSync || !webEnabled || busy != null || pendingSync != null || !webSyncMutex.tryLock()) return@launch
            try {
                syncWithRetry(quiet = true)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Automatic failures are retried on the next scheduled sync.
            } finally {
                webSyncMutex.unlock()
            }
        }
    }

    private suspend fun syncWithRetry(choices: Map<String, Boolean>? = null, quiet: Boolean = false) {
        try {
            exchange(choices, quiet)
        } catch (error: ServiceError) {
            if (error.status != 409 || choices != null) throw error
            exchange(quiet = quiet)
        }
    }

    private suspend fun exchange(choices: Map<String, Boolean>? = null, quiet: Boolean = false) {
        val source = book
        val key = boundToken()
        // Any edit or foreground operation takes precedence over an automatic exchange.
        fun canApply() = book === source && credential?.text("token") == key &&
            (!quiet || automaticSync && busy == null)
        if (!canApply()) return

        val local = snapshot(source)
        val downloaded = io { web.call("download", key) }
        val rev = downloaded.getInt("revision")
        val remote = downloaded.getJSONObject("contents")
        if (!canApply()) return

        if (choices != null) {
            val pending = pendingSync
            val stillCurrent = pending != null && rev == pending.revision &&
                withContext(Dispatchers.Default) { pending.local.same(local) }
            if (!stillCurrent) {
                val refreshed = withContext(Dispatchers.Default) { reconcileWebRecords(local, remote, airport = regoLookup::airport) }
                if (!canApply()) return
                pendingSync = PendingSync(local, remote, rev, refreshed.conflicts).takeIf { refreshed.conflicts.isNotEmpty() }
                error("The logbook changed during review. Load the latest entries and try again.")
            }
        }

        val result = withContext(Dispatchers.Default) { reconcileWebRecords(local, remote, choices.orEmpty(), regoLookup::airport) }
        if (!canApply()) return
        if (result.conflicts.isNotEmpty()) {
            pendingSync = PendingSync(local, remote, rev, result.conflicts)
            return
        }

        val shouldPublish = withContext(Dispatchers.Default) { !result.book.same(remote) }
        if (!canApply()) return
        if (shouldPublish) io { web.call("publish", key, json("revision" to rev, "contents" to result.book)) }
        if (!canApply()) return

        val next = withContext(Dispatchers.Default) {
            applyWebRecords(source, result.book, result.flightAliases)
        }
        if (!canApply()) return
        val withCareer = syncLinkedCareer(next, key, ::canApply)
        val changed = withContext(Dispatchers.Default) {
            !local.same(result.book) || !withCareer.objectValue("profile").same(source.objectValue("profile")) ||
                withCareer.text("linkedCareerFingerprint") != source.text("linkedCareerFingerprint")
        }
        if (!canApply()) return
        if (changed) commit(withCareer)
        pendingSync = null
        lastSync = Instant.now()

        if (shareReports) {
            val sharedBook = book
            val sharedEntries = entries
            val (projection, stamp) = withContext(Dispatchers.Default) {
                val reports = reportProjection(sharedBook, sharedEntries)
                reports to digest(reports.canonical().toByteArray()).hex()
            }
            if (credential?.text("token") != key || book !== sharedBook || !shareReports) return
            if (stamp != lastSharedReport) {
                io { web.call("reports", key, json("reports" to projection)) }
                if (credential?.text("token") == key) lastSharedReport = stamp
            }
        }
        if (credential?.text("token") == key) io { runCatching { web.call("sync-receipt", key, json()) } }
    }

    private suspend fun syncLinkedCareer(
        book: JSONObject, key: String, canPublish: () -> Boolean = { true }
    ): JSONObject = try {
        val shared = io { web.call("career-sync", key) }
        val local = linkedCareerPayload(book.objectValue("profile"))
        val remote = shared.optJSONObject("career")
        if (shared.optBoolean("canPublish") && local != null) {
            val desired = remote?.copy() ?: JSONObject()
            local.keys().forEach { field -> desired.put(field, local.get(field)) }
            if (desired.same(remote)) {
                applyLinkedCareer(book, shared)
            } else if (canPublish()) {
                val published = io {
                    web.call("career-sync", key, json("careerVersion" to shared.getInt("careerVersion"), "career" to desired))
                }
                applyLinkedCareer(book, published)
            } else book
        } else applyLinkedCareer(book, shared)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        book
    }

    fun webAction(title: String, action: String, body: JSONObject? = null, onResult: (JSONObject) -> Unit) =
        work(title) { val key = boundToken(); onResult(io { web.call(action, key, body) }) }

    suspend fun billingConfiguration(): JSONObject = io { web.call("subscription-config") }

    val billingIdentity: String? get() = runCatching { boundToken() }.getOrNull()

    fun cachedBillingAccount(): JSONObject? = loadSecret("subscription")
        ?.takeIf { billingIdentity == it.text("identity") && it.optLong("cachedUntil") > Instant.now().epochSecond }

    suspend fun billingAccount(reference: String? = null): JSONObject {
        val token = boundToken()
        val status = io {
            if (reference == null) web.call("subscription-status", token)
            else web.call("subscription-verify", token, json("store" to "google", "reference" to reference))
        }
        check(boundToken() == token) { "The connected JLogbook account changed. Check your subscription again." }
        val cached = if (status.optBoolean("active")) {
            val offlineExpiry = Instant.now().plusSeconds(7L * 86400).epochSecond
            status.put("cachedUntil", minOf(status.getLong("expiresAt"), offlineExpiry))
            status.copy().put("identity", token)
        } else null
        secrets.write("subscription", cached)
        return status
    }

    fun uploadProfile() = work("Transferring pilot profile…") {
        check(hasPilotDetails) { "Add your name and date of birth to send your pilot profile." }
        val key = boundToken()
        val local = profile.asWebProfile(true)
        io {
            val current = web.call("profile-sync", key)
            web.call("profile-sync", key, json("profileVersion" to current.getInt("profileVersion"), "profile" to local))
        }
        toast = "Pilot profile sent"
    }

    fun downloadProfile(onResult: (JSONObject) -> Unit) = webAction("Downloading pilot profile…", "profile-sync") {
        val received = it.optJSONObject("profile") ?: error("No pilot profile has been shared.")
        onResult(received.asWebProfile(false))
    }

    fun recoverWeb(code: String, onDone: () -> Unit) = work("Recovering Web access…") {
        check(credential == null) { "Disconnect this device’s current account first." }
        val privateToken = token()
        val (identifier, downloaded) = io {
            val request = json("key" to code.trim())
            val identity = web.call("recovery-preview", request = request).getString("identifier")
            web.call("recover", privateToken, request.put("identifier", identity))
            identity to web.call("download", privateToken).getJSONObject("contents")
        }
        val original = book.copy().put("identifier", identifier)
        val merged = reconcileWebRecords(snapshot(original), downloaded, airport = regoLookup::airport)
        commit(if (merged.conflicts.isEmpty()) applyWebRecords(original, merged.book, merged.flightAliases) else original)
        val saved = json("identifier" to identifier, "token" to privateToken)
        secrets.write("web", saved)
        credential = saved
        webEnabled = true
        exchange()
        onDone()
    }

    fun cloudSetup(code: String?, onDone: () -> Unit) = work(if (code == null) "Setting up Cloud Backup…" else "Connecting Cloud Backup…") {
        val pending = loadSecret("cloud-enrollment")?.text("key")
        val key = when {
            code != null -> CloudKey.read(code)
            pending != null -> CloudKey.read(pending)
            else -> CloudKey.fresh().also { secrets.write("cloud-enrollment", json("key" to it.storedCode)) }
        }
        val versions = io {
            if (code == null) cloud.enroll(key)
            cloud.versions(key)
        }
        secrets.write("cloud", json("key" to key.storedCode))
        secrets.write("cloud-enrollment", null)
        cloudKey = key
        cloudConnected = true
        recordCloudBackupTime(key, versions.firstOrNull()?.let { Instant.parse(it.text("createdAt")) })
        onDone()
    }

    fun cloudVersions(onResult: (List<JSONObject>) -> Unit) = work("Loading Cloud Backups…") {
        val key = cloudKey ?: error("Connect Cloud Backup first.")
        val versions = io { cloud.versions(key) }
        recordCloudBackupTime(key, versions.firstOrNull()?.let { Instant.parse(it.text("createdAt")) })
        onResult(versions)
    }

    fun cloudSave() = work("Encrypting logbook backup…") {
        saveCloudSnapshot(automatic = false)
        toast = "Cloud backup saved"
    }

    suspend fun runAutomaticCloudBackup() {
        delay(3500)
        while (automaticCloud && cloudConnected && store.loadError == null) {
            while (busy != null) delay(1000)
            try {
                saveCloudSnapshot(automatic = true)
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (limit: CloudBackupLimit) {
                delay(Duration.between(Instant.now(), limit.retryAt).toMillis().coerceAtLeast(1000))
            } catch (_: Exception) {
                delay(300_000)
            }
        }
    }

    private suspend fun saveCloudSnapshot(automatic: Boolean) = cloudBackupMutex.withLock {
        val key = cloudKey ?: error("Connect Cloud Backup first.")
        val receipt = cloudBackupReceipt(key)
        val last = preferences.getString("$receipt.date", null)?.let(Instant::parse)
        val next = last?.plusSeconds(cloudBackupInterval)
        if (next != null && next.isAfter(Instant.now())) throw CloudBackupLimit(next)
        val current = book
        val settings = backupPreferences()
        val previous = if (automatic) preferences.getString(receipt, null) else null
        io {
            val archived = readArchiveBytes()
            val data = java.security.MessageDigest.getInstance("SHA-256")
            data.update(current.canonical().toByteArray())
            data.update(settings.canonical().toByteArray())
            if (archived != null) data.update(archived)
            val stamp = data.digest().hex()
            if (previous == stamp) return@io
            cloud.versions(key).firstOrNull()?.let { version ->
                val latest = Instant.parse(version.text("createdAt"))
                recordCloudBackupTime(key, latest)
                val eligibleAt = latest.plusSeconds(cloudBackupInterval)
                if (eligibleAt.isAfter(Instant.now())) throw CloudBackupLimit(eligibleAt)
            }
            val document = json("version" to 1, "logbook" to backup(current), "preferences" to settings)
            if (archived != null) document.put("registrationArchive", android.util.Base64.encodeToString(archived, android.util.Base64.NO_WRAP))
            try {
                val version = cloud.upload(key, document)
                val createdAt = Instant.parse(version.text("createdAt"))
                preferences.edit().putString(receipt, stamp).putString("$receipt.date", createdAt.toString()).apply()
            } catch (limit: CloudBackupLimit) {
                recordCloudBackupTime(key, limit.retryAt.minusSeconds(cloudBackupInterval))
                throw limit
            }
        }
    }

    private fun cloudBackupReceipt(key: CloudKey) = "cloudBackupReceipt.${digest(key.bearer.toByteArray()).hex()}"

    private fun recordCloudBackupTime(key: CloudKey, time: Instant?) {
        preferences.edit().putString("${cloudBackupReceipt(key)}.date", time?.toString()).apply()
    }

    private fun backupPreferences(): JSONObject {
        fun encode(data: Any) = android.util.Base64.encodeToString(data.toString().toByteArray(), android.util.Base64.NO_WRAP)
        val filters = groups.filterNot { item -> presets.any { it.text("id") == item.text("id") } }.map { item ->
            item.copy().apply {
                remove("targetFlights")
                remove("targetMinutes")
                if (text("capacity").isBlank()) remove("capacity")
            }
        }
        val targets = JSONArray()
        groups.filter { !it.isNull("targetFlights") || !it.isNull("targetMinutes") }.forEach { item ->
            targets.put(item.text("id")).put(json("flights" to item.number("targetFlights")?.toInt(),
                "minutes" to item.number("targetMinutes")?.toInt()))
        }
        return json("groups" to encode(JSONArray(filters)), "targets" to encode(targets), "aircraftTypes" to encode(JSONArray(customAircraft)),
            "nightMode" to night, "usesCirium" to providerEnabledForSync(Provider.CIRIUM),
            "rosterStart" to runCatching { java.time.YearMonth.parse(lastRosterMonth()).atDay(1).apple() }.getOrNull())
    }

    private fun restorePreferences(restored: JSONObject) {
        fun array(key: String) = runCatching {
            JSONArray(android.util.Base64.decode(restored.text(key), android.util.Base64.DEFAULT).toString(Charsets.UTF_8))
        }.getOrNull()
        val filters = array("groups")?.objects()
        val targets = array("targets")?.items().orEmpty().chunked(2).mapNotNull { item ->
            val id = item.firstOrNull() as? String ?: return@mapNotNull null
            (item.getOrNull(1) as? JSONObject)?.let { id to it }
        }.toMap()
        if (filters != null || targets.isNotEmpty()) {
            val existing = filters ?: groups
            groups = (existing + presets.filter { it.text("id") in targets }).distinctBy { it.text("id") }.map { item ->
                val target = targets[item.text("id")]
                if (target == null) item else item.copy().put("targetFlights", target.opt("flights")).put("targetMinutes", target.opt("minutes"))
            }
        }
        array("aircraftTypes")?.strings()?.let { customAircraft = it }
        night = restored.optBoolean("nightMode", true)
        val values = preferences.edit().putBoolean("night", night).putString("groups", JSONArray(groups).toString())
            .putString("aircraftTypes", JSONArray(customAircraft).toString())
        restored.number("rosterStart")?.instant()?.day()?.let {
            values.putString("rosterMonth", java.time.YearMonth.from(it).toString())
        }
        values.apply()
    }

    fun cloudRead(version: JSONObject, onResult: (JSONObject) -> Unit) = work("Reading Cloud Backup…") {
        val key = cloudKey ?: error("Connect Cloud Backup first.")
        onResult(io { cloud.download(key, version) })
    }

    fun cloudDisconnect() = save("Disconnect Cloud Backup") {
        secrets.write("cloud", null)
        cloudKey = null
        cloudConnected = false
        setAutoCloud(false)
    }

    fun forgetCwp() = save("Crew Web Portal") {
        secrets.write("cwp", null)
        cwpAccount = null
    }

    private fun rosterWork(
        title: String,
        initial: RosterSyncProgress,
        task: suspend ((RosterSyncProgress) -> Unit) -> Unit
    ) = work(title, cancellable = true) {
        val context = currentCoroutineContext()
        rosterSyncProgress = initial
        try {
            task { next ->
                context.ensureActive()
                rosterSyncProgress = next.copy(fromPortal = initial.fromPortal)
            }
        } finally {
            matchingJob?.cancel()
            matchingJob = null
            earlyReview = null
            rosterSyncProgress = null
        }
    }

    fun stopMatchingAndReview() {
        if (rosterSyncProgress?.canReview != true) return
        earlyReview?.complete(Unit)
    }

    fun cwpDownload(username: String, password: String, range: CwpRange, from: LocalDate?, individually: Boolean) =
        rosterWork("Downloading roster…", RosterSyncProgress.Connecting) { progress ->
            check(canSyncRoster) { "Complete career progression before syncing." }
            val saved = loadSecret("cwp")
            val account = username.trim().ifBlank { saved?.text("username").orEmpty() }
            val pass = password.ifBlank { saved?.takeIf { it.text("username") == account }?.text("password").orEmpty() }
            require(account.isNotBlank() && pass.isNotEmpty()) { "Enter your CWP staff number and password." }
            try {
                val pending = book.pendingRosterReplacementIDs()
                val requestedFrom = if (pending.isEmpty() || range == CwpRange.ALL) null else entries.asSequence()
                    .filter { it.id in pending }.mapNotNull { entry ->
                        entry.rosterSourceID()?.substringBefore('|')?.toLongOrNull()?.let {
                            runCatching { LocalDate.ofEpochDay(it).withDayOfMonth(1) }.getOrNull()
                        }
                    }.minOrNull()
                val effectiveRange = if (requestedFrom == null) range else CwpRange.FROM
                val effectiveFrom = listOfNotNull(requestedFrom, from.takeIf { range == CwpRange.FROM }).minOrNull()
                val roster = io { cwp.download(account, pass, effectiveRange, effectiveFrom, individually, profile, entries, progress) }
                val review = matchRosterRegistrations(roster, progress)
                secrets.write("cwp", json("username" to account, "password" to pass))
                cwpAccount = account
                importSelection = null
                importReview = review.copy(fromRosterSync = true)
            } catch (pending: CwpRevisionRequired) {
                secrets.write("cwp", json("username" to account, "password" to pass))
                cwpAccount = account
                revision = pending.revision
            }
        }

    fun clearRevision() { revision = null }

    fun readRosterPdf(timeMode: CwpTimeMode? = null, read: () -> ByteArray) = rosterWork(
        "Reading roster PDF…", RosterSyncProgress.Importing.copy(fromPortal = false)
    ) { progress ->
        check(canSyncRoster) { "Complete career progression before syncing." }
        val bytes = io(read)
        val roster = try { io { cwp.readPdf(bytes, profile, entries, timeMode) } }
        catch (_: CwpPdfTimeModeRequired) {
            pendingRosterPdf = bytes
            choosingRosterTimeMode = true
            return@rosterWork
        }
        val review = matchRosterRegistrations(roster, progress)
        importSelection = null
        importReview = review
    }

    fun dismissRosterTimeMode() {
        pendingRosterPdf = null
        choosingRosterTimeMode = false
    }

    fun chooseRosterTimeMode(timeMode: CwpTimeMode) {
        val bytes = pendingRosterPdf ?: return
        dismissRosterTimeMode()
        readRosterPdf(timeMode) { bytes }
    }

    suspend fun prepareExternalImport(review: ImportReview): ImportReview {
        val existing = entries
        return withContext(Dispatchers.Default) { reconcileExternalImports(review, existing, regoLookup::airport) }
    }

    fun saveImport(review: ImportReview, selected: Set<String>, onDone: () -> Unit) = save("Import logbook") {
        val imported = review.entries.filter { it.key in selected }
        val (withRegistrations, registrationCount) = applyRegistrationMatches(book, review.registrationMatches)
        val existing = effectiveEntries(withRegistrations).associateBy(Entry::id)
        val merged = mergeImportedFlights(withRegistrations, imported, review.links, existing)
        val externalUpdates = review.externalLinks.mapNotNull { link ->
            existing[link.savedID]?.let { flight -> flight.fillingImportedBlanks(link.source).takeUnless { it.raw.same(flight.raw) } }
        }
        val next = editBook(merged, externalUpdates, updateExisting = true, userEdited = true)
        if (review.days.isNotEmpty()) {
            val merged = mergeRosterDays(book.objectValue("roster").list("days"), review.days)
            next.put("roster", json("days" to JSONArray(merged)))
        }
        review.opening?.let { next.put("openingBalance", mergeOpeningBalances(book.optJSONObject("openingBalance"), it)) }
        commit(next)
        if (review.fromRosterSync) flightAwareFollowUp = regoLookup.followUp(entries)
        if (!review.roster) importedCorrectionIDs = (imported.filterNot(Entry::simulator) + externalUpdates)
            .map(Entry::id).toSet().takeIf { it.isNotEmpty() }
        importReview = null
        importSelection = null
        toast = when {
            externalUpdates.isNotEmpty() -> "${imported.size} new entries saved · ${externalUpdates.size} flights updated"
            registrationCount > 0 -> "${imported.size} new entries saved · $registrationCount registrations filled"
            else -> "${imported.size} entr${if (imported.size == 1) "y" else "ies"} saved"
        }
        onDone()
    }

    private fun mergeImportedFlights(base: JSONObject, imported: List<Entry>, links: List<RosterLink>,
                                     existing: Map<String, Entry>): JSONObject {
        val corrections = links.mapNotNull { link ->
            existing[link.savedID]?.let { applyRosterLink(it, link.source, regoLookup::airport) }
        }
        return editBook(editBook(base, imported, updateExisting = false), corrections, updateExisting = true)
    }

    var importedCorrectionIDs by mutableStateOf<Set<String>?>(null)
    var importRegistrationProgress by mutableStateOf<RosterSyncProgress?>(null)
        private set

    fun reviewSavedImports() {
        importedCorrectionIDs = entries.filter { !it.simulator && it.details.has("logTen") }.map(Entry::id).toSet()
    }

    suspend fun importedCorrections(ids: Set<String>): List<ImportCorrection> {
        val candidates = entries.filter { it.id in ids }
        val name = profile.text("fullName")
        return withContext(Dispatchers.Default) {
            val estimator = FlightLight(getApplication())
            candidates.mapNotNull { entry ->
                currentCoroutineContext().ensureActive()
                importCorrection(entry, name, estimator)
            }
        }
    }

    fun applyImportCorrections(proposals: List<ImportCorrection>, aircraft: Boolean, light: Boolean,
                               credit: Boolean, utc: Boolean, registrationIDs: Set<String>) =
        work("Applying corrections…", cancellable = registrationIDs.isNotEmpty()) {
            val current = entries.associateBy(Entry::id)
            val updates = proposals.mapNotNull { proposal ->
                proposal.takeIf { current[it.entry.id]?.raw?.same(it.entry.raw) == true }
                    ?.apply(aircraft, light, credit, utc)
            }
            if (updates.isNotEmpty()) commit(editBook(book, updates, updateExisting = true, userEdited = true))
            var matched = 0
            if (registrationIDs.isNotEmpty()) {
                val logbook = entries
                val targets = logbook.filter { it.id in registrationIDs && it.registration.isBlank() && !it.simulator }
                    .map { entry ->
                        if (!utc || entry.off != null) entry else reportedUtcTimes(entry)?.let { (off, on) ->
                            entry.copy(raw = entry.raw.copy().put("offBlock", off.apple()).put("onBlock", on.apple()))
                        } ?: entry
                    }.filter { it.off != null && it.on != null }
                val targetsById = targets.associateBy(Entry::id)
                if (targets.isNotEmpty()) {
                    importRegistrationProgress = RosterSyncProgress(3, "Matching aircraft",
                        "Preparing registration lookup.", fromPortal = false, flights = targets.size)
                    try {
                        val results = io {
                            regoLookup.openArchive(logbook.map { targetsById[it.id] ?: it }, registrationArchive(), targets) { step ->
                                viewModelScope.launch {
                                    if (importRegistrationProgress != null) importRegistrationProgress =
                                        RosterSyncProgress.matching(targets.size, step.matches.size, step).copy(fromPortal = false, canReview = false)
                                }
                            }
                        }
                        val originals = logbook.associateBy(Entry::id)
                        val verified = results.mapNotNull { result ->
                            originals[result.id]?.let { setRegistration(it, result.registration) }
                        }
                        matched = applyRegistrationSync(verified, offerFlightAware = false)
                    } finally {
                        importRegistrationProgress = null
                    }
                }
            }
            if (registrationIDs.isNotEmpty()) flightAwareFollowUp = regoLookup.followUp(entries.filter { it.id in registrationIDs })
            importedCorrectionIDs = null
            toast = "${updates.size} flights updated" + if (registrationIDs.isNotEmpty()) " · $matched registrations found" else ""
        }

    fun providerAccess(provider: Provider): ProviderAccess? =
        loadSecret("provider-" + provider.name)?.let { ProviderAccess(it.text("key"), it.text("id")) }

    fun saveProviderAccess(provider: Provider, access: ProviderAccess?) = save(provider.title) {
        if (access != null) require(access.key.isNotBlank() && access.key.length <= 4096 && access.appId.length <= 400) {
            "Enter valid provider credentials."
        }
        secrets.write("provider-" + provider.name, access?.let { json("key" to it.key, "id" to it.appId) })
        if (access == null) setProviderEnabledForSync(provider, false)
    }

    fun providerEnabledForSync(provider: Provider): Boolean =
        preferences.getBoolean("registration-provider-sync-" + provider.name, false)

    fun setProviderEnabledForSync(provider: Provider, enabled: Boolean) {
        preferences.edit().putBoolean("registration-provider-sync-" + provider.name, enabled).apply()
    }

    private fun readArchiveBytes(): ByteArray? = try {
        archiveFile.openRead().use { it.readBounded(64_000_000) }
    } catch (_: java.io.FileNotFoundException) {
        null
    }

    fun registrationArchive(): List<Movement> = readArchiveBytes()?.let(::readMovements).orEmpty()

    fun addRegistrationArchive(incoming: List<Movement>): List<Movement> {
        val unique = (registrationArchive() + incoming).distinct()
        val payload = json("format" to "jlog-adsb-archive-v2", "flights" to JSONArray(unique.map { item ->
            json("flight_id" to digest("${item.number}/${item.registration}/${item.departure}/${item.origin}/${item.destination}".toByteArray()).hex(),
                "callsign" to item.number, "registration" to item.registration, "start_ts" to item.departure.toString(),
                "end_ts" to item.arrival?.toString(), "start_airport_ident" to item.origin.takeIf(String::isNotBlank),
                "end_airport_ident" to item.destination.takeIf(String::isNotBlank), "is_movement_report" to item.origin.isNotBlank(),
                "requires_arrival_match" to item.requiresArrival, "start_point" to item.from?.let { json("coordinates" to JSONArray(it.coordinates)) },
                "end_point" to item.to?.let { json("coordinates" to JSONArray(it.coordinates)) })
        })).toString().toByteArray()
        require(payload.size <= 64_000_000) { "The combined registration archive exceeds 64 MB." }
        writeAtomic(archiveFile, payload)
        return unique
    }

    private fun writeAtomic(file: android.util.AtomicFile, bytes: ByteArray) {
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    private suspend fun matchRosterRegistrations(review: ImportReview, progress: (RosterSyncProgress) -> Unit): ImportReview {
        val existing = entries
        val existingByID = existing.filterNot(Entry::simulator).associateBy(Entry::id)
        val excluded = book.excludedFlightIDs()
        val previous = existing + effectiveEntries(book, includeDeleted = true).filter { !it.simulator && it.id in excluded } +
            book.list("simulatorFlights").map { Entry(true, it) }
        val deletedSessions = book.deletedFlightIDs()
        val eligible = review.entries.filterNot { if (it.simulator) it.id in deletedSessions else it.id in excluded }
        val overlap = io { reconcileRosterImports(review.copy(entries = eligible), previous, regoLookup::airport) }
        val links = overlap.links.associate { it.source.id to it.savedID }
        val verified = eligible.map { incoming ->
            val saved = existingByID[incoming.id] ?: links[incoming.id]?.let(existingByID::get)
            if (saved != null && incoming.registration.isBlank() && saved.registration.isNotBlank() &&
                sameRegistrationSector(incoming, saved)) setRegistration(incoming, saved.registration) else incoming
        }
        val flights = verified.filterNot(Entry::simulator)
        val known = flights.filter { it.registration.isNotBlank() }.map(Entry::id).toSet()
        val rosterIDs = flights.map { it.id to (links[it.id] ?: it.id) }
        val early = CompletableDeferred<Unit>()
        earlyReview = early
        val latest = java.util.concurrent.atomic.AtomicReference<List<Entry>>(emptyList())
        fun matched(matches: List<Entry>): Int {
            val found = matches.map(Entry::id).toSet()
            return rosterIDs.count { (source, saved) -> source in known || source in found || saved in found }
        }
        progress(RosterSyncProgress.matching(flights.size, known.size, RegistrationProgress(RegistrationStage.LOCAL, emptyList())))
        val providers = Provider.entries.filter(::providerEnabledForSync).mapNotNull { provider ->
            providerAccess(provider)?.let { provider to it }
        }.toMap()
        val task = viewModelScope.async(Dispatchers.IO) {
            runInterruptible {
                regoLookup.rosterImport(existing, registrationArchive(), verified, review.coveredRosterDates, providers = providers) { update ->
                    latest.set(update.matches)
                    viewModelScope.launch {
                        if (earlyReview === early && !early.isCompleted) {
                            progress(RosterSyncProgress.matching(flights.size, matched(update.matches), update))
                        }
                    }
                }
            }
        }
        matchingJob = task
        val found = try {
            select<List<Entry>> {
                task.onAwait { it }
                early.onAwait { task.cancel(); latest.get() }
            }
        } finally {
            earlyReview = null
            matchingJob = null
            task.cancel()
        }
        progress(RosterSyncProgress.review(flights.size, matched(found)))
        return io {
            registrationReview(review, verified, previous, existingByID, found).copy(
                rosterFlightCount = flights.size, rosterRegistrationsMatched = matched(found))
        }
    }

    private fun registrationReview(review: ImportReview, verified: List<Entry>, previous: List<Entry>,
                                   existingByID: Map<String, Entry>, found: List<Entry>): ImportReview {
        val coveredDays = review.coveredRosterDates
        val matches = found.associateBy(Entry::id)
        val available = verified.map { source ->
            val match = matches[source.id]
            if (match != null && sameRegistrationSector(source, match)) setRegistration(source, match.registration) else source
        }
        val sources = available.filterNot(Entry::simulator).groupBy(Entry::id)
        val pending = book.pendingRosterReplacementIDs()
        val candidates = existingByID.values.filter { it.id in pending }.mapNotNull { saved ->
            val source = saved.rosterSourceID()?.let { sources[it]?.singleOrNull() } ?: return@mapNotNull null
            if (source.off == saved.off && source.on == saved.on && (source.type.isBlank() || source.type == saved.type)) null
            else RosterReplacement(saved, source)
        }
        val result = reconcileRosterImports(review.copy(entries = available), previous, regoLookup::airport)
        return result.copy(
            links = result.links.filter { link ->
                existingByID[link.savedID]?.let(regoLookup::rosterDate) in coveredDays ||
                    review.reportDates[link.source.id] in coveredDays
            },
            rosterReplacements = candidates,
            registrationMatches = matches.values.filter { it.id in existingByID }
        )
    }

    fun hasFlightAwareKey() = loadSecret("flightaware") != null

    fun flightAwareKey() = loadSecret("flightaware")?.text("key") ?: error("Save a FlightAware key first.")

    fun saveFlightAwareKey(key: String, onSaved: () -> Unit) = save("FlightAware AeroAPI") {
        require(key.isNotBlank() && key.length <= 400) { "Enter a valid AeroAPI key." }
        secrets.write("flightaware", json("key" to key.trim()))
        onSaved()
    }

    fun applyRegistrationSync(matches: List<Entry>, offerFlightAware: Boolean): Int {
        val (updated, count) = applyRegistrationMatches(book, matches)
        if (count > 0) commit(updated)
        if (offerFlightAware) flightAwareFollowUp = regoLookup.followUp(entries)
        return count
    }

    fun saveRegistrations(matches: List<Entry>) = save("Save registration matches") {
        val (updated, count) = applyRegistrationMatches(book, matches)
        if (count > 0) commit(updated)
        toast = "$count registrations saved"
    }

    fun clearFlightAndSimulatorEntries(onDone: () -> Unit) = save("Clear entries") {
        check(!webSyncMutex.isLocked) { "Wait for device sync to finish, then try again." }
        commit(clearedLogbookEntries(book, cwp::isSimulatorDuty))
        forgetJRosterConnection(revokeRelay = true)
        setAutoSync(false)
        setAutoCloud(false)
        pendingSync = null
        lastSync = null
        lastSharedReport = null
        importReview = null
        toast = "Flights and simulator sessions cleared"
        onDone()
    }

    fun replaceWithEmpty() = save("Reset logbook") {
        commit(emptyBook(), restore = true)
        forgetJRosterConnection(revokeRelay = true)
        secrets.clear()
        archiveFile.delete()
        recoveryFile.delete()
        preferences.edit().clear().apply()
        advanceIntroduction(completedIntroductionStep)
        credential = null
        cloudKey = null
        webEnabled = false
        pairedIPad = false
        iPadJRosterStatus = null
        iPadCloudBackupSettings = null
        cloudConnected = false
        automaticSync = false
        automaticCloud = false
        shareReports = false
        night = true
        groups = emptyList()
        customAircraft = emptyList()
        lastSharedReport = null
        pair = null
        cwpAccount = null
        signInCode = null
        pendingSync = null
        lastSync = null
        toast = "Logbook reset"
    }
}

private fun UUIDCheck(value: String) = runCatching { java.util.UUID.fromString(value) }.isSuccess

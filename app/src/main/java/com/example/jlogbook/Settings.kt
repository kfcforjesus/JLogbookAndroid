package com.example.jlogbook

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate

@Composable internal fun SettingsScreen(state: LogbookState, open: (Screen) -> Unit, subscriptionsEnabled: Boolean = false, entriesCleared: () -> Unit = {}) {
    val p = PaletteNow.current
    LaunchedEffect(state.webEnabled) {
        if (state.webEnabled) state.checkIPadConnection()
    }
    FlowPage {
        SettingsDisclosure("Backup & Export", "backup") {
            OpenRow("Logbook backups", symbol = "backup") { open(Screen("backups")) }
            OpenRow("Logbook export", symbol = "import") { open(Screen("exports")) }
        }
        SettingsDisclosure("Web access", "globe", expandedByDefault = true,
            status = if (state.webEnabled) "Enabled" else "Disabled",
            statusColor = if (state.webEnabled) p.green else p.muted) {
            if (state.webEnabled) {
                state.lastSync?.let { ValueRow("Last synced", "${it.day().label()} ${it.clock()} UTC") }
                ButtonTile("Sync now", "down") { state.sync() }
                if (state.pendingSync != null) OpenRow("Review sync conflicts", symbol = "filter") { open(Screen("conflicts")) }
            }
            OpenRow("Web access settings", symbol = "globe") { open(Screen("web")) }
            if (subscriptionsEnabled) OpenRow("Subscription", symbol = "profile") { open(Screen("subscription")) }
        }
        SettingsDisclosure("Connected Apps & Devices", "devices", expandedByDefault = true) {
            val rosterConnected = state.jRosterConnected || state.managedJRosterOnIPad != null
            val rosterTitle = when {
                rosterConnected -> "JRoster connected"
                state.jRosterAwaitingApproval -> "JRoster approval pending"
                else -> "Connect JRoster"
            }
            val iPadConnected = state.webEnabled && state.pairedIPad
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ConnectionTile(rosterTitle, R.drawable.jroster_icon, rosterConnected, Modifier.weight(1f)) {
                    open(Screen("jroster"))
                }
                ConnectionTile(if (iPadConnected) "iPad connected" else "Connect iPad", R.drawable.jlogbook_logo, iPadConnected, Modifier.weight(1f)) {
                    open(Screen("device-sync"))
                }
            }
        }
        SettingsDisclosure("Aircraft registration lookup", "plane", expandedByDefault = true) {
            ButtonTile("Rego Sync", "search") { open(Screen("rego")) }
        }
        SettingsDisclosure("Opening totals", "book") {
            val balance = state.book.optJSONObject("openingBalance")
            if (balance != null) {
                ValueRow("Flight time", "${hours(balance.list("aircraft").sumOf(::openingFlightMinutes))} h")
                ValueRow("Simulator time", "${hours(balance.list("simulators").sumOf { it.whole("minutes") })} h")
            }
            OpenRow(if (balance == null) "Add opening totals" else "Edit opening totals", symbol = "book") { open(Screen("opening-totals")) }
        }
        SettingsDisclosure("Master Reset", "settings", titleColor = p.warning) {
            ButtonTile("Clear flights and simulator sessions", "plane", primary = false, foreground = p.warning) {
                state.message = Message("Clear flights and simulator sessions?",
                    "This clears flights, simulator sessions, their corrections and carried-forward hours on this device. Your profile, career progression and saved sign-ins stay in place. Automatic backup and device sync turn off on this device, and existing online copies stay available.",
                    "plane", "Clear Entries", "Cancel", { state.clearFlightAndSimulatorEntries(entriesCleared) }, true)
            }
            ButtonTile("Erase local data", primary = false, foreground = p.red) {
                state.message = Message("Erase JLogbook on this device?", "This erases your pilot profile, flights, roster, corrections, local recovery copies, settings and saved sign-ins on this device. Keep your recovery codes for cloud backups and JLogbook Web. Exported files and online copies stay available.",
                    "backup", "Erase Local Data", "Cancel", { state.replaceWithEmpty() }, true)
            }
        }
    }
}

@Composable private fun SettingsDisclosure(
    title: String, symbol: String, expandedByDefault: Boolean = false, status: String? = null,
    statusColor: androidx.compose.ui.graphics.Color = PaletteNow.current.muted,
    titleColor: androidx.compose.ui.graphics.Color = PaletteNow.current.tint,
    content: @Composable ColumnScope.() -> Unit
) {
    val p = PaletteNow.current
    var expanded by rememberSaveable { mutableStateOf(expandedByDefault) }
    Panel {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button) { expanded = !expanded }.heightIn(min = 42.dp),
            verticalAlignment = Alignment.CenterVertically) {
            PanelTitle(title, symbol, titleColor) {
                status?.let { Txt(it, 12, color = statusColor, bold = true) }
                Glyph(if (expanded) "down" else "next", p.faint, Modifier.size(16.dp))
            }
        }
        if (expanded) content()
    }
}

@Composable private fun ConnectionTile(
    title: String, @DrawableRes artwork: Int, connected: Boolean, modifier: Modifier, onTap: () -> Unit
) {
    val p = PaletteNow.current
    val color = if (connected) p.green else p.tint
    val shape = RoundedCornerShape(11.dp)
    Column(
        modifier.fillMaxHeight().heightIn(min = 60.dp)
            .clip(shape)
            .background(color.copy(alpha = if (connected) 0.24f else 0.10f))
            .border(1.dp, color.copy(alpha = 0.16f), shape)
            .clickable(role = Role.Button, onClick = onTap)
            .padding(horizontal = 6.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically)
    ) {
        Image(painterResource(artwork), contentDescription = null,
            modifier = Modifier.size(24.dp).clip(RoundedCornerShape(5.dp)))
        Txt(title, 13, bold = true, color = color, alignment = TextAlign.Center)
    }
}

@Composable internal fun DeviceSyncScreen(
    state: LogbookState, open: (Screen) -> Unit, close: () -> Unit, onLinked: () -> Unit
) {
    if (state.webEnabled) {
        IPadConnectionScreen(state, close, onLinked) { open(Screen("conflicts")) }
        return
    }
    val p = PaletteNow.current
    SheetPage("Connect iPad", "devices", close) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Txt("One logbook across both devices", 18, bold = true)
            Txt("Keep flights, simulator sessions, pilot details and career progression in sync between your phone and iPad while JLogbook is open.", color = p.muted)
        }
        Panel(spacing = 12) {
            Txt("If your iPad already syncs your logbook, get a four-digit code here and approve it on your iPad.", color = p.muted)
            ButtonTile("Connect to iPad Logbook", "devices") { open(Screen("pair")) }
        }
        Panel(spacing = 12) {
            Txt("If this phone has the logbook you want to use, set up sync here first. Then enter the four-digit code shown on your iPad.", color = p.muted)
            ButtonTile("Start Sync from This Phone", "book", primary = false) {
                state.message = Message(
                    "Start sync from this phone?",
                    "JLogbook will use the logbook on this phone to set up your private sync account. Then you can approve a four-digit code from your iPad.",
                    "devices", "Set Up Device Sync", "Cancel", { state.enableWeb(forDeviceSync = true) {} }
                )
            }
        }
    }
}

@Composable internal fun WebScreen(state: LogbookState, activity: MainActivity, open: (Screen) -> Unit, close: () -> Unit) {
    val p = PaletteNow.current
    SheetPage("Web access", "globe", close) {
        Panel(edge = if (state.webEnabled) p.green.copy(alpha = 0.55f) else p.border) {
            PanelTitle(if (state.webEnabled) "Web access enabled" else "Web access disabled", "globe",
                if (state.webEnabled) p.green else p.tint)
            Txt("jtools.com.au/JLogbook", 14, color = p.muted)
            if (state.webEnabled) {
                val code = state.signInCode
                if (code != null) CodeCard(code.text("code"), "Browser sign-in code", "Single use · ${code.whole("expiresIn")} seconds")
                ButtonTile("Generate browser sign-in code", "filter") { state.browserCode() }
                ButtonTile("Open JLogbook Web", "globe", primary = false) { activity.openWebsite(portal) }
                ButtonTile("Sync now", "down", primary = false) { state.sync() }
                ToggleRow("Sync while JLogbook is open", state.automaticSync) { state.setAutoSync(it) }
                ToggleRow("Share Additional Reports", state.shareReports, "Includes roster workload and duty reports.") { state.updateReportSharing(it) }
            } else {
                Txt("Connect your logbook to use the browser or sync with your iPad or iPhone.", color = p.muted)
                ButtonTile("Link this Android device", "globe") { open(Screen("pair")) }
                ButtonTile("Enable Web access", "plus", primary = false) {
                    state.message = Message("Enable Web access?", "This sends your flight and simulator records to your private JLogbook Web account.",
                        "globe", "Enable", "Cancel", { state.enableWeb {} })
                }
                ButtonTile("Use a Web recovery key", "backup", primary = false) { open(Screen("web-recovery")) }
            }
        }
        if (state.webEnabled) {
            if (state.pendingSync != null) Panel {
                PanelTitle("Review sync conflicts", "filter", p.warning)
                OpenRow("Choose entry versions", "${state.pendingSync?.conflicts?.size ?: 0} differing entries") { open(Screen("conflicts")) }
            }
            Panel {
                PanelTitle("Web account & requests", "settings")
                OpenRow("Linked devices", symbol = "globe") { open(Screen("linked")) }
                OpenRow("Web account & requests", symbol = "filter") { open(Screen("web-tools")) }
            }
            Panel {
                PanelTitle("Connection", "globe")
                ButtonTile("Disconnect this device", primary = false) {
                    state.message = Message("Disconnect this device?", "Your files and the other connected devices will still be available.",
                        "globe", "Disconnect", "Cancel", { state.disconnectWeb {} })
                }
                ButtonTile("Disable Web access for all devices", primary = false, foreground = p.red) {
                    state.message = Message("Disable Web access?", "This removes the server copy and signs out every linked device and browser.",
                        "globe", "Disable Web access", "Cancel", { state.disableWeb {} }, true)
                }
            }
        }
    }
}

@Composable internal fun CodeCard(code: String, title: String, subtitle: String) {
    val p = PaletteNow.current
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().background(p.inset, RoundedCornerShape(14.dp)).padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Txt(title, 13, bold = true, color = p.muted)
        Txt(if (code.length == 8) code.chunked(4).joinToString(" ") else code, if (code.length > 12) 17 else 30, bold = true, color = p.tint)
        Txt(subtitle, 12, color = p.muted)
        ButtonTile("Copy code", modifier = Modifier, primary = false) {
            val clip = ClipData.newPlainText(title, code)
            if (android.os.Build.VERSION.SDK_INT >= 24) clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        }
    }
}

@Composable internal fun PairScreen(state: LogbookState, close: () -> Unit, onLinked: () -> Unit) {
    val p = PaletteNow.current
    val draft = state.pair
    var remaining by remember { mutableLongStateOf(0L) }
    LaunchedEffect(draft?.token, draft?.identifier) {
        val current = draft ?: return@LaunchedEffect
        while (current.identifier == null) {
            remaining = (current.expires.epochSecond - Instant.now().epochSecond).coerceAtLeast(0)
            try { state.pollPair() } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* A transient network error is retried while the code is open. */ }
            delay(4000)
        }
    }
    SheetPage("Link this device", "devices", close, back = "Cancel") {
        Panel {
            if (draft == null) {
                Txt("Generate a four-digit code on this phone. You’ll approve it on your iPad, where your logbook is already syncing.", color = p.muted)
                ButtonTile("Generate Linking Code", "plus") { state.startPair() }
            } else if (draft.identifier == null) {
                Txt("On your iPad, open JLogbook → Settings → Connected Apps & Devices → Connect Phone. Tap Enter Linking Code, enter this code, then review and approve the request.", color = p.muted)
                CodeCard(draft.code, "Device linking code", if (remaining > 0) "Expires in ${remaining / 60}:${"%02d".format(remaining % 60)}" else "Checking approval")
                Txt("Waiting for approval", 13, bold = true, color = p.warning)
                ButtonTile("Generate a new code", primary = false) { state.startPair() }
            } else {
                LabelLine("Device approved", p.green, "check")
                Txt("JLogbook combines entries from both devices and counts matching flights and simulator sessions once.", color = p.muted)
                ButtonTile("Link and Sync", "down") { state.finishPair(onLinked) }
            }
        }
    }
}

@Composable private fun LabelLine(title: String, color: androidx.compose.ui.graphics.Color, glyph: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Glyph(glyph, color, Modifier.size(19.dp))
        Txt(title, 15, bold = true, color = color)
    }
}

private suspend fun LogbookState.checkIPadConnection() {
    try {
        refreshIPadConnection()
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (_: Exception) {
        // Keep the most recent confirmed state until a refresh succeeds.
    }
}

@Composable private fun IPadConnectionScreen(
    state: LogbookState, close: () -> Unit, onLinked: () -> Unit, openConflicts: () -> Unit
) {
    val p = PaletteNow.current
    var code by rememberSaveable { mutableStateOf("") }
    var approvedUntil by rememberSaveable { mutableLongStateOf(0L) }
    var checked by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        state.checkIPadConnection()
        checked = true
    }
    LaunchedEffect(approvedUntil) {
        if (approvedUntil == 0L) return@LaunchedEffect
        while (Instant.now().epochSecond < approvedUntil) {
            state.checkIPadConnection()
            if (state.pairedIPad) {
                onLinked()
                return@LaunchedEffect
            }
            delay(4_000)
        }
        approvedUntil = 0L
    }
    SheetPage(if (state.pairedIPad) "Connected to iPad" else "Connect iPad", "devices", close) {
        if (state.pairedIPad) {
            Panel(edge = p.green.copy(alpha = 0.5f)) {
                PanelTitle("iPad connected", "check", p.green)
                ButtonTile("Disconnect this phone", primary = false, foreground = p.red) {
                    state.message = Message(
                        "Disconnect from iPad?",
                        "This stops syncing on this phone. Your logbook stays available on both devices.",
                        "devices", "Disconnect", "Cancel", { state.disconnectIPad(close) }, true
                    )
                }
            }
        } else if (approvedUntil != 0L) {
            Panel {
                PanelTitle("Waiting for iPad", "devices")
                Txt("On your iPad, tap Link and Sync to finish connecting.", color = p.muted)
            }
        } else {
            Panel {
                PanelTitle("Enter Linking Code", "devices")
                Txt("On your iPad, open Settings → Connected Apps & Devices → Connect Phone → Connect to Phone Logbook and generate a four-digit code.", color = p.muted)
                Input("Four-digit linking code", code, { code = it.filter { digit -> digit in '0'..'9' }.take(4) }, keyboard = digitsKeyboard)
                ButtonTile("Review linking request", "check", enabled = checked && code.length == 4) {
                    state.webAction("Checking linking code…", "device-link-preview", json("code" to code)) { request ->
                        if (request.text("label") != "iPad") {
                            state.message = Message("Use the code from your iPad", "This phone can connect to one iPad.", "devices")
                        } else {
                            state.message = Message("Approve iPad?", "This iPad will be able to sync your flights, simulator sessions, pilot details and career progression.",
                                "devices", "Approve device", "Cancel", {
                                    state.webAction("Approving iPad…", "device-link-approve", json("id" to request.text("id"), "label" to "Android")) {
                                        code = ""
                                        state.setAutoSync(true)
                                        approvedUntil = Instant.now().epochSecond + 180
                                    }
                                })
                        }
                    }
                }
            }
        }
        Panel {
            PanelTitle("Device sync", "devices")
            ButtonTile("Sync Now", "down", primary = false) { state.sync() }
            ToggleRow("Sync while JLogbook is open", state.automaticSync) { state.setAutoSync(it) }
            state.lastSync?.let { ValueRow("Last synced", "${it.day().label()} ${it.clock()} UTC") }
            if (state.pendingSync != null) ButtonTile("Review Sync Changes", "filter", onTap = openConflicts)
        }
    }
}

@Composable internal fun WebRecoveryScreen(state: LogbookState, close: () -> Unit) {
    var key by remember { mutableStateOf("") }
    SheetPage("Recover Web access", "backup", close, back = "Cancel") {
        Panel {
            PanelTitle("Web recovery key", "backup")
            Input("Recovery key", key, { key = it }, secret = true)
            ButtonTile("Recover Web access", "check", enabled = key.isNotBlank()) {
                state.message = Message("Recover Web access?", "Recovery replaces the previous device credential. Use device linking to keep access on both devices.",
                    "globe", "Recover access", "Cancel", { state.recoverWeb(key, close) })
            }
        }
    }
}

@Composable internal fun WebToolsScreen(state: LogbookState, open: (Screen) -> Unit, close: () -> Unit) {
    var sessions by remember { mutableStateOf(emptyList<JSONObject>()) }
    var requests by remember { mutableStateOf(emptyList<JSONObject>()) }
    var recovery by remember { mutableStateOf("") }
    fun loadSessions() = state.webAction("Loading browser sessions…", "sessions-device") { sessions = it.list("sessions") }
    fun loadRequests() = state.webAction("Loading requests…", "requests-device") { requests = it.list("requests") }
    SheetPage("Web account & requests", "settings", close) {
        Panel {
            PanelTitle("Linked devices", "globe")
            ButtonTile("Manage linked devices", primary = false) { open(Screen("linked")) }
        }
        Panel {
            PanelTitle("Browser sessions", "globe")
            ButtonTile("Load browser sessions", primary = false, onTap = ::loadSessions)
            sessions.forEach { item ->
                OpenRow(item.text("label"), "Expires ${Instant.ofEpochSecond(item.optLong("expires")).day().label()}", "globe") {
                    state.message = Message("Sign out this browser?", item.text("label"), "globe", "Sign out", "Cancel", {
                        state.webAction("Revoking browser session…", "revoke-device-session", json("id" to item.text("id"))) {
                            sessions = sessions.filterNot { it.text("id") == item.text("id") }
                        }
                    })
                }
            }
        }
        Panel {
            PanelTitle("Transfer pilot profile", "profile")
            ButtonTile("Send pilot profile", primary = false, enabled = state.hasPilotDetails) {
                state.message = Message("Send pilot profile?", "This shares your pilot details and career progression with your linked devices.",
                    "profile", "Send profile", "Cancel", { state.uploadProfile() })
            }
            ButtonTile("Download pilot profile", primary = false) {
                state.downloadProfile { received ->
                    state.message = Message("Apply pilot profile?", received.text("fullName"), "profile", "Apply profile", "Cancel", {
                        state.saveProfile(received) { state.toast = "Pilot profile updated" }
                    })
                }
            }
        }
        Panel {
            PanelTitle("Requests for this device", "filter")
            ButtonTile("Load requests", primary = false, onTap = ::loadRequests)
            requests.forEach { item ->
                val roster = item.text("kind") == "roster"
                val title = if (roster) "Roster import" else "Registration lookup"
                ValueRow(title, item.text("state").replaceFirstChar(Char::uppercaseChar), inset = true)
                if (item.text("state") in listOf("pending", "reviewing")) {
                    ButtonTile("Review $title", primary = false) {
                        if (roster && !state.canSyncRoster) {
                            state.message = Message("Finish setup to sync", "Complete your career progression first.", "profile",
                                "Review career progression", "Cancel", { open(Screen(if (state.hasProfile) "career" else "pilot")) })
                        } else {
                            state.webAction("Opening request…", "update-device-request", json("id" to item.text("id"), "state" to "reviewing")) {
                                requests = it.list("requests"); open(Screen(if (roster) "sync" else "rego"))
                            }
                        }
                    }
                    ButtonTile("Mark completed", primary = false) {
                        state.webAction("Updating request…", "update-device-request", json("id" to item.text("id"), "state" to "completed")) {
                            requests = it.list("requests")
                        }
                    }
                }
            }
        }
        Panel {
            PanelTitle("Web recovery key", "backup")
            if (recovery.isNotBlank()) CodeCard(recovery, "Web recovery key", "Keep this key somewhere private.")
            ButtonTile("Generate new recovery key", primary = false) {
                state.message = Message("Generate a recovery key?", "A new key replaces any previously saved Web recovery key.", "backup",
                    "Generate key", "Cancel", {
                        state.webAction("Generating recovery key…", "recovery-key", json()) { recovery = it.getString("key") }
                    })
            }
        }
    }
}

@Composable internal fun ConflictScreen(state: LogbookState, review: PendingSync, close: () -> Unit) {
    val choices = remember(review) { mutableStateMapOf<String, Boolean>() }
    SheetPage("Review sync conflicts", "filter", close, footer = {
        ButtonTile("Apply choices", "check", enabled = choices.size == review.conflicts.size) { state.sync(choices.toMap()) }
    }) {
        review.conflicts.forEach { conflict ->
            Panel {
                PanelTitle(conflict.local.title, "plane")
                ValueRow("Android", conflict.local.searchable.trim() + " · " + hours(conflict.local.block) + " h", inset = true)
                ValueRow("Synced logbook", conflict.remote.searchable.trim() + " · " + hours(conflict.remote.block) + " h", inset = true)
                Pick("Keep entry from", when (choices[conflict.key]) { true -> "Android"; false -> "Synced logbook"; null -> "" },
                    listOf("Android", "Synced logbook")) { choices[conflict.key] = it == "Android" }
            }
        }
    }
}

@Composable internal fun BackupScreen(state: LogbookState, activity: MainActivity, open: (Screen) -> Unit, close: () -> Unit) {
    SheetPage("Logbook backup", "backup", close) {
        Panel {
            PanelTitle("Local backup", "backup")
            ButtonTile("Save logbook backup", "backup") {
                activity.export("JLogbook-Backup-${LocalDate.now()}.json", "application/json", backup(state.book).toString(2).toByteArray())
            }
            ButtonTile("Restore from backup", "import", primary = false) {
                activity.choose(arrayOf("application/json", "text/plain", "application/octet-stream")) { uri ->
                    state.work("Reading backup…") {
                        val data = state.io { JSONObject(activity.read(uri, 32 * 1024 * 1024).toString(Charsets.UTF_8)) }
                        val book = validatedBackup(data)
                        state.message = Message("Restore logbook backup?", "${book.list("flights").size} flights and ${book.list("simulatorFlights").size} simulator sessions.",
                            "backup", "Restore", "Cancel", { state.restoreBackup(data) })
                    }
                }
            }
        }
        Panel {
            PanelTitle("Cloud Backup", "backup")
            ButtonTile("Manage Cloud Backup", "globe", primary = false) { open(Screen("cloud")) }
        }
    }
}

@Composable internal fun CloudScreen(state: LogbookState, close: () -> Unit) {
    var key by remember { mutableStateOf("") }
    var showCode by remember { mutableStateOf(false) }
    var available by remember { mutableStateOf<List<JSONObject>?>(null) }
    SheetPage("Cloud Backup", "backup", close) {
        state.iPadCloudBackupSettings?.let { linked ->
            val p = PaletteNow.current
            Panel {
                PanelTitle("iPad cloud backup", "backup")
                val status = when {
                    linked.automatic -> "Automatic backups on"
                    linked.connected -> "Automatic backups off"
                    else -> "Cloud backup off"
                }
                Txt(status, bold = true, color = if (linked.automatic) p.green else p.text)
                Txt("Managed in JLogbook Settings on your iPad.", 13, color = p.muted)
            }
        }
        Panel {
            PanelTitle(if (state.cloudConnected) "Cloud Backup connected" else "Encrypted Cloud Backup", "backup")
            if (state.cloudConnected) {
                ButtonTile("Back up now", "backup") { state.cloudSave() }
                ToggleRow("Automatic cloud backups", state.automaticCloud) { state.setAutoCloud(it) }
                Txt("Up to ten cloud backups, with at least 24 hours between backups.", 13, color = PaletteNow.current.muted)
                ButtonTile("View backup versions", "clock", primary = false) { state.cloudVersions { available = it } }
                ButtonTile(if (showCode) "Hide recovery code" else "Show recovery code", primary = false) { showCode = !showCode }
                if (showCode) state.cloudRecoveryCode?.let { CodeCard(it, "Cloud recovery code", "Save this case-sensitive code in a password manager.") }
                ButtonTile("Disconnect Cloud Backup", primary = false) {
                    state.message = Message("Disconnect Cloud Backup?", "Backups remain in your cloud account.", "backup", "Disconnect", "Cancel", { state.cloudDisconnect() })
                }
            } else {
                ButtonTile("Set up cloud backup", "plus") { state.cloudSetup(null) { showCode = true } }
                Input("Existing recovery code", key, { key = it }, secret = true)
                ButtonTile("Connect cloud backup", "globe", primary = false, enabled = key.isNotBlank()) {
                    state.cloudSetup(key) { key = "" }
                }
            }
        }
        available?.let { versions ->
            Panel {
                PanelTitle("Cloud backups", "clock")
                if (versions.isEmpty()) Txt("No saved backups.")
                versions.forEach { version ->
                    val date = runCatching { Instant.parse(version.text("createdAt")) }.getOrNull()
                    OpenRow(date?.let { "${it.day().label()} ${it.clock()} UTC" } ?: "Backup",
                        "${version.whole("bytes") / 1024} KB", "backup") {
                        state.cloudRead(version) { snapshot ->
                            val backup = snapshot.getJSONObject("logbook")
                            val book = validatedBackup(backup)
                            state.message = Message("Restore cloud backup?", "${book.list("flights").size} flights and ${book.list("simulatorFlights").size} simulator sessions.",
                                "backup", "Restore", "Cancel", { state.restoreBackup(backup, snapshot) })
                        }
                    }
                }
            }
        }
    }
}

@Composable internal fun ExportScreen(state: LogbookState, activity: MainActivity, converter: LocalInterchange, close: () -> Unit) {
    var from by rememberSaveable { mutableStateOf("") }
    var to by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf("All entries") }
    fun entries(): List<Entry> {
        val start = from.takeIf(String::isNotBlank)?.let(LocalDate::parse)
        val end = to.takeIf(String::isNotBlank)?.let(LocalDate::parse)
        require(start == null || end == null || start <= end) { "The start date must be before the end date." }
        return state.entries.filter { entry ->
            val date = entry.date
            (start == null || date != null && date >= start) && (end == null || date != null && date <= end) &&
                (kind == "All entries" || entry.simulator == (kind == "Simulator"))
        }
    }
    fun export(format: String) = state.work("Preparing logbook export…") {
        val records = try { entries() } catch (_: java.time.DateTimeException) { throw IllegalArgumentException("Enter dates as YYYY-MM-DD.") }
        val stem = "JLogbook-${LocalDate.now()}"
        when (format) {
            "PDF", "Print" -> {
                val pdf = state.io { pdfExport(records, state.profile, state.book.optJSONObject("openingBalance").takeIf { from.isBlank() && to.isBlank() }) }
                if (format == "PDF") activity.export("$stem.pdf", "application/pdf", pdf) else activity.print(pdf)
            }
            "CSV" -> activity.export("$stem.csv", "text/csv", converter.export(records, false))
            "LogTen" -> activity.export("$stem-LogTen.txt", "text/tab-separated-values", converter.export(records, true))
        }
    }
    SheetPage("Logbook export", "import", close) {
        Panel {
            PanelTitle("Export selection", "filter")
            DateInput("From (optional)", from) { from = it }
            DateInput("Through (optional)", to) { to = it }
            Segments(listOf("All entries", "Flights", "Simulator"), kind, { kind = it })
        }
        Panel {
            PanelTitle("Logbook export", "book")
            ButtonTile("Export logbook PDF", "import") { export("PDF") }
            ButtonTile("Print logbook", "book", primary = false) { export("Print") }
            ButtonTile("Export for LogTen", "import", primary = false) { export("LogTen") }
            ButtonTile("Download CSV", "import", primary = false) { export("CSV") }
        }
    }
}

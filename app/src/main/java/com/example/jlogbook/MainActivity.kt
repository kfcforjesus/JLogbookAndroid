package com.example.jlogbook

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color as NativeColor
import android.net.Uri
import android.os.Bundle
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.FileOutputStream

class MainActivity : ComponentActivity() {
    private lateinit var model: LogbookState
    private var onFile: ((Uri) -> Unit)? = null
    private var pendingSave: Pair<ByteArray, String>? = null
    private var inForeground by mutableStateOf(false)
    internal var back: (() -> Boolean)? = null

    // The document launchers are registered with ComponentActivity, with no Fragment host.
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val handler = onFile
        onFile = null
        if (uri != null) handler?.invoke(uri)
    }
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val saveDocument = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = pendingSave
        pendingSave = null
        if (result.resultCode == Activity.RESULT_OK && pending != null) result.data?.data?.let { uri ->
            model.work("Saving file…") {
                model.io {
                    val output = contentResolver.openOutputStream(uri, "w") ?: error("JLogbook couldn’t open the selected file.")
                    output.use { it.write(pending.first) }
                }
                model.toast = pending.second
            }
        }
    }

    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val rosterApproval = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        model.finishJRosterApproval(result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK })
    }

    internal fun askJRosterApproval() {
        val intent = model.beginJRosterApproval() ?: return
        try {
            rosterApproval.launch(intent)
        } catch (_: ActivityNotFoundException) {
            model.finishJRosterApproval(null, couldOpen = false)
        }
    }

    internal fun openJRosterApp() {
        val intent = packageManager.getLaunchIntentForPackage(JRosterConnection.packageName)
        try {
            if (intent == null) throw ActivityNotFoundException()
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            model.message = Message("Open JRoster", "Install or update JRoster on this device.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = ViewModelProvider(this)[LogbookState::class.java]
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = NativeColor.TRANSPARENT
        window.navigationBarColor = NativeColor.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (back?.invoke() == true) return
                isEnabled = false
                try { onBackPressedDispatcher.onBackPressed() } finally { isEnabled = true }
            }
        })
        setContentView(ComposeView(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setContent {
                JTheme(model.night) {
                    SideEffect {
                        WindowCompat.getInsetsController(window, window.decorView).apply {
                            isAppearanceLightStatusBars = false
                            isAppearanceLightNavigationBars = !model.night
                        }
                    }
                    LogbookApp(model, this@MainActivity, inForeground)
                }
            }
        })
    }

    override fun onStart() { super.onStart(); inForeground = true }
    override fun onStop() { inForeground = false; super.onStop() }

    internal fun choose(mimes: Array<String>, receive: (Uri) -> Unit) {
        onFile = receive
        try { openDocument.launch(mimes) } catch (error: ActivityNotFoundException) { model.showError("Open document", error) }
    }

    internal fun read(uri: Uri, maximum: Int): ByteArray =
        contentResolver.openInputStream(uri)?.use { it.readBounded(maximum) } ?: error("JLogbook couldn’t open the selected file.")

    internal fun export(name: String, mime: String, bytes: ByteArray) {
        if (pendingSave != null) return
        pendingSave = bytes to "$name saved"
        try {
            saveDocument.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mime
                putExtra(Intent.EXTRA_TITLE, name)
            })
        } catch (error: ActivityNotFoundException) {
            pendingSave = null
            model.showError("Save file", error)
        }
    }

    internal fun openWebsite(address: String) {
        val uri = Uri.parse(address)
        if (uri.scheme != "https") return
        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (error: ActivityNotFoundException) {
            model.showError("Open website", error)
        }
    }

    internal fun print(bytes: ByteArray) {
        val manager = getSystemService(PrintManager::class.java)
        manager.print("JLogbook", object : PrintDocumentAdapter() {
            override fun onLayout(old: PrintAttributes?, attributes: PrintAttributes?, cancellation: CancellationSignal,
                                  callback: LayoutResultCallback, extras: Bundle?) {
                if (cancellation.isCanceled) callback.onLayoutCancelled()
                else callback.onLayoutFinished(PrintDocumentInfo.Builder("JLogbook.pdf")
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), old != attributes)
            }

            override fun onWrite(pages: Array<out PageRange>, destination: ParcelFileDescriptor,
                                 cancellation: CancellationSignal, callback: WriteResultCallback) {
                if (cancellation.isCanceled) { callback.onWriteCancelled(); return }
                try {
                    FileOutputStream(destination.fileDescriptor).use { it.write(bytes) }
                    callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (error: Exception) { callback.onWriteFailed(error.localizedMessage) }
            }
        }, PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4.asLandscape()).build())
    }
}

internal data class Screen(
    val name: String, val entry: Entry? = null, val entries: List<Entry> = emptyList(),
    val title: String = "", val data: JSONObject? = null, val mapScope: String? = null, val mapAirports: String? = null
)

private val tabs = listOf("Logbook", "Totals", "Data", "Map", "Profile", "Settings")
private val tabIcons = listOf("book", "table", "bars", "map", "profile", "settings")

@Composable private fun LogbookApp(state: LogbookState, activity: MainActivity, visible: Boolean) {
    var tab by rememberSaveable { mutableStateOf("Logbook") }
    var stack by remember { mutableStateOf(emptyList<Screen>()) }
    val engine = remember { LocalInterchange(activity) }
    val subscriptionScope = rememberCoroutineScope()
    val subscriptions = remember(activity, state) { AndroidSubscription(activity, state, subscriptionScope) }
    val current = stack.lastOrNull()
    val introducing = state.introductionStep < firstLogbookImportStep
    val firstImport = state.introductionStep == firstLogbookImportStep
    val subscriptionRequired = !BuildConfig.DEBUG && !subscriptions.active
    val afterLink = if (subscriptionRequired) "subscription" else null
    val p = PaletteNow.current
    fun open(screen: Screen) { stack = stack + screen }
    fun back() { stack = stack.dropLast(1) }
    fun showLinkedLogbook() {
        stack = afterLink?.let { listOf(Screen(it)) }.orEmpty()
        tab = "Logbook"
    }
    fun finishImport() {
        stack = if (stack.lastOrNull()?.name == "import-review") stack.dropLast(1) else stack
        if (stack.lastOrNull()?.name in listOf("sync", "files-import")) back()
        if (firstImport) state.advanceIntroduction(completedIntroductionStep)
    }
    fun requireProfile(action: () -> Unit) {
        if (state.hasProfile) action()
        else open(Screen("pilot"))
    }
    fun sync() {
        if (state.canSyncRoster) open(Screen("sync"))
        else state.message = Message("Finish setup to sync",
            (if (state.hasProfile) "" else "Enter your pilot details first. ") +
                "JLogbook needs your career progression to assign PIC and co-pilot time when syncing.",
            "profile", if (state.hasProfile) "Review career progression" else "Set up pilot profile", "Cancel", {
                open(Screen(if (state.hasProfile) "career" else "pilot"))
            })
    }
    DisposableEffect(activity) { onDispose { engine.close(); subscriptions.close(); activity.back = null } }
    LaunchedEffect(visible, subscriptionRequired, state.jRosterRequest, state.canSyncRoster, state.automaticJRosterImport) {
        while (visible && !subscriptionRequired && state.jRosterRequest != null && state.canSyncRoster && !state.jRosterEnded) {
            state.checkJRoster()
            delay(15_000)
        }
    }
    LaunchedEffect(visible, subscriptionRequired, state.webEnabled, state.book.text("identifier")) {
        while (visible && !subscriptionRequired && state.webEnabled) {
            state.refreshIPadJRosterStatus()
            delay(45_000)
        }
    }
    LaunchedEffect(visible, state.webEnabled, state.book.text("identifier")) {
        if (visible) {
            subscriptions.refresh()
            while (true) {
                delay(300_000)
                subscriptions.refresh()
            }
        }
    }
    SideEffect {
        activity.back = {
            when {
                state.message != null -> { state.message = null; true }
                state.flightAwareFollowUp != null -> { state.flightAwareFollowUp = null; true }
                state.importedCorrectionIDs != null && state.busy == null -> { state.importedCorrectionIDs = null; true }
                state.revision != null -> { state.clearRevision(); true }
                state.busy != null -> { state.stopWork(); true }
                current != null -> { back(); true }
                introducing -> { state.advanceIntroduction(state.introductionStep - 1); true }
                firstImport -> true
                tab != "Logbook" -> { tab = "Logbook"; true }
                else -> false
            }
        }
    }
    LaunchedEffect(state.toast) {
        state.toast?.let { Toast.makeText(activity, it, Toast.LENGTH_SHORT).show(); state.toast = null }
    }
    LaunchedEffect(state.importReview) {
        if (state.importReview != null && stack.none { it.name == "import-review" }) open(Screen("import-review"))
    }
    LaunchedEffect(visible, subscriptionRequired, state.automaticSync, state.webEnabled) {
        while (visible && !subscriptionRequired && state.automaticSync && state.webEnabled) {
            state.syncAutomatically()
            delay(45_000)
        }
    }
    LaunchedEffect(visible, subscriptionRequired, state.automaticSync, state.book) {
        if (visible && !subscriptionRequired && state.automaticSync && state.webEnabled) { delay(2500); state.syncAutomatically() }
    }
    LaunchedEffect(visible, subscriptionRequired, state.webEnabled, state.book.text("identifier")) {
        while (visible && !subscriptionRequired && state.webEnabled) {
            state.refreshIPadCloudBackupSettings()
            delay(45_000)
        }
    }
    LaunchedEffect(visible, state.automaticCloud, state.cloudConnected, state.book, state.night) {
        if (visible && state.automaticCloud && state.cloudConnected) state.runAutomaticCloudBackup()
    }

    val showHome = !introducing && !firstImport && !subscriptionRequired && (current == null || stack.firstOrNull()?.name == "map-route")
    Box(Modifier.fillMaxSize().background(p.canvas)) {
        if (showHome) {
            val accessibility = if (current == null) Modifier else Modifier.clearAndSetSemantics { }
            Column(Modifier.fillMaxSize().then(accessibility)) {
                PhoneHeader(tab, state.night, state::setNight,
                    import = { requireProfile { open(Screen("files-import")) } },
                    add = { requireProfile { open(Screen("flight")) } }, sync = ::sync)
                Box(Modifier.weight(1f).fillMaxWidth().background(p.header)) {
                    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)).background(p.canvas)) {
                        when (tab) {
                            "Logbook" -> LogbookScreen(state, ::open)
                            "Totals" -> TotalsScreen(state, ::open)
                            "Data" -> GraphsScreen(state, ::open)
                            "Map" -> FlightMapScreen(state.entries, state.night, covered = current != null, open = ::open)
                            "Profile" -> ProfileScreen(state, ::open)
                            "Settings" -> SettingsScreen(state, ::open, subscriptions.enabled) { tab = "Logbook" }
                        }
                    }
                }
                BottomTabs(tab) { tab = it }
            }
        }
        if (!showHome || current != null) Column(Modifier.fillMaxSize().background(if (current?.name == "map-route") Color.Transparent else p.canvas)) {
            if (introducing) {
                LogbookIntroduction(state.introductionStep,
                    previous = { state.advanceIntroduction(state.introductionStep - 1) },
                    next = { state.advanceIntroduction(state.introductionStep + 1) })
            } else if (firstImport && current == null) {
                ImportScreen(state, activity, engine, close = {}, startEmpty = { state.advanceIntroduction(completedIntroductionStep) })
            } else if (!firstImport && subscriptionRequired && current?.name !in setOf("pair", "web-recovery", "conflicts", "subscription")) {
                SubscriptionScreen(state, subscriptions, ::open)
            } else if (current?.name == "sync" && state.revision != null) {
                RevisionScreen(requireNotNull(state.revision), state::clearRevision) { activity.openWebsite(cwpRevisionPage) }
            } else if (current != null) {
                key(current) {
                    val close = {
                        if (current.name == "import-review") state.importReview = null
                        back()
                    }
                    when (current.name) {
                        "subscription" -> SubscriptionScreen(state, subscriptions, ::open, close)
                        "flight", "sim", "draft-flight", "draft-sim" -> {
                            val saved = current.entry?.takeIf { current.name in listOf("flight", "sim") }
                            EditorScreen(state, current.entry, current.name.endsWith("sim"), close, current.name.startsWith("draft"),
                                convert = saved?.let { source -> { open(Screen("convert", source)) } })
                        }
                        "convert" -> current.entry?.let { source ->
                            val draft = remember(source) { conversionDraft(source) }
                            EditorScreen(state, draft, draft.simulator, close, conversionSource = source,
                                conversionSaved = {
                                    val saved = state.entries.firstOrNull { it.key == draft.key }
                                    stack = saved?.let { listOf(Screen("record", it)) }.orEmpty()
                                    tab = "Logbook"
                                })
                        }
                        "record" -> EntryDetail(state, requireNotNull(current.entry), ::open, close)
                        "duplicates" -> DuplicateFlightReview(state, close)
                        "matches" -> MatchingScreen(current.title, current.entries, ::open, close)
                        "map-route" -> MatchingScreen(current.title, current.entries, ::open, close, current.mapScope, current.mapAirports)
                        "pilot", "career" -> ProfileEditor(state, current.name == "career", close)
                        "sync" -> RosterSyncScreen(state, activity, close)
                        "files-import" -> ImportScreen(state, activity, engine, close)
                        "import-review" -> state.importReview?.let { ImportReviewScreen(state, it, ::open, close, ::finishImport) {
                            open(Screen("pilot"))
                        } }
                        "device-sync", "linked" -> DeviceSyncScreen(state, ::open, close, ::showLinkedLogbook)
                        "jroster" -> JRosterConnectionScreen(state, activity::askJRosterApproval, activity::openJRosterApp, close, ::open)
                        "web" -> WebScreen(state, activity, ::open, close)
                        "pair" -> PairScreen(state, close, ::showLinkedLogbook)
                        "web-recovery" -> WebRecoveryScreen(state, close)
                        "web-tools" -> WebToolsScreen(state, ::open, close)
                        "conflicts" -> state.pendingSync?.let { ConflictScreen(state, it, close) } ?: SheetPage("Sync review", "globe", close) {
                            Txt("Your logbook is up to date.")
                        }
                        "backups" -> BackupScreen(state, activity, ::open, close)
                        "opening-totals" -> OpeningTotalsScreen(state, close)
                        "cloud" -> CloudScreen(state, close)
                        "exports" -> ExportScreen(state, activity, engine, close)
                        "rego" -> RegistrationScreen(state, activity, close)
                        "group-edit" -> GroupEditor(state, current.data, close)
                        "group" -> GroupDetail(state, requireNotNull(current.data), ::open, close)
                        "duty" -> RosterDayScreen(requireNotNull(current.data), state, ::open, close)
                    }
                }
            }
        }
        state.importedCorrectionIDs?.let { ids ->
            ImportCorrectionsScreen(state, ids) { state.importedCorrectionIDs = null }
        }
        state.importRegistrationProgress?.let { progress ->
            RosterSyncProgressScreen(progress, state.canStopWork, state::stopWork, {}, registrationOnly = true)
        }
        state.busy?.takeUnless { (current?.name == "sync" && state.rosterSyncProgress != null) || state.importRegistrationProgress != null }?.let { text ->
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.23f)).clickable(indication = null,
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) {}, contentAlignment = Alignment.Center) {
                Panel(Modifier.widthIn(max = 300.dp).padding(horizontal = 26.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        CircularProgressIndicator(Modifier.size(23.dp), strokeWidth = 3.dp)
                        Txt(text, 15, bold = true)
                    }
                    if (state.canStopWork) ButtonTile("Stop", primary = false, onTap = state::stopWork)
                }
            }
        }
        state.flightAwareFollowUp?.let { summary ->
            FlightAwareGuide(summary, state, activity, inRegoSync = current?.name == "rego") {
                state.flightAwareFollowUp = null
            }
        }
        state.message?.let { BrandedAlert(it) { state.message = null } }
    }
}

@Composable internal fun PhoneHeader(tab: String, night: Boolean, switch: () -> Unit, import: () -> Unit, add: () -> Unit, sync: () -> Unit) {
    val p = PaletteNow.current
    Column(Modifier.fillMaxWidth().background(p.header).statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Image(painterResource(R.drawable.jlogbook_logo), null, Modifier.size(34.dp).clip(RoundedCornerShape(9.dp)))
            Txt(when (tab) { "Logbook" -> "JLogbook"; "Profile" -> "Pilot profile"; else -> tab },
                26, Modifier.weight(1f), bold = true, color = Color.White, lines = 1)
            IconButton(switch, Modifier.size(44.dp).semantics { contentDescription = if (night) "Night mode. Change day/night appearance" else "Day mode. Change day/night appearance" }) {
                Glyph("sun", if (night) Color(0xffd0d4dc) else Color.White, Modifier.size(27.dp))
            }
        }
        if (tab == "Logbook") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ButtonTile("Import", "import", Modifier.weight(1f), color = Color.White.copy(alpha = 0.17f), onTap = import)
                ButtonTile("Add Flight", "plus", Modifier.weight(1f), color = Color.White.copy(alpha = 0.17f), onTap = add)
                ButtonTile("Sync", "down", Modifier.weight(1f), color = Color.White, foreground = p.blue, onTap = sync)
            }
        }
    }
}

@Composable private fun BottomTabs(selected: String, choose: (String) -> Unit) {
    val p = PaletteNow.current
    Row(Modifier.fillMaxWidth().background(p.bar).navigationBarsPadding().padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.Center) {
        tabs.forEachIndexed { index, name ->
            val active = selected == name
            val indicator by animateColorAsState(if (active) p.selected else Color.Transparent, label = "Selected tab")
            val ink = if (active) p.tint else p.muted
            Column(Modifier.weight(1f).clip(RoundedCornerShape(32.dp)).background(indicator).clickable(role = Role.Tab) {
                choose(name)
            }.heightIn(min = 50.dp).padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Glyph(tabIcons[index], ink, Modifier.size(22.dp))
                Txt(name, 11, bold = true, color = if (active) ink else p.text, lines = 1)
            }
        }
    }
}

@Composable internal fun SheetPage(
    title: String, symbol: String, close: () -> Unit, back: String = "Done",
    footer: @Composable (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit
) {
    val p = PaletteNow.current
    Column(Modifier.fillMaxSize().background(p.canvas).navigationBarsPadding().imePadding()) {
        ModalHeader(title, symbol, back, close)
        Box(Modifier.weight(1f)) { FlowPage(content) }
        footer?.let { Column(Modifier.fillMaxWidth().background(p.surface).padding(12.dp)) { it() } }
    }
}

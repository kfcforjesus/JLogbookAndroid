package com.example.jlogbook

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo

internal data class RosterSection(
    val number: Int, val count: Int, val verified: Int, val total: Int, val limit: Int, val reason: String
)

internal data class RosterSyncProgress(
    val stage: Int,
    val title: String,
    val detail: String,
    val fromPortal: Boolean = true,
    val flights: Int? = null,
    val matched: Int = 0,
    val checked: Int = 0,
    val checks: Int = 0,
    val canReview: Boolean = false,
    val waitingMinutes: Int? = null,
    val section: RosterSection? = null
) {
    companion object {
        val Connecting = RosterSyncProgress(0, "Connecting securely", "Checking the roster periods available in CWP.")
        val Importing = RosterSyncProgress(2, "Preparing your roster", "Reading roster days, flights and operating crew.")
        fun matching(flights: Int, matched: Int, progress: RegistrationProgress) =
            RosterSyncProgress(3, "Matching aircraft", progress.stage.detail, flights = flights, matched = matched,
                checked = progress.completed, checks = progress.total, canReview = progress.stage != RegistrationStage.LOCAL)

        fun review(flights: Int, matched: Int) =
            RosterSyncProgress(3, "Preparing flight review", "Organising the roster and matches found so far.",
                flights = flights, matched = matched)

        fun downloading(current: Int = 1, total: Int = 1) = RosterSyncProgress(
            1, "Downloading roster", if (total == 1) "Getting the detailed roster PDF from CWP."
            else "Getting roster period $current of $total from CWP."
        )

        fun combined(periods: Int) = RosterSyncProgress(
            1, "Downloading combined roster", "Requesting one PDF for $periods CWP roster periods."
        )

        fun waiting(periods: Int, minutes: Int) = RosterSyncProgress(
            1, "Waiting for CWP PDF", "Waiting for CWP to return one PDF for $periods roster periods.",
            waitingMinutes = minutes
        )
    }
}

@Composable internal fun RosterSyncProgressScreen(progress: RosterSyncProgress, canCancel: Boolean, cancel: () -> Unit, review: () -> Unit, registrationOnly: Boolean = false) {
    val p = PaletteNow.current
    val motion = rememberInfiniteTransition(label = "Roster sync")
    val rotation by motion.animateFloat(0f, 360f, infiniteRepeatable(tween(1150, easing = LinearEasing)), label = "Sync icon")
    val phase by motion.animateFloat(0f, 1f, infiniteRepeatable(tween(1350, easing = LinearEasing)), label = "Progress sweep")
    val shape = RoundedCornerShape(24.dp)
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) { delay(1000); seconds++ }
    }
    Box(Modifier.fillMaxSize().background(p.header).statusBarsPadding()
        .background(p.canvas).safeDrawingPadding().padding(12.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth()
                .clip(shape).background(if (p.night) p.surface else Color(0xfff6faff))
                .verticalScroll(rememberScrollState()).padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 82.dp).background(
                    Brush.horizontalGradient(listOf(Color(0xff0545eb), Color(0xff05abff))), RoundedCornerShape(20.dp)
                ).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(Modifier.size(46.dp).background(Color.White.copy(alpha = 0.18f), CircleShape), contentAlignment = Alignment.Center) {
                    Glyph("sync", Color.White, Modifier.size(27.dp).graphicsLayer { rotationZ = rotation })
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Txt(if (registrationOnly) "Rego Sync" else "Roster Sync", 22, bold = true, color = Color.White)
                    Txt(if (registrationOnly) "Checking imported flights" else if (progress.fromPortal) "Downloading your CWP roster" else "Importing your roster PDF",
                        13, bold = true, color = Color.White.copy(alpha = 0.82f))
                }
                Txt("%d:%02d".format(seconds / 60, seconds % 60), 12, bold = true, color = Color.White)
            }
            progress.section?.let { section ->
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.inset).padding(12.dp)
                    .semantics(mergeDescendants = true) {
                        liveRegion = LiveRegionMode.Polite
                        progressBarRangeInfo = ProgressBarRangeInfo(section.verified.toFloat(), 0f..section.total.toFloat())
                    }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PanelTitle("Downloading in sections", "download-doc")
                    Txt("${section.reason} Sync will use up to ${section.limit} roster periods per PDF.", 13, color = p.muted)
                    Txt("${section.verified} of ${section.total} roster periods verified", 13, bold = true)
                    Meter(section.verified.toFloat() / section.total, p.tint, height = 8)
                }
            }
            if (progress.flights != null) {
                RosterRadar(rotation)
                RegistrationCoverage(progress)
            } else if (progress.section == null) Canvas(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(8.dp).clip(CircleShape)
                .background((if (p.night) Color.White else p.blue).copy(alpha = 0.10f))) {
                val width = 82.dp.toPx()
                val eased = ((1 - cos(PI * phase)) / 2).toFloat()
                val start = -width + (size.width + 2 * width) * eased
                val highlight = p.blue.copy(alpha = 0.05f)
                drawRect(Brush.horizontalGradient(listOf(highlight, Color.Cyan, highlight), startX = start, endX = start + width),
                    topLeft = Offset(start, 0f), size = Size(width, size.height))
            }
            Column(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(progress.title, color = p.text, textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium)
                Text(progress.detail, color = p.muted, textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                if (progress.fromPortal) {
                    RosterStage("Connect", "globe", 0, progress, Modifier.weight(1f))
                    RosterStage("Download", "download-doc", 1, progress, Modifier.weight(1f))
                }
                RosterStage("Read", "import", 2, progress, Modifier.weight(1f))
                RosterStage("Match", "plane", 3, progress, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ButtonTile(if (canCancel) "Cancel" else "Stopping…", "close",
                    if (progress.canReview) Modifier else Modifier.weight(1f), primary = false, enabled = canCancel, onTap = cancel)
                if (progress.canReview) ButtonTile("Stop matching & review", "close", Modifier.weight(1f),
                    primary = false, foreground = p.warning, onTap = review)
            }
        }
    }
}

@Composable private fun RosterStage(label: String, icon: String, index: Int, progress: RosterSyncProgress, modifier: Modifier) {
    val p = PaletteNow.current
    val active = index == progress.stage
    val complete = index < progress.stage
    val tint by animateColorAsState(
        when {
            active -> p.tint
            complete -> p.green
            else -> p.muted
        }, tween(260), label = "$label color"
    )
    val shape = RoundedCornerShape(13.dp)
    Column(
        modifier.clearAndSetSemantics {
            contentDescription = label
            stateDescription = when { active -> "In progress"; complete -> "Complete"; else -> "Waiting" }
        }
            .background(tint.copy(alpha = if (active) 0.16f else 0.10f), shape)
            .border(if (active) 1.5.dp else 1.dp, tint.copy(alpha = if (active) 0.58f else 0.18f), shape)
            .heightIn(min = 71.dp).padding(horizontal = 2.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
    ) {
        Glyph(if (complete) "check" else icon, tint, Modifier.size(19.dp))
        if (active) GlowingStageLabel(label, tint, p.night)
        else Txt(label, 11, bold = true, color = tint, lines = 1)
    }
}

@Composable private fun GlowingStageLabel(label: String, tint: Color, night: Boolean) {
    val motion = rememberInfiniteTransition(label = "Stage label glow")
    val phase by motion.animateFloat(0f, 1f, infiniteRepeatable(tween(2150, easing = LinearEasing)),
        label = "Sweep across letters")
    var width by remember { mutableIntStateOf(0) }
    val center = (-0.32f + 1.64f * phase) * width
    val halfBand = 0.2f * width
    val edge = if (night) Color.Cyan else Color(0xff2268df)
    val peak = if (night) Color.White else Color(0xff08247d)
    val modifier = Modifier.onSizeChanged { width = it.width }
    if (width == 0) Txt(label, 11, modifier, bold = true, color = tint, lines = 1)
    else Text(label, modifier, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(
        brush = Brush.horizontalGradient(listOf(tint, edge, peak, edge, tint), center - halfBand, center + halfBand),
        shadow = Shadow(tint.copy(alpha = if (night) 0.45f else 0.22f), blurRadius = 5f),
        fontFamily = Font, fontWeight = FontWeight.SemiBold, fontSize = 11.sp, lineHeight = 13.75.sp
    ))
}

@Composable private fun RegistrationCoverage(progress: RosterSyncProgress) {
    val p = PaletteNow.current
    val count = progress.flights ?: return
    val fraction = if (count == 0) 0f else (progress.matched.toFloat() / count).coerceIn(0f, 1f)
    val animated by animateFloatAsState(fraction, tween(300), label = "Flights with registrations")
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
        contentDescription = "Flights with registrations"
        progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
    }, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Txt("%,d of %,d flights matched".format(progress.matched, count), 14, bold = true)
            Txt("%.1f%%".format(fraction * 100), 15, bold = true, color = p.tint)
        }
        Meter(animated, p.tint, height = 8)
        if (progress.checks > 0) Txt("%,d of %,d lookups checked".format(progress.checked, progress.checks), 12, color = p.muted)
    }
}

@Composable private fun RosterRadar(rotation: Float) {
    val outline = RoundedCornerShape(17.dp)
    val glow = Color(0xff26d5ff)
    Box(Modifier.fillMaxWidth().height(142.dp).clip(outline)
        .background(Brush.horizontalGradient(listOf(Color(0xff092446), Color(0xff045780)))),
        contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val radius = size.height * 0.43f
            for (ring in 1..4) drawCircle(glow.copy(alpha = 0.20f), radius * ring / 4, center,
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()))
            for (spoke in 0..7) {
                val theta = spoke * PI / 4
                drawLine(glow.copy(alpha = 0.15f), center, center + Offset((cos(theta) * radius).toFloat(), (sin(theta) * radius).toFloat()))
            }
            drawArc(Brush.sweepGradient(listOf(Color.Transparent, glow.copy(alpha = 0.45f), Color.Transparent), center),
                rotation, 83f, true, center - Offset(radius, radius), Size(radius * 2, radius * 2))
            for (dot in listOf(0.14f, 0.42f, 0.72f)) {
                val theta = dot * PI * 2
                drawCircle(glow.copy(alpha = 0.8f), 3.dp.toPx(), center + Offset((cos(theta) * radius * dot).toFloat(),
                    (sin(theta) * radius * dot).toFloat()))
            }
        }
        Box(Modifier.size(39.dp).background(Color(0xff007fb9), CircleShape), contentAlignment = Alignment.Center) {
            Glyph("plane", Color.White, Modifier.size(25.dp))
        }
    }
}

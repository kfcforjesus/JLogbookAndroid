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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos

internal data class RosterSyncProgress(
    val stage: Int,
    val title: String,
    val detail: String,
    val fromPortal: Boolean = true
) {
    companion object {
        val Connecting = RosterSyncProgress(0, "Connecting securely", "Checking the roster periods available in CWP.")
        val Importing = RosterSyncProgress(2, "Preparing your roster", "Reading roster days, flights and operating crew.")
        val Matching = RosterSyncProgress(2, "Matching aircraft", "Checking saved registrations, historical data and ADS-B tracks.")

        fun downloading(current: Int = 1, total: Int = 1) = RosterSyncProgress(
            1, "Downloading roster", if (total == 1) "Getting the detailed roster PDF from CWP."
            else "Getting roster period $current of $total from CWP."
        )

        fun combined(periods: Int) = RosterSyncProgress(
            1, "Downloading combined roster", "Requesting one PDF for $periods CWP roster periods."
        )
    }
}

@Composable internal fun RosterSyncProgressScreen(progress: RosterSyncProgress, canCancel: Boolean, cancel: () -> Unit) {
    val p = PaletteNow.current
    val motion = rememberInfiniteTransition(label = "Roster sync")
    val rotation by motion.animateFloat(0f, 360f, infiniteRepeatable(tween(1150, easing = LinearEasing)), label = "Sync icon")
    val phase by motion.animateFloat(0f, 1f, infiniteRepeatable(tween(1350, easing = LinearEasing)), label = "Progress sweep")
    val shape = RoundedCornerShape(24.dp)
    Box(Modifier.fillMaxSize().background(p.header).statusBarsPadding()
        .background(p.canvas).safeDrawingPadding().padding(12.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth()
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
                    Txt("Roster Sync", 22, bold = true, color = Color.White)
                    Txt(if (progress.fromPortal) "Downloading your CWP roster" else "Importing your roster PDF",
                        13, bold = true, color = Color.White.copy(alpha = 0.82f))
                }
            }
            Canvas(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(8.dp).clip(CircleShape)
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
                RosterStage("CONNECT", "globe", 0, progress, Modifier.weight(1f))
                RosterStage("DOWNLOAD", "download-doc", 1, progress, Modifier.weight(1f))
                RosterStage("IMPORT", "import", 2, progress, Modifier.weight(1f))
            }
            TextButton(onClick = cancel, enabled = canCancel) {
                Txt(if (canCancel) "Cancel" else "Stopping…", 15, bold = true, color = p.tint)
            }
        }
    }
}

@Composable private fun RosterStage(label: String, icon: String, index: Int, progress: RosterSyncProgress, modifier: Modifier) {
    val p = PaletteNow.current
    val active = index == progress.stage
    val tint by animateColorAsState(
        when {
            active -> if (p.night) Color(0xff399fff) else p.blue
            progress.fromPortal && index < progress.stage -> p.green
            else -> p.muted
        }, tween(260), label = "$label color"
    )
    val scale by animateFloatAsState(if (active) 1.035f else 1f, tween(260), label = "$label scale")
    val shape = RoundedCornerShape(13.dp)
    Column(
        modifier.graphicsLayer { scaleX = scale; scaleY = scale }
            .background(tint.copy(alpha = if (active) 0.16f else 0.10f), shape)
            .border(if (active) 1.5.dp else 1.dp, tint.copy(alpha = if (active) 0.58f else 0.18f), shape)
            .heightIn(min = 58.dp).padding(horizontal = 2.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
    ) {
        Glyph(icon, tint, Modifier.size(19.dp))
        Txt(label, 11, bold = true, color = tint)
    }
}

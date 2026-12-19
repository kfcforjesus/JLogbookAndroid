package com.example.jlogbook

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal data class Palette(val night: Boolean) {
    val canvas = if (night) Color(0xff0f1724) else Color(0xffedf5fc)
    val surface = if (night) Color(0xff1a2638) else Color.White
    val inset = if (night) Color(0xff111c2a) else Color(0xffeaf3fc)
    val border = if (night) Color(0xff29415c) else Color(0xffd5e4f3)
    val text = if (night) Color(0xfff4f6f9) else Color(0xff171c24)
    val muted = if (night) Color(0xffa7b5c7) else Color(0xff526379)
    val faint = if (night) Color(0xff7d91a9) else Color(0xff687a90)
    val blue = Color(0xff075cf0)
    val tint = if (night) Color(0xff85bfff) else Color(0xff004bd7)
    val warning = if (night) Color(0xffffab45) else Color(0xffa64a00)
    val green = if (night) Color(0xff59d782) else Color(0xff14793c)
    val red = if (night) Color(0xffff8e83) else Color(0xffb62927)
    val bar = if (night) Color(0xff0e1012) else Color(0xfff5f7fa)
    val selected = if (night) Color(0xff303234) else Color(0xffe2e4e8)
    val header = Brush.horizontalGradient(if (night) listOf(Color(0xff0f1c36), Color(0xff14335c), Color(0xff215280))
        else listOf(Color(0xff0038d1), Color(0xff065cf2), Color(0xff168fff)))
    val bright = Brush.horizontalGradient(listOf(Color(0xff063bf4), Color(0xff009aff)))
}

internal val PaletteNow = staticCompositionLocalOf { Palette(true) }
internal val Font = FontFamily.SansSerif

@Composable internal fun JTheme(dark: Boolean, block: @Composable () -> Unit) {
    val p = remember(dark) { Palette(dark) }
    val base = if (dark) darkColorScheme(primary = p.tint, background = p.canvas, surface = p.surface,
        onSurface = p.text, onBackground = p.text, error = p.red)
    else lightColorScheme(primary = p.tint, background = p.canvas, surface = p.surface, onSurface = p.text, onBackground = p.text, error = p.red)
    CompositionLocalProvider(PaletteNow provides p) {
        MaterialTheme(colorScheme = base, content = block)
    }
}

@Composable internal fun Txt(
    value: String, size: Int = 15, modifier: Modifier = Modifier, bold: Boolean = false,
    color: Color = PaletteNow.current.text, lines: Int = Int.MAX_VALUE, alignment: TextAlign? = null
) = Text(value, modifier, color = color, maxLines = lines, overflow = TextOverflow.Ellipsis,
    textAlign = alignment,
    style = TextStyle(fontFamily = Font, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        fontSize = size.sp, lineHeight = (size * 1.25).sp))

@Composable internal fun Glyph(symbol: String, color: Color, modifier: Modifier = Modifier.size(20.dp)) {
    val known = symbol in setOf("book", "table", "chart", "bars", "profile", "settings", "sun", "plus", "down", "import",
        "plane", "next", "back", "search", "calendar", "check", "clock", "route", "map", "crew", "globe", "backup", "close", "filter", "sim", "devices", "sync", "download-doc", "shield")
    if (!known) {
        Box(modifier, contentAlignment = Alignment.Center) { Txt(symbol, 17, bold = true, color = color, lines = 1) }
        return
    }
    Canvas(modifier) {
        val factor = size.width / 24f
        val sw = 1.65f
        scale(factor, size.height / 24f, Offset.Zero) {
            fun line(a: Float, b: Float, c: Float, d: Float) = drawLine(color, Offset(a,b), Offset(c,d), sw, StrokeCap.Round)
            fun path(vararg xy: Pair<Float, Float>) {
                val points = Path().apply { moveTo(xy.first().first, xy.first().second); xy.drop(1).forEach { lineTo(it.first, it.second) } }
                drawPath(points, color, style = Stroke(sw, cap = StrokeCap.Round))
            }
            fun circle(x: Float, y: Float, r: Float) = drawCircle(color, r, Offset(x,y), style = Stroke(sw))
            fun rect(l: Float, t: Float, w: Float, h: Float) =
                drawRoundRect(color, Offset(l,t), Size(w,h), androidx.compose.ui.geometry.CornerRadius(1.5f), style = Stroke(sw))
            when (symbol) {
                "book" -> { rect(5f,3f,14f,18f); line(8f,3f,8f,21f); line(8f,17f,19f,17f) }
                "table" -> { rect(3f,5f,18f,14f); line(3f,10f,21f,10f); line(3f,14f,21f,14f); line(12f,5f,12f,19f) }
                "shield" -> path(12f to 3f, 20f to 6f, 19f to 14f, 16f to 18f, 12f to 21f, 8f to 18f, 5f to 14f, 4f to 6f, 12f to 3f)
                "bars" -> { path(5f to 19f, 5f to 12f); path(12f to 19f, 12f to 5f); path(19f to 19f, 19f to 9f) }
                "chart" -> { path(4f to 4f, 4f to 20f, 21f to 20f); path(7f to 15f, 11f to 10f, 15f to 13f, 20f to 7f) }
                "profile" -> { circle(12f,12f,9f); circle(12f,9f,2.6f); drawArc(color, 205f, 130f, false, Offset(6f,13f), Size(12f,8f), style = Stroke(sw)) }
                "settings" -> { circle(12f,12f,3f); circle(12f,12f,7f); repeat(8) { i ->
                    val a = i * Math.PI / 4
                    line((12 + 7*kotlin.math.cos(a)).toFloat(), (12 + 7*kotlin.math.sin(a)).toFloat(),
                        (12 + 10*kotlin.math.cos(a)).toFloat(), (12 + 10*kotlin.math.sin(a)).toFloat())
                } }
                "sun" -> { circle(12f,12f,4.6f); repeat(8) { i ->
                    val a = i * Math.PI / 4
                    line((12 + 7*kotlin.math.cos(a)).toFloat(), (12 + 7*kotlin.math.sin(a)).toFloat(),
                        (12 + 10*kotlin.math.cos(a)).toFloat(), (12 + 10*kotlin.math.sin(a)).toFloat())
                } }
                "plus" -> { line(5f,12f,19f,12f); line(12f,5f,12f,19f) }
                "down" -> { circle(12f,12f,9f); line(12f,7f,12f,16f); path(8f to 12f, 12f to 16f, 16f to 12f) }
                "sync" -> {
                    drawArc(color, 190f, 147f, false, Offset(3.5f, 3.5f), Size(17f, 17f), style = Stroke(sw, cap = StrokeCap.Round))
                    drawArc(color, 10f, 147f, false, Offset(3.5f, 3.5f), Size(17f, 17f), style = Stroke(sw, cap = StrokeCap.Round))
                    path(16f to 9f, 20f to 9f, 22f to 6f)
                    path(2f to 18f, 4f to 15f, 8f to 15f)
                }
                "download-doc" -> {
                    path(5f to 2f, 14f to 2f, 19f to 7f, 19f to 22f, 5f to 22f, 5f to 2f)
                    path(14f to 2f, 14f to 7f, 19f to 7f)
                    line(12f, 10f, 12f, 18f)
                    path(9f to 15f, 12f to 18f, 15f to 15f)
                }
                "import" -> { path(8f to 5f, 8f to 10f, 12f to 13f, 16f to 10f, 16f to 5f); line(12f,3f,12f,12f); path(6f to 12f, 3f to 17f, 3f to 21f, 21f to 21f, 21f to 17f, 18f to 12f); line(3f,17f,21f,17f) }
                "plane" -> drawPath(Path().apply {
                    moveTo(21f, 11f); lineTo(15f,11f); lineTo(9f,3f); lineTo(7f,3f); lineTo(10f,11f)
                    lineTo(5f,11f); lineTo(3f,8f); lineTo(2f,8f); lineTo(3f,12f); lineTo(2f,16f); lineTo(3f,16f); lineTo(5f,13f)
                    lineTo(10f,13f); lineTo(7f,21f); lineTo(9f,21f); lineTo(15f,13f); lineTo(21f,13f); close()
                }, color)
                "next" -> path(9f to 6f, 15f to 12f, 9f to 18f)
                "back" -> path(15f to 6f, 9f to 12f, 15f to 18f)
                "search" -> { circle(10f,10f,5.5f); line(14f,14f,20f,20f) }
                "calendar" -> { rect(3f,5f,18f,16f); line(3f,10f,21f,10f); line(7f,3f,7f,7f); line(17f,3f,17f,7f) }
                "check" -> path(5f to 12f, 10f to 17f, 20f to 7f)
                "clock" -> { circle(12f,12f,9f); path(12f to 6f, 12f to 12f, 16f to 14f) }
                "route" -> { circle(5f,16f,2f); circle(19f,7f,2f); path(7f to 16f, 12f to 16f, 12f to 7f, 17f to 7f) }
                "map" -> { path(3f to 6f, 9f to 3f, 15f to 6f, 21f to 3f, 21f to 18f, 15f to 21f, 9f to 18f, 3f to 21f, 3f to 6f); line(9f,3f,9f,18f); line(15f,6f,15f,21f) }
                "crew" -> { circle(8f,8f,3f); circle(17f,9f,2.5f); drawArc(color, 180f, 180f, false, Offset(2f,13f), Size(12f,9f), style = Stroke(sw)); drawArc(color, 240f,120f,false, Offset(12f,14f),Size(11f,8f),style=Stroke(sw)) }
                "globe" -> { circle(12f,12f,9f); drawOval(color, Offset(8f,3f), Size(8f,18f),style=Stroke(sw)); line(3f,12f,21f,12f) }
                "backup" -> { rect(3f,7f,18f,13f); line(3f,15f,21f,15f); circle(17f,17.5f,0.7f) }
                "close" -> { line(6f,6f,18f,18f); line(18f,6f,6f,18f) }
                "filter" -> { line(4f,7f,20f,7f); line(7f,12f,17f,12f); line(10f,17f,14f,17f) }
                "devices" -> { rect(3f,4f,11f,15f); rect(15f,9f,6f,12f); line(7f,16f,10f,16f); line(17f,18f,19f,18f) }
                "sim" -> { rect(3f,4f,18f,12f); line(12f,16f,12f,20f); line(7f,20f,17f,20f) }
            }
        }
    }
}

@Composable internal fun Panel(
    modifier: Modifier = Modifier, edge: Color = PaletteNow.current.border, spacing: Int = 8,
    content: @Composable ColumnScope.() -> Unit
) {
    val p = PaletteNow.current
    val shape = RoundedCornerShape(16.dp)
    Column(modifier.fillMaxWidth().clip(shape).background(p.surface).border(1.dp, edge, shape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(spacing.dp), content = content)
}

@Composable internal fun PanelTitle(title: String, symbol: String, color: Color = PaletteNow.current.tint, trailing: @Composable (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.size(29.dp).background(color.copy(alpha = 0.13f), RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
            Glyph(symbol, color, Modifier.size(17.dp))
        }
        Txt(title, 16, Modifier.weight(1f), bold = true)
        trailing?.invoke()
    }
}

@Composable internal fun ButtonTile(
    title: String, symbol: String? = null, modifier: Modifier = Modifier.fillMaxWidth(),
    primary: Boolean = true, enabled: Boolean = true, color: Color? = null, foreground: Color? = null,
    onTap: () -> Unit
) {
    val p = PaletteNow.current
    val fill = color ?: if (primary) p.blue else p.tint.copy(alpha = 0.10f)
    val ink = foreground ?: if (primary) Color.White else p.tint
    Row(
        modifier.clip(RoundedCornerShape(11.dp)).background(fill.copy(alpha = if (enabled) fill.alpha else fill.alpha * 0.40f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onTap).heightIn(min = 42.dp).padding(horizontal = 9.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
    ) {
        symbol?.let { Glyph(it, ink, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)) }
        Txt(title, 14, bold = true, color = ink.copy(alpha = if (enabled) 1f else 0.5f), lines = 2)
    }
}

@Composable internal fun ValueRow(label: String, value: String, warning: Boolean = false, inset: Boolean = false) {
    val p = PaletteNow.current
    Row(
        Modifier.fillMaxWidth().then(if (inset) Modifier.background(p.inset, RoundedCornerShape(9.dp)).padding(11.dp)
        else Modifier.padding(vertical = 4.dp)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Txt(label, 13, Modifier.weight(1f), color = if (warning) p.warning else p.muted)
        Txt(value.ifBlank { "—" }, 14, Modifier.weight(1f, fill = false), bold = warning, color = if (warning) p.warning else p.text)
    }
}

@Composable internal fun OpenRow(title: String, subtitle: String? = null, symbol: String? = null,
                                color: Color = PaletteNow.current.tint, onTap: () -> Unit) {
    val p = PaletteNow.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(p.inset).clickable(onClick = onTap)
        .padding(horizontal = 11.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        symbol?.let { Glyph(it, color, Modifier.size(19.dp)) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Txt(title, 14, bold = true)
            subtitle?.let { Txt(it, 12, color = p.muted) }
        }
        Glyph("next", p.faint, Modifier.size(15.dp))
    }
}

@Composable internal fun Search(value: String, change: (String) -> Unit, hint: String, modifier: Modifier = Modifier,
                                onSearch: (() -> Unit)? = null) {
    val p = PaletteNow.current
    TextField(value, change, modifier.fillMaxWidth(), singleLine = true, placeholder = { Txt(hint, 14, color = p.faint) },
        keyboardOptions = if (onSearch == null) KeyboardOptions.Default
            else KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
        leadingIcon = { Glyph("search", p.muted) },
        trailingIcon = if (value.isNotBlank()) { { IconButton({ change("") }) { Glyph("close", p.muted) } } } else null,
        textStyle = TextStyle(fontSize = 14.sp, fontFamily = Font),
        shape = RoundedCornerShape(11.dp),
        colors = TextFieldDefaults.colors(focusedContainerColor = p.inset, unfocusedContainerColor = p.inset,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
}

@Composable internal fun Input(label: String, value: String, update: (String) -> Unit, modifier: Modifier = Modifier.fillMaxWidth(),
                              secret: Boolean = false, multi: Boolean = false,
                              keyboard: KeyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text),
                              transformation: VisualTransformation = VisualTransformation.None, fieldId: String = label,
                              completed: ((String) -> Boolean)? = null, submitted: (() -> Unit)? = null) {
    val p = PaletteNow.current
    val order = LocalFlightInputOrder.current?.takeIf { it.contains(fieldId) }
    val next = order?.hasNext(fieldId) == true
    OutlinedTextField(value, { text ->
        update(text)
        if (text != value && completed?.invoke(text) == true) order?.advance(fieldId)
    }, modifier.then(if (order == null) Modifier else Modifier.focusRequester(order.target(fieldId))),
        label = { Txt(label, 13, color = p.muted) }, singleLine = !multi,
        minLines = if (multi) 2 else 1, textStyle = inputTextStyle,
        visualTransformation = if (secret) PasswordVisualTransformation() else transformation,
        keyboardOptions = when {
            next -> keyboard.copy(imeAction = ImeAction.Next)
            submitted != null -> keyboard.copy(imeAction = ImeAction.Done)
            else -> keyboard
        },
        keyboardActions = when {
            submitted != null -> KeyboardActions(onNext = { submitted() }, onDone = { submitted() })
            next -> KeyboardActions(onNext = { order?.advance(fieldId) })
            else -> KeyboardActions.Default
        },
        colors = inputColors(), shape = RoundedCornerShape(11.dp))
}

internal val inputTextStyle = TextStyle(fontSize = 15.sp, fontFamily = Font)

@Composable internal fun inputColors(): TextFieldColors {
    val p = PaletteNow.current
    return OutlinedTextFieldDefaults.colors(focusedBorderColor = p.tint, unfocusedBorderColor = p.border,
        focusedContainerColor = p.inset, unfocusedContainerColor = p.inset)
}

@Composable internal fun Segments(labels: List<String>, selected: String, onChange: (String) -> Unit,
                                 symbols: List<String>? = null, modifier: Modifier = Modifier.fillMaxWidth()) {
    val p = PaletteNow.current
    val shape = RoundedCornerShape(12.dp)
    Row(modifier.clip(shape).background(p.inset).border(1.dp, p.border, shape).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        labels.forEachIndexed { index, title ->
            val active = selected == title
            val itemShape = RoundedCornerShape(9.dp)
            Column(
                Modifier.weight(1f).heightIn(min = if (symbols == null) 40.dp else 50.dp).clip(itemShape)
                    .then(if (active) Modifier.background(p.bright) else Modifier)
                    .clickable(role = Role.Tab) { onChange(title) }.padding(horizontal = 3.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
            ) {
                val ink = if (active) Color.White else p.muted
                symbols?.getOrNull(index)?.let { Glyph(it, ink, Modifier.size(17.dp)); Spacer(Modifier.height(4.dp)) }
                Txt(title, if (labels.size > 4) 10 else 12, bold = true, color = ink, lines = 2)
            }
        }
    }
}

@Composable internal fun Pick(label: String, value: String, options: List<String>, modifier: Modifier = Modifier.fillMaxWidth(),
    expandedState: MutableState<Boolean> = remember { mutableStateOf(false) }, dayReportStyle: Boolean = false,
    change: (String) -> Unit) {
    val p = PaletteNow.current
    var expanded by expandedState
    val styled = dayReportStyle && !p.night
    val shape = RoundedCornerShape(if (styled) 12.dp else 10.dp)
    val anchor = if (styled) {
        Modifier.widthIn(min = 120.dp).heightIn(min = 44.dp).clip(shape)
            .background(Color(0xffe1ebf5))
            .border(1.dp, Color(0xffc9d9e8), shape)
            .semantics { contentDescription = "$label, $value" }
    } else Modifier.fillMaxWidth().clip(shape).background(p.inset)
    Box(modifier, contentAlignment = if (styled) Alignment.CenterEnd else Alignment.CenterStart) {
        Row(anchor.clickable(role = Role.Button) { expanded = true }
            .padding(horizontal = if (styled) 16.dp else 11.dp, vertical = if (styled) 8.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            if (styled) {
                val ink = Color(0xff23446a)
                Glyph("calendar", ink, Modifier.size(17.dp))
                Spacer(Modifier.width(7.dp))
                Txt(value, 14, bold = true, color = ink, lines = 1)
            } else {
                Txt(label, 13, Modifier.weight(1f), color = p.muted)
                Txt(value.ifBlank { "Choose" }, 14, bold = true, color = p.tint, lines = 1)
                Spacer(Modifier.width(7.dp))
                Glyph("filter", p.tint, Modifier.size(14.dp))
            }
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.heightIn(max = 420.dp)) {
            options.forEach { option -> DropdownMenuItem(text = { Txt(option) }, onClick = { expanded = false; change(option) }) }
        }
    }
}

@Composable internal fun ToggleRow(title: String, checked: Boolean, subtitle: String? = null, onChange: (Boolean) -> Unit) {
    val p = PaletteNow.current
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Txt(title, 14, bold = true)
            subtitle?.let { Txt(it, 12, color = p.muted) }
        }
        Switch(checked, onCheckedChange = null,
            colors = SwitchDefaults.colors(checkedTrackColor = p.blue, checkedThumbColor = Color.White))
    }
}

@Composable internal fun FlowPage(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable internal fun ModalHeader(title: String, symbol: String, back: String = "Cancel", onBack: () -> Unit, subtitle: String? = null) {
    val p = PaletteNow.current
    Row(Modifier.fillMaxWidth().background(p.header).statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Glyph(symbol, Color.White, Modifier.size(24.dp))
        Column(Modifier.weight(1f)) {
            Txt(title, 22, bold = true, color = Color.White, lines = 2)
            subtitle?.let { Txt(it, 12, color = Color.White.copy(alpha = 0.86f)) }
        }
        ButtonTile(back, if (back == "Cancel") "close" else null, modifier = Modifier,
            color = Color(0xff031f4a).copy(alpha = 0.45f), foreground = Color.White, onTap = onBack)
    }
}

@Composable internal fun BrandedAlert(alert: Message, onDismiss: () -> Unit) {
    val p = PaletteNow.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.padding(24.dp).widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp))
            .background(p.surface).border(1.dp, p.border, RoundedCornerShape(24.dp))) {
            Row(Modifier.fillMaxWidth().background(p.header).padding(17.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Glyph(alert.symbol, Color.White, Modifier.size(23.dp))
                Txt(alert.title, 20, bold = true, color = Color.White)
            }
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Txt(alert.text, 15)
                ButtonTile(alert.primary, color = if (alert.destructive) Color(0xffb62927) else null) {
                    onDismiss()
                    alert.action?.invoke()
                }
                alert.cancel?.let { title ->
                    ButtonTile(title, primary = false) {
                        onDismiss()
                        alert.cancelAction?.invoke()
                    }
                }
            }
        }
    }
}

@Composable internal fun Meter(fraction: Float, color: Color = PaletteNow.current.tint, height: Int = 6) {
    val p = PaletteNow.current
    val shape = RoundedCornerShape(10.dp)
    val animated by androidx.compose.animation.core.animateFloatAsState(fraction.coerceIn(0f, 1f), label = "Hours")
    Box(Modifier.fillMaxWidth().height(height.dp).clip(shape).background(p.border)) {
        Box(Modifier.fillMaxWidth(animated).fillMaxHeight().background(color, shape))
    }
}

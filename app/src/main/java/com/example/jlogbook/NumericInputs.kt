package com.example.jlogbook

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp

internal val digitsKeyboard = KeyboardOptions(keyboardType = KeyboardType.Number)
internal val decimalKeyboard = KeyboardOptions(keyboardType = KeyboardType.Decimal)

internal class NumericPattern(private val width: Int, private val separator: Char, vararg boundaries: Int) : VisualTransformation {
    private val breaks = boundaries.toList()

    fun digits(text: String) = text.filter { it in '0'..'9' }.take(width)

    fun format(digits: String): String = buildString {
        digits.forEachIndexed { index, digit ->
            if (index in breaks) append(separator)
            append(digit)
        }
    }

    override fun filter(text: AnnotatedString): TransformedText {
        val inserted = breaks.filter { it < text.length }
        val offsets = object : OffsetMapping {
            override fun originalToTransformed(offset: Int) = offset + inserted.count { it <= offset }
            override fun transformedToOriginal(offset: Int) = offset - inserted.indices.count { inserted[it] + it < offset }
        }
        return TransformedText(AnnotatedString(format(text.text)), offsets)
    }
}

internal val isoDatePattern = NumericPattern(8, '-', 4, 6)
internal val isoMonthPattern = NumericPattern(6, '-', 4)
internal val clockPattern = NumericPattern(4, ':', 2)

internal class FlightInputOrder(
    private val fields: List<String>,
    private val optionalFields: Set<String>,
    private val targets: MutableMap<String, FocusRequester>,
    private val finish: () -> Unit
) {
    fun target(field: String) = targets.getOrPut(field) { FocusRequester() }
    fun contains(field: String) = field in fields
    fun hasNext(field: String) = next(field) != null

    private fun next(field: String): String? {
        val index = fields.indexOf(field)
        return if (index < 0) null else fields.drop(index + 1).firstOrNull { it !in optionalFields }
    }

    fun advance(field: String) {
        val nextField = next(field)
        if (nextField == null) finish() else targets[nextField]?.requestFocus()
    }
}

internal val LocalFlightInputOrder = staticCompositionLocalOf<FlightInputOrder?> { null }

@Composable internal fun PatternInput(label: String, value: String, pattern: NumericPattern,
    complete: ((String) -> Boolean)? = null, update: (String) -> Unit) {
    Input(label, pattern.digits(value), { update(pattern.format(pattern.digits(it))) },
        keyboard = digitsKeyboard, transformation = pattern,
        completed = complete?.let { validate -> { validate(pattern.format(pattern.digits(it))) } })
}

private val decimalTenth = Regex("[0-9]+[.,][0-9]")

@Composable internal fun DurationInput(
    label: String,
    value: String,
    update: (String) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    fieldId: String = label,
    allowsZero: Boolean = true
) {
    val palette = PaletteNow.current
    val order = LocalFlightInputOrder.current?.takeIf { it.contains(fieldId) }
    val next = order?.hasNext(fieldId) == true
    var input by remember { mutableStateOf(TextFieldValue(value)) }
    val displayed = if (input.text == value) input else TextFieldValue(value, TextRange(value.length))
    fun change(edited: TextFieldValue) {
        val decimal = edited.text.indexOfFirst { it == '.' || it == ',' }
        if (decimal >= 0 && (edited.text.length - decimal > 2 ||
                edited.text.drop(decimal + 1).any { it !in '0'..'9' } || ':' in edited.text)) return
        input = edited
        update(edited.text)
        if (edited.text != value) {
            val completeClock = edited.text.substringAfter(':', "").length == 2
            val completeTenth = !value.startsWith(edited.text) && decimalTenth.matches(edited.text)
            val duration = if (completeClock || completeTenth) minutes(edited.text) else null
            if (duration != null && (allowsZero || duration > 0)) order?.advance(fieldId)
        }
    }
    val start = displayed.selection.min
    val withColon = value.replaceRange(start, displayed.selection.max, ":")
    OutlinedTextField(displayed, ::change, modifier.then(
        if (order == null) Modifier else Modifier.focusRequester(order.target(fieldId))
    ), label = { Txt(label, 13, color = palette.muted) }, singleLine = true, textStyle = inputTextStyle,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = if (next) ImeAction.Next else ImeAction.Done),
        keyboardActions = if (next) KeyboardActions(onNext = {
            if (value.isBlank() || minutes(value) != null) order?.advance(fieldId)
        }) else KeyboardActions.Default,
        trailingIcon = {
            IconButton(onClick = { change(TextFieldValue(withColon, TextRange(start + 1))) },
                modifier = Modifier.semantics { contentDescription = "Colon" },
                enabled = withColon.matches(Regex("[0-9]+:[0-9]*"))) {
                Txt(":", 20, bold = true, color = palette.tint)
            }
        }, colors = inputColors(), shape = androidx.compose.foundation.shape.RoundedCornerShape(11.dp))
}

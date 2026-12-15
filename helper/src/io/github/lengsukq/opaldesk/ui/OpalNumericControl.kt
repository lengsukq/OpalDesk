package io.github.lengsukq.opaldesk.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import java.util.Locale
import kotlin.math.roundToInt

/** Formatting and clamping shared by sliders, exact entry and reset. */
internal object NumericValuePolicy {
    fun parseDpi(text: String): Int? {
        val digits = text.trim()
        if (digits.any { it !in '0'..'9' }) return null
        return digits.toIntOrNull()?.takeIf { it in ProfileConfigStore.MIN_DPI..ProfileConfigStore.MAX_DPI }
    }

    fun normalize(value: Float, range: ClosedFloatingPointRange<Float>, step: Float): Float {
        val safe = if (value.isFinite()) value.coerceIn(range) else range.start
        return if (step > 0f) (range.start + ((safe - range.start) / step).roundToInt() * step).coerceIn(range) else safe
    }
    fun parse(text: String, range: ClosedFloatingPointRange<Float>, displayFactor: Float, step: Float): Float? =
        text.trim().replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }
            ?.let { normalize(it / displayFactor, range, step) }
}

/** One interaction model for all bounded numeric settings. Expensive operations commit only once. */
@Composable
internal fun OpalNumericControl(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    defaultValue: Float,
    onCommit: (Float) -> Unit,
    modifier: Modifier = Modifier,
    suffix: String = "",
    displayFactor: Float = 1f,
    decimals: Int = 0,
    step: Float = 0f,
    exactDpi: Boolean = false,
    commitUnchanged: Boolean = false,
) {
    fun format(v: Float) = String.format(Locale.US, "%.${decimals}f", v * displayFactor)
    val committed = NumericValuePolicy.normalize(value, range, step)
    var text by remember(value, range) { mutableStateOf(format(committed)) }
    var dragText by remember { mutableStateOf<String?>(null) }
    val parsed = if (exactDpi) {
        NumericValuePolicy.parseDpi(text)?.toFloat()
    } else {
        NumericValuePolicy.parse(text, range, displayFactor, step)
    }
    fun commit(v: Float) {
        val next = NumericValuePolicy.normalize(v, range, step)
        text = format(next)
        if (commitUnchanged || next != committed) onCommit(next)
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (exactDpi) {
                DpiTextField(dragText ?: text, { text = it }, format(committed), Modifier.weight(1f),
                    enabled = dragText == null, onDone = { parsed?.let(::commit) })
            } else {
                OpalTextInput(value = dragText ?: text, onValueChange = { if (dragText == null) text = it.take(16) },
                    placeholder = format(committed), modifier = Modifier.weight(1f))
            }
            if (suffix.isNotEmpty()) OpalText(suffix, fontSize = 11.sp, color = OpalPalette.TextSecondary)
            OpalButton(label = stringResource(R.string.numeric_apply), compact = true,
                enabled = parsed != null, onClick = { parsed?.let { commit(it) } })
            OpalButton(label = stringResource(R.string.numeric_reset), compact = true,
                filled = false, onClick = { commit(defaultValue) })
        }
        OpalGlassSlider(value = committed, valueRange = range, onCommit = ::commit,
            onDraft = { next -> dragText = next?.let { format(NumericValuePolicy.normalize(it, range, step)) } },
            modifier = Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            OpalText(format(range.start) + suffix, fontSize = 10.sp, color = OpalPalette.TextMuted)
            OpalText(format(range.endInclusive) + suffix, fontSize = 10.sp, color = OpalPalette.TextMuted)
        }
    }
}

@Composable
private fun DpiTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier,
    enabled: Boolean,
    onDone: () -> Unit,
) {
    OpalTextInput(
        value = value, onValueChange = onValueChange, placeholder = placeholder,
        modifier = modifier, enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (enabled) onDone() }),
    )
}

/** Only absolute overrides belong in the field. Percentages use a separate tagged encoding. */
@Composable
internal fun AppDpiInput(pkg: String, preference: Int, enabled: Boolean = true, onCommit: (Int) -> Unit) {
    var text by remember(pkg, preference) {
        mutableStateOf(preference.takeIf { it in ProfileConfigStore.MIN_DPI..ProfileConfigStore.MAX_DPI }?.toString().orEmpty())
    }
    val dpi = NumericValuePolicy.parseDpi(text)
    fun applyDpi() {
        if (enabled && dpi != null && dpi != preference) onCommit(dpi)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OpalText(stringResource(R.string.app_display_editor_density), fontSize = 12.sp)
        DpiTextField(text, { text = it }, "${ProfileConfigStore.MIN_DPI}–${ProfileConfigStore.MAX_DPI}",
            Modifier.weight(1f), enabled, ::applyDpi)
        OpalButton(label = stringResource(R.string.numeric_apply), compact = true,
            enabled = enabled && dpi != null && dpi != preference, onClick = ::applyDpi)
    }
}

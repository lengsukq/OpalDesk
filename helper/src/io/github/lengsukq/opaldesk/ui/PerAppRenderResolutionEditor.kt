package io.github.lengsukq.opaldesk.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R

@Composable
internal fun PerAppRenderResolutionEditor(pkg: String, isOpen: Boolean) {
    val ctx = LocalContext.current
    var size by remember(pkg) { mutableStateOf<Pair<Int, Int>?>(null) }
    var width by remember(pkg) { mutableStateOf("") }
    var height by remember(pkg) { mutableStateOf("") }
    var busy by remember(pkg) { mutableStateOf(false) }
    val status by BridgeClient.statusFlow.collectAsState()
    fun load(result: Pair<Int, Int>?) {
        size = result
        width = result?.first?.takeIf { it > 0 }?.toString().orEmpty()
        height = result?.second?.takeIf { it > 0 }?.toString().orEmpty()
    }
    LaunchedEffect(pkg, status.connected, isOpen) {
        if (isOpen && status.connected) {
            busy = true
            BridgeClient.getAppRenderResolutionAsync(pkg) { result ->
                busy = false
                if (result != null) load(result)
            }
        }
    }
    val w = width.toIntOrNull() ?: 0
    val h = height.toIntOrNull() ?: 0
    val valid = size != null && w in 240..4096 && h in 200..4096 && w % 2 == 0 && h % 2 == 0 && w.toLong() * h <= 3_800_000L
    fun commit(w: Int, h: Int) {
        busy = true
        BridgeClient.setAppRenderResolutionAsync(pkg, w, h) { ok ->
            busy = false
            if (ok) load(w to h)
            else android.widget.Toast.makeText(ctx, ctx.getString(R.string.app_render_resolution_failed), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(OpalPalette.ChipFill).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OpalText(stringResource(R.string.app_render_resolution), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        OpalText(stringResource(R.string.app_render_resolution_hint), fontSize = 11.sp, color = OpalPalette.TextSecondary)
        OpalText(if (size == null) "—" else if ((size?.first ?: 0) > 0) "${size?.first} × ${size?.second}" else stringResource(R.string.display_dpi_auto),
            fontSize = 12.sp, color = OpalPalette.TextSecondary)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OpalTextInput(width, { width = it.filter(Char::isDigit).take(4) }, "1280", Modifier.weight(1f))
            OpalText("×", fontSize = 12.sp)
            OpalTextInput(height, { height = it.filter(Char::isDigit).take(4) }, "720", Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OpalButton(label = stringResource(R.string.numeric_apply), enabled = isOpen && status.connected && !busy && valid,
                compact = true, onClick = { commit(w, h) }, modifier = Modifier.weight(1f))
            OpalButton(label = stringResource(R.string.numeric_reset), enabled = isOpen && status.connected && !busy && size != null,
                compact = true, filled = false, onClick = { commit(0, 0) }, modifier = Modifier.weight(1f))
        }
    }
}

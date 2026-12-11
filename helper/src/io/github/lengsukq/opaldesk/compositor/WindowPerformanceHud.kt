package io.github.lengsukq.opaldesk.compositor

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.PerformanceHudPrefs
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.widgets.DockTelemetryMath
import io.github.lengsukq.opaldesk.widgets.rememberDockTelemetrySnapshot
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** Uses the existing SurfaceTexture counter; it measures presented frames, not game-engine FPS. */
@Composable
internal fun WindowPerformanceHud(window: CompositorWindow, frames: AtomicLong, ready: Boolean, modifier: Modifier) {
    val apps by PerformanceHudPrefs.enabledApps.collectAsState()
    if (!ready || !window.focused || !window.isLive || window.isMinimized || window.pkg !in apps) return
    val telemetry = rememberDockTelemetrySnapshot(enabled = true)
    var fps by remember(window.windowId) { mutableStateOf<Int?>(null) }
    LaunchedEffect(window.windowId, frames) {
        var previous = frames.get()
        var time = SystemClock.elapsedRealtime()
        while (true) {
            delay(1000L)
            val now = SystemClock.elapsedRealtime()
            val current = frames.get()
            fps = ((current - previous).coerceAtLeast(0L) * 1000.0 / (now - time).coerceAtLeast(1L)).roundToInt()
            previous = current
            time = now
        }
    }
    fun percent(value: Int?) = value?.takeIf { it >= 0 }?.let { "$it%" } ?: "—"
    Column(modifier.padding(8.dp).background(Color(0xDC15171C), RoundedCornerShape(8.dp)).padding(9.dp)) {
        OpalText("${stringResource(R.string.app_hud_presented_fps)}  ${fps?.toString() ?: "—"}", fontSize = 12.sp,
            color = Color(0xFF85E5AD), fontFamily = FontFamily.Monospace)
        OpalText("${window.contentWidth} × ${window.contentHeight}", fontSize = 10.sp, color = Color.White, fontFamily = FontFamily.Monospace)
        OpalText(stringResource(R.string.app_hud_device_metrics), fontSize = 10.sp, color = Color.White)
        OpalText("CPU ${percent(telemetry.cpuPercent)}  GPU ${percent(telemetry.gpuPercent)}", fontSize = 10.sp, color = Color.White, fontFamily = FontFamily.Monospace)
        OpalText("RAM ${percent(telemetry.ramPercent)}  ${DockTelemetryMath.formatTemp(telemetry.tempCelsius)}", fontSize = 10.sp, color = Color.White, fontFamily = FontFamily.Monospace)
        OpalText(DockTelemetryMath.formatWatts(telemetry.powerWatts, telemetry.isCharging), fontSize = 10.sp, color = Color.White, fontFamily = FontFamily.Monospace)
    }
}

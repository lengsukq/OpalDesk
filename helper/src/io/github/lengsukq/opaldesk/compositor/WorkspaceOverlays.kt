package io.github.lengsukq.opaldesk.compositor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlassCard
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalStatusBadge
import io.github.lengsukq.opaldesk.ui.OpalText
import kotlin.math.roundToInt

/**
 * Single-source-of-truth multi-window tiling dispatcher shared by Top Menu Bar,
 * Control Center, Home Console Bento Grid, and physical keyboard shortcuts.
 */
fun applyWindowTilingLayout(
    layout: WindowTilingLayout,
    scene: CompositorScene,
    canvasW: Int,
    canvasH: Int,
    density: Float,
    dockInsetDp: Float = CompositorGeometry.DOCK_INSET_DP,
    topBarDp: Float = CompositorGeometry.TOP_BAR_DP,
    workspace: WorkspaceUiState? = null,
) {
    if (workspace != null && WorkspaceWindowActions.requestTiling(workspace, layout)) return
    val candidates = scene.visibleWindows.sortedByDescending { it.zOrder }
        .ifEmpty { scene.windows.sortedByDescending { it.zOrder } }
    if (candidates.isEmpty()) return
    val keyboardInsets = if (workspace == null) WorkspaceTilingInsets.resolve(canvasW, canvasH) else null
    val safeDock = workspace?.windowDockInsets ?: keyboardInsets?.dock
    val safeTop = workspace?.windowTopInsetDp ?: keyboardInsets?.top
    val frames = CompositorGeometry.computeTilingFrames(
        layout = layout,
        windowCount = candidates.size,
        canvasW = canvasW,
        canvasH = canvasH,
        density = density,
        dockInsetDp = safeDock?.bottom ?: dockInsetDp,
        topBarDp = safeTop ?: topBarDp,
        leftDockDp = safeDock?.left ?: 0f,
        rightDockDp = safeDock?.right ?: 0f,
    )
    frames.forEachIndexed { idx, rect ->
        val win = candidates[idx]
        if (win.isMinimized) {
            BridgeClient.sendWindowActionAsync(win.windowId, BridgeProtocol.WinAction.FOCUS)
        }
        BridgeClient.updateWindowFrameAsync(
            windowId = win.windowId,
            left = rect.left,
            top = rect.top,
            right = rect.right,
            bottom = rect.bottom,
            presentation = BridgeProtocol.Presentation.FLOATING,
        )
    }
}

@Composable
internal fun OfflineDaemonPromptCard(
    onOpenConsole: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OpalGlassCard(
        modifier = modifier.widthIn(max = 420.dp).fillMaxWidth(),
        cornerRadius = 20.dp,
        fillColor = OpalPalette.GlassPopover,
        contentPadding = PaddingValues(24.dp),
    ) {
        OpalStatusBadge(label = stringResource(R.string.workspace_daemon_disconnected_badge), color = OpalPalette.AccentAmber)
        Spacer(Modifier.height(12.dp))
        OpalText(text = stringResource(R.string.workspace_daemon_disconnected_title), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        OpalText(
            text = stringResource(R.string.workspace_daemon_disconnected_desc),
            fontSize = 13.sp,
            color = OpalPalette.TextSecondary,
        )
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            OpalButton(label = stringResource(R.string.workspace_go_activate), onClick = onOpenConsole, modifier = Modifier.weight(1f))
            OpalButton(label = stringResource(R.string.common_back), filled = false, onClick = onExit)
        }
    }
}

/**
 * Crisp macOS-style black-filled, white-outlined arrow pointer rendered at `(positionPx.x, positionPx.y)`
 * on top of the external monitor Presentation canvas.
 */
@Composable
internal fun MacVirtualPointerCursor(positionPx: Offset) {
    Canvas(
        modifier = Modifier
            .offset { IntOffset(positionPx.x.roundToInt(), positionPx.y.roundToInt()) }
            .size(26.dp),
    ) {
        val w = size.width
        val h = size.height
        val arrow = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, h * 0.84f)
            lineTo(w * 0.24f, h * 0.64f)
            lineTo(w * 0.42f, h * 0.96f)
            lineTo(w * 0.56f, h * 0.89f)
            lineTo(w * 0.38f, h * 0.58f)
            lineTo(w * 0.68f, h * 0.58f)
            close()
        }
        drawPath(path = arrow, color = Color(0xFF0E1015))
        drawPath(
            path = arrow,
            color = Color.White,
            style = Stroke(width = 1.6.dp.toPx(), join = StrokeJoin.Round),
        )
    }
}

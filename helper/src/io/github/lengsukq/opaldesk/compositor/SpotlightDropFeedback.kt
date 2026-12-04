package io.github.lengsukq.opaldesk.compositor

import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.prefs.DockPosition
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.ui.*
import io.github.lengsukq.opaldesk.widgets.DesktopDropGrid
import kotlin.math.roundToInt

internal enum class SpotlightDropTarget { DESKTOP, DOCK, TRASH, NONE }
internal object SpotlightDropPolicy {
    fun dockBounds(width: Float, height: Float, inset: Float, position: DockPosition): Rect {
        val band = inset.coerceIn(1f, if (position.isVertical) width.coerceAtLeast(1f) else height.coerceAtLeast(1f))
        return when(position) {
            DockPosition.BOTTOM -> Rect(0f, height-band, width, height)
            DockPosition.TOP -> Rect(0f, 0f, width, band)
            DockPosition.LEFT -> Rect(0f, 0f, band, height)
            DockPosition.RIGHT -> Rect(width-band, 0f, width, height)
        }
    }

    fun trashBounds(
        canvasW: Float,
        canvasH: Float,
        density: Float,
        dockPosition: DockPosition = DockPosition.BOTTOM,
        dockBounds: Rect? = null,
        topBarDp: Float = CompositorGeometry.TOP_BAR_DP,
    ): Rect {
        val safeW = canvasW.coerceAtLeast(1f)
        val safeH = canvasH.coerceAtLeast(1f)
        val pillW = minOf(196f * density, (safeW - 32f * density).coerceAtLeast(minOf(safeW, 132f * density)))
        val pillH = 50f * density
        val left = ((safeW - pillW) * 0.5f).coerceAtLeast(0f)
        val topBarPx = (topBarDp * density).coerceAtLeast(0f)
        val topDock = dockBounds.takeIf { dockPosition == DockPosition.TOP }
        val visualTop = if (topDock != null) {
            (topDock.bottom + 10f * density).coerceAtMost((safeH - pillH - 12f * density).coerceAtLeast(topBarPx))
        } else {
            topBarPx + 10f * density
        }
        val hitTop = when {
            topDock != null -> (visualTop - 4f * density).coerceAtLeast(topDock.bottom)
            topBarPx > 0f -> (visualTop - 4f * density).coerceAtLeast(topBarPx)
            else -> 0f
        }
        val hitBottom = (visualTop + pillH + 10f * density).coerceAtMost(safeH)
        return Rect(left, hitTop, (left + pillW).coerceAtMost(safeW), hitBottom.coerceAtLeast(hitTop + 1f))
    }

    fun target(position: Offset, desktop: Rect?, dock: Rect?, trash: Rect? = null): SpotlightDropTarget = when {
        trash?.contains(position) == true -> SpotlightDropTarget.TRASH
        dock?.contains(position) == true -> SpotlightDropTarget.DOCK
        desktop?.contains(position) == true -> SpotlightDropTarget.DESKTOP
        else -> SpotlightDropTarget.NONE
    }
}

@Composable
internal fun SpotlightDropFeedback(
    item: SpotlightDragItem,
    dock: Rect?,
    grid: DesktopDropGrid?,
    target: SpotlightDropTarget,
    isZh: Boolean,
    settling: Boolean,
    settleCenter: Offset? = null,
    showGridTarget: Boolean = true,
    trash: Rect? = null,
    trashLabel: String = "",
) {
    val density = LocalDensity.current
    var lifted by remember(item.appKey, item.start) { mutableStateOf(false) }
    LaunchedEffect(item.appKey, item.start) { lifted = true }
    val scale by animateFloatAsState(
        when {
            settling && target == SpotlightDropTarget.TRASH -> .54f
            settling -> .82f
            lifted -> 1.12f
            else -> .84f
        },
        spring(dampingRatio = .75f, stiffness = Spring.StiffnessMedium),
        label = "liftScale",
    )
    val opacity by animateFloatAsState(if (settling) .1f else if (lifted) .98f else .55f, tween(170), label = "dropAlpha")
    val targetAlpha by animateFloatAsState(if (target == SpotlightDropTarget.DOCK) .24f else .10f, tween(120), label = "dockTarget")
    val trashHovered = target == SpotlightDropTarget.TRASH
    val trashScale by animateFloatAsState(
        if (trashHovered) 1.07f else 1f,
        spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "trashDropScale",
    )
    val center = if (settling) settleCenter ?: (if (target == SpotlightDropTarget.DESKTOP) grid?.cellCenter(item.position) else null) ?: item.position else item.position
    val x by animateFloatAsState(center.x, if (settling) tween(160) else snap(), label = "dropX")
    val y by animateFloatAsState(center.y, if (settling) tween(160) else snap(), label = "dropY")
    val accent = OpalPalette.AccentBlue
    val danger = OpalPalette.AccentDanger
    Box(Modifier.fillMaxSize().zIndex(10_060f)) {
        if (trash != null) {
            val pillTopOffsetPx = with(density) { (if (trash.top <= 1f) 10.dp else 4.dp).toPx() }
            val pillHeight = 46.dp
            val pillW = with(density) { trash.width.coerceAtLeast(1f).toDp() }
            val pillFill = if (trashHovered) {
                danger.copy(alpha = 0.90f)
            } else {
                if (OpalPalette.isDark) Color(0xD82A161C) else Color(0xF0FFF1F2)
            }
            val pillRim = if (trashHovered) Color.White.copy(alpha = 0.80f) else danger.copy(alpha = 0.60f)
            val pillTint = if (trashHovered) Color.White else danger
            Box(
                modifier = Modifier
                    .offset { IntOffset(trash.left.roundToInt(), (trash.top + pillTopOffsetPx).roundToInt()) }
                    .size(width = pillW, height = pillHeight)
                    .graphicsLayer { scaleX = trashScale; scaleY = trashScale }
                    .shadow(if (trashHovered) 18.dp else 12.dp, CircleShape)
                    .clip(CircleShape)
                    .background(pillFill)
                    .border(if (trashHovered) 1.5.dp else 1.1.dp, pillRim, CircleShape)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OpalGlyphIcon(glyph = ChromeGlyph.TRASH, tint = pillTint, size = 17.dp)
                    OpalText(
                        text = trashLabel.ifBlank { if (isZh) "拖到此处移除" else "Drop to Remove" },
                        color = pillTint,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }
        if (dock != null) {
            val margin = with(density) { 5.dp.toPx() }
            Box(Modifier.offset { IntOffset((dock.left+margin).roundToInt(),(dock.top+margin).roundToInt()) }
                .size(with(density) {(dock.width-2*margin).coerceAtLeast(1f).toDp()},with(density) {(dock.height-2*margin).coerceAtLeast(1f).toDp()})
                .clip(RoundedCornerShape(16.dp)).background(accent.copy(alpha = targetAlpha))
                .border(1.4.dp, accent.copy(alpha = if (target == SpotlightDropTarget.DOCK) .9f else .4f), RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center) {
                OpalText(if (isZh) "固定到 Dock" else "Pin to Dock", color = accent, fontSize = 12.sp)
            }
        }
        if (showGridTarget && target == SpotlightDropTarget.DESKTOP && grid != null) {
            val cell = grid.cellCenter(item.position)
            val pad = with(density) { 4.dp.toPx() }
            Box(Modifier.offset { IntOffset((cell.x-grid.cellW/2+pad).roundToInt(),(cell.y-grid.cellH/2+pad).roundToInt()) }
                .size(with(density){(grid.cellW-2*pad).coerceAtLeast(1f).toDp()},with(density){(grid.cellH-2*pad).coerceAtLeast(1f).toDp()})
                .clip(RoundedCornerShape(12.dp)).background(accent.copy(alpha=.16f)).border(1.5.dp,accent.copy(alpha=.8f),RoundedCornerShape(12.dp)))
        }
        val half = with(density) { 28.dp.toPx() }
        Box(Modifier.offset { IntOffset((x-half).roundToInt(), (y-half).roundToInt()) }
            .size(56.dp).graphicsLayer { scaleX = scale; scaleY = scale; alpha = opacity }
            .shadow(12.dp,RoundedCornerShape(14.dp)).clip(RoundedCornerShape(14.dp)).background(OpalPalette.GlassPopover.copy(alpha=1f)),
            contentAlignment = Alignment.Center) {
            val icon = item.icon
            if (icon != null) Image(icon, contentDescription = item.title, modifier = Modifier.fillMaxSize())
            else when (item.builtin) {
                BuiltinDesktopShortcut.DEX_SETTINGS -> io.github.lengsukq.opaldesk.widgets.DexSettingsShortcutIcon(Modifier.fillMaxSize())
                BuiltinDesktopShortcut.GUIDE -> OpalGuideVectorMark(size = 30.dp)
                null -> OpalText(item.title.take(1), color=accent, fontSize=24.sp)
            }
        }
    }
}

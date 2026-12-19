package io.github.lengsukq.opaldesk.ui

import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.view.Display
import android.view.InputDevice
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.external.DisplayPairLayout
import io.github.lengsukq.opaldesk.external.DisplayPairLayoutPolicy
import io.github.lengsukq.opaldesk.external.ExternalInputRescue
import io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge
import io.github.lengsukq.opaldesk.external.MonitorSide
import io.github.lengsukq.opaldesk.external.MouseCrossingController
import io.github.lengsukq.opaldesk.external.PairAlignment
import io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient
import io.github.lengsukq.opaldesk.ui.packStringResource as stringResource
import kotlin.math.min
import kotlin.math.roundToInt

/** Shared by the host display panel and in-desktop mouse settings. */
@Composable
internal fun MouseCrossingSettings(precision: Boolean) {
    val ext by ExternalTrackpadBridge.sessionFlow.collectAsState()
    val rescue by ExternalInputRescue.session.collectAsState()
    val binding by BetaPeripheralLockClient.state.collectAsState()
    val state by MouseCrossingController.state.collectAsState()
    val unavailable = when {
        !ext.isPhysicalActive || ext.isWirelessDisplay || ext.isRemoteCastDisplay -> R.string.mouse_cross_wired
        precision || binding.global || binding.pending || rescue != null -> R.string.mouse_cross_manual
        else -> null
    }
    val devices = if (unavailable == null) rememberMice() else emptyList()
    val message = unavailable ?: when {
        devices.isEmpty() -> R.string.mouse_cross_empty
        state.failed -> R.string.mouse_cross_failed
        else -> R.string.mouse_cross_hint
    }
    val context = LocalContext.current
    OpalGlassCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp, contentPadding = PaddingValues(12.dp)) {
        OpalText(stringResource(R.string.mouse_cross_title), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        OpalText(stringResource(message), fontSize = 11.sp,
            color = if (message == R.string.mouse_cross_failed) OpalPalette.AccentAmber else OpalPalette.TextSecondary)
        devices.forEach { device ->
            val selected = state.selectedId == device.id
            val detail = when {
                !selected -> ""
                state.displayId == null -> stringResource(R.string.mouse_cross_checking)
                else -> stringResource(R.string.mouse_cross_active, stringResource(
                    if (state.displayId == 0) R.string.mouse_cross_host else R.string.mouse_cross_external))
            }
            OpalSwitchRow(
                title = stringResource(R.string.mouse_cross_device, device.name, device.id),
                subtitle = detail, checked = selected,
                onCheckedChange = {
                    if (it) MouseCrossingController.select(context, device) else MouseCrossingController.stop()
                },
            )
        }
        if (devices.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            OpalText(stringResource(R.string.mouse_cross_side), fontSize = 12.sp, color = OpalPalette.TextSecondary)
            OpalText(stringResource(R.string.mouse_cross_drag_hint), fontSize = 11.sp, color = OpalPalette.TextSecondary)
            val sizes = rememberDisplayPairSizes(ext.displayId)
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                DisplayPairPreview(
                    hostW = sizes.first.first,
                    hostH = sizes.first.second,
                    extW = sizes.second.first,
                    extH = sizes.second.second,
                    layout = state.layout,
                    active = state.displayId,
                    onLayoutChange = { MouseCrossingController.setLayout(it) },
                )
                OpalSegmentedRow(
                    options = listOf(stringResource(R.string.mouse_cross_left), stringResource(R.string.mouse_cross_right),
                        stringResource(R.string.mouse_cross_above), stringResource(R.string.mouse_cross_below)),
                    selectedIndex = state.side.ordinal,
                    onSelect = { MouseCrossingController.setSide(MonitorSide.entries[it]) },
                )
                Spacer(Modifier.height(4.dp))
                OpalText(stringResource(R.string.mouse_cross_align), fontSize = 12.sp, color = OpalPalette.TextSecondary)
                OpalSegmentedRow(
                    options = listOf(
                        stringResource(R.string.mouse_cross_align_start),
                        stringResource(R.string.mouse_cross_align_center),
                        stringResource(R.string.mouse_cross_align_end),
                    ),
                    selectedIndex = if (state.layout.offsetPx == null) state.layout.alignment.ordinal else -1,
                    onSelect = { MouseCrossingController.setLayout(state.layout.withAlignment(PairAlignment.entries[it])) },
                )
            }
            if (state.selectedId != null) {
                Spacer(Modifier.height(6.dp))
                val globalSubtitle = when {
                    state.globalActive -> R.string.mouse_cross_global_active
                    state.globalUnavailable -> R.string.mouse_cross_global_fallback
                    else -> R.string.mouse_cross_global_hint
                }
                OpalSwitchRow(
                    title = stringResource(R.string.mouse_cross_global_title),
                    subtitle = stringResource(globalSubtitle),
                    checked = state.globalRequested,
                    onCheckedChange = { MouseCrossingController.setGlobalEnabled(it) },
                )
            }
        }
    }
}

@Composable
private fun rememberMice(): List<InputDevice> {
    val context = LocalContext.current
    var devices by remember { mutableStateOf(emptyList<InputDevice>()) }
    DisposableEffect(context) {
        val manager = context.getSystemService(InputManager::class.java)
        fun refresh() {
            val connected = manager?.let { m -> m.inputDeviceIds.toList().mapNotNull { m.getInputDevice(it) } }.orEmpty()
            devices = connected.filter { mouse ->
                MouseCrossingController.eligible(mouse) && connected.count { it.descriptor == mouse.descriptor } == 1
            }
        }
        val listener = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) = refresh()
            override fun onInputDeviceChanged(deviceId: Int) = refresh()
            override fun onInputDeviceRemoved(deviceId: Int) = refresh()
        }
        manager?.registerInputDeviceListener(listener, null)
        refresh()
        onDispose { manager?.unregisterInputDeviceListener(listener) }
    }
    return devices
}

@Suppress("DEPRECATION")
@Composable
private fun rememberDisplayPairSizes(externalDisplayId: Int): Pair<Pair<Int, Int>, Pair<Int, Int>> {
    val context = LocalContext.current
    return remember(context, externalDisplayId) {
        val manager = context.getSystemService(DisplayManager::class.java)
        fun readSize(id: Int, fallback: Pair<Int, Int>): Pair<Int, Int> {
            if (id < 0 || manager == null) return fallback
            val display: Display = manager.getDisplay(id) ?: return fallback
            val point = Point()
            display.getRealSize(point)
            return if (point.x > 0 && point.y > 0) point.x to point.y else fallback
        }
        readSize(Display.DEFAULT_DISPLAY, 1440 to 900) to readSize(externalDisplayId, 1920 to 1080)
    }
}

@Composable
private fun DisplayPairPreview(
    hostW: Int,
    hostH: Int,
    extW: Int,
    extH: Int,
    layout: DisplayPairLayout,
    active: Int?,
    onLayoutChange: (DisplayPairLayout) -> Unit,
) {
    val density = LocalDensity.current
    val currentLayout by rememberUpdatedState(layout)
    val currentCallback by rememberUpdatedState(onLayoutChange)
    val geometry = remember(hostW, hostH, extW, extH, layout) {
        DisplayPairLayoutPolicy.resolve(hostW, hostH, extW, extH, layout)
    }
    var dragOrigin by remember { mutableStateOf(geometry) }
    var dragStartLayout by remember { mutableStateOf(layout) }
    var dragScale by remember { mutableFloatStateOf(0.05f) }
    var dragAccum by remember { mutableStateOf(Offset.Zero) }
    var dragging by remember { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth().height(156.dp).padding(vertical = 8.dp)
            .background(OpalPalette.ChipFill.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .border(1.dp, OpalPalette.BorderHairline, RoundedCornerShape(14.dp)),
    ) {
        val availW = with(density) { maxWidth.toPx() }
        val availH = with(density) { maxHeight.toPx() }
        val fitBounds = if (dragging) dragOrigin.unionBounds else geometry.unionBounds
        val scale = if (dragging) dragScale else {
            val raw = min((availW * 0.80f) / fitBounds.width.coerceAtLeast(1), (availH * 0.80f) / fitBounds.height.coerceAtLeast(1))
            if (raw.isFinite() && raw > 0f) raw else 0.05f
        }
        val currentScale by rememberUpdatedState(scale)
        val offsetX = (availW - fitBounds.width * scale) / 2f
        val offsetY = (availH - fitBounds.height * scale) / 2f

        fun leftOf(left: Int) = offsetX + (left - fitBounds.left) * scale
        fun topOf(top: Int) = offsetY + (top - fitBounds.top) * scale

        @Composable
        fun ScreenRect(
            host: Boolean,
            left: Float,
            top: Float,
            w: Float,
            h: Float,
            seamStartPx: Int,
            seamEndPx: Int,
            modifier: Modifier = Modifier,
        ) {
            val highlight = active != null && (active == 0) == host
            val ink = if (highlight) OpalPalette.AccentBlue else OpalPalette.TextSecondary
            val shape = RoundedCornerShape(8.dp)
            val vertical = geometry.isVerticalSeam()
            val seamThickness = with(density) { 3.5.dp.toPx() }
            val seamOffset = seamStartPx * scale
            val seamLength = ((seamEndPx - seamStartPx).coerceAtLeast(0)) * scale
            val face = layout.side.facing(host)
            Box(
                modifier = modifier
                    .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
                    .size(with(density) { w.toDp() }, with(density) { h.toDp() })
                    .background(ink.copy(alpha = if (highlight) 0.16f else 0.09f), shape)
                    .border(if (highlight) 1.5.dp else 1.dp, if (highlight) ink else OpalPalette.BorderHairline, shape),
            ) {
                OpalText(
                    stringResource(if (host) R.string.mouse_cross_host else R.string.mouse_cross_external),
                    color = ink,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 4.dp),
                )
                if (seamLength > 2f) {
                    val sx = when (face) { MonitorSide.LEFT -> 0f; MonitorSide.RIGHT -> (w - seamThickness).coerceAtLeast(0f); else -> seamOffset }
                    val sy = when (face) { MonitorSide.ABOVE -> 0f; MonitorSide.BELOW -> (h - seamThickness).coerceAtLeast(0f); else -> seamOffset }
                    val sw = if (vertical) seamThickness else seamLength
                    val sh = if (vertical) seamLength else seamThickness
                    Box(
                        Modifier.offset { IntOffset(sx.roundToInt(), sy.roundToInt()) }
                            .size(with(density) { sw.toDp() }, with(density) { sh.toDp() })
                            .background(OpalPalette.AccentEmerald, RoundedCornerShape(2.dp)),
                    )
                }
            }
        }

        ScreenRect(
            host = true,
            left = leftOf(geometry.hostRect.left),
            top = topOf(geometry.hostRect.top),
            w = geometry.hostRect.width * scale,
            h = geometry.hostRect.height * scale,
            seamStartPx = geometry.hostSeamStart,
            seamEndPx = geometry.hostSeamEnd,
        )
        ScreenRect(
            host = false,
            left = leftOf(geometry.externalRect.left),
            top = topOf(geometry.externalRect.top),
            w = geometry.externalRect.width * scale,
            h = geometry.externalRect.height * scale,
            seamStartPx = geometry.externalSeamStart,
            seamEndPx = geometry.externalSeamEnd,
            modifier = Modifier.pointerInput(hostW, hostH, extW, extH) {
                detectDragGestures(
                    onDragStart = {
                        dragStartLayout = currentLayout
                        dragOrigin = DisplayPairLayoutPolicy.resolve(hostW, hostH, extW, extH, currentLayout)
                        dragScale = currentScale
                        dragAccum = Offset.Zero
                        dragging = true
                    },
                    onDragEnd = { dragging = false },
                    onDragCancel = {
                        dragging = false
                        currentCallback(dragStartLayout)
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        dragAccum += dragAmount
                        val next = DisplayPairLayoutPolicy.layoutFromDrag(
                            hostW = hostW,
                            hostH = hostH,
                            extW = extW,
                            extH = extH,
                            startGeometry = dragOrigin,
                            dxDesktop = dragAccum.x / dragScale.coerceAtLeast(0.0001f),
                            dyDesktop = dragAccum.y / dragScale.coerceAtLeast(0.0001f),
                        )
                        currentCallback(next)
                    },
                )
            },
        )
    }
}

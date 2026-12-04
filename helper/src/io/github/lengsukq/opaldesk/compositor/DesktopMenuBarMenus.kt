package io.github.lengsukq.opaldesk.compositor

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.desktopMotionClick
import io.github.lengsukq.opaldesk.ui.desktopPanelEntrance
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface

/**
 * macOS-style Workstation Brand Menu anchored below the top-left `● OpalDesk ▾` menu trigger.
 * Consolidates quick workstation navigation without accidental jumps out of DeX desktop.
 */
@Composable
fun WorkstationBrandMenuPopover(
    isWidgetEditMode: Boolean,
    hasWindows: Boolean,
    onOpenDexSettings: () -> Unit,
    onOpenWidgetStore: () -> Unit,
    onToggleWidgetEditMode: () -> Unit,
    onOpenWindowTiling: () -> Unit,
    onOpenExpose: () -> Unit,
    onHideTopBar: () -> Unit,
    onOpenGuide: () -> Unit,
    onOpenFaq: () -> Unit,
    onOpenConsole: () -> Unit,
    onExitDesktop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .width(224.dp)
            .desktopPanelEntrance(travelDp = -4f)
            .liquidGlassSurface(
                shape = shape,
                fill = OpalPalette.LiquidPopoverFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = 24.dp,
            )
            .pointerInput(Unit) { detectTapGestures {} }
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        BrandMenuItem(
            title = stringResource(R.string.topbar_menu_dex_settings),
            glyph = ChromeGlyph.CONTROL_CENTER,
            accent = OpalPalette.AccentBlue,
            onClick = onOpenDexSettings,
        )
        BrandMenuDivider()
        BrandMenuItem(
            title = stringResource(R.string.topbar_menu_widget_store),
            glyph = ChromeGlyph.APPS_GRID,
            onClick = onOpenWidgetStore,
        )
        BrandMenuItem(
            title = stringResource(
                if (isWidgetEditMode) R.string.topbar_menu_exit_edit_desktop else R.string.topbar_menu_edit_desktop,
            ),
            glyph = ChromeGlyph.HOME_DESKTOP,
            accent = if (isWidgetEditMode) OpalPalette.AccentEmerald else OpalPalette.TextPrimary,
            onClick = onToggleWidgetEditMode,
        )
        BrandMenuItem(
            title = stringResource(R.string.topbar_menu_window_tiling),
            glyph = ChromeGlyph.TILE_LEFT,
            enabled = hasWindows,
            onClick = onOpenWindowTiling,
        )
        BrandMenuItem(
            title = stringResource(R.string.taskbar_recents),
            glyph = ChromeGlyph.EXPOSE,
            onClick = onOpenExpose,
        )
        BrandMenuDivider()
        BrandMenuItem(
            title = stringResource(R.string.topbar_menu_hide_top_bar),
            glyph = ChromeGlyph.CHEVRON_UP,
            onClick = onHideTopBar,
        )
        BrandMenuItem(
            title = stringResource(R.string.taskbar_cc_guide),
            glyph = ChromeGlyph.SEARCH,
            onClick = onOpenGuide,
        )
        BrandMenuItem(
            title = stringResource(R.string.topbar_menu_faq),
            glyph = ChromeGlyph.NOTIFICATIONS,
            onClick = onOpenFaq,
        )
        BrandMenuDivider()
        BrandMenuItem(
            title = stringResource(R.string.taskbar_cc_console),
            glyph = ChromeGlyph.CONSOLE,
            onClick = onOpenConsole,
        )
        BrandMenuItem(
            title = stringResource(R.string.taskbar_cc_exit_dex),
            glyph = ChromeGlyph.CLOSE,
            accent = OpalPalette.AccentDanger,
            onClick = onExitDesktop,
        )
    }
}

@Composable
private fun BrandMenuItem(
    title: String,
    glyph: ChromeGlyph,
    accent: Color = OpalPalette.TextPrimary,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val effectiveTint = if (enabled) accent else OpalPalette.TextMuted
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .then(if (enabled) Modifier.desktopMotionClick(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 7.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        OpalGlyphIcon(
            glyph = glyph,
            tint = effectiveTint,
            size = 13.5.dp,
        )
        OpalText(
            text = title,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = effectiveTint,
            maxLines = 1,
        )
    }
}

@Composable
private fun BrandMenuDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp, horizontal = 8.dp)
            .height(0.8.dp)
            .background(OpalPalette.DividerColor),
    )
}

package io.github.lengsukq.opaldesk.compositor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.SavedLayoutWindow
import io.github.lengsukq.opaldesk.prefs.SavedTaskLayoutPreset
import io.github.lengsukq.opaldesk.prefs.TaskLayoutPresetCodec
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlyphButton
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.OpalTextInput
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface

/**
 * Horizontal Liquid Glass Task Layouts strip inside Mission Control (调度中心):
 * lets users pin the currently open apps + window bounds as a reusable task workspace preset,
 * and relaunch & rearrange any saved task preset in one tap.
 */
@Composable
internal fun ExposeTaskLayoutsStrip(
    openWindowCount: Int,
    suggestedSaveName: String,
    presets: List<SavedTaskLayoutPreset>,
    isCompactWidth: Boolean,
    onSaveCurrentLayout: (customName: String) -> Unit,
    onRestorePreset: (SavedTaskLayoutPreset) -> Unit,
    onDeletePreset: (SavedTaskLayoutPreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    var editingSave by remember { mutableStateOf(false) }
    var draftName by remember(suggestedSaveName) { mutableStateOf(suggestedSaveName) }
    val panelShape = RoundedCornerShape(18.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .liquidGlassSurface(
                shape = panelShape,
                fill = OpalPalette.LiquidPopoverFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = 14.dp,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .padding(horizontal = if (isCompactWidth) 12.dp else 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OpalText(
                    text = stringResource(R.string.workspace_task_layout_title),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.TextPrimary,
                )
                if (presets.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(OpalPalette.ChipFill)
                            .border(0.6.dp, OpalPalette.BorderHairline, CircleShape)
                            .padding(horizontal = 7.dp, vertical = 1.dp),
                    ) {
                        OpalText(
                            text = "${presets.size}",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = OpalPalette.TextSecondary,
                        )
                    }
                }
            }
            if (openWindowCount > 0) {
                PinCurrentTaskChip(
                    compact = true,
                    onClick = {
                        draftName = suggestedSaveName
                        editingSave = !editingSave
                    },
                )
            }
        }

        AnimatedVisibility(
            visible = editingSave && openWindowCount > 0,
            enter = fadeIn(tween(160)) + expandVertically(tween(180, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(150, easing = FastOutSlowInEasing)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OpalTextInput(
                    value = draftName,
                    onValueChange = { draftName = it.take(TaskLayoutPresetCodec.MAX_NAME_LEN) },
                    placeholder = stringResource(R.string.workspace_task_layout_name_hint),
                    modifier = Modifier.weight(1f),
                )
                OpalButton(
                    label = stringResource(R.string.workspace_task_layout_confirm_save),
                    compact = true,
                    accent = OpalPalette.AccentEmerald,
                    onClick = {
                        onSaveCurrentLayout(draftName)
                        editingSave = false
                    },
                )
                OpalGlyphButton(glyph = ChromeGlyph.CLOSE, size = 28.dp) {
                    editingSave = false
                }
            }
        }

        if (presets.isEmpty()) {
            val cardShape = RoundedCornerShape(14.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(OpalPalette.ChipFill)
                    .border(0.75.dp, OpalPalette.BorderHairline, cardShape)
                    .then(
                        if (openWindowCount > 0) {
                            Modifier.clickable {
                                draftName = suggestedSaveName
                                editingSave = true
                            }
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PlusBadgeIcon(active = openWindowCount > 0)
                OpalText(
                    text = if (openWindowCount > 0) {
                        stringResource(R.string.workspace_task_layout_save_sub, openWindowCount)
                    } else {
                        stringResource(R.string.workspace_task_layout_empty_hint)
                    },
                    fontSize = 11.5.sp,
                    color = if (openWindowCount > 0) OpalPalette.TextPrimary else OpalPalette.TextMuted,
                    maxLines = 2,
                )
            }
        } else {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(end = 4.dp),
            ) {
                if (openWindowCount > 0) {
                    item(key = "__pin_current__") {
                        PinCurrentTaskActionCard(
                            openWindowCount = openWindowCount,
                            onClick = {
                                draftName = suggestedSaveName
                                editingSave = true
                            },
                        )
                    }
                }
                items(presets, key = { it.id }) { preset ->
                    SavedTaskLayoutCard(
                        preset = preset,
                        onClick = { onRestorePreset(preset) },
                        onDelete = { onDeletePreset(preset) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PinCurrentTaskChip(
    compact: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(OpalPalette.AccentEmerald.copy(alpha = 0.16f))
            .border(0.85.dp, OpalPalette.AccentEmerald.copy(alpha = 0.50f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        OpalText(
            text = "+",
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = OpalPalette.AccentEmerald,
        )
        OpalText(
            text = stringResource(R.string.workspace_task_layout_save),
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = OpalPalette.AccentEmerald,
            maxLines = 1,
        )
    }
}

@Composable
private fun PlusBadgeIcon(active: Boolean) {
    val tint = if (active) OpalPalette.AccentEmerald else OpalPalette.TextMuted
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(tint.copy(alpha = 0.14f))
            .border(0.7.dp, tint.copy(alpha = 0.35f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        OpalText(
            text = "+",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = tint,
        )
    }
}

@Composable
private fun PinCurrentTaskActionCard(
    openWindowCount: Int,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .widthIn(min = 148.dp, max = 184.dp)
            .height(58.dp)
            .clip(shape)
            .background(OpalPalette.AccentEmerald.copy(alpha = 0.10f))
            .border(0.9.dp, OpalPalette.AccentEmerald.copy(alpha = 0.40f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        PlusBadgeIcon(active = true)
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            OpalText(
                text = stringResource(R.string.workspace_task_layout_save),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.AccentEmerald,
                maxLines = 1,
            )
            OpalText(
                text = stringResource(R.string.workspace_task_layout_save_sub, openWindowCount),
                fontSize = 10.sp,
                color = OpalPalette.TextSecondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SavedTaskLayoutCard(
    preset: SavedTaskLayoutPreset,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val ctx = LocalContext.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .width(236.dp)
            .height(58.dp)
            .clip(shape)
            .background(OpalPalette.ChipFill)
            .border(0.75.dp, OpalPalette.BorderSubtle, shape)
            .clickable(onClick = onClick)
            .padding(start = 9.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        MiniTaskLayoutWireframe(windows = preset.windows)

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            OpalText(
                text = preset.name,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextPrimary,
                maxLines = 1,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                preset.windows.distinctBy { "${it.pkg}:${it.userId}" }.take(3).forEach { w ->
                    var icon by remember(w.pkg, w.userId) {
                        mutableStateOf(AppCatalogRepository.getCachedIcon(w.pkg, w.userId))
                    }
                    LaunchedEffect(w.pkg, w.userId) {
                        if (icon == null) {
                            icon = AppCatalogRepository.loadAppIconAsync(ctx, w.pkg, w.userId)
                        }
                    }
                    val bmp = icon
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = null,
                            modifier = Modifier
                                .size(15.dp)
                                .clip(RoundedCornerShape(4.dp)),
                        )
                    }
                }
                OpalText(
                    text = stringResource(R.string.workspace_task_layout_apps_count, preset.windows.size),
                    fontSize = 10.sp,
                    color = OpalPalette.TextSecondary,
                    maxLines = 1,
                )
            }
        }

        Box(
            modifier = Modifier.align(Alignment.Top),
        ) {
            OpalGlyphButton(
                glyph = ChromeGlyph.CLOSE,
                size = 20.dp,
                dangerHover = true,
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun MiniTaskLayoutWireframe(windows: List<SavedLayoutWindow>) {
    val accent = OpalPalette.AccentBlue
    val secondary = OpalPalette.AccentCyan
    val borderCol = OpalPalette.BorderSubtle
    val bgCol = OpalPalette.WindowCanvasBg.copy(alpha = 0.55f)
    Canvas(
        modifier = Modifier
            .size(width = 48.dp, height = 36.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(bgCol)
            .border(0.6.dp, borderCol, RoundedCornerShape(7.dp))
            .padding(3.dp),
    ) {
        val sorted = windows.sortedBy { it.zOrder }
        sorted.forEachIndexed { idx, w ->
            val l = (w.leftRatio.coerceIn(0f, 0.9f)) * size.width
            val t = (w.topRatio.coerceIn(0f, 0.9f)) * size.height
            val r = (w.rightRatio.coerceIn(0.1f, 1f)) * size.width
            val b = (w.bottomRatio.coerceIn(0.1f, 1f)) * size.height
            val rw = (r - l).coerceAtLeast(4f)
            val rh = (b - t).coerceAtLeast(4f)
            val isTop = idx == sorted.lastIndex
            val fill = when {
                w.minimized -> borderCol.copy(alpha = 0.25f)
                isTop -> accent.copy(alpha = 0.36f)
                else -> secondary.copy(alpha = 0.22f)
            }
            val stroke = if (isTop) accent.copy(alpha = 0.85f) else borderCol.copy(alpha = 0.65f)
            drawRoundRect(
                color = fill,
                topLeft = Offset(l, t),
                size = Size(rw, rh),
                cornerRadius = CornerRadius(3f, 3f),
            )
            drawRoundRect(
                color = stroke,
                topLeft = Offset(l, t),
                size = Size(rw, rh),
                cornerRadius = CornerRadius(3f, 3f),
                style = Stroke(width = 1.2f),
            )
        }
    }
}

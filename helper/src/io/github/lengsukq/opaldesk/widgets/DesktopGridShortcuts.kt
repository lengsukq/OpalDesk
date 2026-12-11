package io.github.lengsukq.opaldesk.widgets

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import io.github.lengsukq.opaldesk.ui.desktopMotionClick
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.compositor.AppCatalogRepository
import io.github.lengsukq.opaldesk.compositor.InstalledAppEntry
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.LocalOpalColors
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalGuideDesktopIconTile
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.onTapOrContextAction
import io.github.lengsukq.opaldesk.ui.LocalDesktopShortcutDrag
import io.github.lengsukq.opaldesk.ui.BuiltinDesktopShortcut
import io.github.lengsukq.opaldesk.ui.spotlightDragGesture
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private data class DesktopIconShadowKey(
    val widthPx: Int,
    val heightPx: Int,
    val cornerRadiusPx: Int,
    val blurPx: Int,
    val yOffsetPx: Int,
    val insetPx: Int,
    val isDark: Boolean,
)

private data class CachedIconShadow(
    val bitmap: ImageBitmap,
    val padX: Int,
    val padTop: Int,
)

private val desktopIconShadowCache = ConcurrentHashMap<DesktopIconShadowKey, CachedIconShadow>()

private fun getOrCreateIconShadow(key: DesktopIconShadowKey): CachedIconShadow? {
    desktopIconShadowCache[key]?.let { return it }
    if (key.widthPx <= 0 || key.heightPx <= 0) return null
    if (desktopIconShadowCache.size >= 12) {
        desktopIconShadowCache.clear()
    }
    val padX = key.blurPx * 2
    val padTop = key.blurPx * 2
    val padBottom = key.blurPx * 2 + key.yOffsetPx
    val bmpW = (key.widthPx + padX * 2).coerceAtLeast(1)
    val bmpH = (key.heightPx + padTop + padBottom).coerceAtLeast(1)
    val shadowColor = Color.Black.copy(alpha = if (key.isDark) 0.34f else 0.22f).toArgb()
    val created = runCatching {
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val c = AndroidCanvas(bmp)
        val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.TRANSPARENT
            setShadowLayer(key.blurPx.toFloat(), 0f, key.yOffsetPx.toFloat(), shadowColor)
        }
        val left = padX + key.insetPx.toFloat()
        val top = padTop + key.insetPx.toFloat()
        val right = padX + key.widthPx - key.insetPx.toFloat()
        val bottom = padTop + key.heightPx - key.insetPx.toFloat()
        if (right > left && bottom > top) {
            c.drawRoundRect(left, top, right, bottom, key.cornerRadiusPx.toFloat(), key.cornerRadiusPx.toFloat(), paint)
        }
        CachedIconShadow(bitmap = bmp.asImageBitmap(), padX = padX, padTop = padTop)
    }.getOrNull() ?: return null
    desktopIconShadowCache[key] = created
    return created
}

/**
 * Single buttery-smooth Gaussian feathered drop shadow matching macOS / OpalDesk squircle icons.
 * Pre-renders the Gaussian shadow once per (size, radius, theme) into a shared [ImageBitmap] so
 * high-DPI tablets (e.g. 3048x2032) blit a cached GPU texture with zero per-frame blur overhead.
 */
internal fun Modifier.desktopIconGlassShadow(
    cornerRadiusDp: Float = 14f,
    isDark: Boolean = true,
): Modifier = drawBehind {
    val w = size.width.roundToInt()
    val h = size.height.roundToInt()
    if (w <= 0 || h <= 0) return@drawBehind
    val key = DesktopIconShadowKey(
        widthPx = w,
        heightPx = h,
        cornerRadiusPx = cornerRadiusDp.dp.toPx().roundToInt(),
        blurPx = ceil(11.dp.toPx()).toInt().coerceAtLeast(1),
        yOffsetPx = 4.dp.toPx().roundToInt(),
        insetPx = 2.dp.toPx().roundToInt(),
        isDark = isDark,
    )
    val cached = getOrCreateIconShadow(key) ?: return@drawBehind
    drawImage(
        image = cached.bitmap,
        topLeft = Offset(-cached.padX.toFloat(), -cached.padTop.toFloat()),
    )
}

/**
 * Desktop app shortcut item hosted inside the unified desktop widget grid so
 * icons and widgets share one collision-free coordinate system.
 */
sealed interface DesktopGridShortcutItem {
    val stableKey: String

    data object BuiltinDexSettings : DesktopGridShortcutItem {
        override val stableKey: String = BuiltinDesktopShortcut.DEX_SETTINGS.placementKey
    }

    data object BuiltinGuide : DesktopGridShortcutItem {
        override val stableKey: String = BuiltinDesktopShortcut.GUIDE.placementKey
    }

    data class App(val entry: InstalledAppEntry) : DesktopGridShortcutItem {
        override val stableKey: String = appPlacementKey(entry.appKey)
    }

    companion object {
        fun appPlacementKey(appKey: String): String = "app_$appKey"
    }
}

/**
 * Builds the complete list of desktop shortcut grid items (built-in entries followed by all
 * user-added desktop shortcuts matching [allApps]), preserving user order without any
 * hardcoded item cap.
 */
internal fun buildDesktopGridShortcuts(
    showGuideIcon: Boolean,
    allApps: List<InstalledAppEntry>,
    desktopAppKeys: List<String>,
    showDexSettingsIcon: Boolean = true,
): List<DesktopGridShortcutItem> {
    val byKey = allApps.associateBy { it.appKey }
    return buildList(2 + desktopAppKeys.size) {
        if (showDexSettingsIcon) add(DesktopGridShortcutItem.BuiltinDexSettings)
        if (showGuideIcon) add(DesktopGridShortcutItem.BuiltinGuide)
        desktopAppKeys.asSequence().distinct().mapNotNull { byKey[it] }.forEach { entry ->
            add(DesktopGridShortcutItem.App(entry))
        }
    }
}

@Composable
internal fun DexSettingsShortcutIcon(modifier: Modifier = Modifier) {
    val iconShape = RoundedCornerShape(13.dp)
    val isDark = OpalPalette.isDark
    Box(
        modifier = modifier
            .desktopIconGlassShadow(cornerRadiusDp = 13f, isDark = isDark)
            .clip(iconShape)
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFF475569), Color(0xFF1E293B)),
                ),
            )
            .border(0.9.dp, Color.White.copy(alpha = 0.34f), iconShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(26.dp)) {
            val cx = size.width * 0.5f
            val cy = size.height * 0.5f
            val sw = 2.1.dp.toPx()
            val innerR = size.minDimension * 0.17f
            val bodyR = size.minDimension * 0.33f
            val toothOut = size.minDimension * 0.47f
            drawCircle(color = Color.White, radius = innerR, center = Offset(cx, cy), style = Stroke(sw))
            drawCircle(color = Color.White.copy(alpha = 0.94f), radius = bodyR, center = Offset(cx, cy), style = Stroke(sw))
            for (i in 0 until 8) {
                val rad = (i * 45.0) * PI / 180.0
                drawLine(
                    color = Color.White,
                    start = Offset(cx + (bodyR * cos(rad)).toFloat(), cy + (bodyR * sin(rad)).toFloat()),
                    end = Offset(cx + (toothOut * cos(rad)).toFloat(), cy + (toothOut * sin(rad)).toFloat()),
                    strokeWidth = sw,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

@Composable
internal fun FrostedDeleteBadge(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badgeSize: Dp = 24.dp,
    iconSize: Dp = 10.dp,
    touchSize: Dp = badgeSize,
) {
    val colors = LocalOpalColors.current
    Box(
        modifier = modifier
            .size(touchSize)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(badgeSize)
                .clip(CircleShape)
                .background(if (colors.isDark) Color(0xE02A181C) else Color(0xF0FFF1F2))
                .border(1.dp, OpalPalette.AccentDanger.copy(alpha = 0.68f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            OpalGlyphIcon(glyph = ChromeGlyph.CLOSE, tint = OpalPalette.AccentDanger, size = iconSize)
        }
    }
}

@Composable
internal fun DesktopGridShortcutTile(
    item: DesktopGridShortcutItem,
    isEditMode: Boolean,
    onOpenDexSettings: () -> Unit = {},
    onOpenGuide: () -> Unit,
    onContextGuide: (Offset) -> Unit,
    onLaunchApp: (InstalledAppEntry) -> Unit,
    onContextApp: (String, Offset) -> Unit,
    onRemoveShortcut: ((DesktopGridShortcutItem) -> Unit)? = null,
    fallbackDragModifier: Modifier? = null,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val drag = LocalDesktopShortcutDrag.current
    val appKey = (item as? DesktopGridShortcutItem.App)?.entry?.appKey
    val builtin = when (item) {
        DesktopGridShortcutItem.BuiltinDexSettings -> BuiltinDesktopShortcut.DEX_SETTINGS
        DesktopGridShortcutItem.BuiltinGuide -> BuiltinDesktopShortcut.GUIDE
        is DesktopGridShortcutItem.App -> null
    }
    val lifted by remember(drag, appKey, builtin) { derivedStateOf { drag?.item?.let { it.builtin == builtin && (builtin != null || it.appKey == appKey) } == true } }
    val tileAlpha by animateFloatAsState(if (lifted) .25f else if (isEditMode) .72f else 1f, tween(130), label = "desktopLiftAlpha")

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Box(contentAlignment = Alignment.TopCenter) {
            when (item) {
                DesktopGridShortcutItem.BuiltinDexSettings -> {
                    val title = if (ctx.resources.configuration.locales[0].language == "zh") "DeX 设置" else "DeX Settings"
                    DexSettingsDesktopIconTile(
                        onOpen = { if (!isEditMode) onOpenDexSettings() },
                        interactionModifier = drag?.let {
                            Modifier.spotlightDragGesture(item.stableKey, title, null, it,
                                immediateDrag = isEditMode, builtin = BuiltinDesktopShortcut.DEX_SETTINGS,
                                onTap = { if (!isEditMode) onOpenDexSettings() })
                        } ?: fallbackDragModifier,
                        modifier = Modifier.alpha(tileAlpha),
                    )
                }

                DesktopGridShortcutItem.BuiltinGuide -> {
                    val title = androidx.compose.ui.res.stringResource(io.github.lengsukq.opaldesk.R.string.guide_icon_label)
                    val selfIcon = remember(ctx.packageName) { AppCatalogRepository.getAppIcon(ctx, ctx.packageName) }
                    OpalGuideDesktopIconTile(
                        onOpen = { if (!isEditMode) onOpenGuide() },
                        onContextMenu = { pos -> if (!isEditMode) onContextGuide(pos) },
                        interactionModifier = drag?.let {
                            Modifier.spotlightDragGesture(item.stableKey, title, selfIcon, it,
                                onSecondaryTap = { pos -> if (!isEditMode) onContextGuide(pos) },
                                immediateDrag = isEditMode, builtin = BuiltinDesktopShortcut.GUIDE,
                                onTap = { if (!isEditMode) onOpenGuide() })
                        } ?: fallbackDragModifier,
                        modifier = Modifier.alpha(tileAlpha),
                    )
                }

                is DesktopGridShortcutItem.App -> {
                    val app = item.entry
                    val icon = remember(app.appKey) {
                        AppCatalogRepository.getAppIcon(ctx, app.pkg, app.userId, app.profileType)
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .alpha(tileAlpha)
                            .widthIn(max = 78.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .then(
                                drag?.let {
                                    Modifier.spotlightDragGesture(
                                        app.appKey, app.label, icon, it,
                                        onSecondaryTap = { rootPos -> if (!isEditMode) onContextApp(app.appKey, rootPos) },
                                        immediateDrag = isEditMode,
                                        onTap = { if (!isEditMode) onLaunchApp(app) },
                                    )
                                } ?: fallbackDragModifier ?: Modifier.onTapOrContextAction(
                                    app.appKey,
                                    isEditMode,
                                    onPrimaryTap = { if (!isEditMode) onLaunchApp(app) },
                                    onContextAction = { rootPos -> if (!isEditMode) onContextApp(app.appKey, rootPos) },
                                ),
                            )
                            .padding(vertical = 4.dp, horizontal = 4.dp),
                    ) {
                        val iconShape = RoundedCornerShape(13.dp)
                        val isDark = OpalPalette.isDark
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .desktopIconGlassShadow(cornerRadiusDp = 13f, isDark = isDark)
                                .clip(iconShape)
                                .background(
                                    if (icon == null) {
                                        OpalPalette.GlassSurface
                                    } else {
                                        Color.Transparent
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (icon != null) {
                                io.github.lengsukq.opaldesk.ui.DesktopStyledAppIcon(
                                    bitmap = icon,
                                    preserveProfileBadge = app.userId > 0,
                                    contentDescription = app.label,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                OpalText(text = app.label.take(1), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(OpalPalette.GlassSurface.copy(alpha = if (OpalPalette.isDark) 0.52f else 0.72f))
                                .padding(horizontal = 6.dp, vertical = 1.5.dp),
                        ) {
                            OpalText(
                                text = app.label,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = OpalPalette.TextPrimary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            val removeAction = onRemoveShortcut?.takeIf {
                isEditMode && !lifted
            }
            if (removeAction != null) {
                FrostedDeleteBadge(
                    onClick = { removeAction(item) },
                    badgeSize = 22.dp,
                    iconSize = 9.5.dp,
                    touchSize = 28.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .offset(x = 22.dp, y = (-4).dp),
                )
            }
        }
    }
}

@Composable
private fun DexSettingsDesktopIconTile(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    interactionModifier: Modifier? = null,
) {
    val ctx = LocalContext.current
    val isZh = remember(ctx) {
        val lang = runCatching {
            ctx.resources.configuration.locales.takeIf { !it.isEmpty }?.get(0)?.language
        }.getOrNull() ?: Locale.getDefault().language
        lang.equals("zh", ignoreCase = true)
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .width(74.dp)
            .clip(RoundedCornerShape(12.dp))
            .then(interactionModifier ?: Modifier.desktopMotionClick(onClick = onOpen))
            .padding(vertical = 6.dp, horizontal = 4.dp),
    ) {
        DexSettingsShortcutIcon(Modifier.size(48.dp))
        Spacer(Modifier.height(5.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(OpalPalette.GlassSurface.copy(alpha = if (OpalPalette.isDark) 0.52f else 0.72f))
                .padding(horizontal = 6.dp, vertical = 1.5.dp),
        ) {
            OpalText(
                text = if (isZh) "DeX 设置" else "DeX Settings",
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextPrimary,
                maxLines = 1,
            )
        }
    }
}

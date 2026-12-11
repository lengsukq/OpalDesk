package io.github.lengsukq.opaldesk.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.ime.OpalDeskImeChannel
import io.github.lengsukq.opaldesk.prefs.AppPrefs

/**
 * Floating Liquid Glass popover opened from the DeX Control Center for configuring
 * DeX IME display routing (`DISPLAY_IME_POLICY_LOCAL` / `AUTO` / `HIDE`) and locking a
 * dedicated system keyboard while inside DeX.
 */
@Composable
fun DexImeSettingsPopover(
    maxHeight: Dp,
    onOpenSystemImeSettings: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val status by BridgeClient.statusFlow.collectAsState()
    val imeState by BridgeClient.imeStateFlow.collectAsState()
    val bridgeEditor by OpalDeskImeChannel.editorStateFlow.collectAsState()
    val displayMode by AppPrefs.dexImeDisplayModeFlow.collectAsState()
    val lockedImeId by AppPrefs.dexLockedImeIdFlow.collectAsState()
    val muteHostOnCast by AppPrefs.muteHostImeOnCastFlow.collectAsState()
    val hardKbdMode by AppPrefs.hardKbdSoftImeModeFlow.collectAsState()
    val autoBridgeOnCast by AppPrefs.autoBridgeImeOnCastFlow.collectAsState()
    var localImes by remember { mutableStateOf<List<DexImeOption>>(emptyList()) }

    fun refreshAll() {
        localImes = DexImeCatalog.loadLocalEnabledImes(ctx)
        if (status.connected) {
            BridgeClient.refreshDexImeStateAsync()
        }
    }

    LaunchedEffect(Unit) {
        AppPrefs.hydrateFlows(ctx)
        refreshAll()
    }

    val options = remember(localImes, imeState.enabledImeIds, lockedImeId, imeState.currentImeId) {
        DexImeCatalog.mergeOptions(
            localOptions = localImes,
            daemonEnabledIds = imeState.enabledImeIds,
            lockedImeId = lockedImeId,
            currentSystemImeId = imeState.currentImeId,
        )
    }

    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier = modifier
            .desktopPanelEntrance()
            .widthIn(max = 368.dp)
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .liquidGlassSurface(
                shape = shape,
                fill = OpalPalette.SolidPopoverFill,
                rim = OpalPalette.SolidPopoverRim,
                elevation = 28.dp,
            )
            .pointerInput(Unit) { detectTapGestures {} }
            .padding(12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                OpalText(text = stringResource(R.string.ime_popover_title), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                OpalText(
                    text = DexImeCatalog.formatCompactEntrySubtitle(displayMode, lockedImeId, options),
                    fontSize = 10.5.sp,
                    color = OpalPalette.TextSecondary,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OpalButton(
                    label = stringResource(R.string.common_refresh),
                    compact = true,
                    filled = false,
                    accent = OpalPalette.AccentCyan,
                    onClick = ::refreshAll,
                )
                OpalButton(
                    label = stringResource(R.string.common_close),
                    compact = true,
                    filled = false,
                    accent = OpalPalette.AccentBlue,
                    onClick = onDismiss,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .desktopVerticalScroll(rememberScrollState()),
        ) {
            DexImeSettingsBody(
                connected = status.connected,
                imeState = imeState,
                bridgeEditor = bridgeEditor,
                options = options,
                displayMode = displayMode,
                lockedImeId = lockedImeId,
                muteHostOnCast = muteHostOnCast,
                hardKbdMode = hardKbdMode,
                autoBridgeOnCast = autoBridgeOnCast,
                compact = true,
                onOpenSystemImeSettings = onOpenSystemImeSettings ?: { openSystemImeSettingsFallback(ctx) },
                onApplyConfig = { nextMode, nextLocked, nextMute, nextHardKbd, nextAutoBridge, toastMsg ->
                    applyDexImeConfig(
                        ctx = ctx,
                        connected = status.connected,
                        displayMode = nextMode,
                        lockedImeId = nextLocked,
                        muteHostOnCast = nextMute,
                        hardKbdMode = nextHardKbd,
                        autoBridgeOnCast = nextAutoBridge,
                        successMessage = toastMsg,
                    )
                },
            )
        }
    }
}

/**
 * Flat inner content for [OpalCollapsibleSectionCard] in Tab 1 ("显示与外设") so the IME card
 * opens directly with built-in cast text pipe status, hardware keyboard policy, and locked keyboard list.
 */
@Composable
fun ConsoleDexImeSectionContent() {
    val ctx = LocalContext.current
    val status by BridgeClient.statusFlow.collectAsState()
    val imeState by BridgeClient.imeStateFlow.collectAsState()
    val bridgeEditor by OpalDeskImeChannel.editorStateFlow.collectAsState()
    val displayMode by AppPrefs.dexImeDisplayModeFlow.collectAsState()
    val lockedImeId by AppPrefs.dexLockedImeIdFlow.collectAsState()
    val muteHostOnCast by AppPrefs.muteHostImeOnCastFlow.collectAsState()
    val hardKbdMode by AppPrefs.hardKbdSoftImeModeFlow.collectAsState()
    val autoBridgeOnCast by AppPrefs.autoBridgeImeOnCastFlow.collectAsState()
    var localImes by remember { mutableStateOf<List<DexImeOption>>(emptyList()) }

    LaunchedEffect(status.connected) {
        AppPrefs.hydrateFlows(ctx)
        localImes = DexImeCatalog.loadLocalEnabledImes(ctx)
        if (status.connected) {
            BridgeClient.refreshDexImeStateAsync()
        }
    }

    val options = remember(localImes, imeState.enabledImeIds, lockedImeId, imeState.currentImeId) {
        DexImeCatalog.mergeOptions(
            localOptions = localImes,
            daemonEnabledIds = imeState.enabledImeIds,
            lockedImeId = lockedImeId,
            currentSystemImeId = imeState.currentImeId,
        )
    }

    DexImeSettingsBody(
        connected = status.connected,
        imeState = imeState,
        bridgeEditor = bridgeEditor,
        options = options,
        displayMode = displayMode,
        lockedImeId = lockedImeId,
        muteHostOnCast = muteHostOnCast,
        hardKbdMode = hardKbdMode,
        autoBridgeOnCast = autoBridgeOnCast,
        compact = false,
        showDisplayModeSection = true,
        onOpenSystemImeSettings = { openSystemImeSettingsFallback(ctx) },
        onApplyConfig = { nextMode, nextLocked, nextMute, nextHardKbd, nextAutoBridge, toastMsg ->
            applyDexImeConfig(
                ctx = ctx,
                connected = status.connected,
                displayMode = nextMode,
                lockedImeId = nextLocked,
                muteHostOnCast = nextMute,
                hardKbdMode = nextHardKbd,
                autoBridgeOnCast = nextAutoBridge,
                successMessage = toastMsg,
            )
        },
    )
}

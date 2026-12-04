package io.github.lengsukq.opaldesk.external

import io.github.lengsukq.opaldesk.prefs.WorkspaceProfileConfig
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import kotlin.math.abs

enum class ResolutionOutputChannel {
    LOCAL,
    EXTERNAL_DISPLAY,
    REMOTE_CAST,
}

data class SlotResolutionEvalInput(
    val channel: ResolutionOutputChannel,
    val slot: WorkspaceProfileConfig,
    val currentWidth: Int,
    val currentHeight: Int,
    val currentFps: Int,
    val nativeWidth: Int = 0,
    val nativeHeight: Int = 0,
    val isCustomSizeOverride: Boolean = false,
    val previousNative1To1Active: Boolean = false,
    val hasAnisotropyDistortion: Boolean = false,
    val mirrorCollapsed: Boolean = false,
    val restoreNativeIfUnset: Boolean = false,
)

sealed interface SlotResolutionAction {
    data class ApplyCustom(
        val spec: CustomResolutionSpec,
        val scalingMode: Int,
    ) : SlotResolutionAction

    data class ApplyNative1To1(
        val nativeWidth: Int,
        val nativeHeight: Int,
    ) : SlotResolutionAction

    data class AutoNormalizeNative(
        val nativeWidth: Int,
        val nativeHeight: Int,
    ) : SlotResolutionAction

    data class RestoreNative(
        val scalingMode: Int,
    ) : SlotResolutionAction

    data object NoOp : SlotResolutionAction
}

/**
 * Pure JVM-testable policy resolving how a workspace profile slot's bound resolution and 1:1
 * scaling rules apply on connection, slot auto-match, or manual slot switching.
 */
object SlotResolutionPolicy {
    private const val FPS_MATCH_TOLERANCE_HZ = 2

    fun evaluate(input: SlotResolutionEvalInput): SlotResolutionAction {
        if (input.channel == ResolutionOutputChannel.LOCAL) {
            return SlotResolutionAction.NoOp
        }

        val slot = input.slot
        val customEnabled = !slot.isLocalOnlySlot && slot.autoCustomResolutionEnabled
        val native1To1Enabled = !slot.isLocalOnlySlot &&
            input.channel == ResolutionOutputChannel.EXTERNAL_DISPLAY &&
            slot.externalNative1To1

        if (customEnabled) {
            val spec = slot.customResolution
            if (spec != null) {
                val isNativeTarget = isMatchingNativeDimensions(
                    width = spec.width,
                    height = spec.height,
                    nativeWidth = input.nativeWidth,
                    nativeHeight = input.nativeHeight,
                )
                val scalingMode = if (native1To1Enabled && isNativeTarget) {
                    BridgeProtocol.ExternalScaling.NATIVE_1TO1
                } else if (input.previousNative1To1Active && !native1To1Enabled) {
                    BridgeProtocol.ExternalScaling.FORCE_SYSTEM_AUTO
                } else {
                    BridgeProtocol.ExternalScaling.SMART_AUTO
                }

                val sizeMatches = spec.width == input.currentWidth && spec.height == input.currentHeight
                val fpsMatches = spec.fps <= 0 || abs(spec.fps - input.currentFps) <= FPS_MATCH_TOLERANCE_HZ
                val scalingChangeNeeded = (native1To1Enabled && isNativeTarget && !input.previousNative1To1Active) ||
                    (input.previousNative1To1Active && (!native1To1Enabled || !isNativeTarget))

                if (!sizeMatches || !fpsMatches || input.mirrorCollapsed || scalingChangeNeeded) {
                    return SlotResolutionAction.ApplyCustom(
                        spec = spec,
                        scalingMode = scalingMode,
                    )
                }
                return SlotResolutionAction.NoOp
            }
        }

        if (native1To1Enabled && input.nativeWidth >= 320 && input.nativeHeight >= 320) {
            val needsApply = !input.restoreNativeIfUnset ||
                input.isCustomSizeOverride ||
                !input.previousNative1To1Active ||
                input.currentWidth != input.nativeWidth ||
                input.currentHeight != input.nativeHeight
            return if (needsApply) {
                SlotResolutionAction.ApplyNative1To1(input.nativeWidth, input.nativeHeight)
            } else {
                SlotResolutionAction.NoOp
            }
        }

        if (input.restoreNativeIfUnset && (input.isCustomSizeOverride || input.previousNative1To1Active)) {
            val scalingMode = if (input.previousNative1To1Active) {
                BridgeProtocol.ExternalScaling.FORCE_SYSTEM_AUTO
            } else {
                BridgeProtocol.ExternalScaling.SMART_AUTO
            }
            return SlotResolutionAction.RestoreNative(scalingMode = scalingMode)
        }

        if (input.channel == ResolutionOutputChannel.EXTERNAL_DISPLAY &&
            !input.restoreNativeIfUnset &&
            (input.hasAnisotropyDistortion || input.mirrorCollapsed) &&
            input.nativeWidth >= 320 &&
            input.nativeHeight >= 320
        ) {
            return SlotResolutionAction.AutoNormalizeNative(input.nativeWidth, input.nativeHeight)
        }

        return SlotResolutionAction.NoOp
    }

    fun isMatchingNativeDimensions(
        width: Int,
        height: Int,
        nativeWidth: Int,
        nativeHeight: Int,
    ): Boolean {
        if (width <= 0 || height <= 0 || nativeWidth <= 0 || nativeHeight <= 0) return false
        return (width == nativeWidth && height == nativeHeight) ||
            (width == nativeHeight && height == nativeWidth)
    }

    fun formatSlotResolutionBadge(
        slot: WorkspaceProfileConfig,
        isZh: Boolean,
        compact: Boolean = false,
    ): String {
        if (slot.isLocalOnlySlot) {
            return if (isZh) "本机原生" else "Native"
        }
        val spec = slot.customResolution
        if (slot.autoCustomResolutionEnabled && spec != null) {
            val hzTag = if (spec.fps > 0) "@${spec.fps}Hz" else ""
            val scalingTag = if (slot.externalNative1To1) " · 1:1" else ""
            return "${spec.width}×${spec.height}$hzTag$scalingTag"
        }
        if (slot.externalNative1To1) {
            return if (isZh) "1:1 原生" else "1:1 Native"
        }
        if (!compact && spec != null) {
            val hzTag = if (spec.fps > 0) "@${spec.fps}Hz" else ""
            return if (isZh) {
                "自适应 · 预设 ${spec.width}×${spec.height}$hzTag"
            } else {
                "Adaptive · Saved ${spec.width}×${spec.height}$hzTag"
            }
        }
        return if (isZh) "自适应" else "Adaptive"
    }
}

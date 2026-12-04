package io.github.lengsukq.opaldesk.external

import io.github.lengsukq.opaldesk.prefs.WorkspaceProfileConfig
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotResolutionPolicyTest {

    @Test
    fun localChannelNeverOverridesPrimaryDisplay() {
        val slot = WorkspaceProfileConfig(
            id = 2,
            name = "Mac",
            autoCustomResolutionEnabled = true,
            customResolution = CustomResolutionSpec(2560, 1440, 120),
            externalNative1To1 = true,
        )
        val action = SlotResolutionPolicy.evaluate(
            SlotResolutionEvalInput(
                channel = ResolutionOutputChannel.LOCAL,
                slot = slot,
                currentWidth = 1080,
                currentHeight = 2400,
                currentFps = 120,
            ),
        )
        assertEquals(SlotResolutionAction.NoOp, action)
    }

    @Test
    fun externalChannelAppliesCustomResolutionAndSelectsNative1To1OnlyOnNativeSize() {
        val native1To1Slot = WorkspaceProfileConfig(
            id = 1,
            name = "Portable 4:3",
            autoCustomResolutionEnabled = true,
            customResolution = CustomResolutionSpec(2048, 1536, 60),
            externalNative1To1 = true,
        )
        val onNative = SlotResolutionPolicy.evaluate(
            SlotResolutionEvalInput(
                channel = ResolutionOutputChannel.EXTERNAL_DISPLAY,
                slot = native1To1Slot,
                currentWidth = 1920,
                currentHeight = 1080,
                currentFps = 60,
                nativeWidth = 2048,
                nativeHeight = 1536,
            ),
        )
        assertTrue(onNative is SlotResolutionAction.ApplyCustom)
        onNative as SlotResolutionAction.ApplyCustom
        assertEquals(2048, onNative.spec.width)
        assertEquals(1536, onNative.spec.height)
        assertEquals(BridgeProtocol.ExternalScaling.NATIVE_1TO1, onNative.scalingMode)

        val nonNativeSlot = native1To1Slot.copy(
            customResolution = CustomResolutionSpec(1920, 1080, 60),
        )
        val onScaled = SlotResolutionPolicy.evaluate(
            SlotResolutionEvalInput(
                channel = ResolutionOutputChannel.EXTERNAL_DISPLAY,
                slot = nonNativeSlot,
                currentWidth = 2048,
                currentHeight = 1536,
                currentFps = 60,
                nativeWidth = 2048,
                nativeHeight = 1536,
            ),
        )
        assertTrue(onScaled is SlotResolutionAction.ApplyCustom)
        assertEquals(BridgeProtocol.ExternalScaling.SMART_AUTO, (onScaled as SlotResolutionAction.ApplyCustom).scalingMode)
    }

    @Test
    fun remoteCastAppliesSlotResolutionOnlyWhenDimensionsOrRefreshDiffer() {
        val macSlot = WorkspaceProfileConfig(
            id = 2,
            name = "投屏电脑 / Mac",
            autoCustomResolutionEnabled = true,
            customResolution = CustomResolutionSpec(2880, 1800, 120),
        )
        val changed = SlotResolutionPolicy.evaluate(
            SlotResolutionEvalInput(
                channel = ResolutionOutputChannel.REMOTE_CAST,
                slot = macSlot,
                currentWidth = 1920,
                currentHeight = 1080,
                currentFps = 60,
            ),
        )
        assertTrue(changed is SlotResolutionAction.ApplyCustom)
        assertEquals(2880, (changed as SlotResolutionAction.ApplyCustom).spec.width)

        val alreadyMatching = SlotResolutionPolicy.evaluate(
            SlotResolutionEvalInput(
                channel = ResolutionOutputChannel.REMOTE_CAST,
                slot = macSlot,
                currentWidth = 2880,
                currentHeight = 1800,
                currentFps = 120,
            ),
        )
        assertEquals(SlotResolutionAction.NoOp, alreadyMatching)
    }

    @Test
    fun switchingBackToAdaptiveSlotRestoresNativeAndClears1To1Scaling() {
        val adaptiveSlot = WorkspaceProfileConfig(
            id = 1,
            name = "外接显示器",
            autoCustomResolutionEnabled = false,
            externalNative1To1 = false,
        )
        val restoreAfterCustom = SlotResolutionPolicy.evaluate(
            SlotResolutionEvalInput(
                channel = ResolutionOutputChannel.EXTERNAL_DISPLAY,
                slot = adaptiveSlot,
                currentWidth = 1920,
                currentHeight = 1080,
                currentFps = 60,
                nativeWidth = 3840,
                nativeHeight = 2160,
                isCustomSizeOverride = true,
                restoreNativeIfUnset = true,
            ),
        )
        assertEquals(SlotResolutionAction.RestoreNative(BridgeProtocol.ExternalScaling.SMART_AUTO), restoreAfterCustom)

        val restoreAfter1To1 = SlotResolutionPolicy.evaluate(
            SlotResolutionEvalInput(
                channel = ResolutionOutputChannel.EXTERNAL_DISPLAY,
                slot = adaptiveSlot,
                currentWidth = 2048,
                currentHeight = 1536,
                currentFps = 60,
                nativeWidth = 2048,
                nativeHeight = 1536,
                isCustomSizeOverride = false,
                previousNative1To1Active = true,
                restoreNativeIfUnset = true,
            ),
        )
        assertEquals(SlotResolutionAction.RestoreNative(BridgeProtocol.ExternalScaling.FORCE_SYSTEM_AUTO), restoreAfter1To1)
    }

    @Test
    fun native1To1OnlySlotAppliesAndBadgeFormatsClearly() {
        val slot1To1 = WorkspaceProfileConfig(
            id = 4,
            name = "4:3 便携屏",
            autoCustomResolutionEnabled = false,
            externalNative1To1 = true,
        )
        val action = SlotResolutionPolicy.evaluate(
            SlotResolutionEvalInput(
                channel = ResolutionOutputChannel.EXTERNAL_DISPLAY,
                slot = slot1To1,
                currentWidth = 2048,
                currentHeight = 1536,
                currentFps = 60,
                nativeWidth = 2048,
                nativeHeight = 1536,
            ),
        )
        assertEquals(SlotResolutionAction.ApplyNative1To1(2048, 1536), action)
        assertEquals("1:1 原生", SlotResolutionPolicy.formatSlotResolutionBadge(slot1To1, isZh = true))

        val slotCustom = WorkspaceProfileConfig(
            id = 2,
            name = "Mac",
            autoCustomResolutionEnabled = true,
            customResolution = CustomResolutionSpec(2880, 1800, 120),
        )
        assertEquals("2880×1800@120Hz", SlotResolutionPolicy.formatSlotResolutionBadge(slotCustom, isZh = true))
        assertEquals("本机原生", SlotResolutionPolicy.formatSlotResolutionBadge(WorkspaceProfileConfig(id = 0, name = "本机桌面"), isZh = true))
    }
}

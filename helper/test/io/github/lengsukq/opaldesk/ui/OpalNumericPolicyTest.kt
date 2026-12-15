package io.github.lengsukq.opaldesk.ui

import io.github.lengsukq.opaldesk.prefs.DesktopScalePolicy
import io.github.lengsukq.opaldesk.input.DisplayTuningBounds
import org.junit.Assert.*
import org.junit.Test

class OpalNumericPolicyTest {
    @Test fun exactPercentageInputPreservesFraction() {
        assertEquals(1.237f, NumericValuePolicy.parse("123.7", .5f..3f, 100f, 0f)!!, .0001f)
    }
    @Test fun commaDecimalIsAccepted() {
        assertEquals(1.37f, NumericValuePolicy.parse("1,37", .1f..5f, 1f, 0f)!!, .0001f)
    }
    @Test fun clampsOutOfRangeAndRejectsNonFinite() {
        assertEquals(3f, NumericValuePolicy.parse("999", .5f..3f, 1f, 0f)!!, .0001f)
        assertEquals(.5f, NumericValuePolicy.parse("-2", .5f..3f, 1f, 0f)!!, .0001f)
        assertNull(NumericValuePolicy.parse("NaN", .5f..3f, 1f, 0f))
        assertNull(NumericValuePolicy.parse("Infinity", .5f..3f, 1f, 0f))
    }
    @Test fun exactDpiAcceptsBoundsAndNonPresetIntegers() {
        for (dpi in listOf(120, 275, 560)) {
            val parsed = NumericValuePolicy.parseDpi(" $dpi ")
            assertEquals(dpi, parsed)
            assertEquals(dpi, DisplayTuningBounds.normalizeAppDisplayPreference(parsed!!))
        }
    }
    @Test fun exactDpiRejectsInvalidValuesInsteadOfRoundingOrClamping() {
        val tagged = DisplayTuningBounds.encodeAppScalePercent(125)
        for (text in listOf("", " ", "0", "119", "561", "-200", "+200", "240.5",
            "2e2", "240dpi", "24,0", "2147483648", tagged.toString())) {
            assertNull(text, NumericValuePolicy.parseDpi(text))
        }
    }
    @Test fun integralDpiUsesSingleDpiStep() {
        assertEquals(237f, NumericValuePolicy.normalize(237.2f, 120f..560f, 1f), .0001f)
    }
    @Test fun desktopScalePreservesExpandedPreferences() {
        assertEquals(.5f, DesktopScalePolicy.sanitize(.2f, false), .0001f)
        assertEquals(2.5f, DesktopScalePolicy.sanitize(9f, false), .0001f)
        assertEquals(3f, DesktopScalePolicy.sanitize(9f, true), .0001f)
        assertEquals(1.25f, DesktopScalePolicy.sanitize(Float.NaN, true), .0001f)
    }
    @Test fun viewportLimitsEffectiveDensityButNotLargeDisplays() {
        assertEquals(3f, DesktopScalePolicy.fitViewport(8f, 840, 600), .0001f)
        assertEquals(6f, DesktopScalePolicy.fitViewport(6f, 3840, 2160), .0001f)
    }
    @Test fun helperAndDaemonShareDpiScaleLimits() {
        assertEquals(50, DisplayTuningBounds.clampDpiScalePercent(20))
        assertEquals(200, DisplayTuningBounds.clampDpiScalePercent(240))
        assertEquals(173, DisplayTuningBounds.clampDpiScalePercent(173))
        assertEquals(100, DisplayTuningBounds.clampDpiScalePercent(0))
    }
}

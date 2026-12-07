package com.kashif.cameraK.pro

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ProCameraSettingsTest {
    private val capabilities = ProCameraCapabilities(
        cameraId = "back-wide",
        isoRange = 50..3200,
        exposureTimeRangeNs = 100_000L..1_000_000_000L,
        supportsManualFocus = true,
        exposureCompensationRangeEv = -2f..2f,
        exposureCompensationStepEv = 0.5f,
    )

    @Test
    fun evIsQuantizedInStops() {
        assertEquals(
            0.5f,
            ProCameraSettings(exposureCompensationEv = 0.7f).validated(capabilities).exposureCompensationEv,
        )
        assertEquals(
            -0.5f,
            ProCameraSettings(exposureCompensationEv = -0.7f).validated(capabilities).exposureCompensationEv,
        )
    }

    @Test
    fun manualExposureCannotSilentlyIgnoreEv() {
        assertFailsWith<IllegalArgumentException> {
            ProCameraSettings(ManualExposure(100, 10_000_000), exposureCompensationEv = 1f).validated(capabilities)
        }
    }

    @Test
    fun validatesEachSelectedLensRangeAndFiniteValues() {
        assertFailsWith<IllegalArgumentException> {
            ProCameraSettings(ManualExposure(6400, 10_000_000)).validated(capabilities)
        }
        assertFailsWith<IllegalArgumentException> { ProCameraSettings(ManualExposure(100, 0)).validated(capabilities) }
        assertFailsWith<IllegalArgumentException> {
            ProCameraSettings(focusPosition = Float.NaN).validated(capabilities)
        }
        assertFailsWith<IllegalArgumentException> { ProCameraSettings(focusPosition = 1.01f).validated(capabilities) }
        assertFailsWith<IllegalArgumentException> {
            ProCameraSettings(exposureCompensationEv = 3f).validated(capabilities)
        }
    }

    @Test
    fun unsupportedHardwareAcceptsAutoButRejectsManual() {
        val fixedLens = ProCameraCapabilities()
        assertEquals(ProCameraSettings(), ProCameraSettings().validated(fixedLens))
        assertFailsWith<UnsupportedOperationException> { ProCameraSettings(focusPosition = 0f).validated(fixedLens) }
        assertFailsWith<UnsupportedOperationException> {
            ProCameraSettings(ManualExposure(100, 10_000_000)).validated(fixedLens)
        }
        assertFailsWith<UnsupportedOperationException> {
            ProCameraSettings(exposureCompensationEv = 1f).validated(fixedLens)
        }
    }

    @Test
    fun reportedExposureKeepsRealReadingsAndRoundsIso() {
        assertEquals(ManualExposure(320, 10_000_000L), reportedExposure(320, 10_000_000L))
        // iOS reports ISO as a float and the duration as seconds scaled to nanoseconds.
        assertEquals(ManualExposure(33, 8_333_333L), reportedExposure(32.6f, 8_333_333.4))
    }

    @Test
    fun reportedExposureRejectsMissingOrInvalidReadings() {
        assertNull(reportedExposure(null, 10_000_000L))
        assertNull(reportedExposure(320, null))
        assertNull(reportedExposure(0, 10_000_000L))
        assertNull(reportedExposure(320, -1L))
        // An invalid CMTime converts to NaN seconds before the first frame.
        assertNull(reportedExposure(320f, Double.NaN))
    }
}

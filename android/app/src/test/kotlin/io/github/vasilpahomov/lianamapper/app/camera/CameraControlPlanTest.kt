package io.github.vasilpahomov.lianamapper.app.camera

import android.hardware.camera2.CameraMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CameraControlPlanTest {
    private val ms = 1_000_000L

    /** a FULL camera of a recent phone */
    private val full = CameraTraits(
        capabilities = listOf(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR,
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING,
        ),
        aeModes = listOf(CameraMetadata.CONTROL_AE_MODE_OFF, CameraMetadata.CONTROL_AE_MODE_ON),
        afModes = listOf(CameraMetadata.CONTROL_AF_MODE_OFF, CameraMetadata.CONTROL_AF_MODE_AUTO, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE),
        exposureRangeNs = 13_000L..900 * ms,
        sensitivityRange = 50..3200,
        minFocusDioptres = 10f,
        focusCalibration = CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE,
        focusDistanceSettable = true,
        aeLockAvailable = true,
        awbLockAvailable = true,
        noiseReductionModes = listOf(CameraMetadata.NOISE_REDUCTION_MODE_OFF, CameraMetadata.NOISE_REDUCTION_MODE_FAST),
        edgeModes = listOf(CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST),
        tonemapModes = listOf(CameraMetadata.TONEMAP_MODE_FAST, CameraMetadata.TONEMAP_MODE_PRESET_CURVE),
        rotateAndCropModes = listOf(CameraMetadata.SCALER_ROTATE_AND_CROP_NONE, CameraMetadata.SCALER_ROTATE_AND_CROP_AUTO),
        fpsRanges = listOf(15..30, 30..30),
    )

    /** a LIMITED camera of a mid-range phone: no manual sensor, autofocus with an uncalibrated scale */
    private val limited = CameraTraits(
        capabilities = listOf(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE),
        aeModes = listOf(CameraMetadata.CONTROL_AE_MODE_ON),
        afModes = listOf(CameraMetadata.CONTROL_AF_MODE_AUTO, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE),
        minFocusDioptres = 8f,
        focusCalibration = CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED,
        aeLockAvailable = true,
        awbLockAvailable = true,
        noiseReductionModes = listOf(CameraMetadata.NOISE_REDUCTION_MODE_FAST),
        fpsRanges = listOf(7..30, 15..30),
    )

    @Test
    fun `a camera with manual sensor control is driven by hand`() {
        val plan = planControl(full)
        assertTrue(plan.manualExposure)
        val ladder = assertNotNull(plan.ladder)
        assertEquals(ExposureSetting(10 * ms, 50), ladder.initial)
        assertEquals(FocusControl.MANUAL_DISTANCE, plan.focus)
        assertEquals(FOCUS_DIOPTRES, plan.focusDioptres)
        assertEquals(CameraMetadata.NOISE_REDUCTION_MODE_OFF, plan.noiseReductionMode)
        assertEquals(CameraMetadata.EDGE_MODE_OFF, plan.edgeMode)
        assertTrue(plan.srgbToneCurve)
        assertTrue(plan.rotateAndCropNone)
        assertEquals(30, plan.fixedFps)
        assertTrue(plan.aeLock)
        assertTrue(plan.awbLock)
    }

    @Test
    fun `without manual sensor control the exposure is only locked`() {
        val plan = planControl(limited)
        assertFalse(plan.manualExposure)
        assertNull(plan.ladder)
        // the focus scale means nothing: one autofocus run, then held
        assertEquals(FocusControl.AUTO_LOCK, plan.focus)
        // nothing to switch off: left alone rather than asked for what the camera does not have
        assertNull(plan.noiseReductionMode)
        assertNull(plan.edgeMode)
        assertFalse(plan.srgbToneCurve)
        assertFalse(plan.rotateAndCropNone)
        assertNull(plan.fixedFps, "no fixed 30 fps range offered")
    }

    @Test
    fun `manual sensor control is not believed without AE OFF among the modes`() {
        val plan = planControl(full.copy(aeModes = listOf(CameraMetadata.CONTROL_AE_MODE_ON)))
        assertFalse(plan.manualExposure)
        assertNull(plan.ladder)
        assertFalse(planControl(full.copy(sensitivityRange = null)).manualExposure)
    }

    @Test
    fun `the focus distance is set only on a lens with a calibrated scale`() {
        assertEquals(
            FocusControl.AUTO_LOCK,
            planControl(full.copy(focusCalibration = CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED)).focus,
        )
        assertEquals(
            FocusControl.MANUAL_DISTANCE,
            planControl(full.copy(focusCalibration = CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED)).focus,
        )
        // a lens that focuses no nearer than 5 m is set to its nearest
        assertEquals(0.2f, planControl(full.copy(minFocusDioptres = 0.2f)).focusDioptres)
    }

    @Test
    fun `a fixed-focus lens is left alone`() {
        val fixed = limited.copy(afModes = listOf(CameraMetadata.CONTROL_AF_MODE_OFF), minFocusDioptres = 0f)
        assertEquals(FocusControl.FIXED_LENS, planControl(fixed).focus)
        assertEquals(FocusControl.FIXED_LENS, planControl(CameraTraits()).focus)
    }

    @Test
    fun `noise reduction falls back to minimal`() {
        val plan = planControl(limited.copy(noiseReductionModes = listOf(CameraMetadata.NOISE_REDUCTION_MODE_FAST, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)))
        assertEquals(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL, plan.noiseReductionMode)
    }

    @Test
    fun `the compensation starts two stops down, within the range`() {
        assertEquals(-12, initialCompensation(-12..12, 1.0 / 6))
        assertEquals(-6, initialCompensation(-6..6, 1.0 / 3))
        assertEquals(-2, initialCompensation(-2..2, 0.5))
        assertEquals(0, initialCompensation(IntRange.EMPTY, 1.0 / 3))
        assertEquals(0, initialCompensation(-6..6, 0.0))
    }

    @Test
    fun `a compensation step is one stop`() {
        assertEquals(-6, stepCompensation(-12, +1, -12..12, 1.0 / 6))
        assertEquals(-3, stepCompensation(-6, +1, -6..6, 1.0 / 3))
        assertEquals(-9, stepCompensation(-6, -1, -12..12, 1.0 / 3))
        // the rest of a stop at the end of the range
        assertEquals(-6, stepCompensation(-5, -1, -6..6, 1.0 / 3))
        assertNull(stepCompensation(-6, -1, -6..6, 1.0 / 3))
        assertNull(stepCompensation(0, 0, -6..6, 1.0 / 3))
        assertNull(stepCompensation(0, 1, IntRange.EMPTY, 1.0 / 3))
    }
}

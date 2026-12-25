package io.github.vasilpahomov.lianamapper.app.camera

import android.hardware.camera2.CameraMetadata
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * What to ask of a camera, decided from what it says it can do. Everything here works on plain values (the
 * constants of CameraMetadata are compile-time numbers), so the decisions are tested without a camera;
 * CameraFrameSource reads the characteristics into these types and turns the plan into capture request options.
 */

/** How the focus is held still during a session. */
enum class FocusControl {
    /** autofocus off, the lens set to a distance: needs a lens whose focus scale means something */
    MANUAL_DISTANCE,

    /** one autofocus run, then held where it ended */
    AUTO_LOCK,

    /** a lens that cannot move */
    FIXED_LENS,
}

/** What CameraCharacteristics says about the controls of a camera. */
internal data class CameraTraits(
    val capabilities: List<Int> = emptyList(),
    val aeModes: List<Int> = emptyList(),
    val afModes: List<Int> = emptyList(),
    /** SENSOR_INFO_EXPOSURE_TIME_RANGE, nanoseconds */
    val exposureRangeNs: LongRange? = null,
    val sensitivityRange: IntRange? = null,
    /** LENS_INFO_MINIMUM_FOCUS_DISTANCE, dioptres: the nearest the lens focuses; 0 for a fixed lens */
    val minFocusDioptres: Float? = null,
    /** LENS_INFO_FOCUS_DISTANCE_CALIBRATION */
    val focusCalibration: Int? = null,
    /** LENS_FOCUS_DISTANCE is among the request keys the camera takes */
    val focusDistanceSettable: Boolean = false,
    val aeLockAvailable: Boolean = false,
    val awbLockAvailable: Boolean = false,
    val noiseReductionModes: List<Int> = emptyList(),
    val edgeModes: List<Int> = emptyList(),
    val tonemapModes: List<Int> = emptyList(),
    /** SCALER_AVAILABLE_ROTATE_AND_CROP_MODES; empty before Android 12 */
    val rotateAndCropModes: List<Int> = emptyList(),
    /** CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES */
    val fpsRanges: List<IntRange> = emptyList(),
)

internal data class ControlPlan(
    /** exposure time and sensitivity are set, the auto-exposure is off; otherwise it is only locked */
    val manualExposure: Boolean,
    /** the exposures within reach; present exactly when [manualExposure] */
    val ladder: ExposureLadder?,
    val focus: FocusControl,
    /** for [FocusControl.MANUAL_DISTANCE] */
    val focusDioptres: Float,
    val aeLock: Boolean,
    val awbLock: Boolean,
    /** NOISE_REDUCTION_MODE to ask for; null: leave it alone */
    val noiseReductionMode: Int?,
    /** EDGE_MODE to ask for; null: leave it alone */
    val edgeMode: Int?,
    /** the tone curve can be pinned to the sRGB preset */
    val srgbToneCurve: Boolean,
    /** SCALER_ROTATE_AND_CROP can be set to NONE */
    val rotateAndCropNone: Boolean,
    /** a fixed frame rate range the auto-exposure can be held to, frames per second; null when there is none */
    val fixedFps: Int?,
)

// SCALER_ROTATE_AND_CROP_NONE is a constant of Android 12; before it the list of modes is empty
@Suppress("InlinedApi")
internal fun planControl(traits: CameraTraits): ControlPlan {
    val manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in traits.capabilities
    // MANUAL_SENSOR promises the sensor keys; the mode list is asked as well, because a camera that does not
    // list AE OFF ignores them without a word.
    val exposureRange = traits.exposureRangeNs
    val sensitivityRange = traits.sensitivityRange
    val ladder = if (manualSensor && CameraMetadata.CONTROL_AE_MODE_OFF in traits.aeModes &&
        exposureRange != null && sensitivityRange != null
    ) {
        ExposureLadder(exposureRange, sensitivityRange)
    } else {
        null
    }

    val nearest = traits.minFocusDioptres ?: 0f
    val autoFocus = CameraMetadata.CONTROL_AF_MODE_AUTO in traits.afModes
    // Dioptres mean something only on a lens that is at least approximately calibrated.
    val calibrated = traits.focusCalibration == CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE ||
        traits.focusCalibration == CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED
    val focus = when {
        nearest > 0f && calibrated && CameraMetadata.CONTROL_AF_MODE_OFF in traits.afModes &&
            (manualSensor || traits.focusDistanceSettable) -> FocusControl.MANUAL_DISTANCE
        autoFocus -> FocusControl.AUTO_LOCK
        // a lens that cannot move, or nothing to move it with
        else -> FocusControl.FIXED_LENS
    }

    return ControlPlan(
        manualExposure = ladder != null,
        ladder = ladder,
        focus = focus,
        focusDioptres = if (nearest > 0f) min(FOCUS_DIOPTRES, nearest) else FOCUS_DIOPTRES,
        aeLock = traits.aeLockAvailable,
        awbLock = traits.awbLockAvailable,
        noiseReductionMode = when {
            CameraMetadata.NOISE_REDUCTION_MODE_OFF in traits.noiseReductionModes -> CameraMetadata.NOISE_REDUCTION_MODE_OFF
            CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL in traits.noiseReductionModes -> CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
            else -> null
        },
        edgeMode = if (CameraMetadata.EDGE_MODE_OFF in traits.edgeModes) CameraMetadata.EDGE_MODE_OFF else null,
        srgbToneCurve = CameraMetadata.TONEMAP_MODE_PRESET_CURVE in traits.tonemapModes,
        rotateAndCropNone = CameraMetadata.SCALER_ROTATE_AND_CROP_NONE in traits.rotateAndCropModes,
        fixedFps = if (traits.fpsRanges.any { it.first == FRAME_RATE && it.last == FRAME_RATE }) FRAME_RATE else null,
    )
}

// ---- the exposure compensation of a camera without manual control ----

/**
 * Where the exposure compensation starts when the exposure can only be locked: two stops down. The meter of a
 * camera averages a scene that is mostly dark and burns the LEDs out.
 */
internal fun initialCompensation(range: IntRange, stepEv: Double): Int {
    if (range.isEmpty() || !(stepEv > 0.0)) return 0
    return (INITIAL_COMPENSATION_EV / stepEv).roundToInt().coerceIn(range.first, range.last)
}

/** The compensation index one stop brighter or darker; null at the end of the range. */
internal fun stepCompensation(index: Int, direction: Int, range: IntRange, stepEv: Double): Int? {
    if (direction == 0 || range.isEmpty() || !(stepEv > 0.0)) return null
    val perStop = max(1, (1.0 / stepEv).roundToInt())
    val next = (index + (if (direction > 0) perStop else -perStop)).coerceIn(range.first, range.last)
    return if (next == index) null else next
}

internal const val FRAME_RATE = 30
internal const val FRAME_DURATION_NS = 1_000_000_000L / FRAME_RATE

/** 2.5 m: a garland is shot from 1.5 to 4 m, and at the aperture of a phone all of that is sharp from here */
internal const val FOCUS_DIOPTRES = 0.4f

private const val INITIAL_COMPENSATION_EV = -2.0

package io.github.vasilpahomov.lianamapper.app.camera

import kotlin.math.abs
import kotlin.math.max

/**
 * What the camera reported for one frame: the fields of its TotalCaptureResult that matter for a capture, as
 * plain values. A field the camera did not report has the default.
 */
data class CaptureInfo(
    /** SENSOR_TIMESTAMP in the time base of the camera: the start of the exposure of the frame */
    val sensorTimestampNs: Long,
    /** counts the results since the camera was opened, from 1; 0 when not counted */
    val number: Long = 0L,
    /** SENSOR_EXPOSURE_TIME and SENSOR_SENSITIVITY as applied, 0 when unknown */
    val exposureNs: Long = 0L,
    val iso: Int = 0,
    /** SENSOR_FRAME_DURATION, 0 when unknown */
    val frameDurationNs: Long = 0L,
    /** CONTROL_AE_MODE is OFF */
    val aeOff: Boolean = false,
    /** CONTROL_AE_STATE is SEARCHING: auto exposure is on its way to a new target (a changed compensation) */
    val aeSearching: Boolean = false,
    /** CONTROL_AE_STATE is CONVERGED or FLASH_REQUIRED: auto exposure has settled and is free to move again */
    val aeConverged: Boolean = false,
    /** CONTROL_AE_STATE is LOCKED */
    val aeLocked: Boolean = false,
    /** CONTROL_AWB_STATE is CONVERGED */
    val awbConverged: Boolean = false,
    /** CONTROL_AWB_STATE is LOCKED */
    val awbLocked: Boolean = false,
    /** LENS_STATE is MOVING */
    val lensMoving: Boolean = false,
    /** CONTROL_AE_EXPOSURE_COMPENSATION */
    val exposureCompensation: Int = 0,
    /** LENS_FOCAL_LENGTH, millimetres; NaN when unknown */
    val focalLengthMm: Double = Double.NaN,
    /** LENS_FOCUS_DISTANCE, dioptres; NaN when unknown */
    val focusDioptres: Double = Double.NaN,
    /**
     * The physical camera of a logical multi-camera that took the frame; the camera id otherwise. Empty when
     * unknown: a logical camera before Android 10 does not say which of its cameras delivers.
     */
    val physicalCameraId: String = "",
)

/** What is wrong with a frame as a frame of a capture. */
enum class CaptureIssue {
    /** manual control: auto exposure is not off */
    AUTO_EXPOSURE_ACTIVE,

    /** manual control: the exposure time or the sensitivity is not the requested one */
    EXPOSURE_NOT_APPLIED,
    SENSITIVITY_NOT_APPLIED,

    /** locked auto exposure: the lock is not (or not yet) in effect */
    EXPOSURE_NOT_LOCKED,
    WHITE_BALANCE_NOT_LOCKED,

    /** the lens was moving: the magnification of this frame differs from that of the others */
    LENS_MOVING,

    /** a logical multi-camera switched to another physical camera since the session began */
    CAMERA_SWITCHED,

    /** the focal length differs from that of the first frame of the session */
    FOCAL_LENGTH_CHANGED,
}

/** What the frames of a session are expected to report ([CameraFrameSource.controlTarget]). */
data class ControlTarget(
    /** exposure and focus are set manually; otherwise auto exposure is locked */
    val manual: Boolean = false,
    /** manual control: the requested exposure */
    val exposure: ExposureSetting? = null,
    /**
     * The locks that were requested and that the camera confirmed once. A camera that does not report the state
     * of a lock would otherwise have every frame flagged.
     */
    val aeLock: Boolean = false,
    val awbLock: Boolean = false,
    /** of the first frame of the session; empty / NaN while unknown */
    val physicalCameraId: String = "",
    val focalLengthMm: Double = Double.NaN,
)

/**
 * Compares what a frame reports with what was asked for. Capture request keys a camera does not support are
 * ignored silently, so the request alone proves nothing.
 */
fun checkCapture(target: ControlTarget, info: CaptureInfo): Set<CaptureIssue> {
    val issues = LinkedHashSet<CaptureIssue>()
    if (target.manual) {
        if (!info.aeOff) issues += CaptureIssue.AUTO_EXPOSURE_ACTIVE
        val wanted = target.exposure
        if (wanted != null) {
            // sensors round the exposure to whole lines and the gain to their own steps
            val exposureSlack = max(EXPOSURE_TOLERANCE * wanted.exposureNs, EXPOSURE_SLACK_NS)
            if (abs(info.exposureNs - wanted.exposureNs) > exposureSlack) issues += CaptureIssue.EXPOSURE_NOT_APPLIED
            if (abs(info.iso - wanted.iso) > max(SENSITIVITY_TOLERANCE * wanted.iso, 1.0)) {
                issues += CaptureIssue.SENSITIVITY_NOT_APPLIED
            }
        }
    } else if (target.aeLock && !info.aeLocked) {
        issues += CaptureIssue.EXPOSURE_NOT_LOCKED
    }
    if (target.awbLock && !info.awbLocked) issues += CaptureIssue.WHITE_BALANCE_NOT_LOCKED
    if (info.lensMoving) issues += CaptureIssue.LENS_MOVING
    if (target.physicalCameraId.isNotEmpty() && info.physicalCameraId.isNotEmpty() &&
        info.physicalCameraId != target.physicalCameraId
    ) {
        issues += CaptureIssue.CAMERA_SWITCHED
    }
    if (target.focalLengthMm.isFinite() && info.focalLengthMm.isFinite() &&
        abs(info.focalLengthMm - target.focalLengthMm) > FOCAL_TOLERANCE * target.focalLengthMm
    ) {
        issues += CaptureIssue.FOCAL_LENGTH_CHANGED
    }
    return issues
}

private const val EXPOSURE_TOLERANCE = 0.10
private const val EXPOSURE_SLACK_NS = 200_000.0
private const val SENSITIVITY_TOLERANCE = 0.15
private const val FOCAL_TOLERANCE = 0.01

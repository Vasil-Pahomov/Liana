package io.github.vasilpahomov.lianamapper.app.camera

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.sensor.defaultIntrinsics
import io.github.vasilpahomov.lianamapper.base.sensor.intrinsicsFromSensor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * What the camera says about its lens and sensor: the inputs of the focal length estimate, as plain numbers so
 * that they can be kept with a session and the estimate redone offline. Unknown values are NaN or 0.
 */
data class LensData(
    /** LENS_FOCAL_LENGTH of a capture result (or the first of LENS_INFO_AVAILABLE_FOCAL_LENGTHS), millimetres */
    val focalLengthMm: Double = Double.NaN,
    /** SENSOR_INFO_PHYSICAL_SIZE: the size of the FULL pixel array, millimetres */
    val sensorWidthMm: Double = Double.NaN,
    val sensorHeightMm: Double = Double.NaN,
    /** SENSOR_INFO_PIXEL_ARRAY_SIZE */
    val pixelArrayWidth: Int = 0,
    val pixelArrayHeight: Int = 0,
    /** SENSOR_INFO_ACTIVE_ARRAY_SIZE */
    val activeArrayWidth: Int = 0,
    val activeArrayHeight: Int = 0,
    /** SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE, the pixels LENS_INTRINSIC_CALIBRATION is expressed in */
    val preCorrectionWidth: Int = 0,
    val preCorrectionHeight: Int = 0,
    /** LENS_INTRINSIC_CALIBRATION: f_x, f_y, c_x, c_y, s; empty when the camera does not report it */
    val calibration: List<Double> = emptyList(),
)

enum class IntrinsicsSource {
    /** LENS_INTRINSIC_CALIBRATION, after it passed the sanity checks */
    CALIBRATION,

    /** focal length and sensor size */
    SENSOR_SIZE,

    /** the camera reports nothing usable: a typical phone camera is assumed */
    TYPICAL_PHONE,
}

data class IntrinsicsEstimate(val intrinsics: CameraIntrinsics, val source: IntrinsicsSource)

/**
 * The intrinsics of an analysis stream of [imageWidth] x [imageHeight] pixels (the raw, unrotated image).
 *
 * The focal length comes from the focal length in millimetres and the size of the sensor. The factory
 * calibration is optional and often zero or garbage, so it is used only when it looks like a calibration of this
 * very lens: positive, square pixels within 2 %, the principal point within 10 % of the centre, and a focal
 * length within 15 % of the one computed from the sensor size.
 */
fun estimateIntrinsics(lens: LensData?, imageWidth: Int, imageHeight: Int): IntrinsicsEstimate {
    val fallback = IntrinsicsEstimate(defaultIntrinsics(imageWidth, imageHeight), IntrinsicsSource.TYPICAL_PHONE)
    if (lens == null) return fallback
    val usable = lens.focalLengthMm.isFinite() && lens.focalLengthMm > 0 &&
        lens.sensorWidthMm.isFinite() && lens.sensorWidthMm > 0 &&
        lens.pixelArrayWidth > 0 && lens.activeArrayWidth > 0 && lens.activeArrayHeight > 0
    if (!usable) return fallback

    val nominal = intrinsicsFromSensor(
        focalLengthMm = lens.focalLengthMm,
        sensorWidthMm = lens.sensorWidthMm,
        pixelArrayWidth = lens.pixelArrayWidth,
        activeWidth = lens.activeArrayWidth,
        activeHeight = lens.activeArrayHeight,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
    )
    // a field of view outside 20..130 degrees along the long side is not a phone camera but wrong sensor data
    val relativeFocal = nominal.fx / max(imageWidth, imageHeight)
    if (relativeFocal !in MIN_RELATIVE_FOCAL..MAX_RELATIVE_FOCAL) return fallback

    val calibrated = fromCalibration(lens, imageWidth, imageHeight)
    return if (calibrated != null) {
        IntrinsicsEstimate(calibrated, IntrinsicsSource.CALIBRATION)
    } else {
        IntrinsicsEstimate(nominal, IntrinsicsSource.SENSOR_SIZE)
    }
}

private fun fromCalibration(lens: LensData, imageWidth: Int, imageHeight: Int): CameraIntrinsics? {
    if (lens.calibration.size < 4 || lens.preCorrectionWidth <= 0 || lens.preCorrectionHeight <= 0) return null
    val fx = lens.calibration[0]
    val fy = lens.calibration[1]
    val cx = lens.calibration[2]
    val cy = lens.calibration[3]
    if (!(fx.isFinite() && fy.isFinite() && cx.isFinite() && cy.isFinite())) return null
    if (fx <= 0.0 || fy <= 0.0) return null
    if (abs(fx - fy) > SQUARE_PIXEL_TOLERANCE * max(fx, fy)) return null
    val offsetX = cx - lens.preCorrectionWidth / 2.0
    val offsetY = cy - lens.preCorrectionHeight / 2.0
    if (abs(offsetX) > CENTRE_TOLERANCE * lens.preCorrectionWidth) return null
    if (abs(offsetY) > CENTRE_TOLERANCE * lens.preCorrectionHeight) return null
    // the focal length in sensor pixels as the millimetre values give it
    val fromSize = lens.focalLengthMm * lens.pixelArrayWidth / lens.sensorWidthMm
    if (abs(fx - fromSize) > FOCAL_TOLERANCE * fromSize) return null

    // The stream is the largest centred crop of the active array with the aspect ratio of the stream, scaled to
    // the stream (as in intrinsicsFromSensor). The pre-correction array has the same pixels and, as far as a
    // 10 % check can tell, the same centre.
    val cropWidth = min(lens.activeArrayWidth.toDouble(), lens.activeArrayHeight.toDouble() * imageWidth / imageHeight)
    val scale = imageWidth / cropWidth
    return CameraIntrinsics(
        width = imageWidth,
        height = imageHeight,
        fx = fx * scale,
        fy = fy * scale,
        cx = (imageWidth - 1) / 2.0 + offsetX * scale,
        cy = (imageHeight - 1) / 2.0 + offsetY * scale,
    )
}

private const val SQUARE_PIXEL_TOLERANCE = 0.02
private const val CENTRE_TOLERANCE = 0.10
private const val FOCAL_TOLERANCE = 0.15

// f / long side: 0.23 is a field of view of 130 degrees, 2.84 one of 20 degrees
private const val MIN_RELATIVE_FOCAL = 0.23
private const val MAX_RELATIVE_FOCAL = 2.84

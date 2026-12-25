package io.github.vasilpahomov.lianamapper.base.sensor

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Converts the reading of the Android gravity sensor to the camera frame of the raw (unrotated) camera image.
 *
 * Android sensor frame of a device: x to the right, y up, z out of the screen, in the natural orientation of
 * the device. `Sensor.TYPE_GRAVITY` (and a low-passed `TYPE_ACCELEROMETER`) reports about +9.81 on the axis
 * that points up when the device is at rest, so the normalised reading is the direction of "up".
 *
 * Camera frame of the raw image: x to the right of the image, y down, z forward (into the scene).
 * [sensorOrientationDeg] is `CameraCharacteristics.SENSOR_ORIENTATION`: the clockwise angle by which the raw
 * image has to be rotated to be upright on a device in its natural orientation.
 *
 * Back camera only (it looks along -z of the device).
 *
 * @return the unit vector "up" in the camera frame
 */
fun deviceUpToCameraFrame(gx: Double, gy: Double, gz: Double, sensorOrientationDeg: Int): Vec3 {
    // "up" in the frame of the upright image of the back camera: its x is the device x, its y points down,
    // its z looks away from the user
    val xu = gx
    val yu = -gy
    val zu = -gz
    // The upright image is the raw one rotated clockwise by the sensor orientation; with y pointing down a
    // clockwise turn by t maps (x, y) to (x cos t - y sin t, x sin t + y cos t). The raw frame is the inverse.
    val t = Math.toRadians(sensorOrientationDeg.toDouble())
    val c = cos(t)
    val s = sin(t)
    return Vec3(xu * c + yu * s, -xu * s + yu * c, zu).normalized()
}

/**
 * Approximate intrinsics of an analysis stream from the lens and sensor data of `CameraCharacteristics`.
 *
 * The stream is assumed to be the largest centred crop of the active pixel array that has the aspect ratio of
 * the stream, scaled to the stream size (what the camera pipeline does when no zoom is applied).
 *
 * @param focalLengthMm `LENS_FOCAL_LENGTH` of a capture result (or `LENS_INFO_AVAILABLE_FOCAL_LENGTHS[0]`)
 * @param sensorWidthMm width of `SENSOR_INFO_PHYSICAL_SIZE`: the physical width of the FULL pixel array
 * @param pixelArrayWidth width of `SENSOR_INFO_PIXEL_ARRAY_SIZE`, pixels (the array [sensorWidthMm] refers to)
 * @param activeWidth, activeHeight size of `SENSOR_INFO_ACTIVE_ARRAY_SIZE`, pixels
 * @param imageWidth, imageHeight size of the raw (unrotated) analysis image, pixels
 */
fun intrinsicsFromSensor(
    focalLengthMm: Double,
    sensorWidthMm: Double,
    pixelArrayWidth: Int,
    activeWidth: Int,
    activeHeight: Int,
    imageWidth: Int,
    imageHeight: Int,
): CameraIntrinsics {
    require(focalLengthMm > 0 && sensorWidthMm > 0 && pixelArrayWidth > 0) { "lens data missing" }
    require(activeWidth > 0 && activeHeight > 0 && imageWidth > 0 && imageHeight > 0) { "sizes missing" }
    // focal length in sensor pixels (square pixels: the same along both axes)
    val fSensor = focalLengthMm * pixelArrayWidth / sensorWidthMm
    // the crop of the active array that the stream shows, scaled to the stream
    val cropWidth = min(activeWidth.toDouble(), activeHeight.toDouble() * imageWidth / imageHeight)
    val scale = imageWidth / cropWidth
    return CameraIntrinsics.centered(imageWidth, imageHeight, fSensor * scale)
}

/**
 * A fallback when the device reports no usable lens data: a typical main camera of a phone has a horizontal
 * field of view of about 65..70 degrees on the long side of a 4:3 image.
 */
fun defaultIntrinsics(imageWidth: Int, imageHeight: Int): CameraIntrinsics {
    val longSide = maxOf(imageWidth, imageHeight)
    // f = (w / 2) / tan(hfov / 2), hfov = 67 degrees
    return CameraIntrinsics.centered(imageWidth, imageHeight, longSide * 0.755)
}

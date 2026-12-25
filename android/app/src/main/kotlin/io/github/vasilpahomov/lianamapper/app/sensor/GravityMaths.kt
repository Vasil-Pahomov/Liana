package io.github.vasilpahomov.lianamapper.app.sensor

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/** The mean of the accelerometer readings of one station, in the axes of the device. */
data class GravityMean(
    /** metres per second squared; at rest the vector points up and is about 9.81 long */
    val x: Double,
    val y: Double,
    val z: Double,
    /** RMS angle between the readings and their mean, degrees */
    val spreadDeg: Double,
    val samples: Int,
)

/**
 * Averages accelerometer readings between [begin] and [end].
 *
 * The raw vectors are averaged, not their directions: the accelerations of a shaking hand cancel out in the sum
 * as long as the phone ends where it began. The spread is that of the directions, so it shows how much the phone
 * was shaken or turned. Safe to feed from the sensor thread while another thread calls [begin] and [end].
 */
class GravityAccumulator {
    private var active = false
    private var count = 0
    private var sumX = 0.0
    private var sumY = 0.0
    private var sumZ = 0.0

    // sums of the products of the components of the unit vectors: the second moments of the directions
    private var uxx = 0.0
    private var uxy = 0.0
    private var uxz = 0.0
    private var uyy = 0.0
    private var uyz = 0.0
    private var uzz = 0.0

    @Synchronized
    fun begin() {
        active = true
        count = 0
        sumX = 0.0
        sumY = 0.0
        sumZ = 0.0
        uxx = 0.0
        uxy = 0.0
        uxz = 0.0
        uyy = 0.0
        uyz = 0.0
        uzz = 0.0
    }

    /** One reading; ignored outside [begin] .. [end] and when it cannot be gravity (free fall, a broken sensor). */
    @Synchronized
    fun add(x: Double, y: Double, z: Double) {
        if (!active) return
        val norm = sqrt(x * x + y * y + z * z)
        if (!norm.isFinite() || norm < MIN_NORM) return
        count++
        sumX += x
        sumY += y
        sumZ += z
        val ux = x / norm
        val uy = y / norm
        val uz = z / norm
        uxx += ux * ux
        uxy += ux * uy
        uxz += ux * uz
        uyy += uy * uy
        uyz += uy * uz
        uzz += uz * uz
    }

    /** The mean since [begin]; null when no usable reading came, or without a [begin]. Stops the accumulation. */
    @Synchronized
    fun end(): GravityMean? {
        if (!active) return null
        active = false
        if (count == 0) return null
        val mx = sumX / count
        val my = sumY / count
        val mz = sumZ / count
        val norm = sqrt(mx * mx + my * my + mz * mz)
        if (norm < MIN_NORM) return null
        val dx = mx / norm
        val dy = my / norm
        val dz = mz / norm
        // mean of cos^2 of the angle to the mean direction: d^T M d with M the second moment matrix
        val cos2 = (dx * dx * uxx + dy * dy * uyy + dz * dz * uzz +
            2.0 * (dx * dy * uxy + dx * dz * uxz + dy * dz * uyz)) / count
        val rmsSin = sqrt((1.0 - cos2).coerceIn(0.0, 1.0))
        return GravityMean(mx, my, mz, Math.toDegrees(asin(rmsSin)), count)
    }

    private companion object {
        /** m/s^2: a tenth of g; anything shorter says nothing about where "up" is */
        const val MIN_NORM = 1.0
    }
}

/**
 * The heading of the back camera around the vertical from a reading of a rotation vector sensor
 * (TYPE_GAME_ROTATION_VECTOR): degrees in (-180, 180], growing counter-clockwise seen from above.
 *
 * The reading is the unit quaternion that turns device axes into world axes, the world z pointing up and the
 * world x, y horizontal (with an arbitrary but fixed direction for the game rotation vector). The back camera
 * looks along -z of the device.
 *
 * @param w the fourth value of the reading; NaN when the sensor did not deliver it
 * @return NaN when the camera looks straight up or down: it has no heading then
 */
fun headingFromRotationVector(x: Double, y: Double, z: Double, w: Double = Double.NaN): Double {
    var qw = w
    if (!qw.isFinite()) qw = sqrt((1.0 - x * x - y * y - z * z).coerceAtLeast(0.0))
    val norm = sqrt(x * x + y * y + z * z + qw * qw)
    if (!norm.isFinite() || norm < 1e-6) return Double.NaN
    val qx = x / norm
    val qy = y / norm
    val qz = z / norm
    qw /= norm
    // the third column of the rotation matrix is the device z axis in world axes; the camera looks the other way
    val forwardX = -2.0 * (qx * qz + qw * qy)
    val forwardY = -2.0 * (qy * qz - qw * qx)
    if (forwardX * forwardX + forwardY * forwardY < MIN_HORIZONTAL * MIN_HORIZONTAL) return Double.NaN
    return Math.toDegrees(atan2(forwardY, forwardX))
}

/**
 * Makes a heading continuous: the readings jump from 180 to -180, the angle walked around the garland does not.
 * Fed with every reading of the sensor, so that no turn of more than half a circle goes unnoticed.
 */
class HeadingTracker {
    private var last = Double.NaN
    private var total = Double.NaN

    /** [headingDeg] in (-180, 180]; NaN (no heading at the moment) is skipped. */
    @Synchronized
    fun update(headingDeg: Double) {
        if (!headingDeg.isFinite()) return
        if (!last.isFinite()) {
            total = headingDeg
        } else {
            var delta = (headingDeg - last) % 360.0
            if (delta > 180.0) delta -= 360.0
            if (delta <= -180.0) delta += 360.0
            total += delta
        }
        last = headingDeg
    }

    /** The accumulated heading, degrees, not wrapped; NaN before the first reading. */
    val headingDeg: Double
        @Synchronized get() = total

    @Synchronized
    fun reset() {
        last = Double.NaN
        total = Double.NaN
    }
}

/** sine of about 8 degrees from the vertical */
private const val MIN_HORIZONTAL = 0.14

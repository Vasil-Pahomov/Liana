package io.github.vasilpahomov.lianamapper.app.sensor

import io.github.vasilpahomov.lianamapper.base.sensor.deviceUpToCameraFrame
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GravityMathsTest {
    private val g = 9.81

    // ---- the accumulator ----

    @Test
    fun `nothing is accumulated before begin`() {
        val accumulator = GravityAccumulator()
        accumulator.add(0.0, g, 0.0)
        assertNull(accumulator.end())
        accumulator.begin()
        assertNull(accumulator.end(), "no reading between begin and end")
    }

    @Test
    fun `a phone at rest - the mean is the reading and the spread is zero`() {
        val accumulator = GravityAccumulator()
        accumulator.begin()
        repeat(100) { accumulator.add(0.3, 9.6, 1.9) }
        val mean = assertNotNull(accumulator.end())
        assertEquals(0.3, mean.x, 1e-9)
        assertEquals(9.6, mean.y, 1e-9)
        assertEquals(1.9, mean.z, 1e-9)
        assertEquals(100, mean.samples)
        assertEquals(0.0, mean.spreadDeg, 1e-5)
    }

    @Test
    fun `the spread is the RMS angle of the readings from their mean`() {
        val accumulator = GravityAccumulator()
        accumulator.begin()
        // the phone rocks by 4 degrees to either side of upright, around its z axis
        val a = Math.toRadians(4.0)
        repeat(50) {
            accumulator.add(g * sin(a), g * cos(a), 0.0)
            accumulator.add(-g * sin(a), g * cos(a), 0.0)
        }
        val mean = assertNotNull(accumulator.end())
        assertEquals(0.0, mean.x, 1e-9)
        assertEquals(g * cos(a), mean.y, 1e-9)
        assertEquals(4.0, mean.spreadDeg, 1e-6)
        assertEquals(100, mean.samples)
    }

    @Test
    fun `shaking along the gravity direction does not count as spread`() {
        val accumulator = GravityAccumulator()
        accumulator.begin()
        repeat(20) {
            accumulator.add(0.0, g + 2.0, 0.0)
            accumulator.add(0.0, g - 2.0, 0.0)
        }
        val mean = assertNotNull(accumulator.end())
        assertEquals(g, mean.y, 1e-9)
        assertEquals(0.0, mean.spreadDeg, 1e-5)
    }

    @Test
    fun `readings that cannot be gravity are skipped`() {
        val accumulator = GravityAccumulator()
        accumulator.begin()
        accumulator.add(0.0, 0.2, 0.1)
        accumulator.add(Double.NaN, 9.0, 0.0)
        assertNull(accumulator.end())

        accumulator.begin()
        accumulator.add(0.0, 0.2, 0.1)
        accumulator.add(0.0, 0.0, g)
        assertEquals(1, assertNotNull(accumulator.end()).samples)
    }

    @Test
    fun `end stops the accumulation and begin starts a new one`() {
        val accumulator = GravityAccumulator()
        accumulator.begin()
        accumulator.add(g, 0.0, 0.0)
        assertNotNull(accumulator.end())
        accumulator.add(0.0, g, 0.0)
        assertNull(accumulator.end())

        accumulator.begin()
        accumulator.add(0.0, 0.0, g)
        val mean = assertNotNull(accumulator.end())
        assertEquals(1, mean.samples)
        assertEquals(g, mean.z, 1e-9)
        assertEquals(0.0, mean.x, 1e-9)
    }

    @Test
    fun `the mean of an upright phone is up in the raw camera image`() {
        // Upright in portrait the accelerometer reads +g on y. The sensor of a typical back camera is mounted
        // turned by 90 degrees, so "up" for the user is the left side of the raw image: -x.
        val accumulator = GravityAccumulator()
        accumulator.begin()
        repeat(10) { accumulator.add(0.0, g, 0.0) }
        val mean = assertNotNull(accumulator.end())
        val up = deviceUpToCameraFrame(mean.x, mean.y, mean.z, 90)
        assertEquals(-1.0, up.x, 1e-9)
        assertEquals(0.0, up.y, 1e-9)
        assertEquals(0.0, up.z, 1e-9)
    }

    // ---- the heading ----

    /** The rotation vector of a device whose x, y, z axes are the given world vectors (columns of the rotation). */
    private fun quaternion(xAxis: DoubleArray, yAxis: DoubleArray, zAxis: DoubleArray): DoubleArray {
        val m00 = xAxis[0]; val m10 = xAxis[1]; val m20 = xAxis[2]
        val m01 = yAxis[0]; val m11 = yAxis[1]; val m21 = yAxis[2]
        val m02 = zAxis[0]; val m12 = zAxis[1]; val m22 = zAxis[2]
        val trace = m00 + m11 + m22
        return if (trace > 0) {
            val s = sqrt(trace + 1.0) * 2
            doubleArrayOf((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, s / 4)
        } else if (m00 > m11 && m00 > m22) {
            val s = sqrt(1.0 + m00 - m11 - m22) * 2
            doubleArrayOf(s / 4, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
        } else if (m11 > m22) {
            val s = sqrt(1.0 + m11 - m00 - m22) * 2
            doubleArrayOf((m01 + m10) / s, s / 4, (m12 + m21) / s, (m02 - m20) / s)
        } else {
            val s = sqrt(1.0 + m22 - m00 - m11) * 2
            doubleArrayOf((m02 + m20) / s, (m12 + m21) / s, s / 4, (m10 - m01) / s)
        }
    }

    /**
     * A phone held upright in portrait whose back camera looks along the horizontal direction at [headingDeg]
     * (counter-clockwise from the world x axis, seen from above; world z is up).
     */
    private fun uprightPhone(headingDeg: Double): DoubleArray {
        val h = Math.toRadians(headingDeg)
        val forward = doubleArrayOf(cos(h), sin(h), 0.0)
        // the screen faces the user: device z is against the viewing direction, device y is up,
        // and device x (the right-hand side of the screen) is y cross z
        val z = doubleArrayOf(-forward[0], -forward[1], 0.0)
        val y = doubleArrayOf(0.0, 0.0, 1.0)
        val x = doubleArrayOf(y[1] * z[2] - y[2] * z[1], y[2] * z[0] - y[0] * z[2], y[0] * z[1] - y[1] * z[0])
        return quaternion(x, y, z)
    }

    @Test
    fun `the heading is the direction the camera looks in, counter-clockwise seen from above`() {
        for (heading in listOf(0.0, 30.0, 90.0, 135.0, 179.0, -45.0, -120.0)) {
            val q = uprightPhone(heading)
            assertEquals(heading, headingFromRotationVector(q[0], q[1], q[2], q[3]), 1e-6, "heading $heading")
            // the sensor may deliver the same rotation with the opposite sign
            assertEquals(heading, headingFromRotationVector(-q[0], -q[1], -q[2], -q[3]), 1e-6)
        }
    }

    @Test
    fun `turning to the left increases the heading`() {
        val before = uprightPhone(10.0)
        val after = uprightPhone(25.0)
        val h0 = headingFromRotationVector(before[0], before[1], before[2], before[3])
        val h1 = headingFromRotationVector(after[0], after[1], after[2], after[3])
        assertTrue(h1 > h0)
        assertEquals(15.0, h1 - h0, 1e-6)
    }

    @Test
    fun `the fourth component may be missing`() {
        val q = uprightPhone(40.0)
        // only the vector part is delivered then, of the rotation with a positive scalar part
        val sign = if (q[3] >= 0) 1.0 else -1.0
        assertEquals(40.0, headingFromRotationVector(sign * q[0], sign * q[1], sign * q[2]), 1e-6)
    }

    @Test
    fun `tilting the phone does not change the heading`() {
        val h = Math.toRadians(70.0)
        val tilt = Math.toRadians(25.0)
        // the camera looks 25 degrees upwards
        val forward = doubleArrayOf(cos(h) * cos(tilt), sin(h) * cos(tilt), sin(tilt))
        val z = doubleArrayOf(-forward[0], -forward[1], -forward[2])
        // device x stays horizontal: the right of the viewing direction
        val x = doubleArrayOf(sin(h), -cos(h), 0.0)
        val y = doubleArrayOf(z[1] * x[2] - z[2] * x[1], z[2] * x[0] - z[0] * x[2], z[0] * x[1] - z[1] * x[0])
        val q = quaternion(x, y, z)
        assertEquals(70.0, headingFromRotationVector(q[0], q[1], q[2], q[3]), 1e-6)
    }

    @Test
    fun `a camera that looks straight down has no heading`() {
        // the phone lies on a table, the screen up: device axes are the world axes
        assertTrue(headingFromRotationVector(0.0, 0.0, 0.0, 1.0).isNaN())
        assertTrue(headingFromRotationVector(0.0, 0.0, 0.0, 0.0).isNaN(), "not a rotation at all")
    }

    @Test
    fun `the tracked heading does not jump at half a circle`() {
        val tracker = HeadingTracker()
        assertTrue(tracker.headingDeg.isNaN())
        // walking once and a half around the garland, turning left all the way
        var expected = 170.0
        tracker.update(170.0)
        var raw = 170.0
        repeat(54) {
            raw += 10.0
            expected += 10.0
            if (raw > 180.0) raw -= 360.0
            tracker.update(raw)
        }
        assertEquals(expected, tracker.headingDeg, 1e-9)
        assertEquals(710.0, tracker.headingDeg, 1e-9)

        // and back to the right
        repeat(10) {
            raw -= 15.0
            if (raw <= -180.0) raw += 360.0
            tracker.update(raw)
        }
        assertEquals(560.0, tracker.headingDeg, 1e-9)
    }

    @Test
    fun `moments without a heading are skipped`() {
        val tracker = HeadingTracker()
        tracker.update(Double.NaN)
        assertTrue(tracker.headingDeg.isNaN())
        tracker.update(-170.0)
        tracker.update(Double.NaN)
        tracker.update(175.0)
        // from -170 to 175 is 15 degrees to the right, not 345 to the left
        assertEquals(-185.0, tracker.headingDeg, 1e-9)
        tracker.reset()
        assertTrue(tracker.headingDeg.isNaN())
    }
}

package io.github.vasilpahomov.lianamapper.base.sensor

import io.github.vasilpahomov.lianamapper.base.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeviceFramesTest {
    private fun assertVec(expected: Vec3, actual: Vec3) {
        assertTrue(expected.distanceTo(actual) < 1e-9, "expected $expected, got $actual")
    }

    @Test
    fun portraitPhoneWithTheUsualSensorOrientation() {
        // Held upright in portrait: the device y axis points up. The raw image of a sensor mounted at 90 degrees
        // has to be turned clockwise to be upright, so the scene's "up" points to the left of the raw image.
        assertVec(Vec3(-1.0, 0.0, 0.0), deviceUpToCameraFrame(0.0, 9.81, 0.0, 90))
    }

    @Test
    fun landscapePhoneShowsTheRawImageUpright() {
        // Turned counter-clockwise into landscape: the device x axis points up and the raw image is upright,
        // so "up" is the top of the image (-y).
        assertVec(Vec3(0.0, -1.0, 0.0), deviceUpToCameraFrame(9.81, 0.0, 0.0, 90))
    }

    @Test
    fun otherSensorOrientations() {
        assertVec(Vec3(0.0, -1.0, 0.0), deviceUpToCameraFrame(0.0, 9.81, 0.0, 0))
        assertVec(Vec3(1.0, 0.0, 0.0), deviceUpToCameraFrame(0.0, 9.81, 0.0, 270))
        assertVec(Vec3(0.0, 1.0, 0.0), deviceUpToCameraFrame(0.0, 9.81, 0.0, 180))
    }

    @Test
    fun phoneLyingOnTheTableLooksDown() {
        // screen up: the back camera looks down, "up" is behind it
        assertVec(Vec3(0.0, 0.0, -1.0), deviceUpToCameraFrame(0.0, 0.0, 9.81, 90))
    }

    @Test
    fun tiltedPhoneKeepsTheForwardComponent() {
        // portrait, the top tilted towards the user by 30 degrees: the screen faces the floor a little and the
        // back camera looks upwards, so "up" has a positive forward component
        val up = deviceUpToCameraFrame(0.0, 9.81 * 0.866, -9.81 * 0.5, 90)
        assertEquals(0.5, up.z, 1e-3)
        assertEquals(-0.866, up.x, 1e-3)
    }

    @Test
    fun intrinsicsOfACroppedStream() {
        // a 4:3 sensor of 4000x3000 pixels and 6.4 x 4.8 mm behind a 4.8 mm lens
        val full = intrinsicsFromSensor(4.8, 6.4, 4000, 4000, 3000, 1600, 1200)
        assertEquals(1200.0, full.fx, 1e-6) // 4.8 / 6.4 * 4000 = 3000 px on the sensor, scaled by 1600 / 4000
        assertEquals(799.5, full.cx)
        // a 16:9 stream is cropped vertically: the same horizontal field of view
        val wide = intrinsicsFromSensor(4.8, 6.4, 4000, 4000, 3000, 1920, 1080)
        assertEquals(1440.0, wide.fx, 1e-6)
        // a 1:1 stream is cropped horizontally
        val square = intrinsicsFromSensor(4.8, 6.4, 4000, 4000, 3000, 1500, 1500)
        assertEquals(1500.0, square.fx, 1e-6)
    }

    @Test
    fun physicalSizeRefersToTheFullPixelArray() {
        // the full array is 4080 px over 6.528 mm (1.6 um pixels); the active array is its 4000x3000 middle
        val k = intrinsicsFromSensor(4.8, 6.528, 4080, 4000, 3000, 1600, 1200)
        assertEquals(1200.0, k.fx, 1e-6) // 4.8 mm / 1.6 um = 3000 sensor pixels, scaled by 1600 / 4000
    }
}

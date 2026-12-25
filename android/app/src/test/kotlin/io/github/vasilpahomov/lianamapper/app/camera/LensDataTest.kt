package io.github.vasilpahomov.lianamapper.app.camera

import io.github.vasilpahomov.lianamapper.base.sensor.defaultIntrinsics
import kotlin.test.Test
import kotlin.test.assertEquals

class LensDataTest {
    /** a 12 MP main camera: 4.38 mm lens on a 5.64 x 4.23 mm sensor, a horizontal field of view of 65.5 degrees */
    private val lens = LensData(
        focalLengthMm = 4.38,
        sensorWidthMm = 5.64,
        sensorHeightMm = 4.23,
        pixelArrayWidth = 4032,
        pixelArrayHeight = 3024,
        activeArrayWidth = 4032,
        activeArrayHeight = 3024,
        preCorrectionWidth = 4032,
        preCorrectionHeight = 3024,
    )

    /** the focal length of that lens in pixels of the sensor */
    private val focalSensorPx = 4.38 * 4032 / 5.64

    @Test
    fun `focal length from the lens and the sensor size`() {
        val estimate = estimateIntrinsics(lens, 1600, 1200)
        assertEquals(IntrinsicsSource.SENSOR_SIZE, estimate.source)
        val k = estimate.intrinsics
        assertEquals(1600, k.width)
        assertEquals(1200, k.height)
        // the whole width of the sensor is scaled to 1600 pixels
        assertEquals(4.38 / 5.64 * 1600, k.fx, 1e-6)
        assertEquals(k.fx, k.fy, 0.0)
        assertEquals(799.5, k.cx, 0.0)
        assertEquals(599.5, k.cy, 0.0)
    }

    @Test
    fun `a 4 to 3 stream of a 16 to 9 sensor is a crop of its width`() {
        val wide = lens.copy(activeArrayHeight = 2268, pixelArrayHeight = 2268, sensorHeightMm = 3.17)
        val k = estimateIntrinsics(wide, 1600, 1200).intrinsics
        // 2268 rows give a crop 3024 pixels wide
        assertEquals(focalSensorPx * 1600 / 3024, k.fx, 1e-6)
    }

    @Test
    fun `the physical size belongs to the pixel array, not to the active array`() {
        val bordered = lens.copy(activeArrayWidth = 4000, activeArrayHeight = 3000)
        val k = estimateIntrinsics(bordered, 1600, 1200).intrinsics
        assertEquals(focalSensorPx * 1600 / 4000, k.fx, 1e-6)
    }

    @Test
    fun `without lens data a typical phone camera is assumed`() {
        for (missing in listOf(
            null,
            LensData(),
            lens.copy(focalLengthMm = Double.NaN),
            lens.copy(sensorWidthMm = 0.0),
            lens.copy(pixelArrayWidth = 0),
            lens.copy(activeArrayHeight = 0),
        )) {
            val estimate = estimateIntrinsics(missing, 1600, 1200)
            assertEquals(IntrinsicsSource.TYPICAL_PHONE, estimate.source, "$missing")
            assertEquals(defaultIntrinsics(1600, 1200), estimate.intrinsics)
        }
    }

    @Test
    fun `sensor data that gives an absurd field of view is not believed`() {
        // a sensor "0.5 mm" wide would make this a telescope
        assertEquals(IntrinsicsSource.TYPICAL_PHONE, estimateIntrinsics(lens.copy(sensorWidthMm = 0.5), 1600, 1200).source)
        // and one 50 mm wide a fisheye
        assertEquals(IntrinsicsSource.TYPICAL_PHONE, estimateIntrinsics(lens.copy(sensorWidthMm = 50.0), 1600, 1200).source)
    }

    @Test
    fun `a plausible factory calibration is used, principal point included`() {
        val calibrated = lens.copy(calibration = listOf(focalSensorPx * 1.03, focalSensorPx * 1.035, 2016.0 + 40, 1512.0 - 25, 0.0))
        val estimate = estimateIntrinsics(calibrated, 1600, 1200)
        assertEquals(IntrinsicsSource.CALIBRATION, estimate.source)
        val scale = 1600.0 / 4032
        val k = estimate.intrinsics
        assertEquals(focalSensorPx * 1.03 * scale, k.fx, 1e-6)
        assertEquals(focalSensorPx * 1.035 * scale, k.fy, 1e-6)
        assertEquals(799.5 + 40 * scale, k.cx, 1e-6)
        assertEquals(599.5 - 25 * scale, k.cy, 1e-6)
    }

    @Test
    fun `a calibration that does not look like one is ignored`() {
        val f = focalSensorPx
        val rejected = mapOf(
            "all zero" to listOf(0.0, 0.0, 0.0, 0.0, 0.0),
            "too short" to listOf(f, f),
            "pixels not square" to listOf(f, f * 1.05, 2016.0, 1512.0, 0.0),
            "principal point far from the centre" to listOf(f, f, 2016.0 + 500, 1512.0, 0.0),
            "principal point far from the centre (y)" to listOf(f, f, 2016.0, 1512.0 - 400, 0.0),
            "another focal length" to listOf(f * 1.3, f * 1.3, 2016.0, 1512.0, 0.0),
            "negative" to listOf(-f, -f, 2016.0, 1512.0, 0.0),
            "not a number" to listOf(Double.NaN, f, 2016.0, 1512.0, 0.0),
        )
        for ((why, calibration) in rejected) {
            val estimate = estimateIntrinsics(lens.copy(calibration = calibration), 1600, 1200)
            assertEquals(IntrinsicsSource.SENSOR_SIZE, estimate.source, why)
            assertEquals(estimateIntrinsics(lens, 1600, 1200).intrinsics, estimate.intrinsics, why)
        }
        // without the size of the array it is expressed in, the principal point cannot be checked
        val noArray = lens.copy(calibration = listOf(f, f, 2016.0, 1512.0, 0.0), preCorrectionWidth = 0)
        assertEquals(IntrinsicsSource.SENSOR_SIZE, estimateIntrinsics(noArray, 1600, 1200).source)
    }
}

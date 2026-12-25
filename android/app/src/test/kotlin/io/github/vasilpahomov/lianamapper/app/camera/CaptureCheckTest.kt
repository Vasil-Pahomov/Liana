package io.github.vasilpahomov.lianamapper.app.camera

import kotlin.test.Test
import kotlin.test.assertEquals

class CaptureCheckTest {
    private val ms = 1_000_000L
    private val wanted = ExposureSetting(10 * ms, 100)

    private val manual = ControlTarget(manual = true, exposure = wanted, awbLock = true, physicalCameraId = "2", focalLengthMm = 4.38)

    private val good = CaptureInfo(
        sensorTimestampNs = 1L,
        exposureNs = 10 * ms,
        iso = 100,
        aeOff = true,
        awbLocked = true,
        focalLengthMm = 4.38,
        physicalCameraId = "2",
    )

    @Test
    fun `a frame that reports what was asked for has no issues`() {
        assertEquals(emptySet(), checkCapture(manual, good))
        // sensors round the exposure to whole lines and the gain to their own steps
        assertEquals(emptySet(), checkCapture(manual, good.copy(exposureNs = 9_992_000, iso = 103)))
    }

    @Test
    fun `manual control - auto exposure still running`() {
        assertEquals(setOf(CaptureIssue.AUTO_EXPOSURE_ACTIVE), checkCapture(manual, good.copy(aeOff = false)))
    }

    @Test
    fun `manual control - values the camera did not take`() {
        assertEquals(setOf(CaptureIssue.EXPOSURE_NOT_APPLIED), checkCapture(manual, good.copy(exposureNs = 33 * ms)))
        assertEquals(setOf(CaptureIssue.EXPOSURE_NOT_APPLIED), checkCapture(manual, good.copy(exposureNs = 8 * ms)))
        assertEquals(setOf(CaptureIssue.SENSITIVITY_NOT_APPLIED), checkCapture(manual, good.copy(iso = 400)))
        // a camera that reports nothing has not confirmed anything
        assertEquals(
            setOf(CaptureIssue.EXPOSURE_NOT_APPLIED, CaptureIssue.SENSITIVITY_NOT_APPLIED),
            checkCapture(manual, good.copy(exposureNs = 0, iso = 0)),
        )
    }

    @Test
    fun `a very short exposure is compared with an absolute slack`() {
        val short = ControlTarget(manual = true, exposure = ExposureSetting(1 * ms, 100))
        assertEquals(emptySet(), checkCapture(short, good.copy(exposureNs = 1_150_000)))
        assertEquals(setOf(CaptureIssue.EXPOSURE_NOT_APPLIED), checkCapture(short, good.copy(exposureNs = 1_300_000)))
    }

    @Test
    fun `locked auto exposure`() {
        val locked = ControlTarget(manual = false, aeLock = true, awbLock = true)
        val frame = CaptureInfo(sensorTimestampNs = 1L, aeLocked = true, awbLocked = true, exposureNs = 20 * ms, iso = 640)
        assertEquals(emptySet(), checkCapture(locked, frame))
        assertEquals(setOf(CaptureIssue.EXPOSURE_NOT_LOCKED), checkCapture(locked, frame.copy(aeLocked = false, aeConverged = true)))
        assertEquals(setOf(CaptureIssue.WHITE_BALANCE_NOT_LOCKED), checkCapture(locked, frame.copy(awbLocked = false)))
        // locks the camera never confirmed are not held against the frames
        assertEquals(emptySet(), checkCapture(ControlTarget(), frame.copy(aeLocked = false, awbLocked = false)))
    }

    @Test
    fun `the lens moving, another lens, another focal length`() {
        assertEquals(setOf(CaptureIssue.LENS_MOVING), checkCapture(manual, good.copy(lensMoving = true)))
        assertEquals(setOf(CaptureIssue.CAMERA_SWITCHED), checkCapture(manual, good.copy(physicalCameraId = "3")))
        assertEquals(setOf(CaptureIssue.FOCAL_LENGTH_CHANGED), checkCapture(manual, good.copy(focalLengthMm = 2.2)))
        assertEquals(
            setOf(CaptureIssue.CAMERA_SWITCHED, CaptureIssue.FOCAL_LENGTH_CHANGED),
            checkCapture(manual, good.copy(physicalCameraId = "3", focalLengthMm = 2.2)),
        )
        // nothing to compare with yet, or the camera does not say
        assertEquals(emptySet(), checkCapture(manual.copy(physicalCameraId = "", focalLengthMm = Double.NaN), good.copy(physicalCameraId = "3", focalLengthMm = 2.2)))
        assertEquals(emptySet(), checkCapture(manual, good.copy(physicalCameraId = "", focalLengthMm = Double.NaN)))
    }
}

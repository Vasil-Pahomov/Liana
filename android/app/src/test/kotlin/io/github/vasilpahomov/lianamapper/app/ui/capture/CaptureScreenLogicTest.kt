package io.github.vasilpahomov.lianamapper.app.ui.capture

import io.github.vasilpahomov.lianamapper.app.core.CameraStatus
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.ready
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.summary
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.capture.CaptureNotice
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.InterruptReason
import io.github.vasilpahomov.lianamapper.capture.StationRecord
import io.github.vasilpahomov.lianamapper.capture.StationRejection
import io.github.vasilpahomov.lianamapper.capture.StationResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CaptureScreenLogicTest {
    private val observations = listOf(LedObservation(3, 100.0, 200.0), LedObservation(4, 110.0, 205.0))

    private fun station(id: Int, obs: List<LedObservation> = observations) =
        StationRecord(StationCapture(id, obs, null), summary(id))

    @Test
    fun `the LEDs of the station just added are shown while the phone stays put`() {
        val stations = listOf(station(0, emptyList()), station(1))
        val state = ready(stations).copy(lastStation = StationResult.Added(summary(1)), headingChangeDeg = 1.5)
        assertSame(observations, decodedToShow(state))
        // no gyroscope: no way to tell the phone moved, the dots stay
        assertSame(observations, decodedToShow(state.copy(headingChangeDeg = null)))
    }

    @Test
    fun `with a gyroscope an unknown turn hides the LEDs of the station`() {
        // shot with a heading: the phone has a gyroscope; the turn is unknown after the camera was attached again
        val shot = StationRecord(StationCapture(1, observations, null, meta = StationMeta(headingDeg = 40.0)), summary(1))
        val state = ready(listOf(station(0, emptyList()), shot)).copy(lastStation = StationResult.Added(summary(1)))
        assertNull(decodedToShow(state.copy(headingChangeDeg = null)))
        assertSame(observations, decodedToShow(state.copy(headingChangeDeg = 1.0)))
    }

    @Test
    fun `the LEDs of the station are not shown while the object is turned`() {
        // the object is turned after every station and nothing measures it: the dots would mark old places
        val turned = StationRecord(
            StationCapture(1, observations, null, meta = StationMeta(method = CaptureMethod.TURN_OBJECT)),
            summary(1),
        )
        val state = ready(listOf(station(0, emptyList()), turned)).copy(lastStation = StationResult.Added(summary(1)))
        assertNull(decodedToShow(state))
        assertNull(decodedToShow(state.copy(method = CaptureMethod.TURN_OBJECT)))
        // a station walked to, with the object to be turned from now on
        val walked = state.copy(stations = listOf(station(0, emptyList()), station(1)))
        assertSame(observations, decodedToShow(walked))
        assertNull(decodedToShow(walked.copy(method = CaptureMethod.TURN_OBJECT)))
    }

    @Test
    fun `nothing is shown after a turn, a rejection, or outside aiming`() {
        val stations = listOf(station(0))
        val added = ready(stations).copy(lastStation = StationResult.Added(summary(0)))
        assertNull(decodedToShow(added.copy(headingChangeDeg = DECODED_MAX_TURN_DEG + 1.0)))
        assertNull(decodedToShow(added.copy(headingChangeDeg = -(DECODED_MAX_TURN_DEG + 1.0))))
        assertNull(decodedToShow(added.copy(headingChangeDeg = Double.NaN)))
        assertNull(decodedToShow(added.copy(phase = CapturePhase.Standby)))
        assertNull(decodedToShow(added.copy(lastStation = StationResult.Rejected(StationRejection.UNUSABLE))))
        assertNull(decodedToShow(added.copy(lastStation = null)))
        // the station is gone (removed) or decoded nothing
        assertNull(decodedToShow(added.copy(stations = emptyList())))
        assertNull(decodedToShow(added.copy(stations = listOf(station(0, emptyList())))))
    }

    @Test
    fun `the overlay is placed only for an open camera and a laid out view`() {
        val open = CameraStatus.Open(1280, 960, 90, simulated = false)
        val mapping = assertNotNull(previewMappingOf(open, 1080, 1600))
        assertEquals(1280, mapping.imageWidth)
        assertEquals(960, mapping.imageHeight)
        assertEquals(90, mapping.rotationDegrees)
        assertEquals(1080f, mapping.viewWidth)
        assertNull(previewMappingOf(open, 0, 1600))
        assertNull(previewMappingOf(CameraStatus.Opening, 1080, 1600))
        assertNull(previewMappingOf(CameraStatus.Off, 1080, 1600))
        assertNull(previewMappingOf(open.copy(rotationDegrees = 45), 1080, 1600))
    }

    @Test
    fun `a station added goes quickly, a problem stays until read`() {
        assertEquals(NoticeTiming.QUICK, noticeTiming(CaptureNotice.StationFinished(StationResult.Added(summary(2)))))
        // something to do better next time: two sentences to read
        val moved = CaptureNotice.StationFinished(StationResult.Added(summary(2, moved = true)))
        assertEquals(NoticeTiming.SHORT, noticeTiming(moved))
        val reflections = CaptureNotice.StationFinished(StationResult.Added(summary(2, problems = listOf(StationProblem.REFLECTIONS))))
        assertEquals(NoticeTiming.SHORT, noticeTiming(reflections))
        // a view that repeats an earlier one: the turn of the object or the step aside was forgotten
        val repeated = CaptureNotice.StationFinished(StationResult.Added(summary(2, duplicateOf = 1)))
        assertEquals(NoticeTiming.SHORT, noticeTiming(repeated))
        // the guidance card repeats a turned-down station; an exposure step comes while aiming, over the shutter
        assertEquals(NoticeTiming.SHORT, noticeTiming(CaptureNotice.StationFinished(StationResult.Rejected(StationRejection.UNUSABLE))))
        assertEquals(NoticeTiming.SHORT, noticeTiming(CaptureNotice.ExposureStepped(1)))
        for (notice in listOf(
            CaptureNotice.PossibleBrownOut(level = 40, estimatedCurrentA = 9.4, suggestedLevel = 20),
            CaptureNotice.LinkTimeout,
            CaptureNotice.CameraStalled,
            CaptureNotice.ReconstructionFailed("x"),
        )) {
            assertEquals(NoticeTiming.LONG, noticeTiming(notice), "$notice")
        }
        // shorter than the snackbar's own short time (4 s), which covered the controls until the next aim
        assertTrue(QUICK_NOTICE_MS in 1_500L..3_000L)
    }

    @Test
    fun `the demo walks only while aiming or standing by`() {
        assertTrue(demoWalkEnabled(CapturePhase.Aiming, autorunRunning = false))
        assertTrue(demoWalkEnabled(CapturePhase.Standby, autorunRunning = false))
        assertFalse(demoWalkEnabled(CapturePhase.Aiming, autorunRunning = true))
        for (phase in listOf(
            CapturePhase.Capturing,
            CapturePhase.Idle,
            CapturePhase.Connecting,
            CapturePhase.Failed(LinkFailure.UNREACHABLE),
        ) + InterruptReason.entries.map { CapturePhase.Interrupted(it) }) {
            assertFalse(demoWalkEnabled(phase, autorunRunning = false), "$phase")
        }
    }

    @Test
    fun `the demo buttons turn the garland with the steps that walk the camera`() {
        // walking: to the left first, a positive step to the right
        val walking = demoSteps(turning = false)
        assertEquals(listOf(-15, -5, 5, 15), walking)
        // turning: the step that would walk the camera to the right turns the garland clockwise, its near side to
        // the left, so those buttons come first; the steps passed on are the same ones
        val turning = demoSteps(turning = true)
        assertEquals(listOf(15, 5, -5, -15), turning)
        assertEquals(walking.sorted(), turning.sorted())
    }

    @Test
    fun `the overlay marks scale with the picture within a range`() {
        val reference = OverlayMarks.forPicture(OverlayMarks.REFERENCE_DP)
        assertEquals(1f, reference.scale)
        // the designed sizes on a large phone
        assertEquals(5f, reference.ringMinRadiusDp)
        assertEquals(1.5f, reference.ringStrokeDp)
        assertEquals(3.5f, reference.decodedDotDp)
        assertEquals(6f, reference.decodedShadowDp)
        // the picture of a 360 x 640 dp phone: half size, but the strokes still show
        val small = OverlayMarks.forPicture(162f)
        assertEquals(OverlayMarks.MIN_SCALE, small.scale)
        assertEquals(2.5f, small.ringMinRadiusDp)
        assertTrue(small.ringStrokeDp >= OverlayMarks.MIN_STROKE_DP && small.decodedDotDp >= 2f * OverlayMarks.MIN_STROKE_DP)
        assertTrue(small.decodedShadowDp > small.decodedDotDp)
        assertEquals(0.75f, OverlayMarks.forPicture(300f).scale, 1e-6f)
        assertEquals(OverlayMarks.MAX_SCALE, OverlayMarks.forPicture(1200f).scale)
        // never larger on a smaller picture
        var last = 0f
        for (side in 50..1500 step 25) {
            val marks = OverlayMarks.forPicture(side.toFloat())
            assertTrue(marks.ringMinRadiusDp >= last)
            last = marks.ringMinRadiusDp
        }
        assertEquals(1f, OverlayMarks.forPicture(Float.NaN).scale)
        assertEquals(1f, OverlayMarks.forPicture(0f).scale)
    }

    @Test
    fun `the power limit snaps to half amperes within the range`() {
        assertEquals(2.0f, BudgetSlider.snap(2.0))
        assertEquals(2.5f, BudgetSlider.snap(2.3))
        assertEquals(2.0f, BudgetSlider.snap(2.2))
        assertEquals(BudgetSlider.MIN_A, BudgetSlider.snap(0.05))
        assertEquals(BudgetSlider.MAX_A, BudgetSlider.snap(1000.0))
        assertEquals(2.0f, BudgetSlider.snap(Double.NaN))
    }
}

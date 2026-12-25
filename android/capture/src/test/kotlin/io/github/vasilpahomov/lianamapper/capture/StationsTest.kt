package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.DecodeOptions
import io.github.vasilpahomov.lianamapper.base.model.FrameVerdict
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.GravitySource
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a station adds to the session: the capture, its summary, the model of all stations. */
class StationsTest {

    @Test
    fun `a station carries everything about how it was shot`() = runTest {
        val h = Harness(this)
        h.aimed()
        val result = assertIs<StationResult.Added>(h.shoot())
        val record = h.state.stations.single()
        assertEquals(record.summary, result.summary)
        val capture = record.capture
        assertEquals(0, capture.id)
        assertEquals((0..15).toList(), capture.observations.map { it.led })
        assertEquals(h.rig.station.upInCamera, capture.upInCamera)
        val meta = capture.meta
        assertEquals(8, meta.level)
        assertEquals(10_000_000L, meta.exposureNs)
        assertEquals(100, meta.iso)
        assertTrue(meta.manualExposure)
        assertEquals(4.4, meta.focalLengthMm)
        assertEquals("sim", meta.physicalCameraId)
        assertEquals(0.3, meta.gravitySpreadDeg)
        assertEquals(-90.0, meta.headingDeg)
        val decoder = h.decoders.created.single()
        assertEquals(decoder.framesTotal, meta.framesTaken)
        // 13 patterns, each a round trip and a frame of a camera 70 ms behind
        assertTrue(meta.durationMs in 13L * 70..13L * 300, "duration ${meta.durationMs} ms")
        assertEquals(h.config.decodeOptions, h.decoders.optionsSeen.single())
        assertEquals(h.garland.intrinsics, h.state.intrinsics)
        assertEquals(24, h.state.sessionLedCount)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `stations are summarised against the earlier ones and modelled together`() = runTest {
        val h = Harness(this)
        h.decoders.scripts += StationScript(leds = 0..15)
        h.decoders.scripts += StationScript(leds = 8..23)
        h.decoders.scripts += StationScript(leds = 12..19, problems = listOf(StationProblem.OVEREXPOSED))
        h.aimed()
        assertIs<StationResult.Added>(h.shoot())
        h.await("the first model") { it.reconstruction != null && !it.reconstructing }
        h.await("no turn yet") { it.headingChangeDeg == 0.0 }
        h.rig.walk(35.0)
        // "you have walked about 35 degrees"
        h.await("the heading change") { it.headingChangeDeg == 35.0 }
        assertIs<StationResult.Added>(h.shoot())
        h.rig.walk(-20.0)
        assertIs<StationResult.Added>(h.shoot())
        val s = h.await("the model of three") { it.reconstruction?.stations?.size == 3 && !it.reconstructing }
        val (a, b, c) = s.stations.map { it.summary }
        assertEquals(StationSummary(0, 16, 16, 0, 0, emptyList(), false, 0.3, 0.0, null), a)
        assertEquals(16, b.ledsDecoded)
        assertEquals(8, b.newLeds)
        assertEquals(8, b.sharedWithEarlier)
        assertEquals(8, b.bestOverlap)
        assertEquals(35.0, b.headingChangeDeg!!, 1e-9)
        assertEquals(8, c.ledsDecoded)
        assertEquals(0, c.newLeds)
        assertEquals(8, c.sharedWithEarlier)
        assertEquals(8, c.bestOverlap)
        assertEquals(listOf(StationProblem.OVEREXPOSED), c.problems)
        assertEquals(-20.0, c.headingChangeDeg!!, 1e-9)
        assertEquals(listOf(0, 1, 2), s.reconstruction!!.stations.map { it.stationId })
        assertEquals(listOf(0, 1, 2), h.reconstructor.inputs.last().stations.map { it.id })
        assertEquals(h.garland.intrinsics, h.reconstructor.inputs.last().intrinsics)
        assertEquals(h.config.reconOptions, h.reconstructor.inputs.last().options)
        // the guidance of the model reaches the UI as it is
        assertEquals(listOf(Advice(AdviceKind.MOVE_AROUND, 30.0)), s.reconstruction!!.guidance.advice)

        // removing one summarises the rest again and models them again
        h.controller.removeStation(0)
        val removed = h.await("the model without station 0") { it.reconstruction?.stations?.map { p -> p.stationId } == listOf(1, 2) && !it.reconstructing }
        assertEquals(16, removed.stations[0].summary.newLeds)
        assertEquals(0, removed.stations[1].summary.newLeds)
        // the next station gets a new number
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(listOf(1, 2, 3), h.state.stations.map { it.capture.id })

        h.controller.clear()
        val cleared = h.await("no stations") { it.stations.isEmpty() }
        assertNull(cleared.reconstruction)
        assertFalse(cleared.reconstructing)
        assertNull(cleared.intrinsics)
        assertEquals(CapturePhase.Aiming, cleared.phase)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `an unusable station is not added`() = runTest {
        val h = Harness(this)
        h.decoders.scripts += StationScript(problems = listOf(StationProblem.TOO_FEW_LEDS, StationProblem.BRIGHT_BACKGROUND))
        h.aimed()
        val result = assertIs<StationResult.Rejected>(h.shoot())
        assertEquals(StationRejection.UNUSABLE, result.reason)
        assertEquals(listOf(StationProblem.TOO_FEW_LEDS, StationProblem.BRIGHT_BACKGROUND), result.problems)
        assertNotNull(result.diagnostics)
        assertTrue(h.state.stations.isEmpty())
        assertTrue(h.reconstructor.inputs.isEmpty())
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(0, h.state.stations.single().capture.id)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a station through another lens is refused`() = runTest {
        val h = Harness(this)
        h.aimed()
        assertIs<StationResult.Added>(h.shoot())
        h.rig.camera.focalLengthMm = 6.9
        val longer = assertIs<StationResult.Rejected>(h.shoot())
        assertEquals(StationRejection.CAMERA_CHANGED, longer.reason)
        h.rig.camera.focalLengthMm = 4.4
        h.rig.camera.physicalCameraId = "2"
        assertEquals(StationRejection.CAMERA_CHANGED, (h.shoot() as StationResult.Rejected).reason)
        h.rig.camera.physicalCameraId = "sim"
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(2, h.state.stations.size)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a phone that moved during the station is reported`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 4 }
        // a step on the spot: the picture stays, the accelerometer notices
        h.rig.walk(0.0)
        val done = h.await("the end of the station") { it.lastStation != null && it.phase != CapturePhase.Capturing }
        val summary = assertIs<StationResult.Added>(done.lastStation).summary
        assertTrue(summary.phoneMoved)
        assertTrue(summary.gravitySpreadDeg > h.config.maxGravitySpreadDeg)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the motion tolerance reaches the decoder of the next station and sets how much sway is forgiven`() = runTest {
        // the phone sways 3 degrees at every station: too much for steady hands and for a tripod, nothing for a free hand
        val h = Harness(this, SimRigConfig(gravitySpreadDeg = 3.0))
        assertEquals(MotionTolerance.STEADY, h.state.motion)
        h.aimed()
        assertIs<StationResult.Added>(h.shoot())
        h.controller.setMotionTolerance(MotionTolerance.HANDHELD)
        h.await("hand-held") { it.motion == MotionTolerance.HANDHELD }
        assertIs<StationResult.Added>(h.shoot())
        h.controller.setMotionTolerance(MotionTolerance.TRIPOD)
        h.await("tripod") { it.motion == MotionTolerance.TRIPOD }
        assertIs<StationResult.Added>(h.shoot())
        val modes = listOf(MotionTolerance.STEADY, MotionTolerance.HANDHELD, MotionTolerance.TRIPOD)
        // the mode and nothing else of the options changes
        assertEquals(modes.map { h.config.decodeOptions.copy(motion = it) }, h.decoders.optionsSeen)
        val s = h.state
        assertEquals(modes, s.stations.map { it.motion })
        assertEquals(listOf(true, false, true), s.stations.map { it.summary.phoneMoved })
        // the others keep the mode they were shot in when one is taken out
        h.controller.removeStation(0)
        val after = h.await("two stations") { it.stations.size == 2 }
        assertEquals(modes.drop(1), after.stations.map { it.motion })
        assertEquals(listOf(false, true), after.stations.map { it.summary.phoneMoved })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a station keeps the motion tolerance it started with`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 3 }
        h.controller.setMotionTolerance(MotionTolerance.HANDHELD)
        val done = h.await("the end of the station") { it.phase != CapturePhase.Capturing && it.lastStation != null }
        assertIs<StationResult.Added>(done.lastStation)
        assertEquals(MotionTolerance.HANDHELD, done.motion)
        assertEquals(MotionTolerance.STEADY, h.decoders.optionsSeen.single().motion)
        assertEquals(MotionTolerance.STEADY, done.stations.single().motion)
        // the next one is shot hand-held
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(MotionTolerance.HANDHELD, h.decoders.optionsSeen.last().motion)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `restored stations are judged as shot with steady hands`() = runTest {
        val h = Harness(this, config = CaptureConfig(decodeOptions = DecodeOptions(motion = MotionTolerance.HANDHELD)))
        // a session may start in another mode; the stations of a file say nothing of theirs
        assertEquals(MotionTolerance.HANDHELD, h.state.motion)
        val swaying = StationCapture(
            id = 3,
            observations = (0..9).map { LedObservation(it, 1.0 * it, 2.0) },
            upInCamera = null,
            meta = StationMeta(gravitySpreadDeg = 3.0),
        )
        h.controller.restore(listOf(swaying), h.garland.intrinsics, 24)
        val s = h.await("the restored station") { it.stations.size == 1 }
        assertNull(s.stations.single().motion)
        assertTrue(s.stations.single().summary.phoneMoved)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a slow reconstruction never holds up the next station, and the latest wins`() = runTest {
        val held = HeldDispatcher()
        val h = Harness(this, reconWorker = held)
        h.aimed()
        assertIs<StationResult.Added>(h.shoot())
        h.await("reconstructing") { it.reconstructing }
        h.until("the reconstruction on its worker") { held.pending == 1 }
        // the first model is still being computed
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertIs<StationResult.Added>(h.shoot())
        assertIs<StationResult.Added>(h.shoot())
        assertTrue(h.state.reconstructing)
        assertNull(h.state.reconstruction)
        assertEquals(1, held.pending, "one at a time")
        held.runAll()
        // the model of one station is of no use any more: the next one is computed of all three
        h.until("the next reconstruction") { held.pending == 1 }
        assertNull(h.state.reconstruction)
        held.runAll()
        val s = h.await("the model of three") { !it.reconstructing }
        assertEquals(listOf(0, 1, 2), s.reconstruction!!.stations.map { it.stationId })
        assertEquals(listOf(1, 3), h.reconstructor.inputs.map { it.stations.size })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `restore continues a saved session and reproduces its model`() = runTest {
        val first = Harness(this)
        first.decoders.scripts += StationScript(leds = 0..15)
        first.decoders.scripts += StationScript(leds = 6..20)
        first.decoders.scripts += StationScript(leds = 10..23)
        first.aimed()
        repeat(3) {
            assertIs<StationResult.Added>(first.shoot())
            first.rig.walk(30.0)
        }
        val saved = first.await("the model") { it.reconstruction?.stations?.size == 3 && !it.reconstructing }
        first.controller.close()
        first.cancelScope()

        val second = Harness(this)
        second.controller.restore(saved.captures, saved.intrinsics!!, saved.sessionLedCount)
        val restored = second.await("the restored model") { it.reconstruction != null && !it.reconstructing }
        assertEquals(saved.captures, restored.captures)
        // the same summaries, but no turns: a restored heading counts from a zero nobody knows any more
        assertEquals(listOf(null, 30.0, 30.0), saved.stations.map { it.summary.headingChangeDeg })
        assertEquals(saved.stations.map { it.summary.copy(headingChangeDeg = null) }, restored.stations.map { it.summary })
        assertTrue(restored.stations.all { it.headingReference == null })
        assertEquals(first.reconstructor.inputs.last(), second.reconstructor.inputs.single())
        val a = saved.reconstruction!!
        val b = restored.reconstruction!!
        assertEquals(a.leds, b.leds)
        assertEquals(a.stations, b.stations)
        assertEquals(a.stats, b.stats)
        assertEquals(a.guidance.advice, b.guidance.advice)
        assertEquals(CapturePhase.Idle, restored.phase)

        // and the session goes on from there, without a walked angle until a station of its own
        second.rig.moveCamera(0.0)
        second.aimed()
        assertTrue(second.states.none { it.headingChangeDeg != null })
        assertIs<StationResult.Added>(second.shoot())
        assertEquals(listOf(0, 1, 2, 3), second.state.stations.map { it.capture.id })
        assertNull(second.state.stations.last().summary.headingChangeDeg)
        second.await("a turn from the new station") { it.headingChangeDeg == 0.0 }
        second.await("the model of four") { it.reconstruction?.stations?.size == 4 && !it.reconstructing }
        assertEquals(emptyList(), first.violations + second.violations)
        second.controller.close()
    }

    @Test
    fun `stations of another garland are not mixed with this one`() = runTest {
        val first = Harness(this, ledCount = 30)
        first.aimed()
        assertIs<StationResult.Added>(first.shoot())
        val saved = first.await("the model") { it.reconstruction != null && !it.reconstructing }
        first.controller.close()
        first.cancelScope()

        val h = Harness(this)
        h.controller.restore(saved.captures, saved.intrinsics!!, saved.sessionLedCount)
        h.aimed()
        assertEquals(CaptureNotice.LedCountChanged(30, 24), h.states.mapNotNull { it.notice as? CaptureNotice.LedCountChanged }.firstOrNull())
        val result = assertIs<StationResult.Rejected>(h.shoot())
        assertEquals(StationRejection.LED_COUNT_CHANGED, result.reason)
        assertEquals(1, h.state.stations.size)
        h.controller.clear()
        h.await("no stations") { it.stations.isEmpty() }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), first.violations + h.violations)
        h.controller.close()
    }

    /** The gyroscope of the rig counting from another zero: a rotation vector sensor registered again. */
    private class Rezeroed(private val inner: GravitySource, private val offsetDeg: Double) : GravitySource by inner {
        override fun headingDeg(): Double = inner.headingDeg() + offsetDeg
    }

    @Test
    fun `a camera attached again is not measured against the stations shot before it`() = runTest {
        val h = Harness(this)
        h.aimed()
        assertIs<StationResult.Added>(h.shoot())
        h.rig.walk(20.0)
        h.await("the turn") { it.headingChangeDeg == 20.0 }
        // back from the viewer or the background: a new camera session, its gyroscope 100 degrees off
        h.controller.detachCamera()
        h.await("standby") { it.phase == CapturePhase.Standby }
        val from = h.states.size
        h.controller.attachCamera(h.rig.camera, Rezeroed(h.rig.gravity, 100.0))
        h.await("aiming with a preview") { it.phase == CapturePhase.Aiming && it.preview != null }
        delay(5_000)
        // 120 degrees would be a wrong angle: none is shown, not the walk progress, not the phone on the diagram
        assertTrue(h.states.drop(from).all { it.headingChangeDeg == null }, "an angle against a station of another zero")
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(listOf(1, 2), h.state.stations.map { it.headingReference })
        assertNull(h.state.stations[1].summary.headingChangeDeg, "no turn between stations of two zeros")
        // from the new station on, both headings count from the new zero
        h.await("no turn yet") { it.headingChangeDeg == 0.0 }
        h.rig.walk(-15.0)
        h.await("the turn from the new station") { it.headingChangeDeg == -15.0 }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(-15.0, h.state.stations[2].summary.headingChangeDeg!!, 1e-9)
        // taking out the middle one puts stations of two zeros side by side
        h.controller.removeStation(1)
        val removed = h.await("two stations") { it.stations.size == 2 }
        assertNull(removed.stations[1].summary.headingChangeDeg)
        // the same gravity source attached again is a new zero all the same: the controller cannot know better
        h.controller.detachCamera()
        h.await("standby again") { it.phase == CapturePhase.Standby }
        h.attach()
        h.await("aiming again") { it.phase == CapturePhase.Aiming && it.preview != null }
        assertNull(h.state.headingChangeDeg)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `after a station the shutter waits for a preview taken after it`() = runTest {
        val h = Harness(this)
        h.aimed()
        assertTrue(h.state.readyToCapture)
        assertIs<StationResult.Added>(h.shoot())
        // the very emission that ends the station says "not yet"
        val ended = h.states.first { it.phase == CapturePhase.Aiming && it.lastStation is StationResult.Added }
        assertFalse(ended.levelSettled)
        assertFalse(ended.readyToCapture)
        val ready = h.await("ready again") { it.readyToCapture }
        assertNotNull(ready.preview)
        // also after a station that was not added
        h.decoders.scripts += StationScript(problems = listOf(StationProblem.TOO_FEW_LEDS))
        assertIs<StationResult.Rejected>(h.shoot())
        assertFalse(h.state.readyToCapture)
        h.await("ready after the rejection") { it.readyToCapture }
        // the harness checks every state: never ready without a preview of the present view
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a jump of the camera waits for a pair shown wholly after it`() = runTest {
        val h = Harness(this)
        h.aimed()
        // a pair is under way: its ALL has just reached the unit
        val from = h.commands.size
        h.until("a lit half") { h.commandsSince(from).any { it.isAll(h.ledCount) } }
        val analysed = h.analyzer.calls.size
        h.rig.walk(30.0)
        h.controller.cameraMoved()
        // at once, not when a message has been handled
        assertFalse(h.state.levelSettled)
        assertFalse(h.state.readyToCapture)
        h.await("ready again") { it.readyToCapture }
        // The pair that was under way may show the old view: its preview is analysed but does not settle the aim
        // (the state it makes equals the one before, so it is not told apart by the preview). The next one does.
        assertEquals(analysed + 2, h.analyzer.calls.size)
        assertIs<StationResult.Added>(h.shoot())
        // a jump while nothing is aimed changes nothing
        h.controller.detachCamera()
        h.await("standby") { it.phase == CapturePhase.Standby }
        h.controller.cameraMoved()
        assertEquals(CapturePhase.Standby, h.state.phase)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the state stays consistent through a whole session`() = runTest {
        val h = Harness(this, SimRigConfig(pipelineLatencyNs = 140 * Harness.MS, timestampOffsetNs = 300 * Harness.MS, roundTripMinMs = 2, roundTripMaxMs = 40))
        h.decoders.scripts += StationScript(leds = 0..15)
        h.decoders.scripts += StationScript(leds = 4..18, verdict = { p, a -> if (p % 4 == 1 && a == 0) FrameVerdict.RETRY else FrameVerdict.ACCEPTED })
        h.decoders.scripts += StationScript(problems = listOf(StationProblem.FRAME_TIMING))
        h.decoders.scripts += StationScript(leds = 9..23)
        h.controller.showPattern(LedPattern.single(24, 1), 9)
        h.controller.connect()
        h.await("the pattern") { it.shownPattern != null }
        delay(10_000)
        h.controller.stopPattern()
        h.attach()
        h.await("calibrated") { it.phase == CapturePhase.Aiming && it.link.timingCalibrated && it.levelSettled }
        assertIs<StationResult.Added>(h.shoot())
        h.rig.walk(30.0)
        assertIs<StationResult.Added>(h.shoot())
        h.rig.walk(30.0)
        assertIs<StationResult.Rejected>(h.shoot())
        h.controller.setCurrentBudget(0.3)
        h.controller.detachCamera()
        delay(5_000)
        h.attach()
        h.await("calibrated") { it.phase == CapturePhase.Aiming && it.link.timingCalibrated }
        assertIs<StationResult.Added>(h.shoot())
        h.rig.link.endMappingFromOutside("player")
        h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        h.controller.removeStation(1)
        h.controller.resumeByUser()
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        h.controller.pause()
        h.await("paused") { it.phase is CapturePhase.Interrupted }
        h.controller.resume()
        h.await("the model") { it.phase == CapturePhase.Aiming && !it.reconstructing && it.reconstruction != null }
        // a rejected station leaves no gap in the numbers
        assertEquals(listOf(0, 2), h.state.stations.map { it.capture.id })
        assertTrue(h.states.size > 100, "${h.states.size} states seen")
        assertTrue(h.states.any { it.phase == CapturePhase.Capturing && it.progress!!.framesTaken > it.progress!!.framesDone })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }
}

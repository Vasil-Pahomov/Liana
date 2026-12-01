package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.rig.LinkEvent
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What goes wrong (docs/mapping.md and the brief, section E): the session survives everything it can. */
class FailureTest {

    @Test
    fun `the unit leaves the mode while aiming`() = runTest {
        for ((reason, expected) in listOf(
            "player" to InterruptReason.PLAYER,
            "preempted" to InterruptReason.PREEMPTED,
            "settings" to InterruptReason.SETTINGS,
            "timeout" to InterruptReason.WATCHDOG,
            "whatever" to InterruptReason.OTHER,
        )) {
            val h = Harness(this)
            h.aimed()
            h.rig.link.endMappingFromOutside(reason)
            val s = h.await("interrupted by $reason") { it.phase is CapturePhase.Interrupted }
            assertEquals(CapturePhase.Interrupted(expected, reason), s.phase)
            assertFalse(s.mapping)
            assertNull(s.lastStation)
            val frames = h.rig.link.frameCommands
            // the app coming to the foreground is not a request to take the garland back
            h.controller.resume()
            delay(20_000)
            assertEquals(frames, h.rig.link.frameCommands, "$reason: nothing is sent to a unit that left the mode")
            assertEquals(CapturePhase.Interrupted(expected, reason), h.state.phase)
            // one call of the user resumes
            h.controller.resumeByUser()
            h.await("aiming after $reason") { it.phase == CapturePhase.Aiming }
            assertIs<StationResult.Added>(h.shoot())
            assertEquals(emptyList(), h.violations, reason)
            h.controller.close()
            h.cancelScope()
        }
    }

    @Test
    fun `the unit leaves the mode during a station`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 5 }
        h.rig.link.endMappingFromOutside("player")
        val s = h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        assertEquals(CapturePhase.Interrupted(InterruptReason.PLAYER, "player", stationDropped = true), s.phase)
        val rejected = assertIs<StationResult.Rejected>(s.lastStation)
        assertEquals(StationRejection.MAPPING_ENDED, rejected.reason)
        assertIs<CaptureNotice.StationFinished>(s.notice)
        assertTrue(s.stations.isEmpty())
        assertNull(s.progress)
        // the phase, the lost station and its notice come in one emission
        assertTrue(h.states.filter { (it.phase as? CapturePhase.Interrupted)?.stationDropped == true }.all { it.lastStation === rejected })
        h.controller.resumeByUser()
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(0, h.state.stations.single().capture.id)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a command refused with MAPPING_ENDED interrupts without an event`() = runTest {
        var flaky: FlakyLink? = null
        val h = Harness(this, wrap = { FlakyLink(it).also { f -> flaky = f } })
        h.aimed()
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 3 }
        flaky!!.failNextFrame = MapperLinkException(LinkFailure.MAPPING_ENDED, "inactive")
        val s = h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        assertEquals(CapturePhase.Interrupted(InterruptReason.OTHER, "inactive", stationDropped = true), s.phase)
        assertEquals(StationRejection.MAPPING_ENDED, (s.lastStation as StationResult.Rejected).reason)
        h.controller.resumeByUser()
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the connection drops while aiming`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.rig.link.dropConnection()
        val s = h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        assertEquals(CapturePhase.Interrupted(InterruptReason.DISCONNECTED), s.phase)
        h.controller.resumeByUser()
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertTrue(h.rig.link.isMapping)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a drop in the middle of a station is a possible brown-out`() = runTest {
        val h = Harness(this)
        h.analyzer.suggest = { _, _ -> 30 }
        h.aimed()
        assertEquals(30, h.state.level)
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 2 }
        h.rig.link.dropConnection()
        val s = h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        assertEquals(
            CapturePhase.Interrupted(InterruptReason.DISCONNECTED, stationDropped = true, possibleBrownOut = true),
            s.phase,
        )
        val notice = assertIs<CaptureNotice.PossibleBrownOut>(s.notice)
        assertEquals(30, notice.level)
        assertEquals(24 * 0.060 * 30 / 255, notice.estimatedCurrentA, 1e-12)
        assertTrue(notice.suggestedLevel in 1 until 30)
        assertEquals(StationRejection.DISCONNECTED, (s.lastStation as StationResult.Rejected).reason)
        assertTrue(s.stations.isEmpty())
        // never a brown-out phase without the station it cost and the advice
        val brownOut = h.states.filter { (it.phase as? CapturePhase.Interrupted)?.possibleBrownOut == true }
        assertTrue(brownOut.all { it.lastStation != null && it.notice is CaptureNotice.PossibleBrownOut })
        h.controller.resumeByUser()
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a command that times out costs the station, not the session`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 3 }
        h.rig.link.unresponsive = true
        // the unit answers again before the command in flight gives up (9 s) and before its watchdog fires (15 s)
        delay(8_000)
        h.rig.link.unresponsive = false
        val s = h.await("the station dropped") { it.lastStation != null }
        assertEquals(StationRejection.LINK_TIMEOUT, (s.lastStation as StationResult.Rejected).reason)
        assertTrue(s.stations.isEmpty())
        h.await("aiming") { it.phase == CapturePhase.Aiming && it.preview != null }
        assertTrue(h.rig.link.isMapping)
        assertEquals(0, h.rig.link.watchdogFired)
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a command that times out while aiming is reported and aiming goes on`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.rig.link.unresponsive = true
        delay(8_000)
        h.rig.link.unresponsive = false
        val timedOut = h.await("the timeout") { it.notice == CaptureNotice.LinkTimeout }
        h.await("aiming") { it.phase == CapturePhase.Aiming && it.preview != null && it.noticeSeq == timedOut.noticeSeq }
        assertTrue(h.rig.link.isMapping)
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a unit that stays silent ends by its watchdog`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.rig.link.unresponsive = true
        val s = h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        assertEquals(InterruptReason.WATCHDOG, (s.phase as CapturePhase.Interrupted).reason)
        assertEquals(1, h.rig.link.watchdogFired)
        h.rig.link.unresponsive = false
        h.controller.resumeByUser()
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `connecting fails with the reason`() = runTest {
        val cases = listOf<Pair<(SimulatedLink) -> Unit, CapturePhase.Failed>>(
            { link: SimulatedLink -> link.refuseBegin = "ota" } to CapturePhase.Failed(LinkFailure.REFUSED, "ota"),
            { link: SimulatedLink -> link.isUnit = false } to CapturePhase.Failed(LinkFailure.NOT_A_UNIT, "HTTP 302"),
            { link: SimulatedLink -> link.reachable = false } to CapturePhase.Failed(LinkFailure.UNREACHABLE, "no answer"),
        )
        for ((breakIt, expected) in cases) {
            val h = Harness(this)
            breakIt(h.rig.link)
            h.controller.connect()
            h.attach()
            val s = h.await("$expected") { it.phase is CapturePhase.Failed }
            assertEquals(expected, s.phase)
            assertFalse(h.rig.link.isMapping)
            // neither resume is a retry; connect is
            h.controller.resume()
            h.controller.resumeByUser()
            delay(10_000)
            assertEquals(expected, h.state.phase)
            h.rig.link.refuseBegin = null
            h.rig.link.isUnit = true
            h.rig.link.reachable = true
            h.controller.connect()
            h.await("aiming after $expected") { it.phase == CapturePhase.Aiming }
            assertEquals(emptyList(), h.violations, "$expected")
            h.controller.close()
            h.cancelScope()
        }
    }

    @Test
    fun `a reconstruction that throws costs the model, not the session`() = runTest {
        val h = Harness(this)
        h.reconstructor.failWith = IllegalStateException("broken reconstructor")
        h.aimed()
        assertIs<StationResult.Added>(h.shoot())
        val s = h.await("the failure") { it.notice is CaptureNotice.ReconstructionFailed }
        assertNull(s.reconstruction)
        assertFalse(s.reconstructing)
        assertEquals(1, s.stations.size)
        h.reconstructor.failWith = null
        h.rig.walk(30.0)
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertIs<StationResult.Added>(h.shoot())
        val model = h.await("a model") { it.reconstruction != null && !it.reconstructing }
        assertEquals(listOf(0, 1), model.reconstruction!!.stations.map { it.stationId })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a decoder that throws costs the station, not the session`() = runTest {
        val h = Harness(this)
        h.decoders.scripts += StationScript(throwAt = 3)
        h.aimed()
        val result = h.shoot()
        assertEquals(StationRejection.INTERNAL_ERROR, (result as StationResult.Rejected).reason)
        h.await("aiming") { it.phase == CapturePhase.Aiming }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `an analyzer that throws is reported and aiming goes on`() = runTest {
        val h = Harness(this)
        h.analyzer.failNext = IllegalArgumentException("bad frame")
        h.controller.connect()
        h.attach()
        val s = h.await("the error") { it.notice is CaptureNotice.CameraError }
        assertTrue((s.notice as CaptureNotice.CameraError).detail.contains("bad frame"))
        h.await("aiming settled") { it.phase == CapturePhase.Aiming && it.levelSettled && it.link.timingCalibrated }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    private class BrokenEvents(inner: MapperLink) : MapperLink by inner {
        override val events: Flow<LinkEvent> = flow { throw IllegalStateException("broken events") }
    }

    @Test
    fun `a link whose events break does not take the session down`() = runTest {
        val h = Harness(this, wrap = { BrokenEvents(it) })
        val s = h.await("the error") { it.notice is CaptureNotice.InternalError }
        assertTrue((s.notice as CaptureNotice.InternalError).detail.contains("broken events"))
        h.aimed()
        assertTrue(h.state.readyToCapture)
        assertIs<StationResult.Added>(h.shoot())
        // a lost unit is still noticed, by the commands that fail
        h.rig.link.dropConnection()
        h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a camera that stalls during a station is noticed before the watchdog, whatever its clock`() = runTest {
        // timestamps a minute ahead of the rig: the lag of the rule is a minute, the wait for a frame is not
        for (offsetMs in listOf(0L, 60_000L, -60_000L)) {
            val h = Harness(this, SimRigConfig(timestampOffsetNs = offsetMs * Harness.MS))
            h.aimed()
            h.controller.captureStation()
            h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 2 }
            h.rig.camera.stalled = true
            val startNs = h.now()
            val s = h.await("the station dropped", timeoutMs = 10_000) { it.lastStation != null }
            assertEquals(StationRejection.CAMERA_STALLED, (s.lastStation as StationResult.Rejected).reason, "offset $offsetMs ms")
            assertTrue(h.now() - startNs <= (h.config.frameTimeoutMs + 500) * Harness.MS, "offset $offsetMs ms")
            assertEquals(0, h.rig.link.watchdogFired, "offset $offsetMs ms")
            assertTrue(h.rig.link.isMapping)
            h.rig.camera.stalled = false
            h.await("aiming again") { it.phase == CapturePhase.Aiming && it.preview != null }
            assertIs<StationResult.Added>(h.shoot())
            assertEquals(emptyList(), h.violations, "offset $offsetMs ms")
            h.controller.close()
            h.cancelScope()
        }
    }

    @Test
    fun `a stalled camera is reported while aiming and costs the station`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.rig.camera.stalled = true
        h.await("the stall") { it.notice == CaptureNotice.CameraStalled }
        // the unit is kept in the mode meanwhile
        delay(30_000)
        assertTrue(h.rig.link.isMapping)
        h.controller.captureStation()
        val s = h.await("the station dropped") { it.lastStation != null }
        assertEquals(StationRejection.CAMERA_STALLED, (s.lastStation as StationResult.Rejected).reason)
        h.rig.camera.stalled = false
        h.await("aiming") { it.phase == CapturePhase.Aiming && it.preview != null }
        assertIs<StationResult.Added>(h.shoot())
        assertNotNull(h.state.reconstruction ?: h.await("a model") { it.reconstruction != null }.reconstruction)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }
}

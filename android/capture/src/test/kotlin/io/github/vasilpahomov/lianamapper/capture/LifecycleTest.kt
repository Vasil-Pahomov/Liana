package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Keeping the mapping mode alive, the viewer patterns, pause / resume, close and the end of the scope. */
class LifecycleTest {

    /** The largest pause between two commands that reached the unit since [fromNs]. */
    private fun largestGapMs(times: List<Long>, fromNs: Long, untilNs: Long): Double {
        val t = (times.filter { it >= fromNs } + untilNs).sorted()
        var gap = 0L
        for (i in 1 until t.size) gap = maxOf(gap, t[i] - t[i - 1])
        return gap / 1e6
    }

    @Test
    fun `without a camera the mode is kept alive in the dark`() = runTest {
        val h = Harness(this)
        val times = ArrayList<Long>()
        h.rig.link.onCommand = { _, at -> times += at }
        h.controller.connect()
        val standby = h.await("standby") { it.phase == CapturePhase.Standby }
        assertEquals("demo", standby.device?.name)
        assertEquals(24, standby.params?.ledCount)
        assertFalse(standby.canCapture)
        val start = h.now()
        delay(60_000)
        assertEquals(0, h.rig.link.watchdogFired)
        assertTrue(h.rig.link.isMapping)
        assertTrue(largestGapMs(times, start, h.now()) <= h.sim.timeoutMs / 3.0, "gap ${largestGapMs(times, start, h.now())} ms")
        assertTrue(h.rig.link.holdCommands >= 14)
        assertContentEquals(LedPattern.none(24), h.rig.link.shownAt(h.now()).mask)
        // capturing needs a camera
        h.controller.captureStation()
        delay(1_000)
        assertEquals(CapturePhase.Standby, h.state.phase)
        assertTrue(h.decoders.created.isEmpty())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a viewer pattern stays on and keeps the mode alive`() = runTest {
        val h = Harness(this)
        val times = ArrayList<Long>()
        h.rig.link.onCommand = { _, at -> times += at }
        h.controller.connect()
        h.await("standby") { it.phase == CapturePhase.Standby }
        h.controller.showPattern(LedPattern.single(24, 3), 50)
        val shown = h.await("the pattern") { it.shownPattern != null }
        assertEquals(ShownPattern(1, 50), shown.shownPattern)
        val start = h.now()
        delay(60_000)
        assertEquals(0, h.rig.link.watchdogFired)
        assertTrue(h.rig.link.isMapping)
        assertTrue(largestGapMs(times, start, h.now()) <= h.sim.timeoutMs / 3.0)
        val on = h.rig.link.shownAt(h.now())
        assertContentEquals(LedPattern.single(24, 3), on.mask)
        assertEquals(50, on.level)
        // sent once, then held
        assertEquals(1, h.commands.count { it.mask.contentEquals(LedPattern.single(24, 3)) })

        // the latest of quick calls wins
        h.controller.showPattern(LedPattern.single(24, 4), 50)
        h.controller.showPattern(LedPattern.single(24, 5), 50)
        h.controller.showPattern(LedPattern.single(24, 6), 30)
        h.until("the last pattern") { h.rig.link.shownAt(h.now()).mask.contentEquals(LedPattern.single(24, 6)) }
        assertEquals(30, h.rig.link.shownAt(h.now()).level)
        assertEquals(ShownPattern(1, 30), h.state.shownPattern)

        // a pattern is capped for the LEDs it lights: 255 * 0.5 A / (24 * 60 mA) = 88
        h.controller.setCurrentBudget(0.5)
        h.controller.showPattern(LedPattern.all(24), 255)
        h.await("the capped pattern") { it.shownPattern == ShownPattern(24, 88) }
        h.until("the capped pattern on the garland") { h.rig.link.shownAt(h.now()).level == 88 }
        // one LED alone may go up to the unit's limit
        h.controller.showPattern(LedPattern.single(24, 0), 255)
        h.await("one LED") { it.shownPattern == ShownPattern(1, 100) }
        // a mask of the wrong size is refused
        h.controller.showPattern(ByteArray(1), 10)
        delay(1_000)
        assertEquals(ShownPattern(1, 100), h.state.shownPattern)

        h.controller.stopPattern()
        h.await("no pattern") { it.shownPattern == null && it.phase == CapturePhase.Standby }
        h.until("a dark garland") { h.rig.link.shownAt(h.now()).mask.contentEquals(LedPattern.none(24)) }
        delay(60_000)
        assertEquals(0, h.rig.link.watchdogFired)
        assertTrue(h.rig.link.isMapping)
        // what the session asked for, not what the unit clamped it to
        assertTrue(h.requestedLevels.all { it <= h.sim.maxLevel }, "levels asked for: ${h.requestedLevels.distinct()}")
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a pattern shown while aiming stops the blinking until it is taken away`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.showPattern(LedPattern.single(24, 7), 20)
        h.await("the pattern") { it.phase == CapturePhase.Standby && it.shownPattern != null }
        delay(500)
        val from = h.commands.size
        delay(10_000)
        val during = h.commandsSince(from)
        assertTrue(during.isEmpty(), "commands while the pattern is shown: ${during.size}")
        assertContentEquals(LedPattern.single(24, 7), h.rig.link.shownAt(h.now()).mask)
        h.controller.stopPattern()
        h.await("aiming again") { it.phase == CapturePhase.Aiming && it.preview != null }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `aiming blinks two to three times a second, slower only for a slow camera`() = runTest {
        for (latency in listOf(0L, 70L, 140L, 200L)) {
            val h = Harness(this, SimRigConfig(pipelineLatencyNs = latency * Harness.MS, roundTripMinMs = 3, roundTripMaxMs = 30))
            val start = h.now()
            h.aimed()
            val calibratedMs = (h.now() - start) / 1e6
            val from = h.commands.size
            delay(10_000)
            val rate = h.commandsSince(from).count { it.isAll(h.ledCount) } / 10.0
            assertIs<StationResult.Added>(h.shoot())
            val stationMs = h.state.stations.single().capture.meta.durationMs
            println("latency $latency ms: calibrated after $calibratedMs ms, $rate blinks/s, station of 13 patterns $stationMs ms")
            // a half-blink lasts until the camera has shown the change: a pipeline slower than the half-period
            // slows the blinking down
            if (latency <= 140) assertTrue(rate in 2.0..3.0, "latency $latency: $rate blinks/s")
            else assertTrue(rate >= 1.5, "latency $latency: $rate blinks/s")
            assertTrue(calibratedMs < 6_000, "latency $latency: calibrated after $calibratedMs ms")
            h.controller.close()
            h.cancelScope()
        }
    }

    @Test
    fun `a pattern asked for before the mode is on appears when it is`() = runTest {
        val h = Harness(this)
        h.controller.showPattern(LedPattern.single(24, 2), 40)
        h.controller.connect()
        h.await("the pattern") { it.shownPattern == ShownPattern(1, 40) }
        h.until("the pattern on the garland") { h.rig.link.shownAt(h.now()).mask.contentEquals(LedPattern.single(24, 2)) }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `pause leaves the mapping mode and resume enters it again`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.pause()
        val paused = h.await("paused") { it.phase is CapturePhase.Interrupted }
        assertEquals(CapturePhase.Interrupted(InterruptReason.PAUSED), paused.phase)
        assertFalse(paused.mapping)
        assertFalse(h.rig.link.isMapping)
        assertEquals(1, h.rig.link.endCommands)
        val frames = h.rig.link.frameCommands
        val holds = h.rig.link.holdCommands
        val delivered = h.rig.camera.framesDelivered
        delay(30_000)
        assertEquals(frames, h.rig.link.frameCommands, "no blinking in the background")
        assertEquals(holds, h.rig.link.holdCommands)
        assertEquals(delivered, h.rig.camera.framesDelivered, "no camera frames taken in the background")
        assertEquals(0, h.rig.link.watchdogFired)

        h.controller.resume()
        h.await("aiming again") { it.phase == CapturePhase.Aiming }
        assertTrue(h.rig.link.isMapping)
        assertEquals(2, h.rig.link.beginCommands)
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `pause during a station drops it`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 4 }
        h.controller.pause()
        val paused = h.await("paused") { it.phase is CapturePhase.Interrupted }
        assertEquals(CapturePhase.Interrupted(InterruptReason.PAUSED, stationDropped = true), paused.phase)
        assertEquals(StationRejection.CANCELLED, (paused.lastStation as StationResult.Rejected).reason)
        assertTrue(paused.stations.isEmpty())
        assertFalse(h.rig.link.isMapping)
        h.controller.resume()
        h.await("aiming again") { it.phase == CapturePhase.Aiming }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `coming back to the app does not take the garland back from somebody else`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.rig.link.endMappingFromOutside("player")
        h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        // the app goes to the background and comes back: pause and resume, as their KDoc invites
        h.controller.pause()
        h.controller.resume()
        delay(5_000)
        assertEquals(CapturePhase.Interrupted(InterruptReason.PLAYER, "player"), h.state.phase)
        assertEquals(1, h.rig.link.beginCommands)
        assertFalse(h.rig.link.isMapping)
        // nor is coming back without having gone away
        h.controller.resume()
        delay(5_000)
        assertEquals(1, h.rig.link.beginCommands)
        // the user asks for it
        h.controller.resumeByUser()
        h.await("aiming again") { it.phase == CapturePhase.Aiming }
        assertEquals(2, h.rig.link.beginCommands)
        // a pause of the session itself is resumed by the return to the app, as before
        h.controller.pause()
        h.await("paused") { it.phase is CapturePhase.Interrupted }
        h.controller.resume()
        h.await("aiming after the pause") { it.phase == CapturePhase.Aiming }
        assertEquals(3, h.rig.link.beginCommands)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a pause of the user outlasts the app going away and coming back`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.pauseByUser()
        val paused = h.await("paused") { it.phase is CapturePhase.Interrupted }
        assertEquals(CapturePhase.Interrupted(InterruptReason.PAUSED), paused.phase)
        assertFalse(h.rig.link.isMapping)
        assertEquals(1, h.rig.link.endCommands)
        // the app goes to the background and comes back
        h.controller.pause()
        h.controller.resume()
        delay(10_000)
        assertEquals(CapturePhase.Interrupted(InterruptReason.PAUSED), h.state.phase)
        assertEquals(1, h.rig.link.beginCommands)
        assertEquals(1, h.rig.link.endCommands, "nothing more to leave")
        assertFalse(h.rig.link.isMapping)
        // the user takes it up again
        h.controller.resumeByUser()
        h.await("aiming again") { it.phase == CapturePhase.Aiming }
        assertEquals(2, h.rig.link.beginCommands)
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a pause of the user that comes while the app is away still holds when it is back`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.pause()
        h.await("paused") { it.phase is CapturePhase.Interrupted }
        h.controller.pauseByUser()
        h.controller.resume()
        delay(10_000)
        assertEquals(CapturePhase.Interrupted(InterruptReason.PAUSED), h.state.phase)
        assertEquals(1, h.rig.link.beginCommands)
        assertFalse(h.rig.link.isMapping)
        h.controller.resumeByUser()
        h.await("aiming again") { it.phase == CapturePhase.Aiming }
        assertEquals(2, h.rig.link.beginCommands)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the user resuming while the app is away enters the mode when the app is back`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.pauseByUser()
        h.await("paused") { it.phase is CapturePhase.Interrupted }
        h.controller.pause()
        h.controller.resumeByUser()
        delay(10_000)
        // nobody looks at the garland yet
        assertEquals(CapturePhase.Interrupted(InterruptReason.PAUSED), h.state.phase)
        assertEquals(1, h.rig.link.beginCommands)
        assertFalse(h.rig.link.isMapping)
        h.controller.resume()
        h.await("aiming again") { it.phase == CapturePhase.Aiming }
        assertEquals(2, h.rig.link.beginCommands)
        // connect ends a pause of the user too: it is the user's retry
        h.controller.pauseByUser()
        h.await("paused again") { it.phase is CapturePhase.Interrupted }
        h.controller.connect()
        h.await("aiming after connect") { it.phase == CapturePhase.Aiming }
        h.controller.pause()
        h.await("paused by the app") { it.phase is CapturePhase.Interrupted }
        h.controller.resume()
        h.await("aiming after the app is back") { it.phase == CapturePhase.Aiming }
        assertEquals(4, h.rig.link.beginCommands)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the user resuming while the app is away is not lost after an interruption by somebody else`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.rig.link.endMappingFromOutside("player")
        h.await("interrupted") { it.phase is CapturePhase.Interrupted }
        h.controller.pause()
        h.controller.resumeByUser()
        delay(10_000)
        assertEquals(CapturePhase.Interrupted(InterruptReason.PLAYER, "player"), h.state.phase)
        assertEquals(1, h.rig.link.beginCommands)
        h.controller.resume()
        h.await("aiming again") { it.phase == CapturePhase.Aiming }
        assertEquals(2, h.rig.link.beginCommands)
        // asked once: the next interruption by somebody else waits for the user again
        h.rig.link.endMappingFromOutside("player")
        h.await("interrupted again") { it.phase is CapturePhase.Interrupted }
        h.controller.pause()
        h.controller.resume()
        delay(5_000)
        assertEquals(2, h.rig.link.beginCommands)
        // and a pause of the user after the resume wins over it
        h.controller.pause()
        h.controller.resumeByUser()
        h.controller.pauseByUser()
        h.controller.resume()
        delay(5_000)
        assertEquals(2, h.rig.link.beginCommands)
        assertIs<CapturePhase.Interrupted>(h.state.phase)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `detaching the camera during a station drops it and stands by`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 3 }
        h.controller.detachCamera()
        val s = h.await("standby") { it.phase == CapturePhase.Standby }
        assertEquals(StationRejection.CANCELLED, (s.lastStation as StationResult.Rejected).reason)
        assertFalse(s.cameraAttached)
        // straight from the station to standby: never "aiming" with the camera on its way out
        assertTrue(h.states.none { it.phase == CapturePhase.Aiming && (it.lastStation as? StationResult.Rejected)?.reason == StationRejection.CANCELLED })
        delay(30_000)
        assertEquals(0, h.rig.link.watchdogFired)
        assertTrue(h.rig.link.isMapping)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `resume does nothing unless the session was interrupted`() = runTest {
        val h = Harness(this)
        h.controller.resume()
        delay(5_000)
        assertEquals(CapturePhase.Idle, h.state.phase)
        assertEquals(0, h.rig.link.beginCommands)
        h.controller.connect()
        h.await("standby") { it.phase == CapturePhase.Standby }
        h.controller.resume()
        delay(5_000)
        assertEquals(1, h.rig.link.beginCommands)
        assertEquals(CapturePhase.Standby, h.state.phase)
        h.controller.close()
    }

    @Test
    fun `detaching the camera stands by and attaching it again aims afresh`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.detachCamera()
        val standby = h.await("standby") { it.phase == CapturePhase.Standby }
        assertFalse(standby.cameraAttached)
        val delivered = h.rig.camera.framesDelivered
        delay(30_000)
        assertEquals(delivered, h.rig.camera.framesDelivered)
        assertTrue(h.rig.link.isMapping)
        h.attach()
        // a new camera session: the timing is measured again
        h.await("aiming") { it.phase == CapturePhase.Aiming && !it.link.timingCalibrated }
        h.await("calibrated again") { it.link.timingCalibrated && it.levelSettled }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `close ends the mode and the controller`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.close()
        h.await("idle") { it.phase == CapturePhase.Idle }
        assertFalse(h.rig.link.isMapping)
        val frames = h.rig.link.frameCommands
        h.controller.connect()
        h.controller.showPattern(LedPattern.all(24), 10)
        delay(30_000)
        assertEquals(frames, h.rig.link.frameCommands)
        assertEquals(1, h.rig.link.beginCommands)
        assertEquals(CapturePhase.Idle, h.state.phase)
        assertEquals(emptyList(), h.violations)
    }

    /** A link whose close() only closes, unlike the simulated unit's and the app's: "end" has to come from the controller. */
    private class SilentClose(private val inner: SimulatedLink) : MapperLink by inner {
        private val calls = ArrayList<String>()

        val log: List<String> get() = synchronized(calls) { calls.toList() }

        override suspend fun end() {
            synchronized(calls) { calls += "end" }
            inner.end()
        }

        override fun close() {
            synchronized(calls) { calls += "close" }
        }
    }

    @Test
    fun `close leaves the mode itself before it closes the link, once`() = runTest {
        for (case in listOf("aiming", "station", "paused", "standby", "scope cancelled")) {
            var silent: SilentClose? = null
            val h = Harness(this, wrap = { SilentClose(it).also { s -> silent = s } })
            val link = silent!!
            h.aimed()
            when (case) {
                "station" -> {
                    h.controller.captureStation()
                    h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 2 }
                }
                "paused" -> {
                    h.controller.pause()
                    h.await("paused") { it.phase is CapturePhase.Interrupted }
                }
                "standby" -> {
                    h.controller.detachCamera()
                    h.await("standby") { it.phase == CapturePhase.Standby }
                }
                "scope cancelled" -> {
                    h.cancelScope()
                    h.until("the end of the mode") { !h.rig.link.isMapping }
                }
            }
            h.controller.close()
            h.until("$case: the link closed") { "close" in link.log }
            // the mode was left, by one "end" (the pause's in that case), and before the link was closed
            assertEquals(listOf("end", "close"), link.log, case)
            assertEquals(1, h.rig.link.endCommands, case)
            assertFalse(h.rig.link.isMapping, case)
            assertEquals(CapturePhase.Idle, h.state.phase, case)
            delay(30_000)
            assertEquals(0, h.rig.link.watchdogFired, "$case: the unit did not have to time out")
            assertEquals(emptyList(), h.violations, case)
            h.cancelScope()
        }
    }

    @Test
    fun `cancelling the scope stops everything and ends the mode`() = runTest {
        val h = Harness(this)
        h.aimed()
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 2 }
        h.cancelScope()
        h.until("the end of the mapping mode") { !h.rig.link.isMapping }
        assertEquals(1, h.rig.link.endCommands)
        val frames = h.rig.link.frameCommands
        val holds = h.rig.link.holdCommands
        delay(30_000)
        assertEquals(frames, h.rig.link.frameCommands)
        assertEquals(holds, h.rig.link.holdCommands)
        assertEquals(CapturePhase.Idle, h.controller.state.value.phase)
        assertEquals(emptyList(), h.violations)
    }
}

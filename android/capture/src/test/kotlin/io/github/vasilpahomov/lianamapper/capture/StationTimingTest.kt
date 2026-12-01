package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.FrameVerdict
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.FrameSource
import io.github.vasilpahomov.lianamapper.base.rig.GravityReading
import io.github.vasilpahomov.lianamapper.base.rig.GravitySource
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The station loop against the simulated rig: whatever the network and the camera pipeline do, the decoder gets
 * exactly one frame per pattern, and that frame shows the pattern (it was exposed after the LEDs had changed).
 */
class StationTimingTest {

    /** A capture that spends [costMs] of its own on every frame: the demo on an emulator whose host is busy. */
    private class SlowConsumer(private val inner: FrameSource, private val costMs: Long) : FrameSource by inner {
        override suspend fun frameAfter(afterNs: Long): LumaFrame = inner.frameAfter(afterNs).also { delay(costMs) }
    }

    @Test
    fun `a capture slower than the frames calibrates only with a camera that slows down for it`() = runTest {
        for (divider in listOf(1, 4)) {
            val h = Harness(this, SimRigConfig(framePeriodNs = 50 * Harness.MS, maxFrameRateDivider = divider))
            h.controller.connect()
            h.controller.attachCamera(SlowConsumer(h.rig.camera, 70), h.rig.gravity)
            if (divider == 1) {
                // Every other frame is missed, every toggle has a GAP and is not measured: the failure of the demo
                // autorun on a loaded emulator, "settled=true calibrated=false".
                delay(60_000)
                assertTrue(h.state.levelSettled, "the previews themselves still come")
                assertFalse(h.state.link.timingCalibrated)
            } else {
                val calibrated = h.await("a calibrated aim", 30_000) { it.readyToCapture }
                println("divider $divider: calibrated after ${h.now() / 1_000_000} ms, ${h.rig.camera.framePeriodNs / 1_000_000} ms a frame")
                assertEquals(100 * Harness.MS, h.rig.camera.framePeriodNs, "halved once: 70 ms of work fit into 100")
                assertEquals(8.0, calibrated.link.pipelineLagMs, 1e-9, "an honest camera keeps the guard")
                assertIs<StationResult.Added>(h.shoot())
                // the station got fresh frames only: the rule of FrameGate was not loosened
                assertTrue(h.decoders.created.single().submissions.all { it.fresh })
            }
            assertEquals(emptyList(), h.violations, "divider $divider")
            h.controller.close()
            h.cancelScope()
        }
    }

    private class Case(
        val latencyMs: Long,
        val offsetMs: Long,
        val roundTripMinMs: Int,
        val roundTripMaxMs: Int,
        val seed: Long,
        val framePeriodNs: Long = 33_333_333L,
        val showMs: Int = 1,
    ) {
        override fun toString() = "latency $latencyMs ms, offset $offsetMs ms, round trip $roundTripMinMs..$roundTripMaxMs ms, " +
            "period ${framePeriodNs / 1e6} ms, showMs $showMs, seed $seed"
    }

    /**
     * Aims until the timing is calibrated, shoots two stations and checks every frame the decoder got: that it
     * shows its pattern at the level of the station, and that its exposure started after the LEDs had latched.
     */
    private suspend fun TestScope.check(case: Case) {
        val h = Harness(
            this,
            SimRigConfig(
                pipelineLatencyNs = case.latencyMs * Harness.MS,
                timestampOffsetNs = case.offsetMs * Harness.MS,
                roundTripMinMs = case.roundTripMinMs,
                roundTripMaxMs = case.roundTripMaxMs,
                seed = case.seed,
                framePeriodNs = case.framePeriodNs,
                showMs = case.showMs,
            ),
        )
        val aimed = h.aimed()
        // What the rule adds to "acknowledgement + showMs" must cover the offset of the timestamps; above it, no
        // more than the uplink part of the round trip, a frame period and the guard - and another frame period
        // of slack before a lag that is too large is brought down.
        val lag = aimed.link.pipelineLagMs
        val period = h.sim.framePeriodNs / 1e6
        if (case.offsetMs == 0L) {
            assertEquals(8.0, lag, 1e-9, "$case: an honest camera keeps the guard")
        } else {
            assertTrue(lag > case.offsetMs && lag < case.offsetMs + case.roundTripMaxMs + 2 * period + 8.0 + 1.0, "$case: lag $lag ms")
        }
        repeat(2) { station ->
            val before = h.commands.size
            val result = h.shoot()
            assertIs<StationResult.Added>(result, "$case, station $station")
            val decoder = h.decoders.created.last()
            val stationCommands = h.commands.subList(before, h.commands.size).filter { it.phase == CapturePhase.Capturing }
            assertEquals(decoder.framesTotal, stationCommands.size, "$case: one command per pattern")
            assertEquals(decoder.framesTotal, decoder.submissions.size, "$case: one frame per pattern")
            val level = h.state.stations.last().capture.meta.level
            for ((i, s) in decoder.submissions.withIndex()) {
                assertEquals(i, s.patternIndex, "$case")
                assertEquals(0, s.attempt, "$case")
                assertTrue(s.fresh, "$case: the frame of pattern $i does not show it")
                val command = stationCommands[i]
                assertEquals(level, command.level, "$case: the level changed during the station")
                val exposedNs = s.timestampNs - case.offsetMs * Harness.MS
                val latchedNs = command.atNs + h.sim.showMs * Harness.MS
                assertTrue(exposedNs >= latchedNs, "$case: pattern $i exposed ${(latchedNs - exposedNs) / 1e6} ms before the LEDs latched")
            }
        }
        assertEquals(emptyList(), h.violations, "$case")
        h.controller.close()
        h.cancelScope()
    }

    private fun cases(roundTripMinMs: Int, roundTripMaxMs: Int, seed: Long) = buildList {
        for (latency in listOf(0L, 80L, 140L, 200L)) for (offset in listOf(0L, 500L, -500L)) {
            add(Case(latency, offset, roundTripMinMs, roundTripMaxMs, seed + latency + offset))
        }
    }

    @Test
    fun `one fresh frame per pattern on a quick link`() = runTest {
        for (case in cases(2, 2, 11)) check(case)
    }

    @Test
    fun `one fresh frame per pattern on a slow link`() = runTest {
        for (case in cases(60, 60, 23)) check(case)
    }

    @Test
    fun `one fresh frame per pattern on a jittery link`() = runTest {
        for (case in cases(2, 60, 37)) check(case)
    }

    @Test
    fun `a pipeline that stamps the delivery instead of the exposure`() = runTest {
        // the HAL stamps a frame when it leaves the pipeline: the offset equals the latency
        for (latency in listOf(80L, 140L, 200L)) check(Case(latency, latency, 2, 60, latency))
    }

    @Test
    fun `random cameras and links`() = runTest {
        // Timestamps that run ahead of the clock by about a frame period and the downlink part of the round trip
        // or less are left out: a toggle shows such an offset only now and then (FrameGate, FrameGateTest), and
        // the decoder's own check of every frame is the net there. Beyond that, the first toggle shows it.
        val random = Random(2026)
        repeat(RANDOM_CASES) {
            val latency = random.nextLong(0, 251)
            val roundTripMin = random.nextInt(2, 61)
            val roundTripMax = random.nextInt(roundTripMin, 61)
            val period = listOf(16_666_667L, 33_333_333L, 50_000_000L)[random.nextInt(3)]
            val visible = period / 1_000_000L + roundTripMax + 20
            val offset = when (random.nextInt(4)) {
                0 -> 0L
                1 -> if (latency >= visible) latency else -latency
                2 -> -random.nextLong(10, 801)
                else -> random.nextLong(visible, 801)
            }
            check(Case(latency, offset, roundTripMin, roundTripMax, random.nextLong(), period, listOf(1, 31)[random.nextInt(2)]))
        }
    }

    @Test
    fun `RETRY takes the next camera frame without sending the pattern again`() = runTest {
        val h = Harness(this, SimRigConfig(pipelineLatencyNs = 140 * Harness.MS, roundTripMinMs = 2, roundTripMaxMs = 60))
        h.decoders.scripts += StationScript(verdict = { pattern, attempt -> if (pattern == 4 && attempt < 2) FrameVerdict.RETRY else FrameVerdict.ACCEPTED })
        h.aimed()
        val before = h.commands.size
        val result = h.shoot()
        assertIs<StationResult.Added>(result)
        val decoder = h.decoders.created.last()
        val stationCommands = h.commands.subList(before, h.commands.size).filter { it.phase == CapturePhase.Capturing }
        assertEquals(decoder.framesTotal, stationCommands.size, "no command is sent again")
        val retried = decoder.submissions.filter { it.patternIndex == 4 }
        assertEquals(listOf(0, 1, 2), retried.map { it.attempt })
        assertTrue(retried.all { it.fresh })
        // each one the next frame of the stream
        for (k in 1 until retried.size) {
            assertEquals(h.sim.framePeriodNs / 1e6, (retried[k].timestampNs - retried[k - 1].timestampNs) / 1e6, 1.0)
        }
        assertEquals(decoder.framesTotal + 2, h.state.stations.single().capture.meta.framesTaken)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    private companion object {
        const val RANDOM_CASES = 200
    }

    private class CountingGravity(private val inner: GravitySource) : GravitySource {
        var begins = 0
        var ends = 0
        override fun begin() {
            begins++
            inner.begin()
        }

        override fun end(): GravityReading? {
            ends++
            return inner.end()
        }

        override fun headingDeg(): Double = inner.headingDeg()
    }

    @Test
    fun `ABORTED ends the station cleanly`() = runTest {
        val h = Harness(this)
        h.decoders.scripts += StationScript(verdict = { pattern, _ -> if (pattern == 5) FrameVerdict.ABORTED else FrameVerdict.ACCEPTED })
        val gravity = CountingGravity(h.rig.gravity)
        h.controller.connect()
        h.controller.attachCamera(h.rig.camera, gravity)
        h.await("a calibrated aim") { it.phase == CapturePhase.Aiming && it.levelSettled && it.link.timingCalibrated }
        val before = h.commands.size
        val result = h.shoot()
        assertIs<StationResult.Rejected>(result)
        assertEquals(StationRejection.ABORTED, result.reason)
        assertEquals(listOf(StationProblem.CAMERA_MOVED), result.problems)
        val decoder = h.decoders.created.single()
        assertEquals(6, decoder.submissions.size)
        assertEquals(1, decoder.resultCalls)
        assertEquals(6, h.commands.subList(before, h.commands.size).count { it.phase == CapturePhase.Capturing })
        assertEquals(1, gravity.begins)
        assertEquals(1, gravity.ends)
        assertTrue(h.state.stations.isEmpty())
        // back to aiming, and the next station is fine
        h.await("aiming again") { it.phase == CapturePhase.Aiming }
        assertIs<StationResult.Added>(h.shoot())
        assertEquals(2, gravity.ends)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }
}

package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.FrameVerdict
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.rig.FrameMeta
import io.github.vasilpahomov.lianamapper.base.rig.FrameSource
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a phone camera does and [SimulatedCamera] does not: a rolling shutter (row r of the frame starts its
 * exposure r / height of [skewNs] after the first row, which the timestamp names), frames lost in the pipeline,
 * a delivery latency that varies from frame to frame, and timestamps taken at delivery instead of at exposure.
 * Each row of a frame is rendered from what the garland showed while that row was exposed.
 */
internal class AdversarialCamera(
    private val garland: FakeGarland,
    private val link: SimulatedLink,
    private val clock: MapperClock,
    private val exposureNs: Long = 10 * MS,
    private val skewNs: Long = 25 * MS,
    private val latencyNs: Long = 100 * MS,
    /** added to the latency of each frame, uniform in 0 until this; below a frame period */
    private val latencyJitterNs: Long = 0L,
    /** added to the true start of the exposure in the timestamp */
    private val offsetNs: Long = 0L,
    /** the timestamp is the moment of delivery: an offset that varies with the latency */
    private val stampAtDelivery: Boolean = false,
    private val dropShare: Double = 0.0,
    private val seed: Long = 1L,
) : FrameSource {
    private val startNs = clock.nowNs() + 7 * MS

    /** the true start of the exposure of every frame handed out, by its timestamp */
    val exposedAt = HashMap<Long, Long>()

    override val intrinsics: CameraIntrinsics = garland.intrinsics
    override val framePeriodNs: Long = 33_333_333L
    override val meta = FrameMeta(exposureNs, 100, manual = true, focalLengthMm = 4.4, physicalCameraId = "adversarial")

    // Everything random is a function of the frame number: a frame looked at twice is the same frame.
    private fun random(k: Long, salt: Long) = Random(seed * 1_000_003L + k * 31L + salt)

    private fun exposed(k: Long) = startNs + k * framePeriodNs

    private fun delivered(k: Long) = exposed(k) + maxOf(latencyNs, exposureNs + skewNs) +
        (if (latencyJitterNs > 0) random(k, 1).nextLong(latencyJitterNs) else 0L)

    private fun stamp(k: Long) = if (stampAtDelivery) delivered(k) else exposed(k) + offsetNs

    private fun lost(k: Long) = dropShare > 0.0 && random(k, 2).nextDouble() < dropShare

    override suspend fun frameAfter(afterNs: Long): LumaFrame {
        val now = clock.nowNs()
        var k = maxOf(0L, Math.floorDiv(now - startNs - latencyNs - exposureNs - skewNs - latencyJitterNs, framePeriodNs))
        while (delivered(k) <= now || lost(k) || stamp(k) <= afterNs) k++
        while (clock.nowNs() < delivered(k)) delay((delivered(k) - clock.nowNs() + MS - 1) / MS)
        val timestamp = stamp(k)
        synchronized(exposedAt) { exposedAt[timestamp] = exposed(k) }
        return render(exposed(k), timestamp)
    }

    private fun render(exposedNs: Long, timestampNs: Long): LumaFrame {
        val w = FakeGarland.WIDTH
        val h = FakeGarland.HEIGHT
        val station = garland.station(0.0)
        val pictures = HashMap<SimulatedLink.Shown, ByteArray>()
        fun picture(shown: SimulatedLink.Shown) = pictures.getOrPut(shown) { garland.render(shown.mask, shown.level, station, 0).data }
        val data = ByteArray(w * h)
        for (y in 0 until h) {
            val rowNs = exposedNs + skewNs * y / h
            val before = link.shownAt(rowNs)
            val after = link.shownAt(rowNs + exposureNs)
            val old = picture(before)
            val new = picture(after)
            val share = if (after === before) 0.0 else ((rowNs + exposureNs - after.fromNs).toDouble() / exposureNs).coerceIn(0.0, 1.0)
            for (x in 0 until w) {
                val i = y * w + x
                val a = old[i].toInt() and 0xFF
                val b = new[i].toInt() and 0xFF
                data[i] = (a + (b - a) * share).roundToLong().toByte()
            }
        }
        return LumaFrame(w, h, data, timestampNs)
    }

    private companion object {
        const val MS = 1_000_000L
    }
}

class AdversarialCameraTest {

    /**
     * Aims with [camera] until the timing is calibrated and shoots two stations; returns every frame the decoder
     * got with whether it showed its pattern and whether its first row was exposed after the LEDs had latched.
     */
    private suspend fun TestScope.shoot(
        what: String,
        linkSeed: Long,
        script: StationScript = StationScript(),
        camera: (Harness) -> AdversarialCamera,
    ): List<Pair<Submission, Boolean>> {
        // 100 LEDs: their pixels run down the whole frame, through every part of the rolling shutter
        val h = Harness(this, SimRigConfig(roundTripMinMs = 2, roundTripMaxMs = 40, seed = linkSeed), ledCount = 100)
        h.decoders.fallback = script
        val cam = camera(h)
        h.controller.connect()
        h.controller.attachCamera(cam, h.rig.gravity)
        h.await("$what: a calibrated aim") { it.phase == CapturePhase.Aiming && it.levelSettled && it.link.timingCalibrated }
        val out = ArrayList<Pair<Submission, Boolean>>()
        repeat(2) {
            val before = h.commands.size
            assertIs<StationResult.Added>(h.shoot(), what)
            val decoder = h.decoders.created.last()
            val sent = h.commandsSince(before).filter { it.phase == CapturePhase.Capturing }
            assertEquals(decoder.framesTotal, sent.size, "$what: one command per pattern")
            for (s in decoder.submissions) {
                val latchedNs = sent[s.patternIndex].atNs + h.sim.showMs * Harness.MS
                out += s to (cam.exposedAt.getValue(s.timestampNs) >= latchedNs)
            }
        }
        assertEquals(emptyList(), h.violations, what)
        h.controller.close()
        h.cancelScope()
        return out
    }

    @Test
    fun `a rolling shutter, lost frames and a jittery pipeline get one fresh frame per pattern`() = runTest {
        for (seed in 1L..3L) {
            val cases = listOf<Pair<String, (Harness) -> AdversarialCamera>>(
                "honest timestamps" to { h ->
                    AdversarialCamera(h.garland, h.rig.link, h.clock, latencyNs = 120 * MS, latencyJitterNs = 30 * MS, dropShare = 0.2, seed = seed)
                },
                "timestamps 500 ms ahead" to { h ->
                    AdversarialCamera(h.garland, h.rig.link, h.clock, offsetNs = 500 * MS, latencyNs = 140 * MS, dropShare = 0.2, seed = seed)
                },
                "timestamps 500 ms behind" to { h ->
                    AdversarialCamera(h.garland, h.rig.link, h.clock, offsetNs = -500 * MS, latencyNs = 80 * MS, dropShare = 0.2, seed = seed)
                },
                // within the guard of the rule: a jitter beyond it is not covered (see FrameGate)
                "stamped at delivery" to { h ->
                    AdversarialCamera(h.garland, h.rig.link, h.clock, stampAtDelivery = true, latencyNs = 120 * MS, latencyJitterNs = 6 * MS, seed = seed)
                },
            )
            for ((name, camera) in cases) {
                val what = "$name, seed $seed"
                val frames = shoot(what, seed, camera = camera)
                for ((s, afterLatch) in frames) {
                    assertEquals(0, s.attempt, what)
                    assertTrue(s.fresh && afterLatch, "$what: the frame of pattern ${s.patternIndex} was taken before its pattern was on")
                }
            }
        }
    }

    @Test
    fun `the analyzer only gets pairs that show ALL and NONE, through a rolling shutter and lost frames`() = runTest {
        for (seed in 1L..4L) for (offsetMs in listOf(0L, 30L, 500L, -500L)) for (latencyMs in listOf(0L, 80L, 250L, 400L)) {
            val what = "seed $seed, offset $offsetMs ms, latency $latencyMs ms"
            val h = Harness(this, SimRigConfig(roundTripMinMs = 2, roundTripMaxMs = 60, seed = seed * 7 + offsetMs + latencyMs), ledCount = 100)
            // raises the level whenever it sees nothing, as a real one does
            h.analyzer.suggest = { level, max -> minOf(max, level * 2) }
            h.analyzer.hints = { _, _ -> emptyList() }
            val cam = AdversarialCamera(
                h.garland, h.rig.link, h.clock, offsetNs = offsetMs * MS, latencyNs = latencyMs * MS,
                latencyJitterNs = 25 * MS, dropShare = 0.25, seed = seed,
            )
            h.controller.connect()
            h.controller.attachCamera(cam, h.rig.gravity)
            delay(20_000)
            val calls = h.analyzer.calls
            assertTrue(calls.size >= 15, "$what: ${calls.size} pairs analysed")
            assertEquals(0, calls.count { !it.allShown || !it.noneShown }, "$what: pairs that did not show ALL and NONE")
            assertEquals(emptyList(), h.violations, what)
            h.controller.close()
            h.cancelScope()
        }
    }

    @Test
    fun `timestamps a little ahead slip stale frames past the rule, and the decoder's check catches them`() = runTest {
        // 20 ms ahead: less than a frame period, so a toggle shows the offset only now and then (FrameGate). The
        // decoder looks at every frame and asks for the next one: what it accepts is always fresh.
        var stale = 0
        for (seed in 1L..3L) {
            val frames = shoot("20 ms ahead, seed $seed", seed, StationScript(retryStale = true)) { h ->
                AdversarialCamera(h.garland, h.rig.link, h.clock, offsetNs = 20 * MS, latencyNs = 80 * MS, skewNs = 0L, seed = seed)
            }
            stale += frames.count { !it.first.fresh }
            for ((s, afterLatch) in frames) {
                if (s.verdict != FrameVerdict.RETRY) {
                    assertTrue(s.fresh && afterLatch, "seed $seed: pattern ${s.patternIndex} accepted from a stale frame")
                }
            }
        }
        // on record: the limit is real, it is the decoder that holds the line there
        assertTrue(stale > 0, "no stale frame got past the rule: the limit described in FrameGate has moved")
    }

    private companion object {
        const val MS = 1_000_000L
    }
}

package io.github.vasilpahomov.lianamapper.capture

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The frame-acceptance rule against the model of review-android/framerule_sim.py: a camera with a frame period
 * of 33.3 ms, 10 ms of exposure and 25 ms of rolling-shutter skew; a unit that latches its LEDs showMs = 31 ms
 * after it got the command and whose acknowledgement arrives 2..30 ms after that. A frame is NEW when its
 * exposure started after the LEDs latched, OLD when it was read out before, MIXED otherwise.
 */
class FrameGateTest {

    private enum class Kind { OLD, MIXED, NEW }

    /** One command and the frames around it. All times in nanoseconds on the clock of the rig. */
    private class Toggle(
        val sendNs: Long,
        val ackNs: Long,
        val ledNs: Long,
        /** true exposure starts, ascending */
        val frames: List<Long>,
    )

    private class Model(
        seed: Long,
        /** what the camera adds to the true exposure start when it stamps a frame */
        val offsetNs: Long,
        val ackMinMs: Double = 2.0,
        val ackMaxMs: Double = 30.0,
    ) {
        val random = Random(seed)
        var now = 10_000 * MS

        fun toggle(): Toggle {
            now += (400 + random.nextInt(200)) * MS
            val phase = (random.nextDouble() * PERIOD).toLong()
            val unitNs = now
            val sendNs = unitNs - (random.nextDouble(1.0, 30.0) * MS).toLong()
            val ackNs = unitNs + (random.nextDouble(ackMinMs, ackMaxMs) * MS).toLong()
            val ledNs = unitNs + SHOW_MS * MS
            val frames = ArrayList<Long>()
            var k = Math.floorDiv(unitNs - 300 * MS - phase, PERIOD)
            while (true) {
                val t = phase + k * PERIOD
                if (t > unitNs + 1500 * MS) break
                if (t >= unitNs - 300 * MS) frames += t
                k++
            }
            return Toggle(sendNs, ackNs, ledNs, frames)
        }

        fun kind(t: Long, toggle: Toggle): Kind = when {
            t >= toggle.ledNs -> Kind.NEW
            t + SKEW + EXPOSURE <= toggle.ledNs -> Kind.OLD
            else -> Kind.MIXED
        }

        /** how much of the frame was collected after the LEDs latched, 0..1: what the brightness shows */
        fun change(t: Long, toggle: Toggle): Double =
            ((t + SKEW + EXPOSURE - toggle.ledNs).toDouble() / (SKEW + EXPOSURE)).coerceIn(0.0, 1.0)

        /** The frames the aiming loop looks at for a toggle: from the last one before the command to well after. */
        fun samples(toggle: Toggle, drop: (index: Int, kind: Kind) -> Boolean = { _, _ -> false }): List<ToggleSample> {
            val first = toggle.frames.indexOfLast { it <= toggle.sendNs - 40 * MS }
            val out = ArrayList<ToggleSample>()
            for (i in first until toggle.frames.size) {
                val t = toggle.frames[i]
                if (t > toggle.ledNs + 6 * PERIOD) break
                if (i > first && drop(i, kind(t, toggle))) continue
                out += ToggleSample(t + offsetNs, change(t, toggle))
            }
            return out
        }

        fun calibrate(gate: FrameGate, toggles: Int) {
            repeat(toggles) {
                val toggle = toggle()
                assertEquals(ToggleVerdict.USED, gate.learn(toggle.sendNs, toggle.ackNs, SHOW_MS, PERIOD, samples(toggle), 0.1))
            }
        }

        /** The frame the rule takes for a new command: its kind and how long after the LEDs latched it was exposed. */
        fun take(gate: FrameGate): Pair<Kind, Long> {
            val toggle = toggle()
            val t = toggle.frames.first { gate.accepts(it + offsetNs, toggle.ackNs, SHOW_MS) }
            return kind(t, toggle) to t - toggle.ledNs
        }
    }

    private class Outcome(val bad: Int, val trials: Int, val meanWaitMs: Double, val minLagMs: Double, val maxLagMs: Double)

    private fun run(offsetMs: Double, calibrations: Int = 300, toggles: Int = 8, ackMinMs: Double = 2.0, ackMaxMs: Double = 30.0): Outcome {
        var bad = 0
        var trials = 0
        var wait = 0.0
        var minLag = Double.MAX_VALUE
        var maxLag = -Double.MAX_VALUE
        repeat(calibrations) { round ->
            val model = Model(1000L + round, (offsetMs * MS).toLong(), ackMinMs, ackMaxMs)
            val gate = FrameGate()
            model.calibrate(gate, toggles)
            assertTrue(gate.calibrated)
            minLag = minOf(minLag, gate.lagNs / 1e6)
            maxLag = maxOf(maxLag, gate.lagNs / 1e6)
            repeat(40) {
                val (kind, after) = model.take(gate)
                if (kind != Kind.NEW) bad++
                wait += after / 1e6
                trials++
            }
        }
        return Outcome(bad, trials, wait / trials, minLag, maxLag)
    }

    @Test
    fun `an honest camera keeps the nominal rule`() {
        val o = run(offsetMs = 0.0)
        assertEquals(0, o.bad, "stale or mixed frames of ${o.trials}")
        assertEquals(8.0, o.minLagMs, 1e-9)
        assertEquals(8.0, o.maxLagMs, 1e-9)
        // the acknowledgement delay (16 ms on average), the guard and half a frame period
        assertTrue(o.meanWaitMs < 45.0, "mean wait ${o.meanWaitMs} ms")
    }

    @Test
    fun `an honest camera keeps the nominal rule on a slow link`() {
        val o = run(offsetMs = 0.0, ackMinMs = 30.0, ackMaxMs = 60.0)
        assertEquals(0, o.bad)
        assertEquals(8.0, o.minLagMs, 1e-9)
        assertEquals(8.0, o.maxLagMs, 1e-9)
    }

    @Test
    fun `timestamps ahead of the clock are covered after the first toggle that shows it`() {
        for (offset in listOf(500.0, 80.0, 5_000_000.0)) {
            val o = run(offsetMs = offset)
            assertEquals(0, o.bad, "offset $offset ms: stale or mixed frames of ${o.trials}")
            // never below the offset, never more than the uplink delay, a frame period and a half and the guard above
            assertTrue(o.minLagMs > offset, "offset $offset: lag ${o.minLagMs}")
            assertTrue(o.maxLagMs < offset + 30.0 + 1.5 * 33.3 + 8.0 + 1.0, "offset $offset: lag ${o.maxLagMs}")
            assertTrue(o.meanWaitMs < 100.0, "offset $offset: mean wait ${o.meanWaitMs} ms")
        }
    }

    @Test
    fun `an offset below a frame period is covered from the first toggle that catches a stale frame`() {
        // 35 ms: a pipeline that stamps the end of the readout (the skew and the exposure of the model). Only a
        // toggle whose last stale frame falls behind the rule can show it, about one in five here. Until then
        // stale frames can pass; the decoder's own check of every frame is the net under that.
        var grown = 0
        var badBefore = 0
        var trialsBefore = 0
        val rounds = 300
        repeat(rounds) { round ->
            val model = Model(2000L + round, 35 * MS)
            val gate = FrameGate()
            model.calibrate(gate, 16)
            if (gate.lagNs > 8 * MS) {
                grown++
                assertTrue(gate.lagNs > 35 * MS, "lag ${gate.lagNs / 1e6} ms")
                assertTrue(gate.lagNs < (35 + 30 + 1.5 * 33.3 + 8 + 1).toLong() * MS, "lag ${gate.lagNs / 1e6} ms")
                repeat(40) { assertEquals(Kind.NEW, model.take(gate).first) }
            } else {
                repeat(40) {
                    if (model.take(gate).first != Kind.NEW) badBefore++
                    trialsBefore++
                }
            }
        }
        assertTrue(grown > rounds * 9 / 10, "only $grown of $rounds calibrations noticed the offset in 16 toggles")
        // what the uncovered case costs, so that the number is on record: about a third of the frames
        if (trialsBefore > 0) assertTrue(badBefore > 0 && badBefore < trialsBefore * 6 / 10, "$badBefore of $trialsBefore")
    }

    @Test
    fun `timestamps behind the clock make the lag negative once a window agrees`() {
        for (offset in listOf(-500.0, -5_000_000.0)) {
            val model = Model(7, (offset * MS).toLong())
            val gate = FrameGate()
            model.calibrate(gate, 7)
            // not before the window is full: until then the rule merely waits longer than it has to
            assertEquals(8.0, gate.lagNs / 1e6, 1e-9)
            val o = run(offsetMs = offset)
            assertEquals(0, o.bad, "offset $offset ms: stale or mixed frames of ${o.trials}")
            assertTrue(o.minLagMs > offset, "offset $offset: lag ${o.minLagMs}")
            assertTrue(o.maxLagMs < offset + 30.0 + 1.5 * 33.3 + 8.0 + 1.0, "offset $offset: lag ${o.maxLagMs}")
            // without the negative lag every frame would wait for the offset
            assertTrue(o.meanWaitMs < 100.0, "offset $offset: mean wait ${o.meanWaitMs} ms")
        }
    }

    @Test
    fun `a small offset behind the clock is left alone`() {
        val o = run(offsetMs = -20.0)
        assertEquals(0, o.bad)
        assertEquals(8.0, o.maxLagMs, 1e-9)
    }

    @Test
    fun `toggles around a gap in the frame stream are ignored`() {
        val model = Model(3, 500 * MS)
        val gate = FrameGate()
        repeat(20) {
            val toggle = model.toggle()
            // the last frame of the old state never reached the capture
            val lastOld = toggle.frames.indexOfLast { model.change(it, toggle) < 0.85 }
            val samples = model.samples(toggle) { index, _ -> index == lastOld }
            assertEquals(ToggleVerdict.GAP, gate.learn(toggle.sendNs, toggle.ackNs, SHOW_MS, PERIOD, samples, 0.1))
        }
        assertEquals(0, gate.togglesUsed)
        assertEquals(8.0, gate.lagNs / 1e6, 1e-9)
        assertFalse(gate.calibrated)
    }

    @Test
    fun `a toggle with a lost and repeated command is not measured`() {
        val model = Model(4, 0)
        val gate = FrameGate()
        val toggle = model.toggle()
        val verdict = gate.learn(toggle.sendNs - 3000 * MS, toggle.ackNs, SHOW_MS, PERIOD, model.samples(toggle), 0.1)
        assertEquals(ToggleVerdict.SLOW_ACK, verdict)
        assertEquals(0, gate.togglesUsed)
    }

    @Test
    fun `toggles that cannot be measured are told apart`() {
        val gate = FrameGate()
        fun learn(vararg changes: Double): ToggleVerdict {
            val samples = changes.mapIndexed { i, c -> ToggleSample(1_000 * MS + i * PERIOD, c) }
            return gate.learn(1_000 * MS, 1_010 * MS, 1, PERIOD, samples, 24.0)
        }
        assertEquals(ToggleVerdict.NO_CONTRAST, learn(0.0, 3.0, 5.0, 4.0))
        assertEquals(ToggleVerdict.NO_CONTRAST, learn())
        assertEquals(ToggleVerdict.NO_OLD_FRAME, learn(90.0, 100.0, 100.0))
        assertEquals(ToggleVerdict.UNCONFIRMED, learn(0.0, 0.0, 100.0))
        assertEquals(ToggleVerdict.UNSTABLE, learn(0.0, 100.0, 20.0, 100.0))
        assertEquals(ToggleVerdict.USED, learn(0.0, 10.0, 100.0, 97.0))
        assertEquals(1, gate.togglesUsed)

        assertEquals(-1, gate.firstFresh(listOf(ToggleSample(0, 0.0), ToggleSample(1, 10.0)), 24.0))
        val seen = listOf(ToggleSample(0, 0.0), ToggleSample(1, 40.0), ToggleSample(2, 100.0), ToggleSample(3, 99.0))
        assertEquals(2, gate.firstFresh(seen, 24.0))
        assertTrue(gate.transitionConfirmed(seen, 24.0))
        assertFalse(gate.transitionConfirmed(seen.take(3), 24.0))
    }

    @Test
    fun `one misjudged toggle heals and cannot make the rule unsafe`() {
        // An honest camera; in one toggle a fresh frame is taken for stale (the phone swung away for a moment).
        val honest = Model(5, 0)
        val gate = FrameGate()
        honest.calibrate(gate, 8)
        val toggle = honest.toggle()
        val real = honest.samples(toggle)
        val firstNew = real.indexOfFirst { it.change >= 0.85 }
        // three frames, so that the last "stale" one is behind the rule whatever the acknowledgement delay was
        val fooled = real.mapIndexed { i, s -> if (i in firstNew..firstNew + 2) ToggleSample(s.timestampNs, 0.0) else s }
        assertEquals(ToggleVerdict.USED, gate.learn(toggle.sendNs, toggle.ackNs, SHOW_MS, PERIOD, fooled, 0.1))
        val grown = gate.lagNs
        assertTrue(grown > 8 * MS, "the lag must grow when a frame behind the rule looks stale")
        // the rule is merely slower now, and comes back to within a frame period of what the toggles justify
        honest.calibrate(gate, 8)
        assertTrue(gate.lagNs <= grown)
        assertTrue(gate.lagNs < (8 + 30 + 1.5 * 33.3 + 1).toLong() * MS, "lag ${gate.lagNs / 1e6} ms after healing")
        repeat(2000) { assertEquals(Kind.NEW, honest.take(gate).first) }

        // A camera half a second ahead; in one toggle a stale frame is taken for fresh.
        val ahead = Model(6, 500 * MS)
        val learned = FrameGate()
        ahead.calibrate(learned, 8)
        val before = learned.lagNs
        val other = ahead.toggle()
        val early = ahead.samples(other).let { samples ->
            val j = samples.indexOfFirst { it.change >= 0.85 }
            samples.mapIndexed { i, s -> if (i >= j - 2) ToggleSample(s.timestampNs, 1.0) else s }
        }
        assertEquals(ToggleVerdict.USED, learned.learn(other.sendNs, other.ackNs, SHOW_MS, PERIOD, early, 0.1))
        assertTrue(learned.lagNs > 500 * MS && learned.lagNs <= before, "lag ${learned.lagNs / 1e6} ms, was ${before / 1e6}")
        repeat(2000) { assertEquals(Kind.NEW, ahead.take(learned).first) }
        ahead.calibrate(learned, 7)
        assertTrue(learned.lagNs > 500 * MS, "lag ${learned.lagNs / 1e6} ms")
        repeat(2000) { assertEquals(Kind.NEW, ahead.take(learned).first) }
    }

    @Test
    fun `the threshold is the acknowledgement plus showMs plus the lag`() {
        val gate = FrameGate(FrameGate.Options(guardNs = 5 * MS))
        assertEquals(1_000 * MS + 31 * MS + 5 * MS, gate.thresholdNs(1_000 * MS, 31))
        assertFalse(gate.accepts(1_036 * MS, 1_000 * MS, 31))
        assertTrue(gate.accepts(1_036 * MS + 1, 1_000 * MS, 31))
        gate.reset()
        assertEquals(5 * MS, gate.lagNs)
    }

    private companion object {
        const val MS = 1_000_000L
        const val PERIOD = 33_300_000L
        const val EXPOSURE = 10 * MS
        const val SKEW = 25 * MS
        const val SHOW_MS = 31
    }
}

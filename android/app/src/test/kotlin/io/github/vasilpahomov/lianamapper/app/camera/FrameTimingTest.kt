package io.github.vasilpahomov.lianamapper.app.camera

import kotlin.test.Test
import kotlin.test.assertEquals

class FrameTimingTest {
    private val ms = 1_000_000L
    private val s = 1_000_000_000L

    @Test
    fun `timestamps of a REALTIME camera are taken as they are`() {
        val aligner = TimestampAligner(realtimeSource = true)
        // the phone has slept for an hour: the uptime clock is far behind the clock of the rig
        val rigNow = 5000 * s
        val uptimeNow = 1400 * s
        val exposed = rigNow - 70 * ms
        assertEquals(exposed, aligner.toRig(exposed, rigNow, uptimeNow))
        assertEquals(TimestampBase.REALTIME, aligner.base)
        assertEquals(0L, aligner.offsetNs)
        assertEquals(0, aligner.rebases)
    }

    @Test
    fun `timestamps of an UNKNOWN source are moved from the uptime clock to the clock of the rig`() {
        val aligner = TimestampAligner(realtimeSource = false)
        val rigNow = 5000 * s
        val uptimeNow = 1400 * s
        val exposedUptime = uptimeNow - 70 * ms
        assertEquals(rigNow - 70 * ms, aligner.toRig(exposedUptime, rigNow, uptimeNow))
        assertEquals(TimestampBase.UPTIME, aligner.base)
        assertEquals(3600 * s, aligner.offsetNs)

        // the offset is fixed by the first frame: later frames keep their distances exactly
        val next = aligner.toRig(exposedUptime + 33 * ms, rigNow + 40 * ms, uptimeNow + 40 * ms)
        assertEquals(rigNow - 70 * ms + 33 * ms, next)
        assertEquals(0, aligner.rebases)
    }

    @Test
    fun `timestamps that fit neither clock are anchored to the arrival of the frame`() {
        val aligner = TimestampAligner(realtimeSource = true)
        val rigNow = 5000 * s
        // counted from the start of the camera, say
        val first = aligner.toRig(2 * s, rigNow, rigNow)
        assertEquals(rigNow - TimestampAligner.ASSUMED_LAG_NS, first)
        assertEquals(TimestampBase.ARRIVAL, aligner.base)
        assertEquals(1, aligner.rebases)

        // from then on the differences between frames are those of the camera
        val second = aligner.toRig(2 * s + 33 * ms, rigNow + 35 * ms, rigNow + 35 * ms)
        assertEquals(first + 33 * ms, second)
        assertEquals(1, aligner.rebases)
    }

    @Test
    fun `an exposure in the future is not believed either`() {
        val aligner = TimestampAligner(realtimeSource = true)
        val rigNow = 5000 * s
        val stamped = rigNow + 3 * s
        assertEquals(rigNow - TimestampAligner.ASSUMED_LAG_NS, aligner.toRig(stamped, rigNow, rigNow))
        assertEquals(TimestampBase.ARRIVAL, aligner.base)
    }

    @Test
    fun `the frame period is nominal until frames have been seen, then the median of their distances`() {
        val estimator = FramePeriodEstimator()
        assertEquals(FramePeriodEstimator.NOMINAL_PERIOD_NS, estimator.periodNs)
        var t = 100 * s
        // a camera that runs at 25 frames a second whatever was asked
        repeat(10) {
            estimator.add(t)
            t += 40 * ms
        }
        assertEquals(40 * ms, estimator.periodNs)
        assertEquals(0, estimator.gaps)
    }

    @Test
    fun `dropped frames are counted and do not change the period`() {
        val estimator = FramePeriodEstimator()
        var t = 0L
        repeat(20) { i ->
            estimator.add(t)
            // every fifth frame is lost
            t += if (i % 5 == 4) 66 * ms else 33 * ms
        }
        assertEquals(33 * ms, estimator.periodNs)
        assertEquals(3, estimator.gaps)
    }

    @Test
    fun `a restarted camera does not count as a frame period`() {
        val estimator = FramePeriodEstimator()
        var t = 50 * s
        repeat(8) {
            estimator.add(t)
            t += 33 * ms
        }
        // reopened: its timestamps start somewhere else
        t = 10 * s
        repeat(3) {
            estimator.add(t)
            t += 33 * ms
        }
        assertEquals(FramePeriodEstimator.NOMINAL_PERIOD_NS, estimator.periodNs, "too few frames since the restart")
        repeat(5) {
            estimator.add(t)
            t += 33 * ms
        }
        assertEquals(33 * ms, estimator.periodNs)

        estimator.reset()
        assertEquals(FramePeriodEstimator.NOMINAL_PERIOD_NS, estimator.periodNs)
        assertEquals(0, estimator.gaps)
    }
}

package io.github.vasilpahomov.lianamapper.app.camera

/** What the timestamps of the camera frames are counted from. */
enum class TimestampBase {
    /** the camera stamps frames with SystemClock.elapsedRealtimeNanos(): directly comparable with the clock of the rig */
    REALTIME,

    /**
     * SENSOR_INFO_TIMESTAMP_SOURCE is UNKNOWN: the timestamps are "roughly" in the base of
     * SystemClock.uptimeMillis() and were shifted by the difference of the two clocks
     */
    UPTIME,

    /**
     * The timestamps fit neither clock; they were shifted so that a frame reaches the analyzer a nominal
     * pipeline delay after its exposure. Only differences between frames can be trusted.
     */
    ARRIVAL,
}

/**
 * Puts camera timestamps on the clock of the rig (elapsedRealtimeNanos).
 *
 * Whatever the base, the result differs from the true start of the exposure by a constant at most, which is
 * what the latency calibration of the capture needs; with [TimestampBase.REALTIME] the constant is zero.
 *
 * @param realtimeSource SENSOR_INFO_TIMESTAMP_SOURCE of the camera is REALTIME
 */
class TimestampAligner(private val realtimeSource: Boolean) {
    private var initialised = false

    /** what is added to a camera timestamp; 0 until the first frame */
    @get:Synchronized
    var offsetNs: Long = 0L
        private set

    @get:Synchronized
    var base: TimestampBase = if (realtimeSource) TimestampBase.REALTIME else TimestampBase.UPTIME
        private set

    /** how many times the offset had to be re-anchored to the arrival of a frame */
    @get:Synchronized
    var rebases: Int = 0
        private set

    /**
     * The timestamp of a frame on the clock of the rig.
     *
     * @param cameraNs the timestamp of the frame as the camera gives it
     * @param arrivalRigNs the clock of the rig when the frame reached the analyzer
     * @param uptimeNowNs System.nanoTime() at the same moment (the uptime clock, which stops in deep sleep)
     */
    @Synchronized
    fun toRig(cameraNs: Long, arrivalRigNs: Long, uptimeNowNs: Long): Long {
        if (!initialised) {
            initialised = true
            // The two clocks differ by the time the device has spent in deep sleep, which does not grow while
            // the camera runs.
            offsetNs = if (realtimeSource) 0L else arrivalRigNs - uptimeNowNs
        }
        val lag = arrivalRigNs - (cameraNs + offsetNs)
        if (lag < -FUTURE_TOLERANCE_NS || lag > MAX_LAG_NS) {
            // An exposure cannot start after its frame has arrived, nor seconds before: this camera counts from
            // something else. Without this a caller waiting for "a frame later than now" would wait for ever or
            // be served stale frames.
            offsetNs = arrivalRigNs - ASSUMED_LAG_NS - cameraNs
            base = TimestampBase.ARRIVAL
            rebases++
        }
        return cameraNs + offsetNs
    }

    companion object {
        const val FUTURE_TOLERANCE_NS = 5_000_000L
        const val MAX_LAG_NS = 2_000_000_000L

        /** a typical delay from the start of an exposure to the analyzer: about two and a half frames */
        const val ASSUMED_LAG_NS = 80_000_000L
    }
}

/**
 * The time between frames as the camera really delivers them: the median of the recent differences of the
 * timestamps, so that an occasional dropped frame does not count.
 */
class FramePeriodEstimator(private val nominalNs: Long = NOMINAL_PERIOD_NS, private val window: Int = 15) {
    private val deltas = ArrayDeque<Long>()
    private var last = Long.MIN_VALUE

    /** frames that came more than one and a half periods after their predecessor: the camera or the analyzer dropped some */
    @get:Synchronized
    var gaps: Int = 0
        private set

    @Synchronized
    fun add(timestampNs: Long) {
        val previous = last
        last = timestampNs
        if (previous == Long.MIN_VALUE) return
        val delta = timestampNs - previous
        // a restarted camera or a re-anchored clock: not a frame period
        if (delta <= 0 || delta > MAX_PERIOD_NS) {
            deltas.clear()
            return
        }
        if (delta > periodNs + periodNs / 2) gaps++
        deltas.addLast(delta)
        if (deltas.size > window) deltas.removeFirst()
    }

    /** [nominalNs] until enough frames have been seen */
    val periodNs: Long
        @Synchronized get() {
            if (deltas.size < MIN_SAMPLES) return nominalNs
            val sorted = deltas.sorted()
            return sorted[sorted.size / 2]
        }

    @Synchronized
    fun reset() {
        deltas.clear()
        last = Long.MIN_VALUE
        gaps = 0
    }

    companion object {
        /** 30 frames a second */
        const val NOMINAL_PERIOD_NS = 33_333_333L
        private const val MIN_SAMPLES = 5
        private const val MAX_PERIOD_NS = 1_000_000_000L
    }
}

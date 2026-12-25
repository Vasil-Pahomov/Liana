package io.github.vasilpahomov.lianamapper.capture

/**
 * One camera frame around an ALL/NONE toggle: its timestamp and how far its picture has moved from the state
 * before the toggle towards the state after it ([change] is in any unit, 0 = the old state; the largest value
 * of a toggle is taken for "the new state has settled").
 */
class ToggleSample(val timestampNs: Long, val change: Double)

/** What [FrameGate.learn] did with a toggle. */
enum class ToggleVerdict {
    /** the toggle was measured and the lag reconsidered */
    USED,

    /** the camera did not see the garland change (not in the frame, the room too bright, the lens covered) */
    NO_CONTRAST,

    /** no frame of the old state before the first frame of the new one: nothing to measure between */
    NO_OLD_FRAME,

    /** the new state was seen in the last frame only: it may not have settled */
    UNCONFIRMED,

    /** the picture went back after it had changed (the phone was moving) */
    UNSTABLE,

    /** a frame is missing between the last old and the first new frame: the toggle is ignored */
    GAP,

    /** the acknowledgement took so long (a lost command that was sent again) that it says little about when the LEDs changed */
    SLOW_ACK,
}

/**
 * Decides which camera frame belongs to a pattern (docs/mapping.md, sections 5.2 and 5.3).
 *
 * The rule: after the unit acknowledged a pattern at `ack`, the frame to use is the first one whose timestamp
 * is later than `ack + showMs + lag`. With honest timestamps (start of exposure, on the clock of the rig) the
 * rule is exact with no lag at all, so [lagNs] starts at a small guard and stays there.
 *
 * The lag is learned from the ALL/NONE toggles of the aiming phase, for the cameras that are not honest. Two
 * numbers are taken from a toggle:
 *  - `x`, the timestamp of the last frame that still showed the old state, minus `ack + showMs`. When
 *    `x > lag`, a frame that passes the rule is stale: the timestamps run ahead of the clock (a constant
 *    offset, or a pipeline that stamps frames late).
 *  - `z`, the timestamp of the first frame that showed the new state, minus `send + showMs`. The LEDs cannot
 *    have changed before the command was sent, so `z` is an upper bound of the offset of the timestamps: a rule
 *    with `lag = z + guard` passes fresh frames only. In terms of the stale frame, `z` is `x` plus one frame
 *    period (the next frame) plus the round trip of the command (when in it the unit acted is not known).
 *
 * A stale frame that passes the rule makes the lag grow to `z + guard` at once. A lag that is more than a
 * frame period above the largest `z` of a full window of toggles shrinks to that: this heals a misjudged toggle
 * (the phone swung away), and it follows a camera whose timestamps run behind the clock, where the lag becomes
 * negative - otherwise every pattern would wait for the offset. The largest `z` of the window decides, so a
 * toggle that was judged fresh too early cannot make the rule unsafe: all of them would have to err alike.
 *
 * What this cannot see: timestamps that run ahead by less than a frame period are noticed only when a toggle
 * happens to catch a stale frame behind the rule. Until then such a frame can reach the decoder, which checks
 * every frame against the pattern it expects and asks for another one.
 *
 * Pure and single-threaded apart from [lagNs] and [togglesUsed], which may be read from anywhere.
 */
class FrameGate(val options: Options = Options()) {

    data class Options(
        /** the lag of an honest camera, and the margin added to a learned one */
        val guardNs: Long = 8_000_000L,
        /** toggles that have to agree before the lag shrinks; also the number that makes it [calibrated] */
        val window: Int = 8,
        /** a frame shows the new state when its change reached this share of the settled change */
        val freshShare: Double = 0.85,
        /** consecutive frames further apart than this many frame periods have a gap between them */
        val maxGapPeriods: Double = 1.5,
        /** toggles whose command took longer than this from sending to acknowledgement are not measured */
        val maxRoundTripNs: Long = 250_000_000L,
    )

    init {
        require(options.window >= 1 && options.guardNs >= 0 && options.freshShare > 0.0 && options.freshShare <= 1.0) {
            "bad options $options"
        }
    }

    /** the `z` of the last [Options.window] toggles */
    private val recent = ArrayDeque<Long>()

    /** Added to `ack + showMs`; negative when the camera timestamps run behind the clock. */
    @Volatile
    var lagNs: Long = options.guardNs
        private set

    /** Toggles that could be measured so far. */
    @Volatile
    var togglesUsed: Int = 0
        private set

    /** Enough toggles were measured to trust [lagNs] in both directions. */
    val calibrated: Boolean get() = togglesUsed >= options.window

    /** A frame is usable for a pattern acknowledged at [ackNs] when its timestamp is later than this. */
    fun thresholdNs(ackNs: Long, showMs: Int): Long = ackNs + showMs * NS_PER_MS + lagNs

    fun accepts(frameTimestampNs: Long, ackNs: Long, showMs: Int): Boolean =
        frameTimestampNs > thresholdNs(ackNs, showMs)

    /** Index of the first sample that shows the new state, -1 when the garland was not seen to change. */
    fun firstFresh(samples: List<ToggleSample>, minChange: Double): Int {
        var settled = 0.0
        for (s in samples) if (s.change > settled) settled = s.change
        if (settled <= 0.0 || settled < minChange) return -1
        val limit = options.freshShare * settled
        return samples.indexOfFirst { it.change >= limit }
    }

    /** The new state was seen and a later frame confirmed it: the toggle is over as far as the camera goes. */
    fun transitionConfirmed(samples: List<ToggleSample>, minChange: Double): Boolean {
        val j = firstFresh(samples, minChange)
        return j in 1 until samples.lastIndex
    }

    /**
     * Takes one toggle into account. [samples] are consecutive frames of the stream in order: the last one from
     * before the command was sent (the old state), then every frame up to at least one after the first that
     * shows the new state. [sendNs] and [ackNs] are the times the command was sent and acknowledged on the clock
     * of the rig, [framePeriodNs] the time between frames of the stream now. Changes below [minChange] are noise.
     */
    fun learn(
        sendNs: Long,
        ackNs: Long,
        showMs: Int,
        framePeriodNs: Long,
        samples: List<ToggleSample>,
        minChange: Double,
    ): ToggleVerdict {
        require(framePeriodNs > 0) { "frame period $framePeriodNs" }
        val j = firstFresh(samples, minChange)
        if (j < 0) return ToggleVerdict.NO_CONTRAST
        if (j == 0) return ToggleVerdict.NO_OLD_FRAME
        if (j == samples.lastIndex) return ToggleVerdict.UNCONFIRMED
        val limit = options.freshShare * samples.maxOf { it.change }
        for (k in j + 1..samples.lastIndex) if (samples[k].change < limit) return ToggleVerdict.UNSTABLE
        val step = samples[j].timestampNs - samples[j - 1].timestampNs
        // Without the frame in between, the first fresh frame seen is not the first there was.
        if (step <= 0 || step > options.maxGapPeriods * framePeriodNs) return ToggleVerdict.GAP
        if (ackNs - sendNs > options.maxRoundTripNs) return ToggleVerdict.SLOW_ACK

        val shownNs = showMs * NS_PER_MS
        val x = samples[j - 1].timestampNs - (ackNs + shownNs)
        val z = samples[j].timestampNs - (sendNs + shownNs)
        recent.addLast(z)
        if (recent.size > options.window) recent.removeFirst()
        togglesUsed++

        val lag = lagNs
        if (x > lag) {
            lagNs = z + options.guardNs
        } else if (recent.size >= options.window) {
            val justified = recent.max() + options.guardNs
            if (lag - justified > framePeriodNs) lagNs = justified
        }
        return ToggleVerdict.USED
    }

    /** Forgets everything (another camera, another stream configuration). */
    fun reset() {
        recent.clear()
        togglesUsed = 0
        lagNs = options.guardNs
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
    }
}

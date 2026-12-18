package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.AimHint
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.PreviewAnalyzer
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import io.github.vasilpahomov.lianamapper.base.rig.FrameSource
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The aiming phase: blinks the garland ALL / NONE, analyses every pair for the preview and the LED level, and
 * measures the frame timing on every toggle (docs/mapping.md, section 5.2).
 *
 * Every frame of the camera stream is looked at, also while a command is on its way: the timing calibration
 * needs the last frame of the old state and the first of the new one without a gap between them. The frame
 * handed to the analyzer is the last one of each half-blink, the one with the most time to have settled; a pair
 * that cannot be trusted to show ALL and NONE (see [trustworthy]) is not analysed at all.
 */
internal class AimingLoop(
    private val link: MapperLink,
    private val clock: MapperClock,
    private val frames: FrameSource,
    private val analyzer: PreviewAnalyzer,
    private val gate: FrameGate,
    private val worker: CoroutineDispatcher,
    private val config: CaptureConfig,
    private val params: MappingParams,
    private val host: Host,
    private val log: CaptureLog = CaptureLog.NONE,
) {
    interface Host {
        /** the level of the next blink and the highest level allowed */
        fun level(): Int

        fun levelCap(): Int

        /** What the camera looks at, as a number that changes when the view jumps; asked when a pair begins. */
        fun view(): Int

        /**
         * A pair taken at [level] was analysed; [exposureStep] is the exposure step it led to, 0 for none; [view]
         * is what [Host.view] said when the pair began.
         */
        fun onPreview(stats: PreviewStats, level: Int, exposureStep: Int, view: Int)

        /** A toggle is over: the lag and the round trip may have changed. */
        fun onTiming()

        fun onNotice(notice: CaptureNotice)
    }

    private var lastTimestampNs = Long.MIN_VALUE
    private var lastSignature: FrameSignature? = null

    /** the picture changed during the previous half-blink: a change is worth waiting for in this one */
    private var changeSeenLately = false

    /** toggles not to learn from: the exposure changed, so brightness changes are not the garland's alone */
    private var skipLearning = 0

    /** analysed pairs in a row that found the spots too faint at the level cap */
    private var dimPairs = 0

    // the log: what the last line said, when it was written, and the pairs not analysed since
    private var logKey = ""
    private var logAtNs = Long.MIN_VALUE
    private var untrusted = 0

    suspend fun run(): Nothing {
        val all = LedPattern.all(params.ledCount)
        val none = LedPattern.none(params.ledCount)
        var primed = false
        while (true) {
            try {
                if (!primed) {
                    // One dark half-blink first: the camera gets a picture of the old state to compare the
                    // first ALL with, whatever the garland was showing before.
                    half(none, 0, -1)?.let { frames.recycle(it.frame) }
                    primed = true
                }
                val level = host.level()
                val cap = host.levelCap()
                val view = host.view()
                val lit = half(all, level, +1)
                val dark = try {
                    half(none, level, -1)
                } catch (e: Throwable) {
                    lit?.let { frames.recycle(it.frame) }
                    throw e
                }
                if (lit != null && dark != null && trustworthy(lit, dark)) {
                    analyse(lit.frame, dark.frame, level, cap, view)
                } else {
                    untrusted++
                    traceUntrusted(stalled = lit == null || dark == null)
                    lit?.let { frames.recycle(it.frame) }
                    dark?.let { frames.recycle(it.frame) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MapperLinkException) {
                throw e
            } catch (e: Throwable) {
                // A camera that throws or an analyzer that chokes on a frame must not end the session: the unit
                // would drop out of the mapping mode. Say so and go on blinking.
                lastSignature = null
                changeSeenLately = false
                primed = false
                host.onNotice(CaptureNotice.CameraError(e.toString()))
                delay(ERROR_PAUSE_MS)
            }
        }
    }

    /**
     * The last frame of a half-blink. [settled]: it can be taken to show what was sent - the change was seen and
     * confirmed, or the frame passed the rule without being the first to show the change, or nothing changed in
     * front of the camera at all (the garland is not in the picture: the analyzer is the one to say so).
     * [changed]: something changed in front of the camera during the half.
     */
    private class Half(val frame: LumaFrame, val signature: FrameSignature, val settled: Boolean, val changed: Boolean)

    /**
     * Whether a pair can tell the analyzer anything. Until the timing is learned, a camera whose timestamps run
     * ahead hands out frames of the previous state that pass the rule; such a pair shows NONE as "all" and ALL
     * as "none", and an analyzer that finds no spots in it would raise the level for nothing.
     *
     * "Nothing changed" settles a half only when the garland is not seen at all. A half that merely ended before
     * a slow pipeline showed the change looks the same, so once either half saw the garland change, the pair has
     * to show it: the frame of NONE darker than the frame of ALL. Otherwise both may be pictures of one state.
     */
    private fun trustworthy(lit: Half, dark: Half): Boolean {
        if (!lit.settled || !dark.settled) return false
        val darker = lit.signature.change(dark.signature, -1)
        val brighter = lit.signature.change(dark.signature, +1)
        if (lit.changed || dark.changed) return darker >= FrameSignature.MIN_CHANGE && brighter <= darker
        return brighter < FrameSignature.MIN_CHANGE || brighter <= darker
    }

    /** Shows [mask], follows the camera stream until the change has been seen (or cannot be), returns the last frame. */
    private suspend fun half(mask: ByteArray, level: Int, direction: Int): Half? = coroutineScope {
        val reference = lastSignature
        val samples = ArrayList<ToggleSample>()
        if (reference != null) samples += ToggleSample(lastTimestampNs, 0.0)
        val firstNew = samples.size
        // Blinking stays brisk while the camera sees nothing change (the garland is not in the picture yet).
        // Once it does, a half-blink waits for the change: a slow camera pipeline shows it late, and a frame
        // that passes the rule before the change is seen is exactly what the calibration has to find.
        val patienceMs = if (reference != null && changeSeenLately) config.transitionWaitMs else config.blinkHalfPeriodMs
        val sendNs = clock.nowNs()
        // The command travels while frames keep coming; its failure cancels this scope and surfaces from it.
        val command = async { link.frame(mask, level) }
        var ackNs = NOT_YET
        var checked = firstNew
        var passed = false
        var changed = false
        var kept: LumaFrame? = null
        var keptSignature: FrameSignature? = null
        try {
            while (true) {
                val frame = withTimeoutOrNull(config.frameTimeoutMs) { frames.frameAfter(lastTimestampNs) }
                if (frame == null) {
                    command.await()
                    lastSignature = null
                    changeSeenLately = false
                    host.onNotice(CaptureNotice.CameraStalled)
                    kept?.let(frames::recycle)
                    return@coroutineScope null
                }
                kept?.let(frames::recycle)
                kept = frame
                val signature = withContext(worker) { FrameSignature.of(frame) }
                keptSignature = signature
                samples += ToggleSample(frame.timestampNs, reference?.change(signature, direction) ?: 0.0)
                if (reference != null && reference.difference(signature) >= FrameSignature.MIN_CHANGE) changed = true
                lastSignature = signature
                lastTimestampNs = frame.timestampNs

                if (ackNs == NOT_YET && command.isCompleted) ackNs = command.await()
                if (ackNs == NOT_YET) continue
                while (checked < samples.size) {
                    if (gate.accepts(samples[checked].timestampNs, ackNs, params.showMs)) passed = true
                    checked++
                }
                val elapsedMs = (clock.nowNs() - ackNs) / NS_PER_MS
                if (elapsedMs < config.blinkHalfPeriodMs) continue
                if (gate.transitionConfirmed(samples, FrameSignature.MIN_CHANGE)) break
                if (passed && elapsedMs >= patienceMs) break
                // A camera whose timestamps run far behind the clock passes nothing until that is learned.
                if (elapsedMs >= config.transitionWaitMs + config.blinkHalfPeriodMs) break
            }
        } catch (e: Throwable) {
            kept?.let(frames::recycle)
            throw e
        }
        changeSeenLately = changed
        if (skipLearning > 0) {
            skipLearning--
        } else if (reference != null) {
            gate.learn(sendNs, ackNs, params.showMs, frames.framePeriodNs, samples, FrameSignature.MIN_CHANGE)
        }
        host.onTiming()
        val last = checkNotNull(kept)
        // Judged by the rule as it stands after this toggle: it may just have learned that the frame was stale.
        // A frame that is the first to show the change may have caught it half way (a rolling shutter, an exposure
        // across the moment the LEDs latched); only a later frame confirms it, whatever the rule says - before the
        // timing is learned the rule passes such frames from a camera whose timestamps run ahead.
        val caughtChanging = gate.firstFresh(samples, FrameSignature.MIN_CHANGE) == samples.lastIndex
        val settled = !changed || gate.transitionConfirmed(samples, FrameSignature.MIN_CHANGE) ||
            (!caughtChanging && gate.accepts(last.timestampNs, ackNs, params.showMs))
        Half(last, checkNotNull(keptSignature), settled, changed)
    }

    private suspend fun analyse(lit: LumaFrame, dark: LumaFrame, level: Int, cap: Int, view: Int) {
        val stats = try {
            withContext(worker) { analyzer.analyze(lit, dark, params.ledCount, level, cap) }
        } finally {
            frames.recycle(lit)
            frames.recycle(dark)
        }
        var step = exposureStep(stats, level, cap)
        val asked = step
        if (step != 0) {
            if (frames.stepExposure(step)) {
                skipLearning = 2
                host.onNotice(CaptureNotice.ExposureStepped(step))
            } else {
                step = 0
            }
        }
        trace(stats, level, cap, asked, step)
        host.onPreview(stats, level, step, view)
    }

    /**
     * The exposure step this pair calls for: +1 brighter, -1 darker, 0 none (docs/mapping.md, section 5.2).
     *
     * The level is the first knob: it brightens the LEDs and nothing else. The exposure brightens the room as
     * much as the LEDs, so it is raised only when the level is at its limit and the spots were too faint twice
     * in a row (a median that sits at the edge of the band dips under it now and then), and never while the
     * frame without the LEDs already shows the room. It is lowered at once when the spots clip at level 1, and
     * also, whatever the level, when the room shows: the exposure that was added for faint LEDs must not stay
     * once it lights up the background, or the LEDs are found among false spots.
     */
    private fun exposureStep(stats: PreviewStats, level: Int, cap: Int): Int {
        val background = stats.backgroundLevel
        val dimAtCap = level >= cap && AimHint.TOO_DIM in stats.hints
        dimPairs = if (dimAtCap) dimPairs + 1 else 0
        return when {
            background > BACKGROUND_STEP_DOWN_LUMA -> -1
            level <= 1 && AimHint.TOO_BRIGHT in stats.hints -> -1
            dimAtCap && dimPairs >= DIM_PAIRS_TO_STEP_UP && background < BACKGROUND_STEP_UP_LUMA -> {
                dimPairs = 0
                +1
            }
            else -> 0
        }
    }

    /**
     * A line when the picture of the aim changed or the exposure was stepped, and every few seconds while neither
     * happens. A step asked for and not taken (the end of the ladder, a setting the camera refused lately) is asked
     * for again on every pair while it lasts: that alone is no change. Pairs that cannot be analysed have their own
     * line, see [traceUntrusted].
     */
    private fun trace(stats: PreviewStats, level: Int, cap: Int, asked: Int, step: Int) {
        val nowNs = clock.nowNs()
        val key = "$level/$cap ${stats.suggestedLevel} ${stats.hints} $asked $step"
        if (key == logKey && step == 0 && logAtNs != Long.MIN_VALUE && nowNs - logAtNs < LOG_HEARTBEAT_NS) return
        logKey = key
        logAtNs = nowNs
        val exposure = if (asked == 0) "" else " exposure step $asked " + if (step != 0) "taken" else "not taken"
        val meta = frames.meta
        log.line(
            "aim level $level/$cap ${CaptureLog.preview(stats)}$exposure" +
                " camera ${CaptureLog.num(meta.exposureNs / 1e6)} ms ISO ${meta.iso} untrusted pairs $untrusted",
        )
        untrusted = 0
    }

    /**
     * A line every few seconds while no pair can be analysed (the camera gave no frame in time, the timing is not
     * learned yet, the hand moved the picture); the next pair that is analysed always writes one, marking the way
     * back.
     */
    private fun traceUntrusted(stalled: Boolean) {
        val nowNs = clock.nowNs()
        if (logAtNs != Long.MIN_VALUE && nowNs - logAtNs < LOG_HEARTBEAT_NS) return
        logKey = ""
        logAtNs = nowNs
        log.line("aim no pair analysed: untrusted pairs $untrusted" + if (stalled) ", the camera gave no frame in time" else "")
        untrusted = 0
    }

    private companion object {
        const val NOT_YET = Long.MIN_VALUE
        const val NS_PER_MS = 1_000_000L
        const val ERROR_PAUSE_MS = 1000L
        const val LOG_HEARTBEAT_NS = 3_000_000_000L

        /** pairs in a row too faint at the level cap before the exposure is raised */
        const val DIM_PAIRS_TO_STEP_UP = 2

        /**
         * Median luma of the frame without the LEDs: below [BACKGROUND_STEP_UP_LUMA] the exposure may be raised,
         * above [BACKGROUND_STEP_DOWN_LUMA] it is lowered. A step doubles the light, which takes a luma of 16 to
         * about 26 and one of 48 down to about 32 (sRGB): neither step leads straight to the other.
         */
        const val BACKGROUND_STEP_UP_LUMA = 16.0
        const val BACKGROUND_STEP_DOWN_LUMA = 48.0
    }
}

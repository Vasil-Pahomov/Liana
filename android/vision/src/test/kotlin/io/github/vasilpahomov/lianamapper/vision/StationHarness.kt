package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.math.Vec2
import io.github.vasilpahomov.lianamapper.base.model.DecodeOptions
import io.github.vasilpahomov.lianamapper.base.model.FrameFeedback
import io.github.vasilpahomov.lianamapper.base.model.FrameVerdict
import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulator
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.SimOptions
import io.github.vasilpahomov.lianamapper.base.model.SimStation
import io.github.vasilpahomov.lianamapper.base.model.StationDecodeResult
import kotlin.math.sqrt

/** The simulator with its internals, for the ground truth of the tests. */
internal fun garland(options: SimOptions): SyntheticGarland = DefaultGarlandSimulatorFactory().create(options) as SyntheticGarland

/**
 * The image model of the review the decoder was specified against: LEDs of very different brightness, each with
 * a patch of light beside it (the branch or the wall it shines on).
 */
internal fun roughGarland(options: SimOptions, glowShare: Double = 0.015): SyntheticGarland =
    SyntheticGarland(options, SimImperfections(brightnessSpread = 0.6, glowShare = glowShare, glowSigmaPx = 10.0, glowOffsetPx = 8.0))

/** How far the hand moved the picture between two camera frames of a station: the visible LEDs, one by one. */
private fun motions(sim: SyntheticGarland, station: SimStation, fromFrame: Int, toFrame: Int): List<Vec2> =
    (0 until sim.ledCount).filter { sim.visible(it, station) }.mapNotNull { led ->
        val from = sim.imagePosition(led, station, fromFrame)
        val to = sim.imagePosition(led, station, toFrame)
        if (from == null || to == null) null else to - from
    }

/** Median over the visible LEDs of the distance the hand moved them between two camera frames, pixels. */
internal fun medianMotion(sim: SyntheticGarland, station: SimStation, fromFrame: Int, toFrame: Int): Double {
    val moved = motions(sim, station, fromFrame, toFrame).map { it.norm }.sorted()
    return if (moved.isEmpty()) 0.0 else moved[moved.size / 2]
}

/** How far the hand moved the middle of the visible LEDs between two camera frames, pixels. */
internal fun centroidMotion(sim: SyntheticGarland, station: SimStation, fromFrame: Int, toFrame: Int): Double {
    val moved = motions(sim, station, fromFrame, toFrame)
    if (moved.isEmpty()) return 0.0
    return Vec2(moved.sumOf { it.x } / moved.size, moved.sumOf { it.y } / moved.size).norm
}

/**
 * One station shot on the simulator exactly as the KDoc of StationDecoder prescribes. Camera frames are numbered
 * from 0 in the order they are taken, retries included.
 */
internal class StationRun(
    private val sim: SyntheticGarland,
    private val station: SimStation,
    private val level: Int,
    private val options: DecodeOptions = DecodeOptions(),
    /** positions in the sequence whose first camera frames still show the pattern before */
    private val staleAt: Set<Int> = emptySet(),
    /** how many camera frames are stale at each of those positions */
    private val staleFrames: Int = 1,
    /** a camera this many frames late after every pattern sent, a pattern sent again included */
    private val lateFrames: Int = 0,
    /** what happens to a frame between the camera and the decoder; gets the pattern the frame really shows */
    private val alter: ((LumaFrame, LedPattern) -> LumaFrame)? = null,
) {
    var framesTaken = 0
        private set

    /** camera frame that became the reference (the accepted first ALL); -1 when there was none */
    var referenceFrame = -1
        private set
    val feedback = ArrayList<FrameFeedback>()
    val submitNanos = ArrayList<Long>()
    lateinit var result: StationDecodeResult
        private set

    val retries: Int get() = feedback.count { it.verdict == FrameVerdict.RETRY }
    val aborted: Boolean get() = feedback.lastOrNull()?.verdict == FrameVerdict.ABORTED

    fun run(): StationRun {
        val decoder = DefaultStationDecoderFactory().create(sim.ledCount, options)
        val plan = CodingPlan(sim.ledCount)
        val pendingStale = staleAt.associateWith { staleFrames }.toMutableMap()
        // what the garland showed before the pattern now sent: a stale frame shows it
        var before: LedPattern? = null
        while (true) {
            val pattern = decoder.currentPattern() ?: break
            val position = decoder.framesDone
            var late = lateFrames
            do {
                // the camera delivers a frame that was exposed before the LEDs changed
                val left = pendingStale[position] ?: 0
                if (left > 0) pendingStale[position] = left - 1
                val stale = position > 0 && (left > 0 || late-- > 0)
                val shown = if (stale) before ?: plan.patterns[position - 1] else pattern
                var frame = sim.render(shown.mask, level, station, framesTaken)
                alter?.let { frame = it(frame, shown) }
                val start = System.nanoTime()
                val answer = decoder.submit(frame)
                submitNanos += System.nanoTime() - start
                if (position == 1 && answer.verdict == FrameVerdict.ACCEPTED) referenceFrame = framesTaken
                framesTaken++
                feedback += answer
                // RETRY: the same pattern again - unless the decoder went back to the pattern of the pair
            } while (answer.verdict == FrameVerdict.RETRY && decoder.framesDone == position)
            before = pattern
        }
        result = decoder.result()
        return this
    }

    /** How the observations compare with where the simulator put the LEDs in the reference frame. */
    fun score(): Score {
        val errors = ArrayList<Double>()
        var wrong = 0
        var decodedVisible = 0
        var beyondThreeSigma = 0
        val visible = (0 until sim.ledCount).count { sim.visible(it, station) }
        for (o in result.observations) {
            val truth = if (referenceFrame >= 0) sim.imagePosition(o.led, station, referenceFrame) else null
            if (truth == null) {
                wrong++
                continue
            }
            val dx = o.x - truth.x
            val dy = o.y - truth.y
            val e = sqrt(dx * dx + dy * dy)
            if (e > 3 * o.sigmaPx) beyondThreeSigma++
            if (e > WRONG_PX) {
                wrong++
            } else {
                errors += e
                if (sim.visible(o.led, station)) decodedVisible++
            }
        }
        errors.sort()
        val sigmas = result.observations.map { it.sigmaPx }.sorted()
        return Score(
            visible = visible,
            decoded = result.observations.size,
            decodedVisible = decodedVisible,
            wrong = wrong,
            medianErrorPx = if (errors.isEmpty()) Double.NaN else errors[errors.size / 2],
            p90ErrorPx = if (errors.isEmpty()) Double.NaN else errors[(errors.size * 9) / 10],
            medianSigmaPx = if (sigmas.isEmpty()) Double.NaN else sigmas[sigmas.size / 2],
            beyondThreeSigma = beyondThreeSigma,
        )
    }

    companion object {
        /** An observation farther than this from its LED is a wrong identification, not an inaccurate one. */
        const val WRONG_PX = 3.0
    }
}

internal class Score(
    val visible: Int,
    val decoded: Int,
    val decodedVisible: Int,
    val wrong: Int,
    val medianErrorPx: Double,
    val p90ErrorPx: Double,
    val medianSigmaPx: Double,
    /** observations farther from the truth than three times the error they claim */
    val beyondThreeSigma: Int,
) {
    override fun toString(): String =
        "visible=$visible decoded=$decoded wrong=$wrong medianErr=${"%.3f".format(medianErrorPx)} " +
            "p90Err=${"%.3f".format(p90ErrorPx)} medianSigma=${"%.2f".format(medianSigmaPx)} beyond3sigma=$beyondThreeSigma"
}

/** The level the aiming loop of the app would settle on at this station. */
internal fun settledLevel(sim: GarlandSimulator, station: SimStation, start: Int = 8, maxLevel: Int = 255): Int {
    val analyzer = DefaultPreviewAnalyzer()
    val all = LedPattern.all(sim.ledCount)
    val none = LedPattern.none(sim.ledCount)
    var level = start
    var frame = 10_000
    repeat(10) {
        val dark = sim.render(none, level, station, frame++)
        val lit = sim.render(all, level, station, frame++)
        val stats = analyzer.analyze(lit, dark, sim.ledCount, level, maxLevel)
        if (stats.levelSettled(level)) return level
        level = stats.suggestedLevel
    }
    return level
}

/** Median distance from a visible LED to its nearest visible neighbour in the image, pixels. */
internal fun medianNeighbourDistance(sim: SyntheticGarland, station: SimStation): Double {
    val points = (0 until sim.ledCount).filter { sim.visible(it, station) }.mapNotNull { sim.imagePosition(it, station, 0) }
    val nearest = points.map { p -> points.filter { it !== p }.minOfOrNull { it.distanceTo(p) } ?: Double.NaN }.sorted()
    return if (nearest.isEmpty()) Double.NaN else nearest[nearest.size / 2]
}

package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.AimHint
import io.github.vasilpahomov.lianamapper.base.model.Blob
import io.github.vasilpahomov.lianamapper.base.model.DecodeOptions
import io.github.vasilpahomov.lianamapper.base.model.FrameFeedback
import io.github.vasilpahomov.lianamapper.base.model.FrameRole
import io.github.vasilpahomov.lianamapper.base.model.FrameVerdict
import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulator
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.PreviewAnalyzer
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.ReconstructionInput
import io.github.vasilpahomov.lianamapper.base.model.Reconstructor
import io.github.vasilpahomov.lianamapper.base.model.SimOptions
import io.github.vasilpahomov.lianamapper.base.model.SimStation
import io.github.vasilpahomov.lianamapper.base.model.StationDecodeResult
import io.github.vasilpahomov.lianamapper.base.model.StationDecoder
import io.github.vasilpahomov.lianamapper.base.model.StationDecoderFactory
import io.github.vasilpahomov.lianamapper.base.model.StationDiagnostics
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import kotlin.coroutines.CoroutineContext
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

/**
 * A garland whose picture is its own description: LED i owns one pixel of a small frame, which holds
 * [litValue] of the level when the LED is lit and [BACKGROUND] when it is not. No noise, so a test can ask
 * whether a frame shows exactly a given pattern at a given level - a frame taken during a change does not.
 */
internal class FakeGarland(ledCount: Int = 24) : GarlandSimulator {
    override val options = SimOptions(ledCount = ledCount, width = WIDTH, height = HEIGHT, focalPx = 60.0)
    override val intrinsics: CameraIntrinsics = CameraIntrinsics.centered(WIDTH, HEIGHT, 60.0)
    override val truth: List<Vec3> = List(ledCount) {
        val a = 2 * Math.PI * it / ledCount
        Vec3(0.3 * cos(a), 0.3 * sin(a), 0.5 + it.toDouble() / ledCount)
    }

    init {
        require(ledCount <= (WIDTH / STEP) * (HEIGHT / STEP)) { "too many LEDs for the fake frame" }
    }

    override fun station(azimuthDeg: Double, distance: Double, cameraHeight: Double): SimStation {
        val d = if (distance.isNaN()) 3.0 else distance
        val h = if (cameraHeight.isNaN()) 1.0 else cameraHeight
        val a = Math.toRadians(azimuthDeg)
        val pose = Pose.lookAt(Vec3(d * cos(a), d * sin(a), h), Vec3(0.0, 0.0, 1.0))
        return SimStation(pose, (pose.r * Vec3.Z).normalized())
    }

    override fun visible(led: Int, station: SimStation): Boolean = led in 0 until ledCount

    override fun render(mask: ByteArray, level: Int, station: SimStation, frameIndex: Int): LumaFrame {
        val data = ByteArray(WIDTH * HEIGHT) { BACKGROUND.toByte() }
        for (led in 0 until ledCount) {
            if ((mask[led shr 3].toInt() shr (led and 7)) and 1 == 1) data[pixelOf(led)] = litValue(level).toByte()
        }
        return LumaFrame(WIDTH, HEIGHT, data)
    }

    /** True when the frame is exactly the picture of [mask] at [level]. */
    fun shows(frame: LumaFrame, mask: ByteArray, level: Int): Boolean {
        for (led in 0 until ledCount) {
            val lit = (mask[led shr 3].toInt() shr (led and 7)) and 1 == 1
            val expected = if (lit) litValue(level) else BACKGROUND
            if ((frame.data[pixelOf(led)].toInt() and 0xFF) != expected) return false
        }
        return true
    }

    /** The value of the pixel of a LED. */
    fun valueOf(frame: LumaFrame, led: Int): Int = frame.data[pixelOf(led)].toInt() and 0xFF

    private fun pixelOf(led: Int): Int {
        val perRow = WIDTH / STEP
        return (2 + (led / perRow) * STEP) * WIDTH + 2 + (led % perRow) * STEP
    }

    companion object {
        const val WIDTH = 64
        const val HEIGHT = 48
        const val STEP = 5
        const val BACKGROUND = 10

        fun litValue(level: Int): Int = if (level <= 0) BACKGROUND else minOf(250, 40 + 8 * level)
    }
}

/** The pattern sequence of docs/mapping.md, section 4, for the scripted decoder. */
internal fun stationPatterns(ledCount: Int): List<LedPattern> {
    var bits = 4
    while ((1 shl bits) < ledCount) bits++
    val shift = ((1 shl bits) - ledCount) / 2
    val out = ArrayList<LedPattern>()
    out += LedPattern(LedPattern.none(ledCount), FrameRole.NONE)
    out += LedPattern(LedPattern.all(ledCount), FrameRole.ALL)
    for (bit in bits - 1 downTo 0) {
        val on = ByteArray(LedPattern.maskSize(ledCount))
        val off = ByteArray(LedPattern.maskSize(ledCount))
        for (led in 0 until ledCount) {
            val target = if (((led + shift) shr bit) and 1 == 1) on else off
            target[led shr 3] = (target[led shr 3].toInt() or (1 shl (led and 7))).toByte()
        }
        out += LedPattern(on, FrameRole.BIT_ON, bit)
        out += LedPattern(off, FrameRole.BIT_OFF, bit)
    }
    out += LedPattern(LedPattern.all(ledCount), FrameRole.ALL)
    return out
}

/** One frame handed to a [ScriptedDecoder]. */
internal class Submission(
    val patternIndex: Int,
    val attempt: Int,
    val timestampNs: Long,
    /** the frame is exactly the picture of the pattern it was submitted for */
    val fresh: Boolean,
    val verdict: FrameVerdict,
)

/** What the next station of a [ScriptedDecoders] does. */
internal class StationScript(
    /** the LEDs the station "decodes" */
    val leds: IntRange = 0..15,
    val problems: List<StationProblem> = emptyList(),
    /** the verdict for the given attempt (0 = the first frame) at the given pattern */
    val verdict: (patternIndex: Int, attempt: Int) -> FrameVerdict = { _, _ -> FrameVerdict.ACCEPTED },
    /** thrown by submit at this pattern, to play a broken decoder */
    val throwAt: Int = -1,
    /** answer RETRY to a frame that does not show the pattern exactly, as the real decoder's check does */
    val retryStale: Boolean = false,
    /**
     * After a RETRY at the given pattern and attempt, go back to the pattern before it, as the real decoder does
     * when a complement fails twice (the fault may be in its pattern).
     */
    val goBack: (patternIndex: Int, attempt: Int) -> Boolean = { _, _ -> false },
    /**
     * How far to the right of their usual pixels all LEDs are found, pixels: the phone aimed a little differently,
     * the same view. Without it and [turnPx] every station finds a LED at the same pixel, as stations of one view do.
     */
    val shiftPx: Double = 0.0,
    /**
     * How far the LEDs move with a turn of the object, pixels: LED i by [turnPx] cos(i) to the right, some more,
     * some less, some the other way, as a turn moves the LEDs by their depth. Another view.
     */
    val turnPx: Double = 0.0,
)

internal class ScriptedDecoder(
    override val ledCount: Int,
    private val script: StationScript,
    private val judge: (LumaFrame, LedPattern) -> Boolean,
) : StationDecoder {
    private val patterns = stationPatterns(ledCount)
    private var index = 0
    private var attempt = 0
    private var aborted = false
    val submissions = ArrayList<Submission>()
    var resultCalls = 0

    override fun currentPattern(): LedPattern? = if (aborted) null else patterns.getOrNull(index)

    override fun submit(frame: LumaFrame): FrameFeedback {
        val pattern = checkNotNull(currentPattern()) { "submit after the end of the sequence" }
        if (index == script.throwAt) throw IllegalStateException("scripted decoder failure")
        val fresh = judge(frame, pattern)
        val verdict = if (script.retryStale && !fresh) FrameVerdict.RETRY else script.verdict(index, attempt)
        submissions += Submission(index, attempt, frame.timestampNs, fresh, verdict)
        when (verdict) {
            FrameVerdict.ACCEPTED -> {
                index++
                attempt = 0
            }
            FrameVerdict.RETRY -> if (index > 0 && script.goBack(index, attempt)) {
                index--
                attempt = 0
            } else {
                attempt++
            }
            FrameVerdict.ABORTED -> aborted = true
        }
        return FrameFeedback(verdict)
    }

    override val framesDone: Int get() = index
    override val framesTotal: Int get() = patterns.size

    override fun result(): StationDecodeResult {
        resultCalls++
        if (aborted) {
            return StationDecodeResult(emptyList(), StationDiagnostics(problems = listOf(StationProblem.CAMERA_MOVED)))
        }
        val observations = script.leds.map {
            LedObservation(it, 10.0 + it + script.shiftPx + script.turnPx * cos(it.toDouble()), 20.0 + it)
        }
        return StationDecodeResult(
            observations,
            StationDiagnostics(peaksInReference = observations.size, ledsDecoded = observations.size, problems = script.problems),
        )
    }
}

internal class ScriptedDecoders(private val garland: FakeGarland, private val level: () -> Int) : StationDecoderFactory {
    /** the scripts of the stations to come, in order; when it runs out, [fallback] */
    val scripts = ArrayDeque<StationScript>()
    var fallback = StationScript()
    val created = ArrayList<ScriptedDecoder>()
    val optionsSeen = ArrayList<DecodeOptions>()

    override fun create(ledCount: Int, options: DecodeOptions): StationDecoder {
        optionsSeen += options
        val script = scripts.removeFirstOrNull() ?: fallback
        return ScriptedDecoder(ledCount, script) { frame, pattern -> garland.shows(frame, pattern.mask, level()) }.also { created += it }
    }
}

/** A preview analyzer that answers by script and notes whether the pair it got shows what it should. */
internal class FakeAnalyzer(private val garland: FakeGarland) : PreviewAnalyzer {
    class Call(val level: Int, val maxLevel: Int, val allShown: Boolean, val noneShown: Boolean)

    var suggest: (level: Int, maxLevel: Int) -> Int = { level, _ -> level }
    var hints: (level: Int, maxLevel: Int) -> List<AimHint> = { _, _ -> listOf(AimHint.LOOKS_GOOD) }

    /** median luma of the frame without the LEDs, as the analysis reports it */
    var background: () -> Double = { FakeGarland.BACKGROUND.toDouble() }

    /** the spots the analysis reports: where the LEDs are, for CaptureState.objectSettled; none by default */
    var blobs: () -> List<Blob> = { emptyList() }
    var failNext: Throwable? = null
    val calls = ArrayList<Call>()

    override fun analyze(all: LumaFrame, none: LumaFrame, ledCount: Int, level: Int, maxLevel: Int): PreviewStats {
        failNext?.let {
            failNext = null
            throw it
        }
        calls += Call(
            level, maxLevel,
            allShown = garland.shows(all, LedPattern.all(ledCount), level),
            noneShown = garland.shows(none, LedPattern.none(ledCount), 0),
        )
        return PreviewStats(
            blobs = blobs(),
            backgroundLevel = background(),
            clippedShare = 0.0,
            medianPeak = 0.4,
            bounds = null,
            suggestedLevel = suggest(level, maxLevel),
            hints = hints(level, maxLevel),
        )
    }
}

/** Returns the empty model of its input, so a test can tell which stations a model was computed from. */
internal class FakeReconstructor : Reconstructor {
    val inputs = ArrayList<ReconstructionInput>()
    var failWith: Throwable? = null

    override fun reconstruct(input: ReconstructionInput): Reconstruction {
        synchronized(inputs) { inputs += input }
        failWith?.let { throw it }
        val kind = if (input.stations.size < 2) AdviceKind.SHOOT_SECOND_STATION else AdviceKind.MOVE_AROUND
        return Reconstruction.empty(input.ledCount, input.stations, Guidance(listOf(Advice(kind, 30.0)), complete = false))
    }
}

/** A dispatcher that runs nothing until told: "the reconstruction is slow" without real time passing. */
internal class HeldDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    val pending: Int get() = synchronized(queue) { queue.size }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        synchronized(queue) { queue.addLast(block) }
    }

    fun runAll() {
        while (true) {
            val next = synchronized(queue) { queue.removeFirstOrNull() } ?: return
            next.run()
        }
    }
}

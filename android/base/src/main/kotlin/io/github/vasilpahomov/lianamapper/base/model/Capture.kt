package io.github.vasilpahomov.lianamapper.base.model

import kotlin.math.ceil

/**
 * The luma (Y) plane of one camera frame, as the sensor delivers it (not rotated for display):
 * [width] x [height] bytes, row-major, no padding, 0..255, in the tone curve of the camera (close to sRGB).
 *
 * [timestampNs] is the start of the exposure on the clock of the frame source; the decoder does not use it.
 */
class LumaFrame(val width: Int, val height: Int, val data: ByteArray, val timestampNs: Long = 0L) {
    init {
        require(width > 0 && height > 0) { "empty frame ${width}x$height" }
        require(data.size == width * height) { "frame ${width}x$height needs ${width * height} bytes, got ${data.size}" }
    }

    fun at(x: Int, y: Int): Int = data[y * width + x].toInt() and 0xFF
}

/** What the garland shows in one frame of a station sequence. */
enum class FrameRole {
    /** every LED off: the ambient light alone */
    NONE,

    /** every LED on: the reference constellation */
    ALL,

    /** the LEDs whose code has the bit set */
    BIT_ON,

    /** the complement of [BIT_ON] for the same bit */
    BIT_OFF,

    /** anything else the decoder decides to show */
    EXTRA,
}

/**
 * One pattern of a station sequence: which LEDs are lit.
 *
 * [mask] has ceil(ledCount / 8) bytes; LED i is lit iff bit (i and 7) of byte (i shr 3) is set (LSB first).
 * This is exactly what the firmware takes, base64-encoded, in {"cmd":"map","op":"frame","mask":...}.
 */
class LedPattern(val mask: ByteArray, val role: FrameRole, val bit: Int = -1) {
    fun isLit(led: Int): Boolean = (mask[led shr 3].toInt() shr (led and 7)) and 1 == 1

    companion object {
        fun maskSize(ledCount: Int): Int = (ledCount + 7) / 8

        fun all(ledCount: Int): ByteArray {
            val m = ByteArray(maskSize(ledCount))
            for (i in 0 until ledCount) m[i shr 3] = (m[i shr 3].toInt() or (1 shl (i and 7))).toByte()
            return m
        }

        fun none(ledCount: Int): ByteArray = ByteArray(maskSize(ledCount))

        fun single(ledCount: Int, led: Int): ByteArray {
            val m = ByteArray(maskSize(ledCount))
            if (led in 0 until ledCount) m[led shr 3] = (1 shl (led and 7)).toByte()
            return m
        }
    }
}

/**
 * One LED found at one station. [x], [y] are pixels of the analysis image (x right, y down, integer values at
 * pixel centres), in the coordinates of the reference (first ALL) frame of the station.
 */
data class LedObservation(
    val led: Int,
    val x: Double,
    val y: Double,
    /**
     * Expected error of the position, pixels (1 sigma): about 0.5 for a compact unsaturated spot, several pixels
     * for a clipped or diffuse one. The reconstruction divides residuals by it.
     */
    val sigmaPx: Double = 1.0,
    /** peak of the spot in linear light, 0..1 of the full scale (1 = clipped) */
    val peak: Double = 0.0,
    /** number of pixels the position was computed from */
    val areaPx: Int = 0,
    /** a second, separate group of pixels decoded to the same LED (a reflection): the position may be the wrong one */
    val ambiguous: Boolean = false,
)

/** What went wrong at a station, most important first. The UI turns these into advice. */
enum class StationProblem {
    /** hardly any LED could be told from the background */
    NO_LEDS_FOUND,

    /** fewer LEDs were decoded than a usable station needs */
    TOO_FEW_LEDS,

    /** the camera moved more than the registration could follow; hold the phone steadier or rest it on something */
    CAMERA_MOVED,

    /** a pattern and its complement did not look complementary: frames were taken at the wrong moment */
    FRAME_TIMING,

    /** the background is bright; dim the room */
    BRIGHT_BACKGROUND,

    /** many spots are clipped or merge; lower the LED level or the exposure */
    OVEREXPOSED,

    /** LEDs are faint; raise the LED level or the exposure */
    UNDEREXPOSED,

    /** spots touch the border of the image: a part of the garland is probably outside */
    OUT_OF_FRAME,

    /** many LEDs were seen twice (reflections in a window, a mirror, glossy ornaments) */
    REFLECTIONS,
}

/** Measurements of one decoded station, for the statistics panel, for advice and for the diagnostic export. */
data class StationDiagnostics(
    /** bright spots (local maxima of ALL - NONE) in the reference frame: roughly the LEDs the camera can see */
    val peaksInReference: Int = 0,
    /** LEDs decoded to an index */
    val ledsDecoded: Int = 0,
    /** the decoded LEDs a usable station needs ([DecodeOptions.ledsNeeded]); 0 when the sequence did not run to its end */
    val ledsNeeded: Int = 0,
    /** how far the constellation moved between the first and the last reference frame, pixels (median) */
    val driftPx: Double = 0.0,
    /** the largest shift of an accepted frame against the reference that was compensated, pixels */
    val maxShiftPx: Double = 0.0,
    /** the worst registration residual of an accepted frame, pixels (median over the matched spots) */
    val registrationResidualPx: Double = 0.0,
    /** camera frames that were rejected and taken again (stale or badly registered) */
    val retriedFrames: Int = 0,
    /** share of the lit pixels that did not decode to a valid code, 0..1 */
    val invalidShare: Double = 0.0,
    /** the largest share, over the pattern pairs, of lit pixels that were lit in both frames of the pair, 0..1 */
    val worstBothLitShare: Double = 0.0,
    /** the largest share, over the pattern pairs, of lit pixels that were lit in neither frame of the pair, 0..1 */
    val worstNeitherLitShare: Double = 0.0,
    /** share of the spots whose peak is clipped, 0..1 */
    val clippedPeakShare: Double = 0.0,
    /** median peak of the spots in linear light, 0..1 of the full scale */
    val medianPeak: Double = 0.0,
    /** median luma of the frame with every LED off, 0..255 */
    val backgroundLevel: Double = 0.0,
    /** median radius of the core of a spot (the pixels above half of its peak), pixels */
    val medianCoreRadiusPx: Double = 0.0,
    /** LEDs flagged ambiguous */
    val ambiguousLeds: Int = 0,
    val problems: List<StationProblem> = emptyList(),
) {
    /** False when the station should be shot again rather than used. */
    val usable: Boolean
        get() = StationProblem.NO_LEDS_FOUND !in problems && StationProblem.TOO_FEW_LEDS !in problems &&
            StationProblem.CAMERA_MOVED !in problems && StationProblem.FRAME_TIMING !in problems
}

data class StationDecodeResult(
    val observations: List<LedObservation>,
    val diagnostics: StationDiagnostics,
)

/** What the decoder did with the frame just submitted. */
enum class FrameVerdict {
    /** the frame was used; [StationDecoder.currentPattern] has moved on */
    ACCEPTED,

    /**
     * The frame does not show the current pattern (it is stale) or could not be registered to the reference.
     * Take another camera frame of [StationDecoder.currentPattern] and submit it. Mostly the pattern is unchanged
     * and need not be sent again; but when a complement does not fit its pattern twice as if the camera moved, the
     * decoder goes back to the pattern (the fault may be in either frame), and that one has to be shown again first.
     */
    RETRY,

    /** too many retries: the station is over, [StationDecoder.result] names the problem */
    ABORTED,
}

data class FrameFeedback(
    val verdict: FrameVerdict,
    /** bright spots found in the frame */
    val peaks: Int = 0,
    /** estimated shift of the frame against the reference frame, pixels */
    val shiftPx: Double = 0.0,
    /** why the frame was not accepted (RETRY, ABORTED); null when it was, or when the decoder does not say */
    val problem: StationProblem? = null,
    /** median distance of the matched spots from where the registration puts them, pixels; NaN when not registered */
    val residualPx: Double = Double.NaN,
    /** share of the spots of the frame that the registration matched, 0..1; NaN when not registered */
    val matchedShare: Double = Double.NaN,
)

/**
 * How still the camera is held while a station is shot. The steadier, the tighter the tests by which the decoder
 * tells a moved camera from a frame it can use: a loose test lets a frame read a little off the LEDs through, a
 * tight one turns away frames that a shaking hand makes anyway. It has no say in where the LEDs come out: their
 * positions are taken from the reference frames alone.
 */
enum class MotionTolerance {
    /** on a tripod or put down on something: the tests of a still camera */
    TRIPOD,

    /** held with both hands, elbows resting on something or pressed to the body */
    STEADY,

    /** held freely in the hand: the loosest tests, more frames taken again */
    HANDHELD,
}

/** Tunables of the decoder; the defaults are meant to work. */
data class DecodeOptions(
    /** fewer decoded LEDs than this share of the reference spots, or than [minLeds], is TOO_FEW_LEDS: see [ledsNeeded] */
    val minDecodedShare: Double = 0.2,
    val minLeds: Int = 8,
    /** how many times in a row a frame may be answered with [FrameVerdict.RETRY] before the station is aborted */
    val maxRetries: Int = 3,
    /** the camera is known to be still: frames are not registered to the reference (tripods, tests) */
    val assumeStatic: Boolean = false,
    /** how much motion of the camera the tests of a frame forgive */
    val motion: MotionTolerance = MotionTolerance.STEADY,
) {
    /** How many times in a row the decoder answers RETRY at most: [maxRetries], hand-held at least [HANDHELD_RETRIES]. */
    val retriesInRow: Int get() = if (motion == MotionTolerance.HANDHELD) maxOf(maxRetries, HANDHELD_RETRIES) else maxRetries

    /**
     * The decoded LEDs a station of a garland of [ledCount] LEDs needs to be usable, with [spots] bright spots in
     * its reference frame: [minLeds] (no more than the garland has), and [minDecodedShare] of the spots, of which
     * no more than [ledCount] are counted. A garland cannot show more spots than it has LEDs; the rest is its light
     * on what is around it, and on a live tree every LED lights a few needles, each a spot of its own: counted in
     * full, they asked for more LEDs than the garland has.
     *
     * Fewer shared LEDs than [minLeds] let wrong poses into the reconstruction; the share turns away a station of
     * which only a few spots decoded, the rest being unreadable.
     */
    fun ledsNeeded(ledCount: Int, spots: Int): Int {
        val counted = minOf(maxOf(spots, 0), maxOf(ledCount, 0))
        return maxOf(minOf(minLeds, ledCount), ceil(minDecodedShare * counted - 1e-9).toInt())
    }

    companion object {
        /** a shaking hand spoils more frames: retried up to so many times in a row at least */
        const val HANDHELD_RETRIES = 5
    }
}

/**
 * Decodes one station: tells which pattern to show next and consumes the camera frame taken while it was shown.
 *
 * Usage:
 * ```
 * while (true) {
 *     val pattern = decoder.currentPattern() ?: break
 *     // show pattern.mask on the garland and wait until the LEDs have changed
 *     val shownAt = decoder.framesDone
 *     do {
 *         // take a camera frame
 *         val feedback = decoder.submit(frame)
 *         // RETRY: another frame of the same pattern - unless the decoder went back to the one before
 *     } while (feedback.verdict == FrameVerdict.RETRY && decoder.framesDone == shownAt)
 * }
 * val result = decoder.result()
 * ```
 * The sequence is: NONE, ALL, then for every bit of the code BIT_ON and BIT_OFF, then ALL again.
 * Not thread-safe; one instance per station.
 */
interface StationDecoder {
    val ledCount: Int

    /**
     * The pattern to show now; null when the sequence is over. The same object until a frame is accepted, except
     * after a [FrameVerdict.RETRY] with which the decoder went back to the pattern before ([framesDone] went down by
     * one): that pattern must then be shown again before the next frame.
     */
    fun currentPattern(): LedPattern?

    /** The camera frame taken while [currentPattern] was shown. Must not be called after the sequence is over. */
    fun submit(frame: LumaFrame): FrameFeedback

    /** Where the sequence stands: the frames accepted so far, less one for every time the decoder went back. */
    val framesDone: Int

    /** Frames of the whole sequence. */
    val framesTotal: Int

    /** The observations; call once [currentPattern] returns null. Empty, with the problem named, after an abort. */
    fun result(): StationDecodeResult
}

interface StationDecoderFactory {
    fun create(ledCount: Int, options: DecodeOptions = DecodeOptions()): StationDecoder
}

/** A bright spot of a preview frame, for the overlay. [peak] is in linear light, 0..1 of the full scale. */
data class Blob(val x: Double, val y: Double, val radiusPx: Double, val peak: Double)

/** What to tell the user while aiming, most important first. */
enum class AimHint {
    NO_LEDS_VISIBLE,
    FEW_LEDS_VISIBLE,
    DIM_THE_ROOM,

    /**
     * Far more bright spots than the garland has LEDs: its light on walls and furniture, reflections, a halo the
     * picture breaks up into many small ones. They say nothing about the LEDs: the exposure is not raised for them,
     * the level only by the brightest spots, as many as the garland has LEDs; aim at the garland itself.
     */
    STRAY_LIGHT,

    /** spots are clipped even at the lowest LED level: move back or shorten the exposure */
    TOO_BRIGHT,

    /** spots are faint even at the highest allowed LED level: come closer or lengthen the exposure */
    TOO_DIM,

    /** the garland touches the border of the frame */
    STEP_BACK,

    /** the garland takes a small part of the frame */
    COME_CLOSER,
    LOOKS_GOOD,
}

data class PreviewStats(
    val blobs: List<Blob>,
    /** median luma of the frame with every LED off, 0..255 */
    val backgroundLevel: Double,
    /** share of the spots whose peak is clipped, 0..1 */
    val clippedShare: Double,
    /** median peak of the spots in linear light, 0..1 of the full scale; 0 without spots */
    val medianPeak: Double,
    /** the bounding box of the spots as shares of the frame: left, top, right, bottom in 0..1; null without spots */
    val bounds: DoubleArray?,
    /**
     * The LED level to use next, 1..maxLevel: the given level when the exposure of the spots is right, lower when
     * they clip, higher when they are faint.
     */
    val suggestedLevel: Int,
    val hints: List<AimHint>,
) {
    val blobCount: Int get() = blobs.size

    /** True when [suggestedLevel] differs from the level the frames were taken at by less than a step worth taking. */
    fun levelSettled(level: Int): Boolean = suggestedLevel == level
}

/**
 * Looks at a pair of preview frames, [all] taken with every LED lit at [level] and [none] with every LED off,
 * and says what the camera sees and which level to use. Stateless and cheap: called a few times a second.
 */
interface PreviewAnalyzer {
    fun analyze(all: LumaFrame, none: LumaFrame, ledCount: Int, level: Int, maxLevel: Int): PreviewStats
}

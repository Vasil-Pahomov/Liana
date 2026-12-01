package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.model.AimHint
import io.github.vasilpahomov.lianamapper.base.model.Blob
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.PreviewAnalyzer
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What the camera sees while the user aims (docs/mapping.md, section 5.2), from one ALL / NONE pair.
 *
 * The LED level it suggests aims the median spot at [PEAK_LOW]..[PEAK_HIGH] of the full scale in linear light
 * with at most [MAX_CLIPPED_SHARE] of the spots clipped: bright enough to stand far above the noise, with
 * headroom for the LEDs nearer to the camera. A level changes by a factor of two at most per step (a clipped
 * spot does not tell by how much it is too bright) and stays where it is once the exposure is right, so the
 * loop "show, look, set the suggested level" settles.
 *
 * Where both conditions cannot be met at once (LEDs of very different brightness), the median wins: the level is
 * not lowered for the sake of clipped spots when the median would leave the band, and it is raised until the
 * median is in the band even if more spots clip then. Beyond that, a step up towards the middle of the band
 * stops where the brightest spots would start to clip, as far as the unclipped spots of this pair tell. Each of
 * these predictions keeps a margin against the frame-to-frame flicker of the LEDs, so that a level left in one
 * direction is not sought again from the other: that is what keeps a stateless loop from swinging.
 */
class DefaultPreviewAnalyzer : PreviewAnalyzer {
    // scratch of the size of a frame, reused from call to call; the analysis itself keeps no state
    private var scanner: SpotScanner? = null

    @Synchronized
    override fun analyze(all: LumaFrame, none: LumaFrame, ledCount: Int, level: Int, maxLevel: Int): PreviewStats {
        require(all.width == none.width && all.height == none.height) {
            "frames of different sizes: ${all.width}x${all.height} and ${none.width}x${none.height}"
        }
        val width = all.width
        val height = all.height
        val top = max(1, maxLevel)
        val now = level.coerceIn(1, top)

        var scanner = scanner
        if (scanner == null || scanner.width != width || scanner.height != height) {
            scanner = SpotScanner(width, height)
            this.scanner = scanner
        }
        val spots = SpotAnalysis.scanReference(scanner, all.data, none.data, ledCount)
        val blobs = ArrayList<Blob>(spots.count)
        for (i in 0 until spots.count) {
            val radius = max(1f, scanner.coreRadius(spots.index[i]))
            blobs += Blob(spots.x[i].toDouble(), spots.y[i].toDouble(), radius.toDouble(), spots.peak[i].toDouble())
        }
        scanner.clear()

        val background = SpotAnalysis.medianLuma(none.data, width, height)
        val clippedShare = spots.clippedShare
        val medianPeak = spots.medianPeak
        val visible = spots.count >= min(MIN_SPOTS, max(1, ledCount))

        var bounds: DoubleArray? = null
        if (spots.count > 0) {
            var x0 = Float.MAX_VALUE
            var y0 = Float.MAX_VALUE
            var x1 = -Float.MAX_VALUE
            var y1 = -Float.MAX_VALUE
            for (i in 0 until spots.count) {
                x0 = min(x0, spots.x[i])
                x1 = max(x1, spots.x[i])
                y0 = min(y0, spots.y[i])
                y1 = max(y1, spots.y[i])
            }
            bounds = doubleArrayOf(
                ((x0 + 0.5) / width).coerceIn(0.0, 1.0),
                ((y0 + 0.5) / height).coerceIn(0.0, 1.0),
                ((x1 + 0.5) / width).coerceIn(0.0, 1.0),
                ((y1 + 0.5) / height).coerceIn(0.0, 1.0),
            )
        }

        val tooBright = visible && (clippedShare > MAX_CLIPPED_SHARE || medianPeak > PEAK_HIGH)
        val tooDim = visible && !tooBright && medianPeak < PEAK_LOW
        val suggested = when {
            // nothing to judge by: the LEDs may simply be too faint to find
            !visible -> min(top, now * 2)
            // a clipped median says nothing about the true peak
            tooBright && medianPeak >= CLIPPED_PEAK -> max(1, min(now - 1, (now * 0.5).roundToInt()))
            tooBright -> {
                // aim at the target, and move by one level at least or the loop would stall on rounding
                val factor = max(0.5, min(1.0, PEAK_TARGET / medianPeak))
                val lower = max(1, min(now - 1, (now * factor).roundToInt()))
                // When a few near LEDs clip while the typical one is modest, the level below may be too dim
                // and the look after that would step up again: then this level is the best there is.
                if (medianPeak * lower / now >= STEP_DOWN_MARGIN * PEAK_LOW) lower else now
            }

            tooDim -> {
                val median = max(medianPeak, 1e-6)
                val wanted = min(top, max(now + 1, ceil(now * min(2.0, PEAK_TARGET / median) - 1e-9).toInt()))
                // the median has to come into the band whatever clips; on the way to the middle of the band,
                // the step stops where the brightest spots would start to clip
                val enough = ceil(now * STEP_UP_MARGIN * PEAK_LOW / median - 1e-9).toInt()
                val ambient = Srgb.toLinear[background.roundToInt().coerceIn(0, 255)].toDouble()
                min(wanted, max(enough, clipLimit(spots, now, ambient, top)))
            }

            else -> now
        }

        val hints = ArrayList<AimHint>()
        if (!visible) {
            hints += AimHint.NO_LEDS_VISIBLE
        } else if (spots.count < FEW_SHARE * ledCount) {
            hints += AimHint.FEW_LEDS_VISIBLE
        }
        if (background >= BRIGHT_ROOM_LUMA || spots.capped && clippedShare <= MAX_CLIPPED_SHARE) hints += AimHint.DIM_THE_ROOM
        if (visible) {
            // the level cannot go lower: whatever made it want to (clipped spots, or a median above the band)
            if (now == 1 && tooBright) hints += AimHint.TOO_BRIGHT
            if (now == top && tooDim) hints += AimHint.TOO_DIM
            val margin = max(MIN_BORDER_MARGIN_PX, BORDER_MARGIN_SHARE * min(width, height))
            if (spots.nearBorder(width, height, margin) >= max(1, (BORDER_SPOT_SHARE * spots.count).toInt())) {
                hints += AimHint.STEP_BACK
            } else if (bounds != null && max(bounds[2] - bounds[0], bounds[3] - bounds[1]) < SMALL_EXTENT) {
                hints += AimHint.COME_CLOSER
            }
        }
        if (hints.isEmpty() && suggested == now) hints += AimHint.LOOKS_GOOD

        return PreviewStats(
            blobs = blobs,
            backgroundLevel = background,
            clippedShare = clippedShare,
            medianPeak = medianPeak,
            bounds = bounds,
            suggestedLevel = suggested,
            hints = hints,
        )
    }

    /**
     * The highest level, at most [top], at which no more than [MAX_CLIPPED_SHARE] of the spots seen at [level]
     * would clip: the light of a LED grows with the level, the [ambient] light under it does not. A spot counts as
     * clipping from 1 / [CLIP_HEADROOM] of the full scale up.
     */
    private fun clipLimit(spots: ReferenceSpots, level: Int, ambient: Double, top: Int): Int {
        val n = spots.count
        var clipped = 0
        for (i in 0 until n) if (spots.clipped[i]) clipped++
        val allowed = (MAX_CLIPPED_SHARE * n).toInt() - clipped
        if (allowed < 0) return level
        if (allowed >= n - clipped) return top
        val unclipped = FloatArray(n - clipped)
        var k = 0
        for (i in 0 until n) if (!spots.clipped[i]) unclipped[k++] = spots.peak[i]
        unclipped.sort()
        // the brightest spot that may not clip
        val light = unclipped[unclipped.size - 1 - allowed] - ambient
        if (light <= 0.0) return top
        val limit = level * (1.0 / CLIP_HEADROOM - ambient) / light
        return min(top.toDouble(), ceil(limit) - 1).toInt()
    }

    private companion object {
        /** The median spot peak is right between these shares of the full scale, linear light ... */
        const val PEAK_LOW = 0.25
        const val PEAK_HIGH = 0.70

        /** ... with at most this share of the spots clipped. */
        const val MAX_CLIPPED_SHARE = 0.10

        /** Where a correction aims: the geometric middle of the band, so that rounding to a level stays inside. */
        const val PEAK_TARGET = 0.42

        /** A median peak from here up is taken as clipped: the true peak is unknown. */
        const val CLIPPED_PEAK = 0.95

        /**
         * A step down for the sake of the clipped spots is taken only when the median it leads to stays this much
         * above [PEAK_LOW]; a step up takes the median at least [STEP_UP_MARGIN] times above it. The gap between
         * the two keeps a level from being left downwards and then sought again from below: the median moves by a
         * few per cent from look to look.
         */
        const val STEP_DOWN_MARGIN = 1.2
        const val STEP_UP_MARGIN = 1.05

        /**
         * A step up stops where a spot would come this close to clipping (1 / 1.2 of the full scale): the light
         * a LED gives in one exposure varies by about 8 % from frame to frame, and the peak of a spot by as much
         * again with its position on the pixel grid.
         */
        const val CLIP_HEADROOM = 1.2

        /** Fewer spots than this: no garland in sight. */
        const val MIN_SPOTS = 3

        /** Fewer spots than this share of the LEDs: only a small part of the garland is in sight. */
        const val FEW_SHARE = 0.2

        /** Median luma of the dark frame from which the room counts as bright; the same as in the decoder. */
        const val BRIGHT_ROOM_LUMA = 64.0

        /** The same border test as OUT_OF_FRAME of the decoder. */
        const val BORDER_MARGIN_SHARE = 0.02f
        const val MIN_BORDER_MARGIN_PX = 6f
        const val BORDER_SPOT_SHARE = 0.01

        /** The spots span less than this share of the frame in both directions: the garland is small. */
        const val SMALL_EXTENT = 0.33
    }
}

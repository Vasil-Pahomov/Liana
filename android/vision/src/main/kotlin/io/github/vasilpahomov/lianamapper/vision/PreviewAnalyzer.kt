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
 *
 * A garland of N LEDs shows N spots at most, so the brightness is judged by the brightest N spots. Many more than
 * that ([STRAY_LIGHT_FACTOR] times) are its light on walls and in reflections. Then TOO_DIM is not said, so that
 * the exposure is not raised: a loop that did so lit the room up step by step until the LEDs drowned in it. The
 * level is still raised for LEDs that are too faint, but only as long as the brightest N spots are mostly LEDs
 * (they stand out of what is around them, light spread over a wall does not), and never past the level at which
 * the brightest of them would start to clip: some of the N may be the stray light, and its median is not worth
 * blowing the LEDs up for.
 *
 * One or two spots that are clipped are a blown garland (its LEDs merged into blobs by far too much light) only
 * when they are solid blobs of some size ([isBlownBlob]); a single clipped LED, or the edge of a lamp that the hand
 * moved between the two frames, is not, and with so few spots there is no garland in sight. A blown garland halves
 * the level, no garland in sight doubles it. A blob grows with the level once it clips, so a blob a little too small
 * to be blown at one level is blown at twice that level, and the two rules would swing between the two. A solid blob
 * of half that size or more ([BLOWN_HOLD_AREA]), clipped or not, keeps its level instead. The clipped part of a
 * blurred LED grows by less than this band is wide when the level is doubled, and an unclipped spot that could blow
 * up into a blown blob at twice the level is in the band already: the loop stops in it from below and from above.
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

        val leds = max(1, ledCount)
        // A garland of N LEDs shows N spots at most: the brightness is judged by the brightest N, so that its
        // light on a wall or in reflections cannot pass for faint LEDs.
        val judged = spots.brightest(leds)
        val clippedShare = judged.clippedShare
        val medianPeak = judged.medianPeak
        val visible = spots.count >= min(MIN_SPOTS, leds)
        // Far more spots than LEDs: the difference of the frames is full of the garland's light elsewhere, which
        // the scan breaks up into many small maxima. They tell nothing about the LEDs; lighting the LEDs up more
        // for them only lights up the room (and the camera with it, once the level is at its limit).
        val strayLight = spots.count > STRAY_LIGHT_FACTOR * max(leds, MIN_SPOTS)
        // whether the brightest N are LEDs nevertheless, or the stray light itself
        val judgedAreLeds = strayLight && ledLikeShare(scanner, judged) >= MIN_LED_LIKE_SHARE
        // LEDs blown up into one or two solid clipped blobs are not "no garland": they are far too bright
        val saturated = !visible && judged.count > 0 && medianPeak >= CLIPPED_PEAK &&
            (0 until judged.count).any { judged.clipped[it] && isBlownBlob(scanner, judged.index[it]) }
        // a solid blob not far from that size, clipped or not: at twice the level it would likely be a blown one
        val nearlyBlown = !visible && !saturated && judged.count > 0 &&
            (0 until judged.count).any { isBlownBlob(scanner, judged.index[it], BLOWN_HOLD_AREA) }
        scanner.clear()

        val background = SpotAnalysis.medianLuma(none.data, width, height)

        var bounds: DoubleArray? = null
        if (judged.count > 0) {
            var x0 = Float.MAX_VALUE
            var y0 = Float.MAX_VALUE
            var x1 = -Float.MAX_VALUE
            var y1 = -Float.MAX_VALUE
            for (i in 0 until judged.count) {
                x0 = min(x0, judged.x[i])
                x1 = max(x1, judged.x[i])
                y0 = min(y0, judged.y[i])
                y1 = max(y1, judged.y[i])
            }
            bounds = doubleArrayOf(
                ((x0 + 0.5) / width).coerceIn(0.0, 1.0),
                ((y0 + 0.5) / height).coerceIn(0.0, 1.0),
                ((x1 + 0.5) / width).coerceIn(0.0, 1.0),
                ((y1 + 0.5) / height).coerceIn(0.0, 1.0),
            )
        }

        val tooBright = (visible || saturated) && (clippedShare > MAX_CLIPPED_SHARE || medianPeak > PEAK_HIGH)
        // the LEDs are too faint for the level; for the exposure as well only when nothing else is in the frames
        val levelDim = visible && !tooBright && medianPeak < PEAK_LOW
        val tooDim = levelDim && !strayLight
        val suggested = when {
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

            // Nothing to judge by: the LEDs may simply be too faint to find. A blob that twice the level would
            // blow up keeps the level, or the next look would halve it back to this one.
            !visible -> if (nearlyBlown) now else min(top, now * 2)

            // the median of the stray light is no reason to raise anything
            levelDim && strayLight && !judgedAreLeds -> now

            levelDim -> {
                val median = max(medianPeak, 1e-6)
                val wanted = min(top, max(now + 1, ceil(now * min(2.0, PEAK_TARGET / median) - 1e-9).toInt()))
                // On the way to the middle of the band, the step stops where the brightest spots would start to
                // clip. Without stray light the median has to come into the band whatever clips; with it, the median
                // may be partly the stray light, and the LEDs are not blown up for its sake.
                val ambient = Srgb.toLinear[background.roundToInt().coerceIn(0, 255)].toDouble()
                val limit = clipLimit(judged, now, ambient, top)
                val floor = if (strayLight) now else ceil(now * STEP_UP_MARGIN * PEAK_LOW / median - 1e-9).toInt()
                min(wanted, max(floor, limit))
            }

            else -> now
        }

        val hints = ArrayList<AimHint>()
        if (!visible) {
            if (!saturated) hints += AimHint.NO_LEDS_VISIBLE
        } else if (spots.count < FEW_SHARE * ledCount) {
            hints += AimHint.FEW_LEDS_VISIBLE
        }
        // a lit area that had to be limited is the room only when it is not the garland's own light
        if (background >= BRIGHT_ROOM_LUMA || spots.capped && clippedShare <= MAX_CLIPPED_SHARE && !strayLight) {
            hints += AimHint.DIM_THE_ROOM
        }
        // while the LEDs clip, lowering the level comes first: it takes much of the stray light with it
        if (strayLight && !tooBright) hints += AimHint.STRAY_LIGHT
        // the level cannot go lower: whatever made it want to (clipped spots, or a median above the band)
        if (now == 1 && tooBright) hints += AimHint.TOO_BRIGHT
        if (now == top && tooDim) hints += AimHint.TOO_DIM
        // where one or two blown blobs are tells nothing about the size of the garland
        if (visible) {
            val margin = max(MIN_BORDER_MARGIN_PX, BORDER_MARGIN_SHARE * min(width, height))
            if (judged.nearBorder(width, height, margin) >= max(1, (BORDER_SPOT_SHARE * judged.count).toInt())) {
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
     * The share of the [judged] spots that stand out of what is around them the way a LED does: the light at
     * twice the radius of the core around a spot (at least [LED_RING_MIN_PX] away, the median of eight points) is
     * under [LED_RING_SHARE] of the light at the spot. Light spread over a wall or over branches is broken up by
     * the scan into maxima that hardly rise above their surroundings. [scanner] still holds the scan.
     */
    private fun ledLikeShare(scanner: SpotScanner, judged: ReferenceSpots): Double {
        if (judged.count == 0) return 0.0
        val w = scanner.width
        val h = scanner.height
        val ring = FloatArray(8)
        var ledLike = 0
        for (s in 0 until judged.count) {
            val index = judged.index[s]
            val peak = scanner.rawPeak(index)
            if (!(peak > 0f)) continue
            val d = max(LED_RING_MIN_PX, (2 * scanner.coreRadius(index)).roundToInt()).coerceAtMost(LED_RING_MAX_PX)
            val e = (d / SQRT2).roundToInt()
            val x = index % w
            val y = index / w
            var k = 0
            for ((dx, dy) in RING_DIRECTIONS) {
                val step = if (dx != 0 && dy != 0) e else d
                val rx = x + dx * step
                val ry = y + dy * step
                ring[k++] = if (rx in 0 until w && ry in 0 until h) scanner.rawAt(ry * w + rx) else 0f
            }
            ring.sort()
            if ((ring[3] + ring[4]) / 2 < LED_RING_SHARE * peak) ledLike++
        }
        return ledLike.toDouble() / judged.count
    }

    /**
     * Whether the spot at [index] is a solid blob of some size: the pixels connected to it within [BLOWN_REACH]
     * of it that are at half of its height or more number at least [minArea] ([BLOWN_MIN_AREA] is a disc of a
     * radius of about 11 px) and fill at least [BLOWN_FILL] of the box around them. LEDs merged and blown up by far
     * too much light make such blobs. A single clipped LED is smaller (cores of 5 to 6 px radius at the most on a
     * phone), and the edge of a lamp that the hand moved between the two frames leaves a thin crescent, which fills
     * little of its box. [scanner] still holds the scan.
     */
    private fun isBlownBlob(scanner: SpotScanner, index: Int, minArea: Int = BLOWN_MIN_AREA): Boolean {
        val w = scanner.width
        val h = scanner.height
        val half = 0.5f * scanner.rawPeak(index)
        if (!(half > 0f)) return false
        // start at the brightest pixel next to the spot: the spot itself may sit just off it
        var start = index
        val sx = index % w
        val sy = index / w
        for (yy in max(0, sy - 1)..min(h - 1, sy + 1)) {
            for (xx in max(0, sx - 1)..min(w - 1, sx + 1)) {
                if (scanner.rawAt(yy * w + xx) > scanner.rawAt(start)) start = yy * w + xx
            }
        }
        val x0 = max(0, sx - BLOWN_REACH)
        val y0 = max(0, sy - BLOWN_REACH)
        val x1 = min(w - 1, sx + BLOWN_REACH)
        val y1 = min(h - 1, sy + BLOWN_REACH)
        val bw = x1 - x0 + 1
        val seen = BooleanArray(bw * (y1 - y0 + 1))
        val stack = IntArray(seen.size)
        var top = 0
        seen[(start / w - y0) * bw + start % w - x0] = true
        stack[top++] = start
        var area = 0
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        while (top > 0) {
            val i = stack[--top]
            val x = i % w
            val y = i / w
            area++
            minX = min(minX, x)
            maxX = max(maxX, x)
            minY = min(minY, y)
            maxY = max(maxY, y)
            for ((dx, dy) in NEIGHBOURS) {
                val nx = x + dx
                val ny = y + dy
                if (nx < x0 || nx > x1 || ny < y0 || ny > y1) continue
                val cell = (ny - y0) * bw + nx - x0
                if (seen[cell] || scanner.rawAt(ny * w + nx) < half) continue
                seen[cell] = true
                stack[top++] = ny * w + nx
            }
        }
        if (area < minArea) return false
        return area >= BLOWN_FILL * (maxX - minX + 1) * (maxY - minY + 1)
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

        /**
         * More spots than this many times the LEDs: stray light. A LED that clips may break up into two or three
         * maxima (its halo, a flare), and some LEDs have reflections; light spread over a wall gives hundreds.
         */
        const val STRAY_LIGHT_FACTOR = 3

        /**
         * With stray light, the brightest N spots are taken for LEDs when at least this share of them stands out of
         * its surroundings: the light [LED_RING_MIN_PX] to [LED_RING_MAX_PX] around (twice the radius of the core)
         * is under [LED_RING_SHARE] of the light at the spot. A Gaussian spot has 6 % of its peak at twice its core
         * radius (2.35 sigma); a maximum of light spread over a wall has most of it, and even the rough texture of
         * the tests (the added light varies by 0.4 to 1, in linear light by about 0.2 to 1) leaves half of it.
         */
        const val MIN_LED_LIKE_SHARE = 0.5
        const val LED_RING_SHARE = 0.25f
        const val LED_RING_MIN_PX = 4
        const val LED_RING_MAX_PX = 16
        const val SQRT2 = 1.4142135623730951

        /** the eight points of that ring: along the axes and the diagonals */
        val RING_DIRECTIONS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)

        /** One or two clipped spots are blown LEDs when they are solid blobs of this size: see [isBlownBlob]. */
        const val BLOWN_REACH = 24
        const val BLOWN_MIN_AREA = 400
        const val BLOWN_FILL = 0.5
        val NEIGHBOURS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

        /**
         * One or two spots of which one is a solid blob of this size up to [BLOWN_MIN_AREA] keep their level, clipped
         * or not: at twice the level the blob would likely be a blown one, and the level would be halved back. Half
         * of [BLOWN_MIN_AREA], so that a blown blob whose level is halved lands in this band. The part of a clipped
         * Gaussian spot at half of its height or more grows by 2 pi sigma^2 ln 2 (4.4 sigma^2) px when the level is
         * doubled: less than the 200 px of the band up to a sigma of 6.8 px. Unclipped, that part does not grow at
         * all; it is 4.4 sigma^2 px, in the band from a sigma of 6.8 px, the same bound. An evenly lit disc (a LED
         * out of focus right in front of the lens) keeps its size until it clips, and holds as well.
         */
        const val BLOWN_HOLD_AREA = BLOWN_MIN_AREA / 2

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

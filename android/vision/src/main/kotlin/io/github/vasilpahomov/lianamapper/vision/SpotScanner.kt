package io.github.vasilpahomov.lianamapper.vision

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds the bright spots of a frame against the frame taken with every LED off: the local maxima of the
 * smoothed difference of the two in linear light.
 *
 * The work is proportional to the lit area, not to the frame: one pass over the bytes picks the pixels that
 * are above the threshold ("candidates"), and only those are smoothed and tested. That is what keeps a 2 MP
 * frame at a few milliseconds. Pixels below the threshold count as zero in the smoothing, which is harmless
 * for telling where the maxima are.
 *
 * One instance serves frames of one size and is reused from frame to frame; not thread-safe.
 */
internal class SpotScanner(val width: Int, val height: Int) {
    private val lut = Srgb.toLinear

    /** frame - none in linear light at the candidates, zero elsewhere */
    private val raw = FloatArray(width * height)

    /** [raw] smoothed with the 5x5 binomial kernel (sigma 1 px) at the candidates, zero elsewhere */
    private val smooth = FloatArray(width * height)

    private val candidates = IntArray(max(64, (width.toLong() * height * MAX_CANDIDATE_SHARE).toInt()))

    /** Pixels above the threshold in the last scan. */
    var candidateCount = 0
        private set

    /** The last scan met more candidates than it can hold: the frame is mostly "lit", its spots mean little. */
    var overflow = false
        private set

    /** Spots of the last scan, in raster order of their brightest pixel. */
    var peakCount = 0
        private set
    var peakX = FloatArray(256)
        private set
    var peakY = FloatArray(256)
        private set

    /** smoothed value at the maximum */
    var peakValue = FloatArray(256)
        private set

    /** pixel index (y * width + x) of the maximum */
    var peakIndex = IntArray(256)
        private set

    private var parent = IntArray(256)
    private var sumX = DoubleArray(256)
    private var sumY = DoubleArray(256)
    private var sumW = DoubleArray(256)

    /**
     * Scans the window [x0, x1) x [y0, y1) of [frame]. [enter] is [enterTable] of the candidate threshold;
     * spots are the local maxima whose smoothed value exceeds [peakThreshold].
     */
    fun scan(
        frame: ByteArray,
        none: ByteArray,
        enter: IntArray,
        peakThreshold: Float,
        x0: Int = 0,
        y0: Int = 0,
        x1: Int = width,
        y1: Int = height,
    ) {
        clear()
        collect(frame, none, enter, x0, y0, x1, y1)
        smoothCandidates()
        findPeaks(peakThreshold)
        mergePeaks()
    }

    /** Forgets the last scan; the scratch images are zero again. */
    fun clear() {
        for (k in 0 until candidateCount) {
            val i = candidates[k]
            raw[i] = 0f
            smooth[i] = 0f
        }
        candidateCount = 0
        peakCount = 0
        overflow = false
    }

    fun candidateAt(k: Int): Int = candidates[k]

    /** frame - none in linear light at a pixel; zero where the pixel was not a candidate of the last scan */
    fun rawAt(index: Int): Float = raw[index]

    /** The largest [rawAt] in the 3x3 neighbourhood of a pixel: the height of a spot, free of the smoothing. */
    fun rawPeak(index: Int): Float {
        val x = index % width
        val y = index / width
        var best = 0f
        for (yy in max(0, y - 1)..min(height - 1, y + 1)) {
            for (xx in max(0, x - 1)..min(width - 1, x + 1)) {
                val v = raw[yy * width + xx]
                if (v > best) best = v
            }
        }
        return best
    }

    /**
     * Radius of the core of the spot at [index]: of the pixels at or above half of its height in the
     * (2 * reach + 1)^2 window around it. Neighbours closer than that inflate it; good enough for an overlay.
     */
    fun coreRadius(index: Int, reach: Int = 5): Float {
        val x = index % width
        val y = index / width
        val half = 0.5f * rawPeak(index)
        if (half <= 0f) return 0f
        var area = 0
        for (yy in max(0, y - reach)..min(height - 1, y + reach)) {
            for (xx in max(0, x - reach)..min(width - 1, x + reach)) {
                if (raw[yy * width + xx] >= half) area++
            }
        }
        return sqrt(area / Math.PI).toFloat()
    }

    /** Candidates of the last scan whose difference exceeds [threshold]. */
    fun countAbove(threshold: Float): Int {
        var n = 0
        for (k in 0 until candidateCount) if (raw[candidates[k]] > threshold) n++
        return n
    }

    /** The threshold that leaves about [count] candidates of the last scan above it. */
    fun thresholdForCount(count: Int): Float {
        val n = candidateCount
        if (n == 0 || count >= n) return 0f
        val values = FloatArray(n) { raw[candidates[it]] }
        values.sort()
        return values[n - 1 - max(0, count)]
    }

    private fun collect(frame: ByteArray, none: ByteArray, enter: IntArray, x0: Int, y0: Int, x1: Int, y1: Int) {
        // One test per pixel, and one that is almost never met. A cheaper test in front of it (is the pixel
        // above the lowest threshold of the table at all?) saves two loads in a dark room, but when the
        // background sits right at that threshold the processor mispredicts every other pixel and the pass
        // takes five times as long.
        val cap = candidates.size
        var n = 0
        for (y in y0 until y1) {
            var i = y * width + x0
            val end = y * width + x1
            while (i < end) {
                val f = frame[i].toInt() and 0xFF
                val b = none[i].toInt() and 0xFF
                if (f >= enter[b]) {
                    if (n == cap) {
                        overflow = true
                        candidateCount = n
                        return
                    }
                    candidates[n++] = i
                    raw[i] = lut[f] - lut[b]
                }
                i++
            }
        }
        candidateCount = n
    }

    private fun smoothCandidates() {
        val w = width
        val h = height
        for (k in 0 until candidateCount) {
            val i = candidates[k]
            val x = i % w
            val y = i / w
            smooth[i] = if (x >= 2 && x < w - 2 && y >= 2 && y < h - 2) {
                (row(i - 2 * w) + row(i + 2 * w) + 4f * (row(i - w) + row(i + w)) + 6f * row(i)) * (1f / 256f)
            } else {
                smoothAtBorder(x, y)
            }
        }
    }

    private fun row(i: Int): Float = raw[i - 2] + raw[i + 2] + 4f * (raw[i - 1] + raw[i + 1]) + 6f * raw[i]

    /** The same kernel with the image continued by its border pixels. */
    private fun smoothAtBorder(x: Int, y: Int): Float {
        var sum = 0f
        for (dy in -2..2) {
            val yy = (y + dy).coerceIn(0, height - 1)
            var line = 0f
            for (dx in -2..2) {
                val xx = (x + dx).coerceIn(0, width - 1)
                line += BINOMIAL[dx + 2] * raw[yy * width + xx]
            }
            sum += BINOMIAL[dy + 2] * line
        }
        return sum * (1f / 256f)
    }

    private fun findPeaks(threshold: Float) {
        val w = width
        val h = height
        for (k in 0 until candidateCount) {
            val i = candidates[k]
            val v = smooth[i]
            if (v <= threshold) continue
            val x = i % w
            val y = i / w
            val isMax = if (x >= 2 && x < w - 2 && y >= 2 && y < h - 2) isMaxInterior(i, v) else isMaxAtBorder(x, y, i, v)
            if (!isMax) continue
            val left = if (x > 0) smooth[i - 1] else 0f
            val right = if (x < w - 1) smooth[i + 1] else 0f
            val up = if (y > 0) smooth[i - w] else 0f
            val down = if (y < h - 1) smooth[i + w] else 0f
            addPeak(x + subPixel(left, v, right), y + subPixel(up, v, down), v, i)
        }
    }

    /**
     * The largest value of its 5x5 neighbourhood; among equal values the first in raster order, so that a flat
     * top no wider than the window gives one spot.
     */
    private fun isMaxInterior(i: Int, v: Float): Boolean {
        var r = i - 2 * width - 2
        for (dy in 0 until 5) {
            for (dx in 0 until 5) {
                val j = r + dx
                val o = smooth[j]
                if (o > v || (o == v && j < i)) return false
            }
            r += width
        }
        return true
    }

    private fun isMaxAtBorder(x: Int, y: Int, i: Int, v: Float): Boolean {
        for (yy in max(0, y - 2)..min(height - 1, y + 2)) {
            for (xx in max(0, x - 2)..min(width - 1, x + 2)) {
                val j = yy * width + xx
                val o = smooth[j]
                if (o > v || (o == v && j < i)) return false
            }
        }
        return true
    }

    /**
     * Offset of the true maximum from the middle one of three samples, -0.5..0.5: a parabola through their
     * logarithms, which is exact for a Gaussian spot.
     */
    private fun subPixel(a: Float, b: Float, c: Float): Float {
        if (a > 0f && c > 0f) {
            val la = ln(a)
            val lb = ln(b)
            val lc = ln(c)
            val bend = la - 2f * lb + lc
            if (bend < -1e-6f) return (0.5f * (la - lc) / bend).coerceIn(-0.5f, 0.5f)
            return 0f
        }
        val bend = a - 2f * b + c
        return if (bend < -1e-12f) (0.5f * (a - c) / bend).coerceIn(-0.5f, 0.5f) else 0f
    }

    private fun addPeak(x: Float, y: Float, value: Float, index: Int) {
        if (peakCount == peakX.size) {
            val size = peakCount * 2
            peakX = peakX.copyOf(size)
            peakY = peakY.copyOf(size)
            peakValue = peakValue.copyOf(size)
            peakIndex = peakIndex.copyOf(size)
        }
        peakX[peakCount] = x
        peakY[peakCount] = y
        peakValue[peakCount] = value
        peakIndex[peakCount] = index
        peakCount++
    }

    /**
     * Joins maxima that have no valley between them: a clipped spot is a plateau on which the noise of the dark
     * frame leaves several maxima, and they are one spot. Two LEDs that the optics still resolve have a dip of
     * far more than [VALLEY] between them and stay apart.
     */
    private fun mergePeaks() {
        val n = peakCount
        if (n < 2) return
        if (parent.size < n) {
            parent = IntArray(peakX.size)
            sumX = DoubleArray(peakX.size)
            sumY = DoubleArray(peakX.size)
            sumW = DoubleArray(peakX.size)
        }
        for (a in 0 until n) parent[a] = a
        var merged = false
        for (a in 0 until n) {
            val ya = peakIndex[a] / width
            var b = a + 1
            // the spots are in raster order: the rows of the later ones only grow
            while (b < n && peakIndex[b] / width - ya <= MERGE_DISTANCE) {
                val dx = peakX[b] - peakX[a]
                val dy = peakY[b] - peakY[a]
                if (dx * dx + dy * dy <= MERGE_DISTANCE * MERGE_DISTANCE && noValley(a, b)) {
                    val ra = find(a)
                    val rb = find(b)
                    if (ra != rb) {
                        parent[max(ra, rb)] = min(ra, rb)
                        merged = true
                    }
                }
                b++
            }
        }
        if (!merged) return
        for (a in 0 until n) {
            sumX[a] = 0.0
            sumY[a] = 0.0
            sumW[a] = 0.0
        }
        for (a in 0 until n) {
            val r = find(a)
            val v = peakValue[a].toDouble()
            sumX[r] += v * peakX[a]
            sumY[r] += v * peakY[a]
            sumW[r] += v
            if (peakValue[a] > peakValue[r]) {
                peakValue[r] = peakValue[a]
                peakIndex[r] = peakIndex[a]
            }
        }
        var out = 0
        for (a in 0 until n) {
            // a root is the lowest index of its set, so it is never overwritten before it is read
            if (parent[a] != a) continue
            peakX[out] = (sumX[a] / sumW[a]).toFloat()
            peakY[out] = (sumY[a] / sumW[a]).toFloat()
            peakValue[out] = peakValue[a]
            peakIndex[out] = peakIndex[a]
            out++
        }
        peakCount = out
    }

    private fun find(a: Int): Int {
        var r = a
        while (parent[r] != r) {
            parent[r] = parent[parent[r]]
            r = parent[r]
        }
        return r
    }

    private fun noValley(a: Int, b: Int): Boolean {
        val xa = peakIndex[a] % width
        val ya = peakIndex[a] / width
        val xb = peakIndex[b] % width
        val yb = peakIndex[b] / width
        val steps = max(abs(xb - xa), abs(yb - ya))
        val floor = VALLEY * min(peakValue[a], peakValue[b])
        for (s in 1 until steps) {
            val x = xa + ((xb - xa) * s.toFloat() / steps).roundToInt()
            val y = ya + ((yb - ya) * s.toFloat() / steps).roundToInt()
            if (smooth[y * width + x] < floor) return false
        }
        return true
    }

    companion object {
        /** A frame with more than this share of its pixels above the threshold is not worth looking for spots in. */
        const val MAX_CANDIDATE_SHARE = 0.4

        /** Maxima farther apart than this are never one spot, pixels. */
        private const val MERGE_DISTANCE = 10

        /** Two maxima are one spot when the smoothed image between them stays above this share of the lower one. */
        private const val VALLEY = 0.98f

        private val BINOMIAL = floatArrayOf(1f, 4f, 6f, 4f, 1f)

        /**
         * enter[b] is the lowest luma that is more than [threshold] (linear light) above a background of luma b;
         * 256 where there is none.
         */
        fun enterTable(threshold: Float): IntArray {
            val lut = Srgb.toLinear
            val table = IntArray(256)
            var v = 0
            for (b in 0..255) {
                while (v < 256 && lut[v] - lut[b] <= threshold) v++
                table[b] = v
            }
            return table
        }
    }
}

/**
 * The spots of the frame with every LED lit against the frame with every LED off. Shared by the decoder (its
 * reference constellation) and by the preview analysis.
 */
internal class ReferenceSpots(
    /** a pixel is lit by the garland when its difference exceeds this, linear light */
    val threshold: Float,
    /** standard deviation of the difference on the background, linear light */
    val noise: Float,
    /** the lit area had to be limited: the room is bright or the LEDs are far too bright */
    val capped: Boolean,
    val count: Int,
    val x: FloatArray,
    val y: FloatArray,
    /** pixel index of the brightest pixel of each spot */
    val index: IntArray,
    /** the lit frame at the spot in linear light, 0..1 of the full scale */
    val peak: FloatArray,
    val clipped: BooleanArray,
) {
    val clippedShare: Double
        get() = if (count == 0) 0.0 else (0 until count).count { clipped[it] }.toDouble() / count

    val medianPeak: Double
        get() {
            if (count == 0) return 0.0
            val sorted = peak.copyOf(count)
            sorted.sort()
            return sorted[count / 2].toDouble()
        }

    /**
     * The [n] spots with the highest peaks, all of them when there are no more. A garland of n LEDs cannot show
     * more than n: the rest are its light elsewhere (on walls, in reflections, the ripples of a halo).
     */
    fun brightest(n: Int): ReferenceSpots {
        if (count <= n) return this
        if (n <= 0) return without(BooleanArray(count) { true })
        val sorted = peak.copyOf(count)
        sorted.sort()
        val cut = sorted[count - n]
        var above = 0
        for (i in 0 until count) if (peak[i] > cut) above++
        // of the spots exactly at the cut, as many as make n
        var ties = n - above
        val drop = BooleanArray(count)
        for (i in 0 until count) {
            drop[i] = when {
                peak[i] > cut -> false
                peak[i] == cut && ties > 0 -> {
                    ties--
                    false
                }
                else -> true
            }
        }
        return without(drop)
    }

    /** Spots within [margin] pixels of the border of a [width] x [height] image. */
    fun nearBorder(width: Int, height: Int, margin: Float): Int {
        var n = 0
        for (i in 0 until count) {
            if (x[i] < margin || y[i] < margin || x[i] > width - 1 - margin || y[i] > height - 1 - margin) n++
        }
        return n
    }

    /** The same spots without those flagged in [drop] (the first [count] entries); the threshold and the noise stay. */
    fun without(drop: BooleanArray): ReferenceSpots {
        var n = 0
        for (i in 0 until count) if (!drop[i]) n++
        if (n == count) return this
        val keep = IntArray(n)
        var k = 0
        for (i in 0 until count) if (!drop[i]) keep[k++] = i
        return ReferenceSpots(
            threshold, noise, capped, n,
            FloatArray(n) { x[keep[it]] }, FloatArray(n) { y[keep[it]] }, IntArray(n) { index[keep[it]] },
            FloatArray(n) { peak[keep[it]] }, BooleanArray(n) { clipped[keep[it]] },
        )
    }
}

internal object SpotAnalysis {
    /** The threshold is this many standard deviations of the background noise, at least. */
    private const val NOISE_FACTOR = 6f

    /** ... and at least this much of the full scale: seven luma codes above black. */
    private const val MIN_THRESHOLD = 0.003f

    /**
     * ... and at least this share of the typical spot. It keeps the wide halo around a LED (about 1 % of its
     * peak) out of the lit area while LEDs ten times fainter than the typical one still get a few pixels.
     */
    private const val RELATIVE_THRESHOLD = 0.05f

    /** The lit area may not exceed this share of the image. */
    const val MAX_MASK_SHARE = 0.15

    private const val NOISE_SAMPLES = 20_000

    /**
     * Finds the spots of [all] against [none]. The candidates of the scan stay in [scanner] (until its next
     * scan) for the caller to build the lit area from: the pixels whose difference exceeds
     * [ReferenceSpots.threshold].
     */
    fun scanReference(scanner: SpotScanner, all: ByteArray, none: ByteArray, ledCount: Int): ReferenceSpots {
        val width = scanner.width
        val height = scanner.height
        val noise = estimateNoise(all, none, width, height)
        var floor = max(NOISE_FACTOR * noise, MIN_THRESHOLD)
        var attempts = 0
        while (true) {
            scanner.scan(all, none, SpotScanner.enterTable(floor), floor)
            if (!scanner.overflow || ++attempts >= 10) break
            floor *= 1.5f
        }
        var capped = attempts > 0
        val found = scanner.peakCount
        if (found == 0) return ReferenceSpots(floor, noise, capped, 0, FloatArray(0), FloatArray(0), IntArray(0), FloatArray(0), BooleanArray(0))

        // the typical spot: the median of the brightest ones, as many as there are LEDs, so that faint
        // clutter (reflections on the floor, ripples of a halo) cannot drag the threshold down
        val heights = FloatArray(found) { scanner.rawPeak(scanner.peakIndex[it]) }
        heights.sort()
        val top = min(found, max(1, ledCount))
        val typical = heights[found - top + top / 2]
        var threshold = max(floor, RELATIVE_THRESHOLD * typical)

        val cap = (MAX_MASK_SHARE * width * height).toInt()
        if (scanner.countAbove(threshold) > cap) {
            threshold = max(threshold, scanner.thresholdForCount(cap))
            capped = true
        }

        var count = 0
        for (i in 0 until found) if (scanner.peakValue[i] > threshold) count++
        val x = FloatArray(count)
        val y = FloatArray(count)
        val index = IntArray(count)
        val peak = FloatArray(count)
        val clipped = BooleanArray(count)
        val lut = Srgb.toLinear
        var n = 0
        for (i in 0 until found) {
            if (scanner.peakValue[i] <= threshold) continue
            x[n] = scanner.peakX[i]
            y[n] = scanner.peakY[i]
            index[n] = scanner.peakIndex[i]
            val luma = maxLuma3x3(all, width, height, scanner.peakIndex[i])
            peak[n] = if (luma >= Srgb.CLIP_LUMA) 1f else lut[luma]
            clipped[n] = luma >= Srgb.CLIP_LUMA
            n++
        }
        return ReferenceSpots(threshold, noise, capped, count, x, y, index, peak, clipped)
    }

    /**
     * Standard deviation of frame - none (linear light) on the background, from the median of its absolute
     * value over a grid of samples: the lit area is a small part of the image and does not move a median.
     */
    fun estimateNoise(frame: ByteArray, none: ByteArray, width: Int, height: Int): Float {
        val lut = Srgb.toLinear
        val step = max(1, sqrt(width.toDouble() * height / NOISE_SAMPLES).toInt())
        val values = FloatArray(ceil(width.toDouble() / step).toInt() * ceil(height.toDouble() / step).toInt())
        var n = 0
        var y = step / 2
        while (y < height) {
            var x = step / 2
            while (x < width) {
                val i = y * width + x
                values[n++] = abs(lut[frame[i].toInt() and 0xFF] - lut[none[i].toInt() and 0xFF])
                x += step
            }
            y += step
        }
        if (n == 0) return 0f
        values.sort(0, n)
        return 1.4826f * values[n / 2]
    }

    /** Median luma of a frame, 0..255, from every [step]-th pixel in both directions. */
    fun medianLuma(frame: ByteArray, width: Int, height: Int, step: Int = 2): Double {
        val histogram = IntArray(256)
        var n = 0
        var y = 0
        while (y < height) {
            var i = y * width
            val end = i + width
            while (i < end) {
                histogram[frame[i].toInt() and 0xFF]++
                n++
                i += step
            }
            y += step
        }
        var seen = 0
        for (v in 0..255) {
            seen += histogram[v]
            if (2 * seen >= n) return v.toDouble()
        }
        return 255.0
    }

    private fun maxLuma3x3(frame: ByteArray, width: Int, height: Int, index: Int): Int {
        val x = index % width
        val y = index / width
        var best = 0
        for (yy in max(0, y - 1)..min(height - 1, y + 1)) {
            for (xx in max(0, x - 1)..min(width - 1, x + 1)) {
                val v = frame[yy * width + xx].toInt() and 0xFF
                if (v > best) best = v
            }
        }
        return best
    }
}

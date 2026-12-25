package io.github.vasilpahomov.lianamapper.vision

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** An affine map of the image plane: x' = a x + b y + c, y' = d x + e y + f. Here always reference -> frame. */
internal class Affine(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
    fun x(px: Double, py: Double): Double = a * px + b * py + c
    fun y(px: Double, py: Double): Double = d * px + e * py + f

    val determinant: Double get() = a * e - b * d

    /** The point of the reference frame that this map takes to ([px], [py]). */
    fun inverseX(px: Double, py: Double): Double = (e * (px - c) - b * (py - f)) / determinant
    fun inverseY(px: Double, py: Double): Double = (-d * (px - c) + a * (py - f)) / determinant

    companion object {
        val IDENTITY = Affine(1.0, 0.0, 0.0, 0.0, 1.0, 0.0)
    }
}

internal class Registration(
    val transform: Affine,
    /** spots of the frame that fell on a spot of the reference */
    val inliers: Int,
    /** median distance of those from their reference spots, pixels */
    val residualPx: Double,
)

/**
 * Registers the spots of a frame to the spots of the reference frame of a station.
 *
 * A frame shows a subset of the reference constellation, moved by the hand. First a global search finds the
 * translation: every spot of the frame votes for the shifts that put it on a reference spot, over a window of
 * +-[radius] pixels around the transform of the previous frame. Being global, it cannot lock onto a neighbouring
 * LED the way a nearest-neighbour iteration does once the motion exceeds half the spacing of the LEDs. Then
 * matched spots refine the transform to an affine one (roll, and the shear of a rolling shutter).
 *
 * The votes are counted on a map of the reference spots drawn as small blobs of equal height, not on the
 * blurred reference image itself: a spot of the frame then scores for being near a reference spot, however
 * bright or faint that one is.
 */
internal class Registrar(
    private val width: Int,
    private val height: Int,
    private val refX: FloatArray,
    private val refY: FloatArray,
    private val refCount: Int,
    /**
     * How far from its reference spot a spot of a frame may end up and still be matched to it, pixels: the
     * registration refines to this distance. Larger spots are found less precisely. It is lowered to a third of the
     * distance between neighbouring reference spots, so that another reference spot is hardly ever nearer: of the
     * distance that a tenth of the spots have a neighbour within ([SPACING_QUANTILE]). One pair of LEDs that happen
     * to be in line with the camera must not hold every station to [FINAL_GATE]; the median residual and the
     * refit without outliers do not care about a few spots matched to a neighbour. Never below [FINAL_GATE], never
     * above [FIRST_GATE].
     */
    matchGate: Double = FINAL_GATE,
) {
    /** half-width of the translation search, pixels: 2.5 % of the image width (40 px at 1600) */
    val radius: Int = max(8, (SEARCH_SHARE * width).roundToInt())

    private val side = 2 * radius + 1
    private val votes = IntArray(side * side)

    /** the reference spots as blobs of height [SPLAT_HEIGHT], sigma [SPLAT_SIGMA] */
    private val splat = ByteArray(width * height)

    // the reference spots by cell of a grid, for nearest-neighbour queries
    private val gridW = width / CELL + 1
    private val gridH = height / CELL + 1
    private val cellStart = IntArray(gridW * gridH + 1)
    private val cellItems = IntArray(refCount)

    /** centroid of the reference spots: where the shift of a frame is measured */
    val centerX: Double
    val centerY: Double

    /** false when the reference spots lie along a line: an affine fit is then undetermined across it */
    private val spreadOk: Boolean

    /**
     * How far from its expected place a lone spot may be matched: a third of the smallest distance between two
     * reference spots, so that no other reference spot can be nearer (at most the search radius).
     */
    private val looseGate: Double

    /** the matching distance the refinement ends with: [FINAL_GATE] or more, see the constructor */
    val finalGate: Double

    private var matchRef = IntArray(256)
    private var matchPeak = IntArray(256)
    private var residual = DoubleArray(256)
    private var sortBuffer = DoubleArray(256)

    init {
        var sx = 0.0
        var sy = 0.0
        for (i in 0 until refCount) {
            sx += refX[i]
            sy += refY[i]
        }
        centerX = if (refCount > 0) sx / refCount else (width - 1) / 2.0
        centerY = if (refCount > 0) sy / refCount else (height - 1) / 2.0
        spreadOk = minorSpread(refX, refY, refCount) >= MIN_SPREAD_SHARE * width
        drawSplats()
        buildGrid()
        val spacing = smallestSpacing()
        looseGate = (spacing / 3).coerceIn(FIRST_GATE, radius.toDouble())
        finalGate = if (matchGate <= FINAL_GATE) FINAL_GATE else min(matchGate, neighbourSpacing() / 3).coerceIn(FINAL_GATE, FIRST_GATE)
    }

    /**
     * Registers the [n] spots at ([px], [py]) of a frame, starting from the transform [prev] of the last
     * accepted frame. Null when no spot of the frame can be put on a reference spot.
     */
    fun register(px: FloatArray, py: FloatArray, n: Int, prev: Affine): Registration? {
        if (n == 0 || refCount == 0) return null
        ensureCapacity(n)
        // one or two spots match the constellation at many shifts: there the search is left out and each spot
        // goes to the reference spot nearest to it, as far away as that choice is still unambiguous
        val searched = n >= MIN_SEARCH_SPOTS
        var t = if (searched) search(px, py, n, prev) else prev
        var gate = if (searched) FIRST_GATE else looseGate
        for (round in 0 until ROUNDS) {
            var m = match(px, py, n, t, gate)
            if (m == 0) return null
            t = fit(px, py, m, t)
            val median = residuals(px, py, m, t)
            val limit = max(1.0, 2.5 * median)
            var kept = 0
            for (i in 0 until m) {
                if (residual[i] <= limit) {
                    matchRef[kept] = matchRef[i]
                    matchPeak[kept] = matchPeak[i]
                    kept++
                }
            }
            if (kept in 1 until m) {
                m = kept
                t = fit(px, py, m, t)
            }
            gate = max(finalGate, min(FIRST_GATE, gate) * 0.7)
        }
        val m = match(px, py, n, t, finalGate)
        if (m == 0) return null
        return Registration(t, m, residuals(px, py, m, t))
    }

    /** Distance from a point of the reference frame to the nearest reference spot, pixels; [limit] when none is nearer. */
    fun distanceToSpot(x: Double, y: Double, limit: Double): Double {
        val j = nearest(x, y, limit)
        if (j < 0) return limit
        val dx = refX[j] - x
        val dy = refY[j] - y
        return sqrt(dx * dx + dy * dy)
    }

    /** How far [t] moves the middle of the constellation, pixels. */
    fun shiftOf(t: Affine): Double {
        val dx = t.x(centerX, centerY) - centerX
        val dy = t.y(centerX, centerY) - centerY
        return sqrt(dx * dx + dy * dy)
    }

    /** Median over the reference spots of the distance [t] moves them, pixels. */
    fun medianShift(t: Affine): Double {
        if (refCount == 0) return 0.0
        val d = DoubleArray(refCount)
        for (i in 0 until refCount) {
            val x = refX[i].toDouble()
            val y = refY[i].toDouble()
            val dx = t.x(x, y) - x
            val dy = t.y(x, y) - y
            d[i] = sqrt(dx * dx + dy * dy)
        }
        d.sort()
        return d[refCount / 2]
    }

    private fun search(px: FloatArray, py: FloatArray, n: Int, prev: Affine): Affine {
        votes.fill(0)
        val det = prev.determinant
        val stride = max(1, n / MAX_SEARCH_SPOTS)
        val r = radius
        var k = 0
        while (k < n) {
            // where the spot would be in the reference if the camera had not moved since the previous frame
            val qx = px[k] - prev.c
            val qy = py[k] - prev.f
            val bx = ((prev.e * qx - prev.b * qy) / det).roundToInt()
            val by = ((-prev.d * qx + prev.a * qy) / det).roundToInt()
            val xa = max(bx - r, 0)
            val xb = min(bx + r, width - 1)
            if (xa <= xb) {
                for (y in max(by - r, 0)..min(by + r, height - 1)) {
                    var s = y * width + xa
                    var o = (y - by + r) * side + (xa - bx + r)
                    for (x in xa..xb) {
                        votes[o] += splat[s]
                        o++
                        s++
                    }
                }
            }
            k += stride
        }
        var best = -1.0
        var bestDx = 0
        var bestDy = 0
        val rr = (r * r).toDouble()
        for (dy in -r..r) {
            for (dx in -r..r) {
                val v = votes[(dy + r) * side + dx + r]
                if (v == 0) continue
                // between two shifts that explain the frame equally well the smaller motion is the likelier one
                val score = v * (1.0 - DISTANCE_PENALTY * (dx * dx + dy * dy) / rr)
                if (score > best) {
                    best = score
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        // reference = (reference under prev) + (dx, dy), hence the new translation
        return Affine(
            prev.a, prev.b, prev.c - (prev.a * bestDx + prev.b * bestDy),
            prev.d, prev.e, prev.f - (prev.d * bestDx + prev.e * bestDy),
        )
    }

    /** Pairs every spot of the frame with the nearest reference spot within [gate] pixels of where [t] puts it. */
    private fun match(px: FloatArray, py: FloatArray, n: Int, t: Affine, gate: Double): Int {
        val det = t.determinant
        var m = 0
        for (k in 0 until n) {
            val qx = px[k] - t.c
            val qy = py[k] - t.f
            val rx = (t.e * qx - t.b * qy) / det
            val ry = (-t.d * qx + t.a * qy) / det
            val j = nearest(rx, ry, gate)
            if (j >= 0) {
                matchRef[m] = j
                matchPeak[m] = k
                m++
            }
        }
        return m
    }

    private fun nearest(x: Double, y: Double, gate: Double): Int {
        val cx0 = max(0, ((x - gate) / CELL).toInt())
        val cx1 = min(gridW - 1, ((x + gate) / CELL).toInt())
        val cy0 = max(0, ((y - gate) / CELL).toInt())
        val cy1 = min(gridH - 1, ((y + gate) / CELL).toInt())
        if (x + gate < 0 || y + gate < 0) return -1
        var best = -1
        var bestD = gate * gate
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val cell = cy * gridW + cx
                for (s in cellStart[cell] until cellStart[cell + 1]) {
                    val j = cellItems[s]
                    val dx = refX[j] - x
                    val dy = refY[j] - y
                    val d = dx * dx + dy * dy
                    if (d <= bestD) {
                        bestD = d
                        best = j
                    }
                }
            }
        }
        return best
    }

    /**
     * The map of the first [m] pairs: least-squares affine when there are enough of them and they span the
     * plane, a shift with a roll for fewer, and a shift alone (median, with the linear part of [t]) when even
     * that is undetermined or comes out implausible for a hand.
     */
    private fun fit(px: FloatArray, py: FloatArray, m: Int, t: Affine): Affine {
        if (m >= MIN_RIGID_PAIRS) {
            var mrx = 0.0
            var mry = 0.0
            var mqx = 0.0
            var mqy = 0.0
            for (i in 0 until m) {
                mrx += refX[matchRef[i]]
                mry += refY[matchRef[i]]
                mqx += px[matchPeak[i]]
                mqy += py[matchPeak[i]]
            }
            mrx /= m
            mry /= m
            mqx /= m
            mqy /= m
            var sxx = 0.0
            var sxy = 0.0
            var syy = 0.0
            var sxu = 0.0
            var syu = 0.0
            var sxv = 0.0
            var syv = 0.0
            for (i in 0 until m) {
                val dx = refX[matchRef[i]] - mrx
                val dy = refY[matchRef[i]] - mry
                val du = px[matchPeak[i]] - mqx
                val dv = py[matchPeak[i]] - mqy
                sxx += dx * dx
                sxy += dx * dy
                syy += dy * dy
                sxu += dx * du
                syu += dy * du
                sxv += dx * dv
                syv += dy * dv
            }
            val det = sxx * syy - sxy * sxy
            // the matched spots themselves must span the plane, not only the whole constellation
            val minor = (sxx + syy - sqrt((sxx - syy) * (sxx - syy) + 4 * sxy * sxy)) / (2 * m)
            if (m >= MIN_AFFINE_PAIRS && spreadOk && det > 0 && sqrt(max(0.0, minor)) >= MIN_SPREAD_SHARE * width) {
                val a = (sxu * syy - syu * sxy) / det
                val b = (syu * sxx - sxu * sxy) / det
                val d = (sxv * syy - syv * sxy) / det
                val e = (syv * sxx - sxv * sxy) / det
                if (abs(a - 1) <= MAX_LINEAR && abs(e - 1) <= MAX_LINEAR && abs(b) <= MAX_LINEAR && abs(d) <= MAX_LINEAR) {
                    return Affine(a, b, mqx - a * mrx - b * mry, d, e, mqy - d * mrx - e * mry)
                }
            }
            // fewer spots, or spots along a line: a hand mostly shifts and rolls the picture, and a roll is
            // determined by any two spots that are far enough apart
            if (sqrt((sxx + syy) / m) >= MIN_SPREAD_SHARE * width) {
                val angle = atan2(sxv - syu, sxu + syv)
                if (abs(angle) <= MAX_LINEAR) {
                    val c = cos(angle)
                    val s = sin(angle)
                    return Affine(c, -s, mqx - c * mrx + s * mry, s, c, mqy - s * mrx - c * mry)
                }
            }
        }
        for (i in 0 until m) {
            val rx = refX[matchRef[i]].toDouble()
            val ry = refY[matchRef[i]].toDouble()
            sortBuffer[i] = px[matchPeak[i]] - (t.a * rx + t.b * ry)
        }
        val c = medianOf(sortBuffer, m)
        for (i in 0 until m) {
            val rx = refX[matchRef[i]].toDouble()
            val ry = refY[matchRef[i]].toDouble()
            sortBuffer[i] = py[matchPeak[i]] - (t.d * rx + t.e * ry)
        }
        val f = medianOf(sortBuffer, m)
        return Affine(t.a, t.b, c, t.d, t.e, f)
    }

    /** Fills [residual] for the first [m] pairs and returns its median. */
    private fun residuals(px: FloatArray, py: FloatArray, m: Int, t: Affine): Double {
        for (i in 0 until m) {
            val rx = refX[matchRef[i]].toDouble()
            val ry = refY[matchRef[i]].toDouble()
            val dx = t.x(rx, ry) - px[matchPeak[i]]
            val dy = t.y(rx, ry) - py[matchPeak[i]]
            residual[i] = sqrt(dx * dx + dy * dy)
            sortBuffer[i] = residual[i]
        }
        return medianOf(sortBuffer, m)
    }

    private fun medianOf(values: DoubleArray, m: Int): Double {
        values.sort(0, m)
        return values[m / 2]
    }

    private fun ensureCapacity(n: Int) {
        if (matchRef.size >= n) return
        val size = max(n, matchRef.size * 2)
        matchRef = IntArray(size)
        matchPeak = IntArray(size)
        residual = DoubleArray(size)
        sortBuffer = DoubleArray(size)
    }

    /** The smallest distance between two reference spots; the search radius when it is not smaller than that. */
    private fun smallestSpacing(): Double {
        var best = radius.toDouble() * 3
        for (i in 0 until refCount) {
            val x = refX[i].toDouble()
            val y = refY[i].toDouble()
            val cx0 = max(0, ((x - best) / CELL).toInt())
            val cx1 = min(gridW - 1, ((x + best) / CELL).toInt())
            val cy0 = max(0, ((y - best) / CELL).toInt())
            val cy1 = min(gridH - 1, ((y + best) / CELL).toInt())
            for (cy in cy0..cy1) {
                for (cx in cx0..cx1) {
                    val cell = cy * gridW + cx
                    for (s in cellStart[cell] until cellStart[cell + 1]) {
                        val j = cellItems[s]
                        if (j == i) continue
                        val dx = refX[j] - x
                        val dy = refY[j] - y
                        val d = sqrt(dx * dx + dy * dy)
                        if (d < best) best = d
                    }
                }
            }
        }
        return best
    }

    /**
     * The distance within which [SPACING_QUANTILE] of the reference spots have a neighbour, pixels; at most
     * [SPACING_REACH] (no more is asked of it).
     */
    private fun neighbourSpacing(): Double {
        if (refCount < 2) return SPACING_REACH
        val nearest = DoubleArray(refCount)
        for (i in 0 until refCount) {
            val x = refX[i].toDouble()
            val y = refY[i].toDouble()
            var best = SPACING_REACH
            val cx0 = max(0, ((x - best) / CELL).toInt())
            val cx1 = min(gridW - 1, ((x + best) / CELL).toInt())
            val cy0 = max(0, ((y - best) / CELL).toInt())
            val cy1 = min(gridH - 1, ((y + best) / CELL).toInt())
            for (cy in cy0..cy1) {
                for (cx in cx0..cx1) {
                    val cell = cy * gridW + cx
                    for (s in cellStart[cell] until cellStart[cell + 1]) {
                        val j = cellItems[s]
                        if (j == i) continue
                        val dx = refX[j] - x
                        val dy = refY[j] - y
                        val d = sqrt(dx * dx + dy * dy)
                        if (d < best) best = d
                    }
                }
            }
            nearest[i] = best
        }
        nearest.sort()
        return nearest[(SPACING_QUANTILE * (refCount - 1)).toInt()]
    }

    private fun drawSplats() {
        val reach = SPLAT_REACH
        val kernel = IntArray((2 * reach + 1) * (2 * reach + 1))
        for (dy in -reach..reach) {
            for (dx in -reach..reach) {
                kernel[(dy + reach) * (2 * reach + 1) + dx + reach] =
                    (SPLAT_HEIGHT * exp(-(dx * dx + dy * dy) / (2.0 * SPLAT_SIGMA * SPLAT_SIGMA))).roundToInt()
            }
        }
        for (i in 0 until refCount) {
            val cx = refX[i].roundToInt()
            val cy = refY[i].roundToInt()
            for (dy in -reach..reach) {
                val y = cy + dy
                if (y < 0 || y >= height) continue
                for (dx in -reach..reach) {
                    val x = cx + dx
                    if (x < 0 || x >= width) continue
                    val v = kernel[(dy + reach) * (2 * reach + 1) + dx + reach]
                    // the larger of overlapping blobs, not their sum: a spot of the frame counts once
                    if (v > splat[y * width + x]) splat[y * width + x] = v.toByte()
                }
            }
        }
    }

    private fun buildGrid() {
        val cellOf = IntArray(refCount)
        for (i in 0 until refCount) {
            val cx = (refX[i] / CELL).toInt().coerceIn(0, gridW - 1)
            val cy = (refY[i] / CELL).toInt().coerceIn(0, gridH - 1)
            cellOf[i] = cy * gridW + cx
            cellStart[cellOf[i] + 1]++
        }
        for (c in 0 until gridW * gridH) cellStart[c + 1] += cellStart[c]
        val next = cellStart.copyOf()
        for (i in 0 until refCount) cellItems[next[cellOf[i]]++] = i
    }

    companion object {
        private const val SEARCH_SHARE = 0.025

        /** The search uses at most about this many spots of a frame; more only cost time. */
        private const val MAX_SEARCH_SPOTS = 300

        /** Fewer spots than this are matched to the nearest reference spots without a search. */
        private const val MIN_SEARCH_SPOTS = 3

        /** How much a shift at the edge of the search window is marked down against no shift at all. */
        private const val DISTANCE_PENALTY = 0.1

        private const val SPLAT_SIGMA = 1.5
        private const val SPLAT_REACH = 4
        private const val SPLAT_HEIGHT = 100

        private const val CELL = 8

        /** Matching distance of the first refinement round, pixels; it shrinks to [FINAL_GATE]. */
        private const val FIRST_GATE = 4.0
        private const val FINAL_GATE = 2.0

        /** see the matchGate of the constructor: 3 * [FIRST_GATE], beyond which the spacing does not lower the gate */
        private const val SPACING_QUANTILE = 0.1
        private const val SPACING_REACH = 12.0
        private const val ROUNDS = 4

        /**
         * From this many matched spots an affine map is fitted, from [MIN_RIGID_PAIRS] a shift with a roll, below
         * a shift. Two spots are enough for the roll: a frame is only read where it is lit, so the map has to be
         * right at its own spots and nowhere else.
         */
        private const val MIN_AFFINE_PAIRS = 12
        private const val MIN_RIGID_PAIRS = 2

        /** The spots must spread at least this share of the image width across their thinnest direction (RMS). */
        private const val MIN_SPREAD_SHARE = 0.03

        /** The linear part may differ from the identity by this much per element: about 4.5 degrees of roll. */
        private const val MAX_LINEAR = 0.08

        /** RMS extent of the points across their thinnest direction. */
        private fun minorSpread(x: FloatArray, y: FloatArray, n: Int): Double {
            if (n < 3) return 0.0
            var mx = 0.0
            var my = 0.0
            for (i in 0 until n) {
                mx += x[i]
                my += y[i]
            }
            mx /= n
            my /= n
            var sxx = 0.0
            var sxy = 0.0
            var syy = 0.0
            for (i in 0 until n) {
                val dx = x[i] - mx
                val dy = y[i] - my
                sxx += dx * dx
                sxy += dx * dy
                syy += dy * dy
            }
            val minor = (sxx + syy - sqrt((sxx - syy) * (sxx - syy) + 4 * sxy * sxy)) / (2 * n)
            return sqrt(max(0.0, minor))
        }
    }
}

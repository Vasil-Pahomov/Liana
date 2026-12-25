package io.github.vasilpahomov.lianamapper.recon

import kotlin.math.hypot
import kotlin.math.sqrt

/** What the wire says about distances: LEDs i and i + g are at most g pitches apart. */
internal object Wire {
    /** a LED with two views is dropped when it is this many pitches per step from EITHER nearest known neighbour */
    const val TWO_VIEW_FACTOR = 1.5

    /** any LED is dropped when it is this many pitches per step from BOTH nearest known neighbours */
    const val BOTH_FACTOR = 1.3
    private const val MIN_TRUSTED_PAIRS = 5

    /** Distance between two LEDs of [x] (3 per LED). */
    fun distance(x: DoubleArray, a: Int, b: Int): Double {
        val dx = x[3 * a] - x[3 * b]
        val dy = x[3 * a + 1] - x[3 * b + 1]
        val dz = x[3 * a + 2] - x[3 * b + 2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /**
     * The longest distance wire neighbours are found at: the 90th percentile over the adjacent pairs whose LEDs
     * both have three or more views (over all adjacent pairs when there are too few of those). NaN when no two
     * adjacent LEDs are known.
     */
    fun longPitch(x: DoubleArray, views: IntArray): Double {
        val n = views.size
        val trusted = DoubleArray(n)
        val all = DoubleArray(n)
        var nt = 0
        var na = 0
        for (j in 0 until n - 1) {
            if (x[3 * j].isNaN() || x[3 * j + 3].isNaN()) continue
            val d = distance(x, j, j + 1)
            all[na++] = d
            if (views[j] >= 3 && views[j + 1] >= 3) trusted[nt++] = d
        }
        return if (nt > MIN_TRUSTED_PAIRS) LinAlg.percentile(trusted, nt, 90.0) else LinAlg.percentile(all, na, 90.0)
    }

    /** The typical distance between wire neighbours: the median over the adjacent known pairs; NaN without any. */
    fun pitch(x: DoubleArray, ledCount: Int): Double {
        val all = DoubleArray(ledCount)
        var n = 0
        for (j in 0 until ledCount - 1) {
            if (x[3 * j].isNaN() || x[3 * j + 3].isNaN()) continue
            all[n++] = distance(x, j, j + 1)
        }
        return LinAlg.median(all, n)
    }

    /**
     * Drops the LEDs that are farther from their neighbours than the wire allows. An error of an observation
     * along the epipolar line moves a two-view LED in depth without any reprojection error; this rule is the
     * only thing that sees it. Returns the number of LEDs dropped.
     *
     * A two-view LED keeps a chance as a single view ([Solver.ONE_RAY]): one of its two rays is right more often
     * than not. A LED with three agreeing views in an impossible place is a consistent phantom
     * ([Solver.REJECTED]).
     */
    fun apply(solver: Solver): Int {
        val n = solver.ledCount
        val x = solver.x
        var total = 0
        val views = IntArray(n)
        for (round in 0 until 4) {
            for (j in 0 until n) views[j] = if (solver.known(j)) solver.views(j) else 0
            val limit = longPitch(x, views)
            if (!(limit > 0.0)) return total
            // first the LEDs that are off on both sides: once they are gone their neighbours are measured against
            // each other and not against a wrong position
            var dropped = sweep(solver, views, limit, either = false)
            if (dropped == 0) dropped = sweep(solver, views, limit, either = true)
            total += dropped
            if (dropped == 0) break
        }
        return total
    }

    private fun sweep(solver: Solver, views: IntArray, limit: Double, either: Boolean): Int {
        val n = solver.ledCount
        val x = solver.x
        val drop = ArrayList<Int>()
        var prev = -1
        var j = 0
        while (j < n && !solver.known(j)) j++
        while (j < n) {
            var next = j + 1
            while (next < n && !solver.known(next)) next++
            val left = if (prev >= 0) distance(x, j, prev) / (j - prev) else Double.NaN
            val right = if (next < n) distance(x, j, next) / (next - j) else Double.NaN
            if (!(left.isNaN() && right.isNaN())) {
                val lo = if (left.isNaN()) right else if (right.isNaN()) left else minOf(left, right)
                val hi = if (left.isNaN()) right else if (right.isNaN()) left else maxOf(left, right)
                val off = if (either) views[j] == 2 && hi > TWO_VIEW_FACTOR * limit else lo > BOTH_FACTOR * limit
                if (off) drop += j
            }
            prev = j
            j = next
        }
        for (led in drop) {
            solver.lock[led] = if (views[led] == 2) Solver.ONE_RAY else Solver.REJECTED
            solver.setUnknown(led)
        }
        return drop.size
    }
}

/**
 * The image of a LED in a window or on a glossy floor is one consistent point for every camera, so no
 * reprojection test sees it; but it lies outside the body of the garland. A LED is dropped when it is much
 * farther from the axis than the LEDs at its height, or well below the lowest ones.
 */
internal object RadialFilter {
    private const val BAND = 0.15
    private const val FACTOR = 1.5

    fun apply(solver: Solver, frame: GravityFrame): Int {
        val axis = frame.axis ?: return 0
        val n = solver.ledCount
        val g = frame.points
        val idx = IntArray(n)
        var k = 0
        for (j in 0 until n) if (solver.known(j)) idx[k++] = j
        if (k < 8) return 0
        val radius = DoubleArray(k) { hypot(g[3 * idx[it]] - axis.ax, g[3 * idx[it] + 1] - axis.ay) }
        val height = DoubleArray(k) { g[3 * idx[it] + 2] }
        val sorted = height.copyOf()
        java.util.Arrays.sort(sorted)
        val low = LinAlg.percentileSorted(sorted, k, 5.0)
        val extent = LinAlg.percentileSorted(sorted, k, 95.0) - low
        val band = DoubleArray(k)
        var dropped = 0
        for (i in 0 until k) {
            var m = 0
            for (o in 0 until k) if (kotlin.math.abs(height[o] - height[i]) < BAND * extent) band[m++] = radius[o]
            val outside = radius[i] > FACTOR * LinAlg.percentile(band, m, 75.0)
            val below = height[i] < low - BAND * extent
            if (outside || below) {
                solver.lock[idx[i]] = Solver.REJECTED
                solver.setUnknown(idx[i])
                dropped++
            }
        }
        return dropped
    }
}

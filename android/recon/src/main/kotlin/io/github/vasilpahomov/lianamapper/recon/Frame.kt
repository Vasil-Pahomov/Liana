package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/** A vertical axis the garland is wound around, in the gravity-aligned frame. */
internal class AxisModel(
    val ax: Double,
    val ay: Double,
    /** distance from the axis as a function of height: q0 + q1 h + q2 h^2 with h = (z - z0) / zScale */
    val z0: Double,
    val zScale: Double,
    val q0: Double,
    val q1: Double,
    val q2: Double,
    /** RMS of (distance - radius) over the triangulated LEDs, relative to their mean distance */
    val relativeResidual: Double,
    /** +1: the LED index grows counter-clockwise seen from above, -1: clockwise, 0: no consistent direction */
    val winding: Int,
)

/** The world turned so that +z is up, with what was found in it. */
internal class GravityFrame(
    /** world -> gravity-aligned */
    val q: Mat3,
    /** the largest angle between the measured "up" of two registered stations, degrees; NaN with fewer than two */
    val spreadDeg: Double,
    /** LED positions in this frame, 3 per LED, NaN where not triangulated */
    val points: DoubleArray,
    val axis: AxisModel?,
)

internal object Frames {
    private const val MIN_AXIS_POINTS = 12

    /** a wall of lights is thinner than this, relative to its width, seen from above; half a tree is not */
    private const val MIN_FLATNESS = 0.15
    private const val MAX_ROBUST_RESIDUAL = 0.25

    /** the LEDs must go around at least this much of the axis, degrees: a far-away axis fits any flat patch */
    private const val MIN_COVERAGE_DEG = 100.0
    private const val WINDING_AGREEMENT = 0.8
    private const val MIN_WINDING_PAIRS = 5

    fun of(solver: Solver): GravityFrame {
        val measured = ArrayList<Vec3>()
        val assumed = ArrayList<Vec3>()
        for (a in solver.attached) {
            val s = solver.stations[a]
            val r = s.r
            val up = Vec3(
                r[0] * s.up.x + r[3] * s.up.y + r[6] * s.up.z,
                r[1] * s.up.x + r[4] * s.up.y + r[7] * s.up.z,
                r[2] * s.up.x + r[5] * s.up.y + r[8] * s.up.z,
            )
            if (s.hasUp) measured += up else assumed += up
        }
        // the top of the image stands in for "up" only when no station has an accelerometer reading
        val up = robustMean(if (measured.isNotEmpty()) measured else assumed)
        var spread = Double.NaN
        if (measured.size >= 2) {
            spread = 0.0
            for (i in measured.indices) for (j in i + 1 until measured.size) {
                spread = max(spread, angleDeg(measured[i], measured[j]))
            }
        }
        val q = Mat3.rotationBetween(up, Vec3.Z)
        val m = q.toArray()
        val n = solver.ledCount
        val points = DoubleArray(3 * n)
        for (j in 0 until n) {
            val x = solver.x[3 * j]
            val y = solver.x[3 * j + 1]
            val z = solver.x[3 * j + 2]
            points[3 * j] = m[0] * x + m[1] * y + m[2] * z
            points[3 * j + 1] = m[3] * x + m[4] * y + m[5] * z
            points[3 * j + 2] = m[6] * x + m[7] * y + m[8] * z
        }
        return GravityFrame(q, spread, points, fitAxis(points, n))
    }

    private fun angleDeg(a: Vec3, b: Vec3): Double = Math.toDegrees(acos((a dot b).coerceIn(-1.0, 1.0)))

    /** The mean direction with directions far from the rest weighted down. */
    private fun robustMean(dirs: List<Vec3>): Vec3 {
        if (dirs.isEmpty()) return Vec3.Z
        var sum = Vec3.ZERO
        for (d in dirs) sum += d
        var mean = if (sum.norm > 1e-9) sum.normalized() else dirs[0]
        val angles = DoubleArray(dirs.size)
        repeat(5) {
            for (i in dirs.indices) angles[i] = angleDeg(dirs[i], mean)
            val scale = max(1.0, 1.4826 * LinAlg.median(angles.copyOf(), dirs.size))
            sum = Vec3.ZERO
            for (i in dirs.indices) {
                val k = angles[i] / (2.0 * scale)
                sum += dirs[i] * (1.0 / (1.0 + k * k))
            }
            if (sum.norm > 1e-9) mean = sum.normalized()
        }
        return mean
    }

    /**
     * Robust fit (soft-L1) of a vertical axis and of the distance from it as a quadratic in height. Null unless
     * the LEDs really surround an axis: the fit must be tight, the LEDs must not lie in a plane and must cover a
     * good part of the circle.
     */
    private fun fitAxis(g: DoubleArray, ledCount: Int): AxisModel? {
        var n = 0
        for (j in 0 until ledCount) if (!g[3 * j].isNaN()) n++
        if (n < MIN_AXIS_POINTS) return null
        val px = DoubleArray(n)
        val py = DoubleArray(n)
        val pz = DoubleArray(n)
        var k = 0
        var mx = 0.0
        var my = 0.0
        var mz = 0.0
        var zMin = Double.POSITIVE_INFINITY
        var zMax = Double.NEGATIVE_INFINITY
        for (j in 0 until ledCount) {
            if (g[3 * j].isNaN()) continue
            px[k] = g[3 * j]
            py[k] = g[3 * j + 1]
            pz[k] = g[3 * j + 2]
            mx += px[k]
            my += py[k]
            mz += pz[k]
            if (pz[k] < zMin) zMin = pz[k]
            if (pz[k] > zMax) zMax = pz[k]
            k++
        }
        mx /= n
        my /= n
        mz /= n
        var sxx = 0.0
        var sxy = 0.0
        var syy = 0.0
        for (i in 0 until n) {
            sxx += (px[i] - mx) * (px[i] - mx)
            sxy += (px[i] - mx) * (py[i] - my)
            syy += (py[i] - my) * (py[i] - my)
        }
        val half = (sxx + syy) / 2.0
        val disc = sqrt(max(0.0, half * half - (sxx * syy - sxy * sxy)))
        val wide = half + disc
        val thin = half - disc
        if (!(wide > 0.0) || thin < MIN_FLATNESS * MIN_FLATNESS * wide) return null

        val zScale = max((zMax - zMin) / 2.0, 1e-9 * sqrt(wide / n) + 1e-300)
        val radii = DoubleArray(n) { hypot(px[it] - mx, py[it] - my) }
        val r0 = LinAlg.median(radii, n)
        val soft = 0.05 * r0 + 1e-9
        val p = doubleArrayOf(mx, my, r0, 0.0, 0.0)
        val trial = DoubleArray(5)
        val h = DoubleArray(25)
        val a = DoubleArray(25)
        val grad = DoubleArray(5)
        val step = DoubleArray(5)
        val jac = DoubleArray(5)

        fun residual(q: DoubleArray, i: Int): Double {
            val zz = (pz[i] - mz) / zScale
            return hypot(px[i] - q[0], py[i] - q[1]) - (q[2] + q[3] * zz + q[4] * zz * zz)
        }

        fun cost(q: DoubleArray): Double {
            var sum = 0.0
            for (i in 0 until n) {
                val e = residual(q, i) / soft
                sum += 2.0 * (sqrt(1.0 + e * e) - 1.0)
            }
            return sum
        }

        var c = cost(p)
        var lambda = 1e-3
        for (iteration in 0 until 60) {
            java.util.Arrays.fill(h, 0.0)
            java.util.Arrays.fill(grad, 0.0)
            for (i in 0 until n) {
                val dx = px[i] - p[0]
                val dy = py[i] - p[1]
                val r = max(hypot(dx, dy), 1e-300)
                val zz = (pz[i] - mz) / zScale
                val e = (r - (p[2] + p[3] * zz + p[4] * zz * zz)) / soft
                val w = 1.0 / sqrt(1.0 + e * e)
                jac[0] = -dx / r / soft
                jac[1] = -dy / r / soft
                jac[2] = -1.0 / soft
                jac[3] = -zz / soft
                jac[4] = -zz * zz / soft
                for (u in 0 until 5) {
                    grad[u] += w * jac[u] * e
                    for (v in 0 until 5) h[5 * u + v] += w * jac[u] * jac[v]
                }
            }
            var accepted = false
            var c2 = c
            while (lambda < 1e12) {
                System.arraycopy(h, 0, a, 0, 25)
                for (u in 0 until 5) {
                    a[6 * u] += lambda * h[6 * u] + 1e-300
                    step[u] = -grad[u]
                }
                if (LinAlg.cholesky(a, 5)) {
                    LinAlg.choleskySolve(a, 5, step)
                    for (u in 0 until 5) trial[u] = p[u] + step[u]
                    c2 = cost(trial)
                    if (c2 < c) {
                        accepted = true
                        break
                    }
                }
                lambda *= 4.0
            }
            if (!accepted) break
            System.arraycopy(trial, 0, p, 0, 5)
            val gain = c - c2
            val before = c
            c = c2
            lambda = max(lambda / 3.0, 1e-9)
            if (gain < 1e-12 * before) break
        }
        for (u in 0 until 5) if (!p[u].isFinite()) return null

        var meanRadius = 0.0
        var sumSq = 0.0
        val absRes = DoubleArray(n)
        val covered = BooleanArray(36)
        for (i in 0 until n) {
            val e = residual(p, i)
            sumSq += e * e
            absRes[i] = abs(e)
            meanRadius += hypot(px[i] - p[0], py[i] - p[1])
            val az = Math.toDegrees(atan2(py[i] - p[1], px[i] - p[0]))
            covered[(((az + 180.0) / 10.0).toInt()).coerceIn(0, 35)] = true
        }
        meanRadius /= n
        if (!(meanRadius > 0.0) || !(p[2] > 0.0)) return null
        if (1.4826 * LinAlg.median(absRes, n) > MAX_ROBUST_RESIDUAL * meanRadius) return null
        // the part of the circle the LEDs cover: all of it less the widest empty arc
        var widest = 0
        var run = 0
        for (i in 0 until 72) {
            if (covered[i % 36]) run = 0 else run++
            if (run > widest) widest = run
        }
        if (360.0 - 10.0 * widest.coerceAtMost(36) < MIN_COVERAGE_DEG) return null

        return AxisModel(
            p[0], p[1], mz, zScale, p[2], p[3], p[4],
            relativeResidual = sqrt(sumSq / n) / meanRadius,
            winding = winding(g, ledCount, p[0], p[1], meanRadius),
        )
    }

    /** The sense in which consecutive LEDs go around the axis, when four out of five pairs agree. */
    private fun winding(g: DoubleArray, ledCount: Int, ax: Double, ay: Double, meanRadius: Double): Int {
        var plus = 0
        var minus = 0
        for (j in 0 until ledCount - 1) {
            if (g[3 * j].isNaN() || g[3 * j + 3].isNaN()) continue
            val x0 = g[3 * j] - ax
            val y0 = g[3 * j + 1] - ay
            val x1 = g[3 * j + 3] - ax
            val y1 = g[3 * j + 4] - ay
            // next to the axis the azimuth of a LED means nothing
            if (hypot(x0, y0) < 0.1 * meanRadius || hypot(x1, y1) < 0.1 * meanRadius) continue
            val d = wrapRad(atan2(y1, x1) - atan2(y0, x0))
            if (d > 0.0) plus++ else if (d < 0.0) minus++
        }
        val total = plus + minus
        if (total < MIN_WINDING_PAIRS) return 0
        return when {
            plus >= WINDING_AGREEMENT * total -> 1
            minus >= WINDING_AGREEMENT * total -> -1
            else -> 0
        }
    }

    /** An angle brought into (-pi, pi]. */
    fun wrapRad(a: Double): Double {
        var d = a % (2.0 * PI)
        if (d > PI) d -= 2.0 * PI
        if (d <= -PI) d += 2.0 * PI
        return d
    }

    /** An angle brought into (-180, 180]. */
    fun wrapDeg(a: Double): Double {
        var d = a % 360.0
        if (d > 180.0) d -= 360.0
        if (d <= -180.0) d += 360.0
        return d
    }

    /**
     * The azimuth of (x, y) about the Z axis, atan2(y, x) in degrees, brought into (-180, 180]: atan2 itself
     * gives -180 for y = -0.0 and x < 0.
     */
    fun azimuthDeg(x: Double, y: Double): Double = wrapDeg(Math.toDegrees(atan2(y, x)))
}

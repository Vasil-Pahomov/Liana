package io.github.vasilpahomov.lianamapper.recon

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A pose candidate of the yaw search: the new station sees the world as x ~ Rz(phi) X + tau. */
internal class YawCandidate(
    /** median angular epipolar error, radians; 1 is added when most LEDs would lie behind a camera */
    val cost: Double,
    val phi: Double,
    val tau: DoubleArray,
    /** how well the translation is determined: an eigenvalue ratio of the normal matrix, 0..1 */
    val cond: Double,
    /** share of the LEDs in front of both cameras (by [YawSearch.MIN_DEPTH] at least) with a parallax above 1.5 degrees */
    val front: Double,
)

/**
 * Pose of a new station from ray-ray coplanarity with the registered cameras.
 *
 * With "up" known in every camera only the rotation about the vertical is unknown, so it is searched on a grid;
 * for a given yaw the translation follows linearly: a LED seen along the levelled unit ray x by the new station
 * and along the world ray d from the centre C of a registered one gives n . (Rz C + tau) = 0, n = (Rz d) x x.
 * The LEDs need not be triangulated, which is what lets a station join that shares each of its LEDs with only
 * one other station.
 *
 * [homogeneous]: every centre is the origin (the two-view start); tau is then a unit vector, its sign chosen by
 * cheirality.
 */
internal class YawSearch(
    private val n: Int,
    /** n levelled unit rays of the new station */
    private val x: DoubleArray,
    /** n world unit rays of registered stations to the same LEDs */
    private val d: DoubleArray,
    /** n centres of those stations */
    private val c: DoubleArray,
    private val homogeneous: Boolean,
) {
    private val dr = DoubleArray(3 * n)
    private val cr = DoubleArray(3 * n)
    private val nn = DoubleArray(3 * n)
    private val nc = DoubleArray(n)
    private val w = DoubleArray(n)
    private val res = DoubleArray(n)
    private val den = DoubleArray(n)
    private val scratch = DoubleArray(n)
    private val a = DoubleArray(9)
    private val ev = DoubleArray(3)
    private val evec = DoubleArray(9)
    private val inv = DoubleArray(9)

    private var cost = 0.0
    private val tau = DoubleArray(3)
    private var cond = 0.0
    private var front = 0.0

    /** Up to [kmax] local minima of the cost over the yaw, refined to a tenth of the grid step, best first. */
    fun search(stepDeg: Double, kmax: Int): List<YawCandidate> {
        if (n == 0) return emptyList()
        val g = (360.0 / stepDeg).roundToInt()
        val costs = DoubleArray(g)
        for (i in 0 until g) {
            solve(Math.toRadians(i * stepDeg))
            costs[i] = cost
        }
        val minima = ArrayList<Int>()
        for (i in 0 until g) {
            if (costs[i] <= costs[(i + g - 1) % g] && costs[i] <= costs[(i + 1) % g]) minima += i
        }
        minima.sortBy { costs[it] }
        val out = ArrayList<YawCandidate>()
        for (i in minima.take(kmax)) {
            var best: YawCandidate? = null
            for (q in -10..10) {
                val phi = Math.toRadians((i + 0.1 * q) * stepDeg)
                solve(phi)
                if (best == null || cost < best.cost) best = YawCandidate(cost, phi, tau.copyOf(), cond, front)
            }
            if (best != null) out += best
        }
        out.sortBy { it.cost }
        return out
    }

    /**
     * The translation for one yaw by three rounds of reweighted least squares on the Sampson-normalised
     * coplanarity residual. Plain least squares weights a row with the sine of its parallax and is drawn to the
     * yaw at which the parallax vanishes; a few percent of outliers are enough for that.
     */
    private fun solve(phi: Double) {
        val cs = cos(phi)
        val sn = sin(phi)
        for (i in 0 until n) {
            val o = 3 * i
            val dx = cs * d[o] - sn * d[o + 1]
            val dy = sn * d[o] + cs * d[o + 1]
            val dz = d[o + 2]
            dr[o] = dx
            dr[o + 1] = dy
            dr[o + 2] = dz
            var cx = 0.0
            var cy = 0.0
            var cz = 0.0
            if (!homogeneous) {
                cx = cs * c[o] - sn * c[o + 1]
                cy = sn * c[o] + cs * c[o + 1]
                cz = c[o + 2]
            }
            cr[o] = cx
            cr[o + 1] = cy
            cr[o + 2] = cz
            val nx = dy * x[o + 2] - dz * x[o + 1]
            val ny = dz * x[o] - dx * x[o + 2]
            val nz = dx * x[o + 1] - dy * x[o]
            nn[o] = nx
            nn[o + 1] = ny
            nn[o + 2] = nz
            nc[i] = nx * cx + ny * cy + nz * cz
            w[i] = 1.0
        }
        var med = 0.0
        repeat(3) {
            var axx = 0.0
            var axy = 0.0
            var axz = 0.0
            var ayy = 0.0
            var ayz = 0.0
            var azz = 0.0
            var bx = 0.0
            var by = 0.0
            var bz = 0.0
            for (i in 0 until n) {
                val o = 3 * i
                val wi = w[i]
                val nx = nn[o]
                val ny = nn[o + 1]
                val nz = nn[o + 2]
                axx += wi * nx * nx
                axy += wi * nx * ny
                axz += wi * nx * nz
                ayy += wi * ny * ny
                ayz += wi * ny * nz
                azz += wi * nz * nz
                val k = wi * nc[i]
                bx -= k * nx
                by -= k * ny
                bz -= k * nz
            }
            a[0] = axx; a[1] = axy; a[2] = axz
            a[3] = axy; a[4] = ayy; a[5] = ayz
            a[6] = axz; a[7] = ayz; a[8] = azz
            LinAlg.symEigen(a, 3, ev, evec)
            val top = ev[2]
            if (homogeneous) {
                tau[0] = evec[0]
                tau[1] = evec[3]
                tau[2] = evec[6]
                cond = if (top > 0.0) ev[1] / top else 0.0
            } else {
                val reg = 1e-12 * top
                a[0] = axx + reg; a[1] = axy; a[2] = axz
                a[3] = axy; a[4] = ayy + reg; a[5] = ayz
                a[6] = axz; a[7] = ayz; a[8] = azz + reg
                if (LinAlg.inv3(a, 0, inv, 0)) {
                    tau[0] = inv[0] * bx + inv[1] * by + inv[2] * bz
                    tau[1] = inv[3] * bx + inv[4] * by + inv[5] * bz
                    tau[2] = inv[6] * bx + inv[7] * by + inv[8] * bz
                } else {
                    tau[0] = 0.0
                    tau[1] = 0.0
                    tau[2] = 0.0
                }
                cond = if (top > 0.0) ev[0] / top else 0.0
            }
            for (i in 0 until n) {
                val o = 3 * i
                // e: the centre of the registered camera as the new station sees it
                val ex = cr[o] + tau[0]
                val ey = cr[o + 1] + tau[1]
                val ez = cr[o + 2] + tau[2]
                val px = ey * x[o + 2] - ez * x[o + 1]
                val py = ez * x[o] - ex * x[o + 2]
                val pz = ex * x[o + 1] - ey * x[o]
                val qx = ey * dr[o + 2] - ez * dr[o + 1]
                val qy = ez * dr[o] - ex * dr[o + 2]
                val qz = ex * dr[o + 1] - ey * dr[o]
                val dn = px * px + py * py + pz * pz + qx * qx + qy * qy + qz * qz + 1e-18
                val r = (nn[o] * ex + nn[o + 1] * ey + nn[o + 2] * ez) / sqrt(dn)
                den[i] = dn
                res[i] = r
                scratch[i] = abs(r)
            }
            med = LinAlg.median(scratch, n)
            val s = 1.4826 * med + 1e-9
            for (i in 0 until n) {
                val q = res[i] / (2.0 * s)
                w[i] = 1.0 / den[i] / (1.0 + q * q)
            }
        }
        var fr = frontShare(1.0)
        if (homogeneous) {
            val other = frontShare(-1.0)
            if (other > fr) {
                tau[0] = -tau[0]
                tau[1] = -tau[1]
                tau[2] = -tau[2]
                fr = other
            }
        }
        front = fr
        cost = med + if (fr < MIN_FRONT) 1.0 else 0.0
    }

    /**
     * Share of the LEDs that the closest approach of the two rays puts in front of both cameras, at a real
     * distance, with some parallax. This is what rejects "the new camera sits on an old one": that solution zeroes
     * every row of the old station and would otherwise win by cost. A sign test alone does not: the reweighting
     * drives the translation towards that solution without reaching it exactly (|e| from 1e-3 down to 1e-22 was
     * seen), and the closest approach of two rays from almost one point is then "in front" by a distance of the
     * same order.
     */
    private fun frontShare(sign: Double): Double {
        var count = 0
        for (i in 0 until n) {
            val o = 3 * i
            val ex = sign * (cr[o] + tau[0])
            val ey = sign * (cr[o + 1] + tau[1])
            val ez = sign * (cr[o + 2] + tau[2])
            val a = x[o] * dr[o] + x[o + 1] * dr[o + 1] + x[o + 2] * dr[o + 2]
            val xe = x[o] * ex + x[o + 1] * ey + x[o + 2] * ez
            val de = dr[o] * ex + dr[o + 1] * ey + dr[o + 2] * ez
            val sin2 = 1.0 - a * a + 1e-12
            // distances of the closest approach from the new camera along x and from the registered one along d
            if (sin2 > MIN_SIN2_PARALLAX && (xe - a * de) / sin2 > MIN_DEPTH && (a * xe - de) / sin2 > MIN_DEPTH) count++
        }
        return count.toDouble() / n
    }

    companion object {
        const val MIN_FRONT = 0.7

        /** sin^2 of 1.5 degrees */
        const val MIN_SIN2_PARALLAX = 7e-4

        /**
         * The least distance of a LED from a camera, in units of the baseline of the start pair (the unit of the
         * world, held by the adjustment). No real LED is nearer: the baseline of a start pair is at most about
         * twice the distance of the cameras from the garland.
         */
        const val MIN_DEPTH = 0.05
    }
}

/** Intersection of viewing rays. One instance per thread of work: it owns its scratch arrays. */
internal class Triangulator {
    private val a = DoubleArray(9)
    private val m = DoubleArray(9)
    private val inv = DoubleArray(9)
    private val ev = DoubleArray(3)
    private val evec = DoubleArray(9)

    /**
     * The point closest to [k] rays (centres [cs], unit directions [ds], packed by three) into [out] at [oo].
     * False when the rays are too parallel (below [MIN_ANGLE_DEG] for two rays) or the point lies behind a camera.
     */
    fun triangulate(cs: DoubleArray, ds: DoubleArray, k: Int, out: DoubleArray, oo: Int): Boolean {
        if (k < 2) return false
        var axx = k.toDouble()
        var ayy = k.toDouble()
        var azz = k.toDouble()
        var axy = 0.0
        var axz = 0.0
        var ayz = 0.0
        var bx = 0.0
        var by = 0.0
        var bz = 0.0
        for (i in 0 until k) {
            val o = 3 * i
            val dx = ds[o]
            val dy = ds[o + 1]
            val dz = ds[o + 2]
            axx -= dx * dx
            ayy -= dy * dy
            azz -= dz * dz
            axy -= dx * dy
            axz -= dx * dz
            ayz -= dy * dz
            val dc = dx * cs[o] + dy * cs[o + 1] + dz * cs[o + 2]
            bx += cs[o] - dx * dc
            by += cs[o + 1] - dy * dc
            bz += cs[o + 2] - dz * dc
        }
        a[0] = axx; a[1] = axy; a[2] = axz
        a[3] = axy; a[4] = ayy; a[5] = ayz
        a[6] = axz; a[7] = ayz; a[8] = azz
        System.arraycopy(a, 0, m, 0, 9)
        LinAlg.symEigen(m, 3, ev, evec)
        // for two rays the smallest eigenvalue is exactly 1 - cos(angle between them)
        if (!(ev[0] >= MIN_EIGENVALUE)) return false
        if (!LinAlg.inv3(a, 0, inv, 0)) return false
        val px = inv[0] * bx + inv[1] * by + inv[2] * bz
        val py = inv[3] * bx + inv[4] * by + inv[5] * bz
        val pz = inv[6] * bx + inv[7] * by + inv[8] * bz
        for (i in 0 until k) {
            val o = 3 * i
            if (!((px - cs[o]) * ds[o] + (py - cs[o + 1]) * ds[o + 1] + (pz - cs[o + 2]) * ds[o + 2] > 0.0)) return false
        }
        out[oo] = px
        out[oo + 1] = py
        out[oo + 2] = pz
        return true
    }

    companion object {
        const val MIN_ANGLE_DEG = 2.0
        val MIN_EIGENVALUE = 1.0 - cos(Math.toRadians(MIN_ANGLE_DEG))
    }
}

package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Bundle adjustment: Levenberg-Marquardt with the points eliminated (Schur complement), which leaves a dense
 * system of 6 unknowns per camera and one for the shared focal length.
 *
 * Parameters: per camera a rotation increment applied on the left (R <- exp(w) R) and the translation, per point
 * its position, and the focal length. Camera 0 is fixed and the length of the translation of camera 1 is held
 * by a strong prior: together they fix the frame and the scale. There are no gravity priors: on the prototype
 * they changed nothing, and a wrong accelerometer must not bend the model.
 *
 * Residuals are in pixels, multiplied by the weight of the observation (typical sigma / its sigma), with a Huber
 * loss on the norm of the 2-D residual. A step that puts a point behind a camera that observes it is rejected.
 *
 * The arrays passed in are updated in place.
 */
internal class BundleAdjustment(
    private val cameras: Int,
    /** world -> camera rotations, 9 per camera, row-major */
    private val rs: DoubleArray,
    private val ts: DoubleArray,
    private val points: Int,
    private val xs: DoubleArray,
    focal: Double,
    private val n: Int,
    private val obsCamera: IntArray,
    private val obsPoint: IntArray,
    private val obsU: DoubleArray,
    private val obsV: DoubleArray,
    private val obsWeight: DoubleArray,
    private val refineFocal: Boolean,
    private val focalPrior: Double,
) {
    var focal: Double = focal
        private set

    /** norm of the weighted residual of every observation at the solution, pixels */
    var residual = DoubleArray(n)
        private set

    /** the Huber threshold used, pixels */
    var huberK = MIN_HUBER_K
        private set

    /** the robust cost at the solution, priors included */
    var cost = 0.0
        private set

    private val dim = 6 * cameras + 1
    private val baseline0 = if (cameras >= 2) norm3(ts, 3) else 0.0

    // the linearisation
    private val u = DoubleArray(dim * dim)
    private val gc = DoubleArray(dim)
    private val v = DoubleArray(9 * points)
    private val gp = DoubleArray(3 * points)
    private val w = DoubleArray(18 * n)
    private val wf = DoubleArray(3 * points)
    private val vi = DoubleArray(9 * points)
    private val s = DoubleArray(dim * dim)
    private val dc = DoubleArray(dim)
    private val ta = DoubleArray(18)
    private val ju = DoubleArray(6)
    private val jv = DoubleArray(6)
    private val m3 = DoubleArray(9)

    // observations grouped by point, for the elimination
    private val byPoint = IntArray(n)
    private val pointStart = IntArray(points + 1)

    // the state under trial
    private var rs2 = DoubleArray(rs.size)
    private var ts2 = DoubleArray(ts.size)
    private var xs2 = DoubleArray(xs.size)
    private var pc = DoubleArray(3 * n)
    private var res = DoubleArray(2 * n)
    private var pc2 = DoubleArray(3 * n)
    private var res2 = DoubleArray(2 * n)
    private var nr2 = DoubleArray(n)
    private val scratch = DoubleArray(n)

    fun run(maxIterations: Int = 30) {
        if (n == 0 || cameras < 2) return
        for (i in 0 until n) pointStart[obsPoint[i] + 1]++
        for (p in 0 until points) pointStart[p + 1] += pointStart[p]
        val fill = pointStart.copyOf()
        for (i in 0 until n) byPoint[fill[obsPoint[i]]++] = i

        var c = evaluate(rs, ts, xs, focal, pc, res, residual)
        System.arraycopy(residual, 0, scratch, 0, n)
        huberK = max(MIN_HUBER_K, 2.0 * 1.4826 * LinAlg.median(scratch, n))
        c = evaluate(rs, ts, xs, focal, pc, res, residual)
        var lambda = 1e-4
        for (iteration in 0 until maxIterations) {
            if (!c.isFinite()) break
            linearise()
            var c2 = Double.POSITIVE_INFINITY
            var f2 = focal
            var accepted = false
            while (true) {
                if (solve(lambda)) {
                    f2 = focal + dc[dim - 1]
                    c2 = if (f2 > 0.0) evaluate(rs2, ts2, xs2, f2, pc2, res2, nr2) else Double.POSITIVE_INFINITY
                }
                if (c2 < c) {
                    accepted = true
                    break
                }
                lambda *= 5.0
                if (lambda > 1e8) break
            }
            if (!accepted) break
            System.arraycopy(rs2, 0, rs, 0, rs.size)
            System.arraycopy(ts2, 0, ts, 0, ts.size)
            System.arraycopy(xs2, 0, xs, 0, xs.size)
            focal = f2
            var t = pc; pc = pc2; pc2 = t
            t = res; res = res2; res2 = t
            t = residual; residual = nr2; nr2 = t
            val gain = c - c2
            val before = c
            c = c2
            val settled = lambda <= MAX_LAMBDA_FOR_STEP_TEST && cameraStep() < STEP_TOLERANCE
            lambda = max(lambda / 5.0, 1e-9)
            if (gain < 1e-9 * before || settled) break
        }
        cost = c
    }

    /**
     * The robust cost of a state; infinite when an observed point is not in front of its camera. Fills the
     * camera-frame points, the weighted residuals and their norms.
     */
    private fun evaluate(
        rs: DoubleArray, ts: DoubleArray, xs: DoubleArray, f: Double,
        pc: DoubleArray, res: DoubleArray, nr: DoubleArray,
    ): Double {
        val k = huberK
        var sum = 0.0
        for (i in 0 until n) {
            val c = 9 * obsCamera[i]
            val t = 3 * obsCamera[i]
            val p = 3 * obsPoint[i]
            val x = xs[p]
            val y = xs[p + 1]
            val z = xs[p + 2]
            val px = rs[c] * x + rs[c + 1] * y + rs[c + 2] * z + ts[t]
            val py = rs[c + 3] * x + rs[c + 4] * y + rs[c + 5] * z + ts[t + 1]
            val pz = rs[c + 6] * x + rs[c + 7] * y + rs[c + 8] * z + ts[t + 2]
            if (!(pz >= 1e-6)) return Double.POSITIVE_INFINITY
            pc[3 * i] = px
            pc[3 * i + 1] = py
            pc[3 * i + 2] = pz
            val wi = obsWeight[i]
            val ru = (f * px / pz - obsU[i]) * wi
            val rv = (f * py / pz - obsV[i]) * wi
            res[2 * i] = ru
            res[2 * i + 1] = rv
            val r = sqrt(ru * ru + rv * rv)
            nr[i] = r
            sum += if (r < k) r * r else 2.0 * k * r - k * k
        }
        val rb = BASELINE_WEIGHT * (norm3(ts, 3) - baseline0)
        sum += rb * rb
        if (refineFocal) {
            val rf = (f / focalPrior - 1.0) / FOCAL_SIGMA
            sum += rf * rf
        }
        return sum
    }

    /** The normal equations at the current state, in blocks: cameras ([u], [gc]), points ([v], [gp]), mixed ([w], [wf]). */
    private fun linearise() {
        java.util.Arrays.fill(u, 0.0)
        java.util.Arrays.fill(gc, 0.0)
        java.util.Arrays.fill(v, 0.0)
        java.util.Arrays.fill(gp, 0.0)
        java.util.Arrays.fill(wf, 0.0)
        val f = focal
        val k = huberK
        val fi = dim - 1
        for (i in 0 until n) {
            val cam = obsCamera[i]
            val c = 9 * cam
            val p = obsPoint[i]
            val px = pc[3 * i]
            val py = pc[3 * i + 1]
            val pz = pc[3 * i + 2]
            val wi = obsWeight[i]
            val iz = 1.0 / pz
            val nri = residual[i]
            val wt = if (nri < k) 1.0 else k / max(nri, 1e-12)
            // d(u, v) / d(camera-frame point): rows (a00, 0, a02) and (0, a00, a12)
            val a00 = f * iz * wi
            val a02 = -f * px * iz * iz * wi
            val a12 = -f * py * iz * iz * wi
            // the rotated point R X; the derivative by the rotation increment is (R X) x row
            val qx = px - ts[3 * cam]
            val qy = py - ts[3 * cam + 1]
            val qz = pz - ts[3 * cam + 2]
            ju[0] = qy * a02
            ju[1] = qz * a00 - qx * a02
            ju[2] = -qy * a00
            ju[3] = a00
            ju[4] = 0.0
            ju[5] = a02
            jv[0] = qy * a12 - qz * a00
            jv[1] = -qx * a12
            jv[2] = qx * a00
            jv[3] = 0.0
            jv[4] = a00
            jv[5] = a12
            val jfu = px * iz * wi
            val jfv = py * iz * wi
            // d(u, v) / d(point) = rows * R
            val xu0 = a00 * rs[c] + a02 * rs[c + 6]
            val xu1 = a00 * rs[c + 1] + a02 * rs[c + 7]
            val xu2 = a00 * rs[c + 2] + a02 * rs[c + 8]
            val xv0 = a00 * rs[c + 3] + a12 * rs[c + 6]
            val xv1 = a00 * rs[c + 4] + a12 * rs[c + 7]
            val xv2 = a00 * rs[c + 5] + a12 * rs[c + 8]
            val ru = res[2 * i]
            val rv = res[2 * i + 1]

            val base = 6 * cam
            for (a in 0 until 6) {
                val wu = wt * ju[a]
                val wv = wt * jv[a]
                val row = (base + a) * dim
                for (b in a until 6) u[row + base + b] += wu * ju[b] + wv * jv[b]
                u[row + fi] += wu * jfu + wv * jfv
                gc[base + a] += wu * ru + wv * rv
                val o = 18 * i + 3 * a
                w[o] = wu * xu0 + wv * xv0
                w[o + 1] = wu * xu1 + wv * xv1
                w[o + 2] = wu * xu2 + wv * xv2
            }
            u[fi * dim + fi] += wt * (jfu * jfu + jfv * jfv)
            gc[fi] += wt * (jfu * ru + jfv * rv)
            val wfu = wt * jfu
            val wfv = wt * jfv
            wf[3 * p] += wfu * xu0 + wfv * xv0
            wf[3 * p + 1] += wfu * xu1 + wfv * xv1
            wf[3 * p + 2] += wfu * xu2 + wfv * xv2
            val vo = 9 * p
            val v00 = wt * (xu0 * xu0 + xv0 * xv0)
            val v01 = wt * (xu0 * xu1 + xv0 * xv1)
            val v02 = wt * (xu0 * xu2 + xv0 * xv2)
            val v11 = wt * (xu1 * xu1 + xv1 * xv1)
            val v12 = wt * (xu1 * xu2 + xv1 * xv2)
            val v22 = wt * (xu2 * xu2 + xv2 * xv2)
            v[vo] += v00; v[vo + 1] += v01; v[vo + 2] += v02
            v[vo + 3] += v01; v[vo + 4] += v11; v[vo + 5] += v12
            v[vo + 6] += v02; v[vo + 7] += v12; v[vo + 8] += v22
            gp[3 * p] += wt * (xu0 * ru + xv0 * rv)
            gp[3 * p + 1] += wt * (xu1 * ru + xv1 * rv)
            gp[3 * p + 2] += wt * (xu2 * ru + xv2 * rv)
        }
        // the scale: |t1| stays what it was
        val t1 = norm3(ts, 3)
        if (t1 > 0.0) {
            val rb = BASELINE_WEIGHT * (t1 - baseline0)
            for (a in 0 until 3) {
                val ja = BASELINE_WEIGHT * ts[3 + a] / t1
                for (b in a until 3) u[(9 + a) * dim + 9 + b] += ja * BASELINE_WEIGHT * ts[3 + b] / t1
                gc[9 + a] += ja * rb
            }
        }
        if (refineFocal) {
            val j = 1.0 / (focalPrior * FOCAL_SIGMA)
            u[fi * dim + fi] += j * j
            gc[fi] += j * (f / focalPrior - 1.0) / FOCAL_SIGMA
        }
        for (a in 0 until dim) for (b in a + 1 until dim) u[b * dim + a] = u[a * dim + b]
    }

    /**
     * One damped step: the reduced camera system is built and solved, the points follow by back-substitution,
     * and the stepped state goes to rs2, ts2, xs2 (the focal step stays in dc). False when the system is not
     * positive definite, which more damping cures.
     */
    private fun solve(lambda: Double): Boolean {
        System.arraycopy(u, 0, s, 0, dim * dim)
        for (a in 0 until dim) {
            s[a * dim + a] += lambda * u[a * dim + a]
            dc[a] = -gc[a]
        }
        val fi = dim - 1
        for (p in 0 until points) {
            val vo = 9 * p
            System.arraycopy(v, vo, m3, 0, 9)
            m3[0] += lambda * m3[0] + 1e-15
            m3[4] += lambda * m3[4] + 1e-15
            m3[8] += lambda * m3[8] + 1e-15
            if (!LinAlg.inv3(m3, 0, vi, vo)) {
                // a point no observation pins down stays where it is: its observations then act on the cameras alone
                for (q in 0 until 9) vi[vo + q] = 0.0
                continue
            }
            val g0 = gp[3 * p]
            val g1 = gp[3 * p + 1]
            val g2 = gp[3 * p + 2]
            val from = pointStart[p]
            val to = pointStart[p + 1]
            for (ia in from until to) {
                val oa = 18 * byPoint[ia]
                val ca = 6 * obsCamera[byPoint[ia]]
                for (a in 0 until 6) {
                    val w0 = w[oa + 3 * a]
                    val w1 = w[oa + 3 * a + 1]
                    val w2 = w[oa + 3 * a + 2]
                    val t0 = w0 * vi[vo] + w1 * vi[vo + 3] + w2 * vi[vo + 6]
                    val t1 = w0 * vi[vo + 1] + w1 * vi[vo + 4] + w2 * vi[vo + 7]
                    val t2 = w0 * vi[vo + 2] + w1 * vi[vo + 5] + w2 * vi[vo + 8]
                    ta[3 * a] = t0
                    ta[3 * a + 1] = t1
                    ta[3 * a + 2] = t2
                    dc[ca + a] += t0 * g0 + t1 * g1 + t2 * g2
                    val x = t0 * wf[3 * p] + t1 * wf[3 * p + 1] + t2 * wf[3 * p + 2]
                    s[(ca + a) * dim + fi] -= x
                    s[fi * dim + ca + a] -= x
                }
                for (ib in ia until to) {
                    val ob = 18 * byPoint[ib]
                    val cb = 6 * obsCamera[byPoint[ib]]
                    for (a in 0 until 6) {
                        val t0 = ta[3 * a]
                        val t1 = ta[3 * a + 1]
                        val t2 = ta[3 * a + 2]
                        val row = (ca + a) * dim + cb
                        for (b in 0 until 6) {
                            val x = t0 * w[ob + 3 * b] + t1 * w[ob + 3 * b + 1] + t2 * w[ob + 3 * b + 2]
                            s[row + b] -= x
                            if (ib != ia) s[(cb + b) * dim + ca + a] -= x
                        }
                    }
                }
            }
            val f0 = wf[3 * p] * vi[vo] + wf[3 * p + 1] * vi[vo + 3] + wf[3 * p + 2] * vi[vo + 6]
            val f1 = wf[3 * p] * vi[vo + 1] + wf[3 * p + 1] * vi[vo + 4] + wf[3 * p + 2] * vi[vo + 7]
            val f2 = wf[3 * p] * vi[vo + 2] + wf[3 * p + 1] * vi[vo + 5] + wf[3 * p + 2] * vi[vo + 8]
            s[fi * dim + fi] -= f0 * wf[3 * p] + f1 * wf[3 * p + 1] + f2 * wf[3 * p + 2]
            dc[fi] += f0 * g0 + f1 * g1 + f2 * g2
        }
        for (a in 0 until dim) {
            // camera 0, the focal length when it is not refined, and anything without data do not move
            val fixed = a < 6 || (a == fi && !refineFocal) || !(s[a * dim + a] > 0.0)
            if (!fixed) continue
            for (b in 0 until dim) {
                s[a * dim + b] = 0.0
                s[b * dim + a] = 0.0
            }
            s[a * dim + a] = 1.0
            dc[a] = 0.0
        }
        if (!LinAlg.cholesky(s, dim)) return false
        LinAlg.choleskySolve(s, dim, dc)
        for (a in 0 until dim) if (!dc[a].isFinite()) return false

        for (cam in 0 until cameras) {
            val o = 6 * cam
            val r = Mat3.rodrigues(Vec3(dc[o], dc[o + 1], dc[o + 2])) * Mat3.of(rs.copyOfRange(9 * cam, 9 * cam + 9))
            for (i in 0 until 3) for (j in 0 until 3) rs2[9 * cam + 3 * i + j] = r[i, j]
            for (a in 0 until 3) ts2[3 * cam + a] = ts[3 * cam + a] + dc[o + 3 + a]
        }
        val df = dc[fi]
        for (p in 0 until points) {
            val vo = 9 * p
            var h0 = gp[3 * p] + wf[3 * p] * df
            var h1 = gp[3 * p + 1] + wf[3 * p + 1] * df
            var h2 = gp[3 * p + 2] + wf[3 * p + 2] * df
            for (ia in pointStart[p] until pointStart[p + 1]) {
                val oa = 18 * byPoint[ia]
                val ca = 6 * obsCamera[byPoint[ia]]
                for (a in 0 until 6) {
                    val d = dc[ca + a]
                    h0 += w[oa + 3 * a] * d
                    h1 += w[oa + 3 * a + 1] * d
                    h2 += w[oa + 3 * a + 2] * d
                }
            }
            xs2[3 * p] = xs[3 * p] - (vi[vo] * h0 + vi[vo + 1] * h1 + vi[vo + 2] * h2)
            xs2[3 * p + 1] = xs[3 * p + 1] - (vi[vo + 3] * h0 + vi[vo + 4] * h1 + vi[vo + 5] * h2)
            xs2[3 * p + 2] = xs[3 * p + 2] - (vi[vo + 6] * h0 + vi[vo + 7] * h1 + vi[vo + 8] * h2)
        }
        return true
    }

    /** The largest change of a camera parameter (radians, baselines) or of the focal length (relative) in the last step. */
    private fun cameraStep(): Double {
        var step = abs(dc[dim - 1]) / focal
        for (a in 6 until dim - 1) step = max(step, abs(dc[a]))
        return step
    }

    private fun norm3(a: DoubleArray, o: Int) = sqrt(a[o] * a[o] + a[o + 1] * a[o + 1] + a[o + 2] * a[o + 2])

    companion object {
        const val MIN_HUBER_K = 2.0

        /** weight of the prior that holds the baseline, pixels per unit of length */
        const val BASELINE_WEIGHT = 1e4

        /** relative sigma of the prior on the focal length: wide, it only keeps a degenerate case from drifting */
        const val FOCAL_SIGMA = 0.1

        /**
         * The cameras have settled when a step moves none of them by more than this: 1e-5 rad is 0.015 px at
         * f = 1500. The cost keeps creeping long after that, because the points that carry an outlier slide
         * slowly under the reweighted Huber loss. Those points are not waited for: which of their observations
         * is the wrong one is decided by a vote among their rays (Solver.settle), not by where they end up.
         */
        const val STEP_TOLERANCE = 1e-5

        /** a small step under heavy damping says nothing about convergence */
        const val MAX_LAMBDA_FOR_STEP_TEST = 1e-3
    }
}

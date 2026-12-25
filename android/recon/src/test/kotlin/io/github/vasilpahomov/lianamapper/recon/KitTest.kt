package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import java.util.Random
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The building blocks on exact data: linear algebra, the yaw search, triangulation, bundle adjustment. */
class KitTest {

    @Test
    fun symmetricEigenDecomposition() {
        val rng = Random(1)
        for (n in 2..5) repeat(20) {
            val a = DoubleArray(n * n)
            for (i in 0 until n) for (j in i until n) {
                val v = rng.nextGaussian()
                a[i * n + j] = v
                a[j * n + i] = v
            }
            val values = DoubleArray(n)
            val vectors = DoubleArray(n * n)
            LinAlg.symEigen(a.copyOf(), n, values, vectors)
            for (k in 0 until n) {
                if (k > 0) assertTrue(values[k] >= values[k - 1], "ascending")
                for (i in 0 until n) {
                    var av = 0.0
                    for (j in 0 until n) av += a[i * n + j] * vectors[j * n + k]
                    assertEquals(values[k] * vectors[i * n + k], av, 1e-12)
                }
                for (l in 0 until n) {
                    var dot = 0.0
                    for (i in 0 until n) dot += vectors[i * n + k] * vectors[i * n + l]
                    assertEquals(if (k == l) 1.0 else 0.0, dot, 1e-12)
                }
            }
        }
        // a matrix that is already diagonal, and the zero matrix
        val values = DoubleArray(3)
        val vectors = DoubleArray(9)
        LinAlg.symEigen(doubleArrayOf(3.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 2.0), 3, values, vectors)
        assertTrue(values.contentEquals(doubleArrayOf(1.0, 2.0, 3.0)))
        assertEquals(1.0, abs(vectors[3]), 1e-15, "the eigenvector of the smallest value is the y axis")
        LinAlg.symEigen(DoubleArray(9), 3, values, vectors)
        assertTrue(values.all { it == 0.0 })
    }

    @Test
    fun choleskyAndInverse() {
        val rng = Random(2)
        val n = 7
        val b = DoubleArray(n * n) { rng.nextGaussian() }
        val a = DoubleArray(n * n)
        for (i in 0 until n) for (j in 0 until n) {
            for (k in 0 until n) a[i * n + j] += b[k * n + i] * b[k * n + j]
            if (i == j) a[i * n + j] += 0.1
        }
        val x = DoubleArray(n) { rng.nextGaussian() }
        val rhs = DoubleArray(n) { i -> (0 until n).sumOf { a[i * n + it] * x[it] } }
        val l = a.copyOf()
        assertTrue(LinAlg.cholesky(l, n))
        LinAlg.choleskySolve(l, n, rhs)
        for (i in 0 until n) assertEquals(x[i], rhs[i], 1e-9)
        // not positive definite
        assertFalse(LinAlg.cholesky(doubleArrayOf(1.0, 2.0, 2.0, 1.0), 2))
        assertFalse(LinAlg.cholesky(doubleArrayOf(0.0, 0.0, 0.0, 0.0), 2))

        val m = doubleArrayOf(2.0, -1.0, 0.5, 0.3, 1.5, -0.7, 1.1, 0.2, 3.0)
        val inv = DoubleArray(9)
        assertTrue(LinAlg.inv3(m, 0, inv, 0))
        val id = Mat3.of(m) * Mat3.of(inv)
        for (i in 0 until 3) for (j in 0 until 3) assertEquals(if (i == j) 1.0 else 0.0, id[i, j], 1e-12)
        assertFalse(LinAlg.inv3(doubleArrayOf(1.0, 2.0, 3.0, 2.0, 4.0, 6.0, 1.0, 0.0, 1.0), 0, inv, 0), "two parallel rows")
        assertFalse(LinAlg.inv3(DoubleArray(9), 0, inv, 0))
    }

    @Test
    fun orderStatistics() {
        val rng = Random(3)
        for (n in 1..40) {
            val a = DoubleArray(n) { rng.nextInt(10).toDouble() + rng.nextDouble() * (it % 3) }
            val sorted = a.sortedArray()
            for (k in 0 until n) assertEquals(sorted[k], LinAlg.select(a.copyOf(), n, k))
            val median = if (n % 2 == 1) sorted[n / 2] else 0.5 * (sorted[n / 2 - 1] + sorted[n / 2])
            assertEquals(median, LinAlg.median(a.copyOf(), n))
            assertEquals(sorted[0], LinAlg.percentile(a.copyOf(), n, 0.0))
            assertEquals(sorted[n - 1], LinAlg.percentile(a.copyOf(), n, 100.0))
            assertEquals(median, LinAlg.percentile(a.copyOf(), n, 50.0), 1e-12)
        }
        assertEquals(2.5, LinAlg.percentile(doubleArrayOf(1.0, 2.0, 3.0, 4.0), 4, 50.0))
        assertEquals(3.7, LinAlg.percentile(doubleArrayOf(4.0, 1.0, 3.0, 2.0), 4, 90.0), 1e-12)
        assertTrue(LinAlg.median(DoubleArray(0), 0).isNaN())
        assertTrue(LinAlg.percentile(DoubleArray(0), 0, 50.0).isNaN())
    }

    @Test
    fun triangulation() {
        val t = Triangulator()
        val p = Vec3(0.3, -0.2, 2.0)
        val centres = listOf(Vec3(0.0, 0.0, 0.0), Vec3(1.0, 0.0, 0.0), Vec3(0.5, 0.8, -0.2))
        val cs = DoubleArray(9)
        val ds = DoubleArray(9)
        for ((i, c) in centres.withIndex()) {
            val d = (p - c).normalized()
            for (k in 0 until 3) {
                cs[3 * i + k] = c[k]
                ds[3 * i + k] = d[k]
            }
        }
        val out = DoubleArray(3)
        for (k in 2..3) {
            assertTrue(t.triangulate(cs, ds, k, out, 0))
            assertTrue(Vec3(out[0], out[1], out[2]).distanceTo(p) < 1e-12)
        }
        assertFalse(t.triangulate(cs, ds, 1, out, 0), "one ray is not a point")
        // the point behind the first camera
        val flipped = ds.copyOf()
        for (k in 0 until 6) flipped[k] = -flipped[k]
        assertFalse(t.triangulate(cs, flipped, 2, out, 0))
        // rays 1 degree apart: below the limit of 2 degrees
        val near = Vec3(0.0, 0.0, 1.0)
        val tilted = Mat3.rotY(Math.toRadians(-1.0)) * near
        val far = doubleArrayOf(near.x, near.y, near.z, tilted.x, tilted.y, tilted.z)
        assertFalse(t.triangulate(cs, far, 2, out, 0))
        val wider = Mat3.rotY(Math.toRadians(-3.0)) * near
        assertTrue(t.triangulate(cs, doubleArrayOf(near.x, near.y, near.z, wider.x, wider.y, wider.z), 2, out, 0))
    }

    /** Two levelled cameras and exact rays: the search must find the yaw and the direction of the baseline. */
    @Test
    fun yawSearchOnExactRays() {
        val rng = Random(4)
        for (yawDeg in doubleArrayOf(-170.0, -35.5, 12.25, 90.0, 147.0)) {
            val phi = Math.toRadians(yawDeg)
            val tau = Vec3(0.8, -0.5, 0.1)
            val n = 40
            val x = DoubleArray(3 * n)
            val d = DoubleArray(3 * n)
            val c = DoubleArray(3 * n)
            var i = 0
            while (i < n) {
                // points in front of both cameras (both look along +y of their levelled frame, say)
                val p = Vec3(rng.nextGaussian(), 4.0 + rng.nextDouble() * 3, rng.nextGaussian())
                val q = Mat3.rotZ(phi) * p + tau
                if (q.norm < 1.0) continue
                val dn = p.normalized()
                val xn = q.normalized()
                for (k in 0 until 3) {
                    d[3 * i + k] = dn[k]
                    x[3 * i + k] = xn[k]
                }
                i++
            }
            val exact = YawSearch(n, x.copyOf(), d, c, homogeneous = true).search(1.0, 3).first()
            assertTrue(exact.cost < 1e-4, "yaw $yawDeg: cost ${exact.cost}")
            assertEquals(0.0, Frames.wrapDeg(Math.toDegrees(exact.phi) - yawDeg), 0.11, "yaw")
            assertTrue(angleDeg(exact.tau, tau) < 0.5, "baseline direction ${exact.tau.toList()}")
            assertTrue(exact.front > 0.95)

            // A tenth of the rays is wrong the way a wrong decode is: somewhere else in the image, here up to
            // 0.1 rad (150 px at f = 1500) off. The search is three rounds of reweighting, not a consensus
            // search: rays in arbitrary directions (which no image can hold) are beyond it.
            for (k in 0 until n / 10) {
                val o = 3 * (k * 10)
                val v = Vec3(
                    x[o] + 0.2 * (rng.nextDouble() - 0.5), x[o + 1] + 0.2 * (rng.nextDouble() - 0.5), x[o + 2] + 0.2 * (rng.nextDouble() - 0.5),
                ).normalized()
                for (a in 0 until 3) x[o + a] = v[a]
            }
            // (the prototype with a tenth of such outliers: the yaw within 1 degree in nine cases of ten)
            val best = YawSearch(n, x, d, c, homogeneous = true).search(1.0, 3).first()
            assertTrue(best.cost < 5e-3, "yaw $yawDeg with outliers: cost ${best.cost}")
            assertEquals(0.0, Frames.wrapDeg(Math.toDegrees(best.phi) - yawDeg), 3.0, "yaw with outliers")
            assertTrue(angleDeg(best.tau, tau) < 8.0, "baseline direction with outliers ${best.tau.toList()}")
            assertTrue(best.front > 0.85)
        }
    }

    private fun angleDeg(a: DoubleArray, b: Vec3): Double =
        Math.toDegrees(acos((Vec3(a[0], a[1], a[2]).normalized() dot b.normalized()).coerceIn(-1.0, 1.0)))

    /** With rays from two registered cameras at different centres the translation has a scale. */
    @Test
    fun yawSearchAgainstTwoCamerasFindsTheScale() {
        val rng = Random(5)
        val phi = Math.toRadians(58.0)
        val tau = Vec3(-1.4, 0.6, 0.2)
        val centres = listOf(Vec3(0.0, 0.0, 0.0), Vec3(1.0, 0.1, 0.0))
        val n = 30
        val x = DoubleArray(3 * n)
        val d = DoubleArray(3 * n)
        val c = DoubleArray(3 * n)
        for (i in 0 until n) {
            val p = Vec3(rng.nextGaussian(), 5.0 + rng.nextDouble() * 3, rng.nextGaussian())
            val centre = centres[i % 2]
            val dn = (p - centre).normalized()
            val xn = (Mat3.rotZ(phi) * p + tau).normalized()
            for (k in 0 until 3) {
                d[3 * i + k] = dn[k]
                x[3 * i + k] = xn[k]
                c[3 * i + k] = centre[k]
            }
        }
        val best = YawSearch(n, x, d, c, homogeneous = false).search(2.0, 1).first()
        assertEquals(58.0, Math.toDegrees(best.phi), 0.21)
        assertTrue(Vec3(best.tau[0], best.tau[1], best.tau[2]).distanceTo(tau) < 0.02, "tau ${best.tau.toList()}")
        assertTrue(best.cond > 1e-4, "the scale is determined: ${best.cond}")

        // the same rays from one camera only: the position along the baseline is free, and the search says so
        for (i in 0 until n) {
            val p = Vec3(rng.nextGaussian(), 5.0 + rng.nextDouble() * 3, rng.nextGaussian())
            val dn = (p - centres[1]).normalized()
            val xn = (Mat3.rotZ(phi) * p + tau).normalized()
            for (k in 0 until 3) {
                d[3 * i + k] = dn[k]
                x[3 * i + k] = xn[k]
                c[3 * i + k] = centres[1][k]
            }
        }
        val single = YawSearch(n, x, d, c, homogeneous = false).search(2.0, 1).first()
        assertTrue(single.cond < 1e-4 || single.cost >= 1.0, "cond ${single.cond}, cost ${single.cost}")
    }

    /**
     * Nine rows against the camera at the origin of the world, one against another camera: the translation that
     * puts the new camera on the first one (tau = 0) zeroes nine rows at any yaw, and the reweighting is drawn
     * to it. It must not be offered. (A ring of five stations around 50 LEDs: all three candidates of a station
     * were that solution, and a station that shared nine LEDs with its neighbour stayed out.)
     */
    @Test
    fun yawSearchDoesNotPutTheNewCameraOnARegisteredOne() {
        val rng = Random(7)
        val phi = Math.toRadians(81.0)
        val tau = Vec3(0.9, 0.6, 0.05)
        val other = Vec3(0.87, 0.48, -0.03)
        val n = 10
        val x = DoubleArray(3 * n)
        val d = DoubleArray(3 * n)
        val c = DoubleArray(3 * n)
        for (i in 0 until n) {
            val centre = if (i == n - 1) other else Vec3.ZERO
            val p = Vec3(0.4 * rng.nextGaussian(), 2.0 + rng.nextDouble(), 0.4 * rng.nextGaussian())
            // half a pixel of noise at f = 1500
            val noise = Vec3(rng.nextGaussian(), rng.nextGaussian(), rng.nextGaussian()) * 3e-4
            val xn = ((Mat3.rotZ(phi) * p + tau).normalized() + noise).normalized()
            val dn = (p - centre).normalized()
            for (k in 0 until 3) {
                x[3 * i + k] = xn[k]
                d[3 * i + k] = dn[k]
                c[3 * i + k] = centre[k]
            }
        }
        val candidates = YawSearch(n, x, d, c, homogeneous = false).search(2.0, 3)
        for (cand in candidates) {
            val onTheFirst = Vec3(cand.tau[0], cand.tau[1], cand.tau[2]).norm < YawSearch.MIN_DEPTH
            assertTrue(!onTheFirst || cand.cost >= 1.0, "phi ${Math.toDegrees(cand.phi)}: tau ${cand.tau.toList()} at cost ${cand.cost}")
        }
        val best = candidates.first()
        assertEquals(81.0, Math.toDegrees(best.phi), 1.0)
        assertTrue(Vec3(best.tau[0], best.tau[1], best.tau[2]).distanceTo(tau) < 0.1, "tau ${best.tau.toList()}")
    }

    /** Exact observations, perturbed start: the adjustment must come back to zero residual, focal length included. */
    @Test
    fun bundleAdjustmentConvergesOnExactData() {
        val rng = Random(6)
        val focal = 1400.0
        val m = 4
        val poses = List(m) { i ->
            val az = Math.toRadians(-40.0 + 30.0 * i)
            Pose.lookAt(Vec3(3.0 * cos(az), 3.0 * kotlin.math.sin(az), 0.3 * i), Vec3(0.0, 0.0, 0.2))
        }
        // the frame of the adjustment: camera 0 at the origin, the baseline to camera 1 as it is
        val toFirst = poses[0].inverse()
        val cams = poses.map { it.compose(toFirst) }
        val p = 60
        val truth = List(p) { poses[0].apply(Vec3(0.5 * rng.nextGaussian(), 0.5 * rng.nextGaussian(), 0.5 * rng.nextGaussian())) }
        val n = m * p
        val obsCamera = IntArray(n) { it / p }
        val obsPoint = IntArray(n) { it % p }
        val u = DoubleArray(n)
        val v = DoubleArray(n)
        for (i in 0 until n) {
            val pc = cams[obsCamera[i]].apply(truth[obsPoint[i]])
            u[i] = focal * pc.x / pc.z
            v[i] = focal * pc.y / pc.z
        }
        val rs = DoubleArray(9 * m)
        val ts = DoubleArray(3 * m)
        for (i in 0 until m) {
            // camera 0 stays, the others start a degree or two and a few percent off
            val r = if (i == 0) cams[i].r else Mat3.rodrigues(Vec3(rng.nextGaussian(), rng.nextGaussian(), rng.nextGaussian()) * 0.02) * cams[i].r
            val t = if (i == 0) cams[i].t else cams[i].t + Vec3(rng.nextGaussian(), rng.nextGaussian(), rng.nextGaussian()) * 0.05
            System.arraycopy(r.toArray(), 0, rs, 9 * i, 9)
            ts[3 * i] = t.x
            ts[3 * i + 1] = t.y
            ts[3 * i + 2] = t.z
        }
        val baseline = sqrt(ts[3] * ts[3] + ts[4] * ts[4] + ts[5] * ts[5])
        val xs = DoubleArray(3 * p)
        for (j in 0 until p) {
            val q = truth[j] + Vec3(rng.nextGaussian(), rng.nextGaussian(), rng.nextGaussian()) * 0.03
            xs[3 * j] = q.x
            xs[3 * j + 1] = q.y
            xs[3 * j + 2] = q.z
        }
        val ba = BundleAdjustment(m, rs, ts, p, xs, focal * 1.08, n, obsCamera, obsPoint, u, v, DoubleArray(n) { 1.0 }, refineFocal = true, focalPrior = focal * 1.08)
        ba.run(maxIterations = 100)
        assertTrue(ba.residual.max() < 0.05, "largest residual ${ba.residual.max()} px")
        // the prior on the focal length is weak, not absent: with exact data it still pulls by a hair
        assertEquals(focal, ba.focal, 0.5)
        assertEquals(baseline, sqrt(ts[3] * ts[3] + ts[4] * ts[4] + ts[5] * ts[5]), 1e-6, "the baseline is the gauge")
        // camera 0 has not moved
        for (k in 0 until 9) assertEquals(cams[0].r.toArray()[k], rs[k], 0.0)
        // the solution is the truth up to the scale the perturbed baseline fixed
        val scale = baseline / cams[1].t.norm
        for (j in 0 until p) {
            val q = Vec3(xs[3 * j], xs[3 * j + 1], xs[3 * j + 2])
            assertTrue(q.distanceTo(truth[j] * scale) < 2e-3, "point $j: $q against ${truth[j] * scale}")
        }
    }

    @Test
    fun bundleAdjustmentKeepsPointsInFrontAndSurvivesEmptyInput() {
        // nothing to do
        BundleAdjustment(2, DoubleArray(18), DoubleArray(6), 0, DoubleArray(0), 1000.0, 0, IntArray(0), IntArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0), false, 1000.0).run()
        // one camera pair, a point that the data would like to push through the camera: the state stays valid
        val rs = Mat3.IDENTITY.toArray() + Mat3.IDENTITY.toArray()
        val ts = doubleArrayOf(0.0, 0.0, 0.0, -1.0, 0.0, 0.0)
        val xs = doubleArrayOf(0.0, 0.0, 0.01, 0.2, 0.1, 3.0, -0.3, 0.2, 4.0)
        val cam = intArrayOf(0, 1, 0, 1, 0, 1)
        val pt = intArrayOf(0, 0, 1, 1, 2, 2)
        val u = doubleArrayOf(5000.0, -5000.0, 66.0, -270.0, -75.0, -330.0)
        val v = doubleArrayOf(0.0, 0.0, 33.0, 33.0, 50.0, 50.0)
        val ba = BundleAdjustment(2, rs, ts, 3, xs, 1000.0, 6, cam, pt, u, v, DoubleArray(6) { 1.0 }, false, 1000.0)
        ba.run()
        assertTrue(ba.cost.isFinite())
        for (j in 0 until 3) {
            assertTrue(xs[3 * j + 2] > 0.0, "point $j is in front of camera 0")
            assertTrue(rs[15] * xs[3 * j] + rs[16] * xs[3 * j + 1] + rs[17] * xs[3 * j + 2] + ts[5] > 0.0, "and of camera 1")
        }
    }
}

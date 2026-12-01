package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import kotlin.math.abs
import kotlin.math.sqrt

/** A rotation (never a reflection), a uniform scale and a shift: x -> scale * rotation * x + shift. */
class Similarity(val rotation: Mat3, val scale: Double, val shift: Vec3) {
    fun apply(p: Vec3): Vec3 = rotation * p * scale + shift
}

/**
 * The least-squares similarity between two point sets (Umeyama's problem), with the rotation restricted to proper
 * ones so that a mirrored model shows as an error instead of being fitted away. The rotation is found by Horn's
 * closed form: the unit quaternion that maximises q^T N q is the eigenvector of the largest eigenvalue of the
 * symmetric 4 x 4 matrix N, and a unit quaternion is always a proper rotation.
 */
object SimilarityFit {
    /** The similarity that takes [from] onto [to], pair by pair; at least three pairs, not all on one line. */
    fun fit(from: List<Vec3>, to: List<Vec3>): Similarity {
        require(from.size == to.size && from.size >= 3) { "${from.size} and ${to.size} points" }
        val n = from.size.toDouble()
        var ca = Vec3.ZERO
        var cb = Vec3.ZERO
        for (i in from.indices) {
            ca += from[i]
            cb += to[i]
        }
        ca /= n
        cb /= n
        val s = DoubleArray(9)
        var spread = 0.0
        for (i in from.indices) {
            val a = from[i] - ca
            val b = to[i] - cb
            spread += a.norm2
            for (r in 0 until 3) for (c in 0 until 3) s[3 * r + c] += a[r] * b[c]
        }
        val sxx = s[0]; val sxy = s[1]; val sxz = s[2]
        val syx = s[3]; val syy = s[4]; val syz = s[5]
        val szx = s[6]; val szy = s[7]; val szz = s[8]
        val m = doubleArrayOf(
            sxx + syy + szz, syz - szy, szx - sxz, sxy - syx,
            syz - szy, sxx - syy - szz, sxy + syx, szx + sxz,
            szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy,
            sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz,
        )
        val q = largestEigenvector4(m)
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        val rotation = Mat3.of(
            doubleArrayOf(
                w * w + x * x - y * y - z * z, 2 * (x * y - w * z), 2 * (x * z + w * y),
                2 * (x * y + w * z), w * w - x * x + y * y - z * z, 2 * (y * z - w * x),
                2 * (x * z - w * y), 2 * (y * z + w * x), w * w - x * x - y * y + z * z,
            )
        )
        var along = 0.0
        for (i in from.indices) along += (to[i] - cb) dot (rotation * (from[i] - ca))
        val scale = if (spread > 0.0) along / spread else 1.0
        return Similarity(rotation, scale, cb - rotation * ca * scale)
    }

    /** The unit eigenvector of the largest eigenvalue of a symmetric 4 x 4 matrix (row-major), by Jacobi rotations. */
    internal fun largestEigenvector4(matrix: DoubleArray): DoubleArray {
        val a = matrix.copyOf()
        val v = DoubleArray(16) { if (it % 5 == 0) 1.0 else 0.0 }
        repeat(MAX_SWEEPS) {
            var off = 0.0
            for (p in 0 until 4) for (q in p + 1 until 4) off += a[4 * p + q] * a[4 * p + q]
            if (off < 1e-30) return@repeat
            for (p in 0 until 4) for (q in p + 1 until 4) {
                val apq = a[4 * p + q]
                if (abs(apq) < 1e-300) continue
                val theta = (a[4 * q + q] - a[4 * p + p]) / (2 * apq)
                val t = (if (theta >= 0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1))
                val c = 1 / sqrt(t * t + 1)
                val sn = t * c
                for (k in 0 until 4) {
                    val akp = a[4 * k + p]
                    val akq = a[4 * k + q]
                    a[4 * k + p] = c * akp - sn * akq
                    a[4 * k + q] = sn * akp + c * akq
                }
                for (k in 0 until 4) {
                    val apk = a[4 * p + k]
                    val aqk = a[4 * q + k]
                    a[4 * p + k] = c * apk - sn * aqk
                    a[4 * q + k] = sn * apk + c * aqk
                }
                for (k in 0 until 4) {
                    val vkp = v[4 * k + p]
                    val vkq = v[4 * k + q]
                    v[4 * k + p] = c * vkp - sn * vkq
                    v[4 * k + q] = sn * vkp + c * vkq
                }
            }
        }
        var best = 0
        for (i in 1 until 4) if (a[5 * i] > a[5 * best]) best = i
        val out = DoubleArray(4) { v[4 * it + best] }
        val norm = sqrt(out.sumOf { it * it })
        for (i in out.indices) out[i] /= norm
        return out
    }

    private const val MAX_SWEEPS = 50
}

/**
 * How far the triangulated LEDs of a model are from where they really are, for a garland whose truth is known
 * (the demo, the tests): the model is laid over the truth by the best similarity, then each LED is measured, in
 * percent of the height of the true garland.
 */
class TruthErrors(
    /** triangulated LEDs measured */
    val count: Int,
    val medianPct: Double,
    val p90Pct: Double,
    val p95Pct: Double,
    val maxPct: Double,
    val similarity: Similarity?,
) {
    companion object {
        /**
         * Fitted on every triangulated LED, then once more on those within [INLIER_SHARE] of the height, so that a
         * few gross errors do not tilt the comparison of all the others; every triangulated LED is measured.
         */
        fun of(model: Reconstruction, truth: List<Vec3>): TruthErrors {
            val leds = model.leds.filter { it.status.triangulated && it.position != null && it.index in truth.indices }
            if (leds.size < 3) return TruthErrors(leds.size, Double.NaN, Double.NaN, Double.NaN, Double.NaN, null)
            val height = truth.maxOf { it.z } - truth.minOf { it.z }
            var fit = SimilarityFit.fit(leds.map { it.position!! }, leds.map { truth[it.index] })
            val inliers = leds.filter { fit.apply(it.position!!).distanceTo(truth[it.index]) < INLIER_SHARE * height }
            if (inliers.size >= 3 && inliers.size < leds.size) {
                fit = SimilarityFit.fit(inliers.map { it.position!! }, inliers.map { truth[it.index] })
            }
            val errors = leds.map { fit.apply(it.position!!).distanceTo(truth[it.index]) / height * 100.0 }.sorted()
            return TruthErrors(errors.size, percentile(errors, 0.5), percentile(errors, 0.9), percentile(errors, 0.95), errors.last(), fit)
        }

        /** Linear interpolation between the order statistics of an ascending list. */
        fun percentile(sorted: List<Double>, q: Double): Double {
            if (sorted.isEmpty()) return Double.NaN
            val at = q.coerceIn(0.0, 1.0) * (sorted.size - 1)
            val lo = at.toInt()
            val hi = minOf(lo + 1, sorted.size - 1)
            return sorted[lo] + (sorted[hi] - sorted[lo]) * (at - lo)
        }

        private const val INLIER_SHARE = 0.05
    }
}

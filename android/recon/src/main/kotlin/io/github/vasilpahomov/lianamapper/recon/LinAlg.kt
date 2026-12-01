package io.github.vasilpahomov.lianamapper.recon

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The linear algebra the reconstruction needs, on plain DoubleArray (row-major), so that the inner loops of the
 * yaw search and of the bundle adjustment do not allocate.
 */
internal object LinAlg {

    /**
     * Eigen-decomposition of a symmetric n x n matrix by cyclic Jacobi rotations (n is 2..5 here, so the simple
     * method is also the fast one). [a] is destroyed. On return [values] is ascending and column k of [vectors]
     * (vectors[i * n + k]) is the unit eigenvector of values[k].
     */
    fun symEigen(a: DoubleArray, n: Int, values: DoubleArray, vectors: DoubleArray) {
        for (i in 0 until n * n) vectors[i] = 0.0
        for (i in 0 until n) vectors[i * n + i] = 1.0
        for (sweep in 0 until 60) {
            var off = 0.0
            var diag = 0.0
            for (i in 0 until n) {
                diag += a[i * n + i] * a[i * n + i]
                for (j in i + 1 until n) off += a[i * n + j] * a[i * n + j]
            }
            if (off == 0.0 || off <= 1e-32 * diag) break
            for (p in 0 until n - 1) for (q in p + 1 until n) {
                val apq = a[p * n + q]
                if (apq == 0.0) continue
                val theta = (a[q * n + q] - a[p * n + p]) / (2.0 * apq)
                val t = (if (theta >= 0.0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1.0))
                val c = 1.0 / sqrt(t * t + 1.0)
                val s = t * c
                for (k in 0 until n) {
                    val akp = a[k * n + p]
                    val akq = a[k * n + q]
                    a[k * n + p] = c * akp - s * akq
                    a[k * n + q] = s * akp + c * akq
                }
                for (k in 0 until n) {
                    val apk = a[p * n + k]
                    val aqk = a[q * n + k]
                    a[p * n + k] = c * apk - s * aqk
                    a[q * n + k] = s * apk + c * aqk
                }
                for (k in 0 until n) {
                    val vkp = vectors[k * n + p]
                    val vkq = vectors[k * n + q]
                    vectors[k * n + p] = c * vkp - s * vkq
                    vectors[k * n + q] = s * vkp + c * vkq
                }
            }
        }
        for (i in 0 until n) values[i] = a[i * n + i]
        for (i in 0 until n - 1) {
            var m = i
            for (j in i + 1 until n) if (values[j] < values[m]) m = j
            if (m != i) {
                val t = values[i]
                values[i] = values[m]
                values[m] = t
                for (k in 0 until n) {
                    val v = vectors[k * n + i]
                    vectors[k * n + i] = vectors[k * n + m]
                    vectors[k * n + m] = v
                }
            }
        }
    }

    /** Inverse of a 3x3 matrix ([m] at [mo], row-major) into [out] at [oo]; false when it is singular to rounding. */
    fun inv3(m: DoubleArray, mo: Int, out: DoubleArray, oo: Int): Boolean {
        val a = m[mo]
        val b = m[mo + 1]
        val c = m[mo + 2]
        val d = m[mo + 3]
        val e = m[mo + 4]
        val f = m[mo + 5]
        val g = m[mo + 6]
        val h = m[mo + 7]
        val i = m[mo + 8]
        val c00 = e * i - f * h
        val c01 = f * g - d * i
        val c02 = d * h - e * g
        val det = a * c00 + b * c01 + c * c02
        val scale = max(max(abs(a), abs(e)), max(abs(i), max(abs(b), max(abs(c), abs(f)))))
        if (!(abs(det) > 1e-13 * scale * scale * scale)) return false
        val k = 1.0 / det
        out[oo] = c00 * k
        out[oo + 1] = (c * h - b * i) * k
        out[oo + 2] = (b * f - c * e) * k
        out[oo + 3] = c01 * k
        out[oo + 4] = (a * i - c * g) * k
        out[oo + 5] = (c * d - a * f) * k
        out[oo + 6] = c02 * k
        out[oo + 7] = (b * g - a * h) * k
        out[oo + 8] = (a * e - b * d) * k
        return true
    }

    /**
     * Cholesky factorisation A = L L^T of a symmetric positive definite n x n matrix, in place: the lower
     * triangle of [a] becomes L (the upper one is not read). False when a pivot is not positive.
     */
    fun cholesky(a: DoubleArray, n: Int): Boolean {
        for (j in 0 until n) {
            val jn = j * n
            val ajj = a[jn + j]
            var d = ajj
            for (k in 0 until j) d -= a[jn + k] * a[jn + k]
            if (!(d > 1e-14 * abs(ajj)) || !(d > 0.0)) return false
            val l = sqrt(d)
            a[jn + j] = l
            for (i in j + 1 until n) {
                val inn = i * n
                var s = a[inn + j]
                for (k in 0 until j) s -= a[inn + k] * a[jn + k]
                a[inn + j] = s / l
            }
        }
        return true
    }

    /** Solves L L^T x = b with the factor of [cholesky]; [b] becomes x. */
    fun choleskySolve(l: DoubleArray, n: Int, b: DoubleArray) {
        for (i in 0 until n) {
            var s = b[i]
            for (k in 0 until i) s -= l[i * n + k] * b[k]
            b[i] = s / l[i * n + i]
        }
        for (i in n - 1 downTo 0) {
            var s = b[i]
            for (k in i + 1 until n) s -= l[k * n + i] * b[k]
            b[i] = s / l[i * n + i]
        }
    }

    /** The k-th smallest (0-based) of a[0 until n]; reorders [a]. */
    fun select(a: DoubleArray, n: Int, k: Int): Double {
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            // median of three as the pivot: no worst case on sorted input, and no randomness
            var x = a[lo]
            val y = a[mid]
            val z = a[hi]
            x = if (x < y) (if (y < z) y else if (x < z) z else x) else (if (x < z) x else if (y < z) z else y)
            var i = lo
            var j = hi
            while (i <= j) {
                while (a[i] < x) i++
                while (a[j] > x) j--
                if (i <= j) {
                    val t = a[i]
                    a[i] = a[j]
                    a[j] = t
                    i++
                    j--
                }
            }
            if (k <= j) hi = j else if (k >= i) lo = i else return a[k]
        }
        return a[k]
    }

    /** Median of a[0 until n] (the mean of the two middle values for an even n); reorders [a]. NaN for n = 0. */
    fun median(a: DoubleArray, n: Int): Double {
        if (n <= 0) return Double.NaN
        val h = n / 2
        val upper = select(a, n, h)
        if (n % 2 == 1) return upper
        var lower = a[0]
        for (i in 1 until h) if (a[i] > lower) lower = a[i]
        return 0.5 * (lower + upper)
    }

    /** Percentile [q] (0..100) of ascending [sorted] values with linear interpolation; NaN when empty. */
    fun percentileSorted(sorted: DoubleArray, n: Int, q: Double): Double {
        if (n <= 0) return Double.NaN
        val pos = (q / 100.0).coerceIn(0.0, 1.0) * (n - 1)
        val i = pos.toInt().coerceIn(0, n - 1)
        val j = (i + 1).coerceAtMost(n - 1)
        return sorted[i] + (sorted[j] - sorted[i]) * (pos - i)
    }

    /** Percentile of a[0 until n]; sorts that range. */
    fun percentile(a: DoubleArray, n: Int, q: Double): Double {
        if (n <= 0) return Double.NaN
        java.util.Arrays.sort(a, 0, n)
        return percentileSorted(a, n, q)
    }
}

package io.github.vasilpahomov.lianamapper.base.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A 3x3 matrix, immutable, row-major. Rotations are right-handed, angles in radians. */
class Mat3 private constructor(private val m: DoubleArray) {

    operator fun get(row: Int, col: Int): Double = m[3 * row + col]

    operator fun times(v: Vec3) = Vec3(
        m[0] * v.x + m[1] * v.y + m[2] * v.z,
        m[3] * v.x + m[4] * v.y + m[5] * v.z,
        m[6] * v.x + m[7] * v.y + m[8] * v.z,
    )

    operator fun times(o: Mat3): Mat3 {
        val r = DoubleArray(9)
        for (i in 0 until 3) for (j in 0 until 3) {
            r[3 * i + j] = m[3 * i] * o.m[j] + m[3 * i + 1] * o.m[3 + j] + m[3 * i + 2] * o.m[6 + j]
        }
        return Mat3(r)
    }

    operator fun times(s: Double): Mat3 = Mat3(DoubleArray(9) { m[it] * s })
    operator fun plus(o: Mat3): Mat3 = Mat3(DoubleArray(9) { m[it] + o.m[it] })
    operator fun minus(o: Mat3): Mat3 = Mat3(DoubleArray(9) { m[it] - o.m[it] })

    fun transpose(): Mat3 = Mat3(doubleArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]))

    fun row(i: Int) = Vec3(m[3 * i], m[3 * i + 1], m[3 * i + 2])
    fun col(j: Int) = Vec3(m[j], m[3 + j], m[6 + j])

    fun determinant(): Double =
        m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

    val trace: Double get() = m[0] + m[4] + m[8]

    /** A copy of the elements, row-major. */
    fun toArray(): DoubleArray = m.copyOf()

    /**
     * The rotation vector (axis * angle) of a rotation matrix: the inverse of [rodrigues].
     * The matrix must be a proper rotation up to rounding errors.
     */
    fun toRotationVector(): Vec3 {
        val c = ((trace - 1.0) / 2.0).coerceIn(-1.0, 1.0)
        val angle = acos(c)
        val v = Vec3(m[7] - m[5], m[2] - m[6], m[3] - m[1])
        if (angle < 1e-9) return v * 0.5
        if (Math.PI - angle < 1e-6) {
            // near half a turn the antisymmetric part vanishes: the axis comes from the symmetric part
            val xx = sqrt(((m[0] + 1.0) / 2.0).coerceAtLeast(0.0))
            val yy = sqrt(((m[4] + 1.0) / 2.0).coerceAtLeast(0.0))
            val zz = sqrt(((m[8] + 1.0) / 2.0).coerceAtLeast(0.0))
            var axis = when {
                xx >= yy && xx >= zz -> Vec3(xx, (m[1] + m[3]) / (4.0 * xx), (m[2] + m[6]) / (4.0 * xx))
                yy >= zz -> Vec3((m[1] + m[3]) / (4.0 * yy), yy, (m[5] + m[7]) / (4.0 * yy))
                else -> Vec3((m[2] + m[6]) / (4.0 * zz), (m[5] + m[7]) / (4.0 * zz), zz)
            }.normalized()
            if ((axis dot v) < 0.0) axis = -axis
            return axis * angle
        }
        return v * (angle / (2.0 * sin(angle)))
    }

    override fun equals(other: Any?): Boolean = other is Mat3 && m.contentEquals(other.m)
    override fun hashCode(): Int = m.contentHashCode()
    override fun toString(): String =
        "[[${m[0]}, ${m[1]}, ${m[2]}], [${m[3]}, ${m[4]}, ${m[5]}], [${m[6]}, ${m[7]}, ${m[8]}]]"

    companion object {
        val IDENTITY = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
        val ZERO = Mat3(DoubleArray(9))

        /** From 9 elements, row-major; the array is copied. */
        fun of(rowMajor: DoubleArray): Mat3 {
            require(rowMajor.size == 9) { "9 elements expected, got ${rowMajor.size}" }
            return Mat3(rowMajor.copyOf())
        }

        fun ofRows(r0: Vec3, r1: Vec3, r2: Vec3) =
            Mat3(doubleArrayOf(r0.x, r0.y, r0.z, r1.x, r1.y, r1.z, r2.x, r2.y, r2.z))

        fun ofCols(c0: Vec3, c1: Vec3, c2: Vec3) =
            Mat3(doubleArrayOf(c0.x, c1.x, c2.x, c0.y, c1.y, c2.y, c0.z, c1.z, c2.z))

        fun rotX(a: Double): Mat3 {
            val c = cos(a)
            val s = sin(a)
            return Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, c, -s, 0.0, s, c))
        }

        fun rotY(a: Double): Mat3 {
            val c = cos(a)
            val s = sin(a)
            return Mat3(doubleArrayOf(c, 0.0, s, 0.0, 1.0, 0.0, -s, 0.0, c))
        }

        fun rotZ(a: Double): Mat3 {
            val c = cos(a)
            val s = sin(a)
            return Mat3(doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0))
        }

        /** The cross-product matrix: skew(a) * b = a x b. */
        fun skew(a: Vec3) = Mat3(doubleArrayOf(0.0, -a.z, a.y, a.z, 0.0, -a.x, -a.y, a.x, 0.0))

        /** The outer product a * b^T. */
        fun outer(a: Vec3, b: Vec3) = Mat3(
            doubleArrayOf(
                a.x * b.x, a.x * b.y, a.x * b.z,
                a.y * b.x, a.y * b.y, a.y * b.z,
                a.z * b.x, a.z * b.y, a.z * b.z,
            )
        )

        /** The rotation by |w| radians around w (the exponential map). */
        fun rodrigues(w: Vec3): Mat3 {
            val angle = w.norm
            val k = skew(w)
            val k2 = k * k
            // the series near zero avoid dividing by the angle
            val a = if (angle < 1e-8) 1.0 - angle * angle / 6.0 else sin(angle) / angle
            val b = if (angle < 1e-8) 0.5 - angle * angle / 24.0 else (1.0 - cos(angle)) / (angle * angle)
            return IDENTITY + k * a + k2 * b
        }

        /** The smallest rotation that takes the direction [from] to the direction [to]. */
        fun rotationBetween(from: Vec3, to: Vec3): Mat3 {
            val f = from.normalized()
            val t = to.normalized()
            val axis = f cross t
            val s = axis.norm
            val c = f dot t
            if (s < 1e-12) {
                if (c > 0.0) return IDENTITY
                // opposite directions: half a turn around any axis perpendicular to them
                val helper = if (abs(f.x) < 0.9) Vec3.X else Vec3.Y
                return rodrigues((f cross helper).normalized() * Math.PI)
            }
            return rodrigues(axis * (atan2(s, c) / s))
        }
    }
}

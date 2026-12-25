package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import kotlin.math.abs
import kotlin.math.max

/** Switches for the tests: what the public reconstructor always does can be turned off to show that it matters. */
internal class Tuning(
    val wireRule: Boolean = true,
    val radialFilter: Boolean = true,
)

/**
 * The camera as the solver sees it: one focal length. Pixels are taken relative to the principal point and the
 * vertical coordinate is scaled by fx / fy, so that a camera with non-square pixels needs no second unknown.
 */
internal class Camera(val fx: Double, val aspect: Double, val cx: Double, val cy: Double) {
    companion object {
        /** Never fails: nonsense in the intrinsics is replaced by what a phone camera usually has. */
        fun of(i: CameraIntrinsics): Camera {
            val guess = max(i.width, i.height).let { if (it > 0) it.toDouble() else 1000.0 }
            val fx = when {
                i.fx.isFinite() && i.fx > 1e-6 -> i.fx
                i.fy.isFinite() && i.fy > 1e-6 -> i.fy
                else -> guess
            }
            val fy = if (i.fy.isFinite() && i.fy > 1e-6) i.fy else fx
            val cx = if (i.cx.isFinite()) i.cx else (i.width - 1) / 2.0
            val cy = if (i.cy.isFinite()) i.cy else (i.height - 1) / 2.0
            return Camera(fx, fy / fx, cx, cy)
        }
    }
}

/** One station, cleaned: at most one finite observation per valid LED, sorted by LED index. */
internal class Station(
    val inputIndex: Int,
    val id: Int,
    val led: IntArray,
    /** pixels from the principal point; v already divided by the aspect ratio */
    val u: DoubleArray,
    val v: DoubleArray,
    val sigmaPx: DoubleArray,
    val ambiguous: BooleanArray,
    /** LED index -> position in the arrays above, -1 when the station did not decode that LED */
    val slot: IntArray,
    /** unit "up" in the camera frame; the top of the raw image when the station has no accelerometer data */
    val up: Vec3,
    val hasUp: Boolean,
    /** shot with [CaptureMethod.TURN_OBJECT]: the phone stood still and the object was turned */
    val turned: Boolean = false,
) {
    val size: Int get() = led.size

    /** median sigma of the session / sigma of the observation: what the residual is multiplied by */
    val weight = DoubleArray(led.size) { 1.0 }

    /** camera frame -> levelled frame (z up), row-major: the smallest rotation that takes [up] to +z */
    val level: DoubleArray = Mat3.rotationBetween(up, Vec3.Z).toArray()

    /** rejected as an outlier */
    val bad = BooleanArray(led.size)

    /** world -> camera, valid while [registered] */
    val r = DoubleArray(9)
    val t = DoubleArray(3)
    var registered = false

    /** The optical centre in world coordinates into [out] at [o]. */
    fun center(out: DoubleArray, o: Int) {
        out[o] = -(r[0] * t[0] + r[3] * t[1] + r[6] * t[2])
        out[o + 1] = -(r[1] * t[0] + r[4] * t[1] + r[7] * t[2])
        out[o + 2] = -(r[2] * t[0] + r[5] * t[1] + r[8] * t[2])
    }
}

internal object Stations {
    private val IMAGE_TOP = Vec3(0.0, -1.0, 0.0)

    /** The sigma an observation counts with relative to the typical one; limited so that no observation rules a LED. */
    private const val MIN_RELATIVE_SIGMA = 0.5
    private const val MAX_RELATIVE_SIGMA = 8.0

    fun prepare(captures: List<StationCapture>, ledCount: Int, camera: Camera): List<Station> {
        val stations = ArrayList<Station>(captures.size)
        val best = IntArray(ledCount)
        for ((index, cap) in captures.withIndex()) {
            // of several observations of one LED the one with the smaller sigma is kept
            java.util.Arrays.fill(best, -1)
            val obs = cap.observations
            var count = 0
            for ((k, o) in obs.withIndex()) {
                if (o.led !in 0 until ledCount || !o.x.isFinite() || !o.y.isFinite()) continue
                val prev = best[o.led]
                if (prev < 0) {
                    best[o.led] = k
                    count++
                } else if (cleanSigma(o.sigmaPx) < cleanSigma(obs[prev].sigmaPx)) {
                    best[o.led] = k
                }
            }
            val led = IntArray(count)
            val u = DoubleArray(count)
            val v = DoubleArray(count)
            val sigma = DoubleArray(count)
            val ambiguous = BooleanArray(count)
            val slot = IntArray(ledCount) { -1 }
            var n = 0
            for (j in 0 until ledCount) {
                val k = best[j]
                if (k < 0) continue
                val o = obs[k]
                led[n] = j
                u[n] = o.x - camera.cx
                v[n] = (o.y - camera.cy) / camera.aspect
                sigma[n] = cleanSigma(o.sigmaPx)
                ambiguous[n] = o.ambiguous
                slot[j] = n
                n++
            }
            val up = direction(cap.upInCamera)
            val turned = cap.meta.method == CaptureMethod.TURN_OBJECT
            stations += Station(index, cap.id, led, u, v, sigma, ambiguous, slot, up ?: IMAGE_TOP, up != null, turned)
        }
        setWeights(stations)
        return stations
    }

    private fun cleanSigma(s: Double): Double = if (s.isFinite() && s > 0.0) s else 1.0

    /**
     * The unit vector of [v]; null when there is no direction in it. The vector is scaled by its largest
     * component first: the squares of a long one overflow, and its norm would come out infinite and the
     * "unit" vector zero.
     */
    private fun direction(v: Vec3?): Vec3? {
        if (v == null || !v.isFinite) return null
        val m = max(abs(v.x), max(abs(v.y), abs(v.z)))
        if (!(m > 0.0)) return null
        val u = v / m
        val n = u.norm
        return if (m * n > 1e-9) u / n else null
    }

    /** The median sigma over all observations; 1 when there are none. */
    fun medianSigma(stations: List<Station>): Double {
        val all = DoubleArray(stations.sumOf { it.size })
        var n = 0
        for (s in stations) for (x in s.sigmaPx) all[n++] = x
        return if (n == 0) 1.0 else LinAlg.median(all, n)
    }

    private fun setWeights(stations: List<Station>) {
        val med = medianSigma(stations)
        for (s in stations) for (i in 0 until s.size) {
            s.weight[i] = 1.0 / (s.sigmaPx[i] / med).coerceIn(MIN_RELATIVE_SIGMA, MAX_RELATIVE_SIGMA)
        }
    }
}

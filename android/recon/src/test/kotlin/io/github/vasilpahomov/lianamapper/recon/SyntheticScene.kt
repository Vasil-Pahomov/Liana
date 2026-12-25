package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.ReconOptions
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.ReconstructionInput
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A synthetic garland, cameras and observations: the scene of the numpy prototype (scene.py), so that the numbers
 * measured here can be put next to the prototype's. Metres, +z up, the garland stands on the origin.
 */
internal enum class Shape { CONE, CYLINDER, PLANE }

internal class Garland(val points: List<Vec3>, val normals: List<Vec3>)

/** [pose]: scene world -> camera; [up]: what the accelerometer reports, in the camera frame. */
internal class SimCamera(val pose: Pose, val up: Vec3)

internal class Observed(val stations: List<StationCapture>, val outlier: List<Set<Int>>)

internal object Scene {
    /** height of the garland, metres */
    const val H = 1.5
    const val FOCAL = 1500.0
    private const val HALF_WIDTH = 600.0
    private const val HALF_HEIGHT = 800.0

    fun intrinsics(focal: Double = FOCAL): CameraIntrinsics = CameraIntrinsics.centered(1200, 1600, focal)

    /**
     * CONE: a helix on a cone, about constant pitch along the wire, the radius of every LED scattered by
     * [scatter]. CYLINDER: a helix on a cylinder. PLANE: a zigzag on the wall y = 0, the LEDs facing -y.
     * [clockwise] winds the helix the other way.
     */
    fun garland(n: Int, shape: Shape, rng: Random, r0: Double = 0.5, scatter: Double = 0.10, clockwise: Boolean = false): Garland {
        val points = ArrayList<Vec3>(n)
        val normals = ArrayList<Vec3>(n)
        val turns = (sqrt(n.toDouble()) / 1.6).coerceIn(4.0, 20.0)
        val dir = if (clockwise) -1.0 else 1.0
        for (i in 0 until n) {
            val s = i.toDouble() / (n - 1)
            when (shape) {
                Shape.PLANE -> {
                    val rows = max(3, sqrt(n / 3.0).toInt())
                    val phase = s * rows
                    val x = abs(phase - 2.0 * floor(phase / 2.0) - 1.0) * 2.0 - 1.0
                    points += Vec3(0.8 * x, 0.005 * rng.nextGaussian(), s * H)
                    normals += Vec3(0.0, -1.0, 0.0)
                }
                Shape.CONE -> {
                    val q = (1.0 - sqrt(1.0 - 0.99 * s)) / 0.9
                    val th = dir * 2.0 * PI * turns * q
                    val r = r0 * (1.0 - 0.9 * q) * (1.0 + scatter * rng.nextGaussian())
                    points += Vec3(r * cos(th), r * sin(th), H * q + 0.01 * rng.nextGaussian())
                    normals += Vec3(cos(th), sin(th), 0.3).normalized()
                }
                Shape.CYLINDER -> {
                    val th = dir * 2.0 * PI * turns * s
                    val r = r0 * (1.0 + scatter * rng.nextGaussian())
                    points += Vec3(r * cos(th), r * sin(th), H * s + 0.01 * rng.nextGaussian())
                    normals += Vec3(cos(th), sin(th), 0.0)
                }
            }
        }
        return Garland(points, normals)
    }

    /**
     * Hand-held cameras at the given azimuths: random distance and height, aimed roughly at the middle of the
     * garland, a little roll, and an accelerometer that is off by [gravityErrorDeg] in a random direction.
     */
    fun cameras(
        azimuthDeg: DoubleArray,
        rng: Random,
        distance: ClosedFloatingPointRange<Double> = 1.5..3.0,
        height: ClosedFloatingPointRange<Double> = 1.0..1.6,
        gravityErrorDeg: Double = 1.5,
        aimSigma: Double = 0.1,
        rollDeg: Double = 3.0,
    ): List<SimCamera> = azimuthDeg.map { azDeg ->
        val az = Math.toRadians(azDeg)
        val d = distance.start + (distance.endInclusive - distance.start) * rng.nextDouble()
        val c = Vec3(d * cos(az), d * sin(az), height.start + (height.endInclusive - height.start) * rng.nextDouble())
        val target = Vec3(aimSigma * rng.nextGaussian(), aimSigma * rng.nextGaussian(), H / 2 + aimSigma * rng.nextGaussian())
        val fwd = (target - c).normalized()
        val right = (fwd cross Vec3.Z).normalized()
        var r = Mat3.ofRows(right, fwd cross right, fwd)
        r = Mat3.rotZ(Math.toRadians(rollDeg) * rng.nextGaussian()) * r
        var up = r * Vec3.Z
        val axis = (up cross Vec3(rng.nextGaussian(), rng.nextGaussian(), rng.nextGaussian())).normalized()
        up = Mat3.rodrigues(axis * Math.toRadians(gravityErrorDeg)) * up
        SimCamera(Pose(r, -(r * c)), up)
    }

    /**
     * A phone on a tripod and the garland turned on a turntable between stations (CaptureMethod.TURN_OBJECT), in
     * the frame of the garland: turning it by theta about the axis of the turntable is the camera going round
     * that axis by -theta. The garland stands on the turntable, so the axis is the Z axis of the scene; the
     * station i sees it from [azimuthDeg][i].
     *
     * The phone does not move: one distance, one height, one aim and one roll for all stations. It is levelled
     * against the true vertical, which is [tiltDeg] away from the axis in a random direction, and its
     * accelerometer reports that vertical, the same vector in the camera frame at every station; in the frame of
     * the garland it goes round a cone of half-angle [tiltDeg] about Z. [aimSigma] and [rollDeg] are drawn once.
     */
    fun turntable(
        azimuthDeg: DoubleArray,
        rng: Random,
        distance: Double = 2.2,
        height: Double = 1.2,
        tiltDeg: Double = 0.0,
        aimSigma: Double = 0.0,
        rollDeg: Double = 0.0,
    ): List<SimCamera> {
        // the frame of the turntable base, which does not turn: Z is the axis, the camera at azimuth 0
        val tiltAzimuth = 2.0 * PI * rng.nextDouble()
        val vertical = Mat3.rodrigues(Vec3(-sin(tiltAzimuth), cos(tiltAzimuth), 0.0) * Math.toRadians(tiltDeg)) * Vec3.Z
        val c = Vec3(distance, 0.0, height)
        val aim = Vec3(aimSigma * rng.nextGaussian(), aimSigma * rng.nextGaussian(), aimSigma * rng.nextGaussian())
        val fwd = (Vec3(0.0, 0.0, H / 2) + aim - c).normalized()
        val right = (fwd cross vertical).normalized()
        val r = Mat3.rotZ(Math.toRadians(rollDeg) * rng.nextGaussian()) * Mat3.ofRows(right, fwd cross right, fwd)
        val up = r * vertical
        // garland -> base is the turn by theta = -azimuth; garland -> camera is r * Rz(theta), the centre stays put
        return azimuthDeg.map { SimCamera(Pose(r * Mat3.rotZ(-Math.toRadians(it)), -(r * c)), up) }
    }

    /**
     * What the cameras decode. A LED is seen when the angle between its outward normal and the direction to the
     * camera is below [visDeg], it is inside the image and it is not one of the [miss] share that fail to decode.
     * An [outliers] share of the observations is moved by up to [outlierSpanPx] along each axis.
     */
    fun observe(
        garland: Garland,
        cameras: List<SimCamera>,
        rng: Random,
        focal: Double = FOCAL,
        noisePx: Double = 1.0,
        outliers: Double = 0.03,
        visDeg: Double = 85.0,
        miss: Double = 0.1,
        declaredSigmaPx: Double = 1.0,
        withUp: Boolean = true,
        outlierSpanPx: Double = 150.0,
    ): Observed {
        val intr = intrinsics(focal)
        val minCos = cos(Math.toRadians(visDeg))
        val stations = ArrayList<StationCapture>()
        val flagged = ArrayList<Set<Int>>()
        for ((id, cam) in cameras.withIndex()) {
            val centre = cam.pose.center
            val obs = ArrayList<LedObservation>()
            val bad = HashSet<Int>()
            for (j in garland.points.indices) {
                val p = garland.points[j]
                val v = centre - p
                val cosAngle = (v dot garland.normals[j]) / v.norm
                val pc = cam.pose.apply(p)
                var u = focal * pc.x / pc.z + noisePx * rng.nextGaussian()
                var w = focal * pc.y / pc.z + noisePx * rng.nextGaussian()
                val gross = rng.nextDouble() < outliers
                if (gross) {
                    u += -outlierSpanPx + 2.0 * outlierSpanPx * rng.nextDouble()
                    w += -outlierSpanPx + 2.0 * outlierSpanPx * rng.nextDouble()
                }
                val decoded = rng.nextDouble() > miss
                if (cosAngle > minCos && decoded && pc.z > 0.0 && abs(u) < HALF_WIDTH && abs(w) < HALF_HEIGHT) {
                    obs += LedObservation(j, u + intr.cx, w + intr.cy, sigmaPx = declaredSigmaPx)
                    if (gross) bad += j
                }
            }
            stations += StationCapture(id, obs, if (withUp) cam.up else null)
            flagged += bad
        }
        return Observed(stations, flagged)
    }

    /** distance of the window behind the garland from its axis, metres */
    const val WINDOW_Y = 0.9

    /** The image of a point in the window, the plane y = [WINDOW_Y]. */
    fun mirrored(p: Vec3): Vec3 = Vec3(p.x, 2.0 * WINDOW_Y - p.y, p.z)

    /**
     * Observations with a window behind the garland (mirror.py of the prototype): a LED the camera cannot see
     * directly is, with probability [reflected], seen in the glass, when the line of sight to its mirror image
     * passes clear of the tree. The image of a LED is one consistent point for all cameras.
     * [Observed.outlier] holds the LEDs each station saw in the glass.
     */
    fun observeWithWindow(
        garland: Garland,
        cameras: List<SimCamera>,
        rng: Random,
        reflected: Double = 0.15,
        visDeg: Double = 85.0,
        noisePx: Double = 1.0,
        flagAmbiguous: Boolean = false,
    ): Observed {
        val intr = intrinsics()
        val minCos = cos(Math.toRadians(visDeg))
        val stations = ArrayList<StationCapture>()
        val flagged = ArrayList<Set<Int>>()
        for ((id, cam) in cameras.withIndex()) {
            val centre = cam.pose.center
            val obs = ArrayList<LedObservation>()
            val inGlass = HashSet<Int>()
            for (j in garland.points.indices) {
                val p = garland.points[j]
                val v = centre - p
                val direct = (v dot garland.normals[j]) / v.norm > minCos
                val image = mirrored(p)
                val d = image - centre
                val lam = (-(centre.x * d.x + centre.y * d.y) / (d.x * d.x + d.y * d.y)).coerceIn(0.0, 1.0)
                val nearest = centre + d * lam
                val clear = hypot(nearest.x, nearest.y) > 0.5 * (1.0 - 0.9 * (nearest.z / H).coerceIn(0.0, 1.0)) + 0.05
                val reflection = !direct && clear && rng.nextDouble() < reflected
                val pc = cam.pose.apply(if (reflection) image else p)
                val u = FOCAL * pc.x / pc.z + noisePx * rng.nextGaussian()
                val w = FOCAL * pc.y / pc.z + noisePx * rng.nextGaussian()
                val decoded = rng.nextDouble() > 0.1
                if (((direct && decoded) || reflection) && abs(u) < HALF_WIDTH && abs(w) < HALF_HEIGHT) {
                    obs += LedObservation(j, u + intr.cx, w + intr.cy, ambiguous = flagAmbiguous && reflection)
                    if (reflection) inGlass += j
                }
            }
            stations += StationCapture(id, obs, cam.up)
            flagged += inGlass
        }
        return Observed(stations, flagged)
    }

    fun ring(count: Int, startDeg: Double = 0.0): DoubleArray = DoubleArray(count) { startDeg + it * 360.0 / count }

    /** The azimuths with a uniform jitter of +-[jitterDeg], as a hand-held ring of stations has. */
    fun jittered(azimuthDeg: DoubleArray, rng: Random, jitterDeg: Double): DoubleArray =
        DoubleArray(azimuthDeg.size) { azimuthDeg[it] + jitterDeg * (2.0 * rng.nextDouble() - 1.0) }

    fun input(
        ledCount: Int,
        stations: List<StationCapture>,
        focal: Double = FOCAL,
        options: ReconOptions = ReconOptions(),
    ) = ReconstructionInput(ledCount, intrinsics(focal), stations, options)
}

/**
 * The reconstruction laid over the truth by the best similarity (rotation, uniform scale, shift; no reflection,
 * so that a mirrored model shows as an error).
 */
internal class Alignment(
    /** reconstruction -> truth */
    val rotation: Mat3,
    val scale: Double,
    val shift: Vec3,
    /** distance of every LED from its true position, percent of the height of the garland; NaN without a position */
    val errorPct: DoubleArray,
) {
    fun toTruth(p: Vec3): Vec3 = rotation * p * scale + shift

    /** The [q]-th percentile of the error over the LEDs that [select] picks; NaN when there are none. */
    fun percentile(leds: List<LedPoint>, q: Double, select: (LedPoint) -> Boolean = { it.status.triangulated }): Double {
        val e = leds.filter { select(it) && !errorPct[it.index].isNaN() }.map { errorPct[it.index] }.toDoubleArray()
        return LinAlg.percentile(e, e.size, q)
    }

    companion object {
        /**
         * Aligned on the triangulated LEDs; a second pass uses only those within 5 % of the height, so that a
         * few gross LEDs do not tilt the comparison of all the others.
         */
        fun of(rec: Reconstruction, truth: List<Vec3>, height: Double = Scene.H): Alignment? {
            val base = rec.leds.filter { it.status.triangulated }
            if (base.size < 3) return null
            var a = fit(base, truth)
            val good = base.filter { (a.rotation * it.position!! * a.scale + a.shift).distanceTo(truth[it.index]) < 0.05 * height }
            if (good.size >= 3) a = fit(good, truth)
            val err = DoubleArray(truth.size) { Double.NaN }
            for (led in rec.leds) {
                val p = led.position ?: continue
                err[led.index] = (a.rotation * p * a.scale + a.shift).distanceTo(truth[led.index]) / height * 100.0
            }
            return Alignment(a.rotation, a.scale, a.shift, err)
        }

        /** Horn's closed form: the rotation is the top eigenvector of a 4x4 matrix, as a quaternion. */
        private fun fit(leds: List<LedPoint>, truth: List<Vec3>): Alignment {
            var ma = Vec3.ZERO
            var mb = Vec3.ZERO
            for (led in leds) {
                ma += led.position!!
                mb += truth[led.index]
            }
            ma /= leds.size.toDouble()
            mb /= leds.size.toDouble()
            val s = DoubleArray(9)
            var aa = 0.0
            for (led in leds) {
                val a = led.position!! - ma
                val b = truth[led.index] - mb
                aa += a.norm2
                for (i in 0 until 3) for (j in 0 until 3) s[3 * i + j] += a[i] * b[j]
            }
            val n = doubleArrayOf(
                s[0] + s[4] + s[8], s[5] - s[7], s[6] - s[2], s[1] - s[3],
                s[5] - s[7], s[0] - s[4] - s[8], s[1] + s[3], s[6] + s[2],
                s[6] - s[2], s[1] + s[3], -s[0] + s[4] - s[8], s[5] + s[7],
                s[1] - s[3], s[6] + s[2], s[5] + s[7], -s[0] - s[4] + s[8],
            )
            val values = DoubleArray(4)
            val vectors = DoubleArray(16)
            LinAlg.symEigen(n, 4, values, vectors)
            val w = vectors[3]
            val x = vectors[7]
            val y = vectors[11]
            val z = vectors[15]
            val r = Mat3.of(
                doubleArrayOf(
                    1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y),
                    2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
                    2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y),
                )
            )
            var ab = 0.0
            for (led in leds) ab += (truth[led.index] - mb) dot (r * (led.position!! - ma))
            val scale = ab / aa
            return Alignment(r, scale, mb - r * ma * scale, DoubleArray(0))
        }
    }
}

internal fun DoubleArray.median(): Double = LinAlg.median(copyOf(), size)

internal fun horizontal(v: Vec3): Double = hypot(v.x, v.y)

package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.ReconOptions
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.ReconstructionInput
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * A second synthetic scene, written apart from [Scene] so that a convention error the two might share cannot
 * hide: the cameras are built from heading, pitch and roll angles (not from a look-at), the principal point is
 * off the centre of the image, the garland starts above the floor and winds from a phase of its own. The result
 * is compared with the truth carried into the canonical frame by the definition of that frame on
 * [Reconstruction], without fitting a rotation: a model that is mirrored, turned about Z or upside down shows as
 * an error instead of being aligned away.
 */
internal class IndependentScene(
    val points: List<Vec3>,
    val poses: List<Pose>,
    /** azimuth of every camera centre about the true axis (the world Z axis), degrees */
    val azimuthDeg: DoubleArray,
    val intrinsics: CameraIntrinsics,
    val stations: List<StationCapture>,
) {
    fun input(options: ReconOptions = ReconOptions(), stations: List<StationCapture> = this.stations) =
        ReconstructionInput(points.size, intrinsics, stations, options)

    companion object {
        const val HEIGHT = 1.6
        private const val FLOOR = 0.25
        val CAMERA = CameraIntrinsics(1500, 2000, 1700.0, 1700.0, 761.0, 987.5)

        /**
         * A helix around the world Z axis: [ccw] = the LED index grows counter-clockwise seen from above. The
         * radius shrinks from 0.6 to 0.15 towards the top; LEDs face outwards and a little up.
         */
        fun build(
            seed: Long,
            n: Int,
            azimuthDeg: DoubleArray,
            ccw: Boolean = true,
            turns: Double = 6.0,
            scatter: Double = 0.03,
            visDeg: Double = 80.0,
            noisePx: Double = 1.0,
            outliers: Double = 0.02,
            miss: Double = 0.05,
            gravityErrorDeg: Double = 1.0,
            jitterDeg: Double = 4.0,
            withUp: Boolean = true,
            distance: ClosedFloatingPointRange<Double> = 2.0..2.8,
        ): IndependentScene {
            val rng = Random(seed * 7919 + 17)
            val sense = if (ccw) 1.0 else -1.0
            val points = ArrayList<Vec3>()
            val normals = ArrayList<Vec3>()
            for (i in 0 until n) {
                val s = i.toDouble() / max(1, n - 1)
                val theta = 0.7 + sense * 2.0 * PI * turns * s
                val r = (0.6 - 0.45 * s) * (1.0 + scatter * rng.nextGaussian())
                points += Vec3(r * cos(theta), r * sin(theta), FLOOR + HEIGHT * s + 0.004 * rng.nextGaussian())
                normals += Vec3(cos(theta), sin(theta), 0.35).normalized()
            }
            val poses = ArrayList<Pose>()
            val azimuths = DoubleArray(azimuthDeg.size)
            val stations = ArrayList<StationCapture>()
            for ((k, az0) in azimuthDeg.withIndex()) {
                val az = Math.toRadians(az0 + jitterDeg * (2.0 * rng.nextDouble() - 1.0))
                val d = distance.start + (distance.endInclusive - distance.start) * rng.nextDouble()
                val centre = Vec3(d * cos(az), d * sin(az), 0.9 + 0.6 * rng.nextDouble())
                azimuths[k] = Math.toDegrees(atan2(centre.y, centre.x))
                val target = Vec3(0.08 * rng.nextGaussian(), 0.08 * rng.nextGaussian(), FLOOR + HEIGHT / 2 + 0.08 * rng.nextGaussian())
                val pose = headingPitchRoll(centre, target, 3.0 * rng.nextGaussian())
                poses += pose
                // the accelerometer: world up seen from the camera, tilted by the error about a random axis
                var up = pose.r * Vec3.Z
                val axis = (up cross Vec3(rng.nextGaussian(), rng.nextGaussian(), rng.nextGaussian())).normalized()
                up = Mat3.rodrigues(axis * Math.toRadians(gravityErrorDeg)) * up
                val obs = ArrayList<LedObservation>()
                for (j in 0 until n) {
                    val p = points[j]
                    val toCamera = (centre - p).normalized()
                    val pc = pose.apply(p)
                    var u = CAMERA.fx * pc.x / pc.z + CAMERA.cx + noisePx * rng.nextGaussian()
                    var v = CAMERA.fy * pc.y / pc.z + CAMERA.cy + noisePx * rng.nextGaussian()
                    val gross = rng.nextDouble() < outliers
                    if (gross) {
                        u += 300.0 * (2.0 * rng.nextDouble() - 1.0)
                        v += 300.0 * (2.0 * rng.nextDouble() - 1.0)
                    }
                    val lost = rng.nextDouble() < miss
                    if ((toCamera dot normals[j]) < cos(Math.toRadians(visDeg)) || lost || pc.z <= 0.0) continue
                    if (u < 0.0 || v < 0.0 || u > CAMERA.width - 1.0 || v > CAMERA.height - 1.0) continue
                    obs += LedObservation(j, u, v, sigmaPx = 1.0)
                }
                // shuffled: the reconstruction must not depend on the order of the observations
                java.util.Collections.shuffle(obs, rng)
                stations += StationCapture(100 + k, obs, if (withUp) up else null)
            }
            return IndependentScene(points, poses, azimuths, CAMERA, stations)
        }

        /**
         * World -> camera for a camera at [centre] aimed at [target]: x to the right of the image, y down, z
         * forward, built from the heading and the pitch of the line of sight and a roll about it.
         */
        fun headingPitchRoll(centre: Vec3, target: Vec3, rollDeg: Double): Pose {
            val f = (target - centre).normalized()
            val heading = atan2(f.y, f.x)
            val pitch = asin(f.z.coerceIn(-1.0, 1.0))
            val forward = Vec3(cos(pitch) * cos(heading), cos(pitch) * sin(heading), sin(pitch))
            // facing along the heading with +Z up, the right hand points this way
            val right = Vec3(sin(heading), -cos(heading), 0.0)
            val down = Vec3(-forward.z * right.y, forward.z * right.x, forward.x * right.y - forward.y * right.x)
            val roll = Math.toRadians(rollDeg)
            val r2 = right * cos(roll) + down * sin(roll)
            val d2 = down * cos(roll) - right * sin(roll)
            val rot = Mat3.ofRows(r2, d2, forward)
            val pose = Pose(rot, -(rot * centre))
            // the conventions of Pose, checked here rather than trusted: right is +x, up in the world is -y
            val ahead = pose.apply(target)
            check(abs(rot.determinant() - 1.0) < 1e-9)
            check(pose.apply(target + right * 0.1).x > ahead.x + 1e-6)
            check(pose.apply(target + Vec3.Z * 0.1).y < ahead.y - 1e-6)
            check(ahead.z > 0.0)
            return pose
        }
    }
}

/**
 * The truth in the canonical frame of a reconstruction, by the definition on [Reconstruction]: +Z up, the Z
 * axis on the true axis of the helix when the result has an axis (otherwise through the centroid of the
 * triangulated LEDs), z = 0 at the middle of the height of the placed LEDs, the first registered station at
 * azimuth -90 degrees. A scale and a shift are fitted (four numbers, no rotation): the extreme LEDs that fix the
 * scale and z = 0 of the result carry errors of their own, a rotation or a reflection would not be fitted away.
 */
internal class CanonicalTruth(val rec: Reconstruction, val scene: IndependentScene) {
    val origin: Vec3
    val gamma: Double
    val scale: Double

    /** what the fit added after scaling: the error of the origin of the result (z = 0 rests on the extreme LEDs) */
    val shift: Vec3
    val canonical: List<Vec3>

    /** error of every placed LED, percent of the height of the model; NaN where there is no position */
    val errorPct: DoubleArray

    init {
        val tri = rec.leds.filter { it.status.triangulated }
        var ox = 0.0
        var oy = 0.0
        if (rec.axis == null && tri.isNotEmpty()) {
            ox = tri.sumOf { scene.points[it.index].x } / tri.size
            oy = tri.sumOf { scene.points[it.index].y } / tri.size
        }
        val placed = rec.leds.filter { it.position != null }
        val zMin = placed.minOfOrNull { scene.points[it.index].z } ?: 0.0
        val zMax = placed.maxOfOrNull { scene.points[it.index].z } ?: 0.0
        origin = Vec3(ox, oy, (zMin + zMax) / 2.0)
        val first = rec.stations.indexOfFirst { it.registered }
        val c0 = if (first >= 0) scene.poses[first].center else Vec3.X
        gamma = -PI / 2.0 - atan2(c0.y - oy, c0.x - ox)
        val turn = Mat3.rotZ(gamma)
        val raw = scene.points.map { turn * (it - origin) }
        // one scale and a shift, fitted on the triangulated LEDs; no rotation
        var n = 0
        var ma = Vec3.ZERO
        var mb = Vec3.ZERO
        for (led in tri) {
            ma += raw[led.index]
            mb += led.position!!
            n++
        }
        if (n > 0) {
            ma /= n.toDouble()
            mb /= n.toDouble()
        }
        var num = 0.0
        var den = 0.0
        for (led in tri) {
            num += (led.position!! - mb) dot (raw[led.index] - ma)
            den += (raw[led.index] - ma).norm2
        }
        scale = if (den > 0.0) num / den else 1.0
        shift = mb - ma * scale
        canonical = raw.map { it * scale + shift }
        val height = scale * (zMax - zMin)
        errorPct = DoubleArray(scene.points.size) { j ->
            val p = rec.leds[j].position
            if (p == null || !(height > 0.0)) Double.NaN else p.distanceTo(canonical[j]) / height * 100.0
        }
    }

    /** A camera centre of the scene in the canonical frame. */
    fun centre(station: Int): Vec3 = Mat3.rotZ(gamma) * (scene.poses[station].center - origin) * scale + shift

    /** The optical axis of a camera of the scene in the canonical frame. */
    fun forward(station: Int): Vec3 = Mat3.rotZ(gamma) * scene.poses[station].forward

    fun percentile(q: Double, select: (Int) -> Boolean): Double {
        val e = errorPct.indices.filter { select(it) && !errorPct[it].isNaN() }.map { errorPct[it] }.toDoubleArray()
        return LinAlg.percentile(e, e.size, q)
    }

    companion object {
        fun angleDeg(a: Vec3, b: Vec3): Double = Math.toDegrees(kotlin.math.acos(((a.normalized()) dot (b.normalized())).coerceIn(-1.0, 1.0)))

        fun wrapDeg(a: Double): Double {
            var d = a % 360.0
            if (d > 180.0) d -= 360.0
            if (d <= -180.0) d += 360.0
            return d
        }
    }
}

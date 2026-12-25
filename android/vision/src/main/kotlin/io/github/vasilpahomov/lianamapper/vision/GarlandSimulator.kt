package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec2
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulator
import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulatorFactory
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.SimOptions
import io.github.vasilpahomov.lianamapper.base.model.SimShape
import io.github.vasilpahomov.lianamapper.base.model.SimStation
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** The synthetic garland and camera of the tests and of the demo mode. */
class DefaultGarlandSimulatorFactory : GarlandSimulatorFactory {
    override fun create(options: SimOptions): GarlandSimulator = SyntheticGarland(options)
}

/**
 * What a real picture has and [SimOptions] has no field for. All off by default: the demo mode shows the plain
 * model. The decoder tests turn them on to reproduce the image model the decoder was specified against.
 */
internal class SimImperfections(
    /** LED-to-LED spread of the brightness (the LEDs point every which way): standard deviation of its logarithm */
    val brightnessSpread: Double = 0.0,
    /** the light a LED throws on what is next to it (a branch, the wall): its peak as a share of the LED's peak */
    val glowShare: Double = 0.0,
    val glowSigmaPx: Double = 10.0,
    /** how far beside the LED that patch is: standard deviation per axis, pixels */
    val glowOffsetPx: Double = 8.0,
    /**
     * Small sharp glints around each LED, lit with it: the needles of a live tree it shines on, tinsel. Each is a
     * spot of its own for the decoder, and it decodes to the LED's code. So many per LED, each at [glintShare] of the
     * LED's peak (under the 30 % from which a second image makes a LED ambiguous) ...
     */
    val glintsPerLed: Int = 0,
    val glintShare: Double = 0.15,
    val glintSigmaPx: Double = 1.0,
    /** ... at a distance evenly between these, pixels: beyond the 10 px within which the scan may merge two maxima */
    val glintMinDistancePx: Double = 12.0,
    val glintMaxDistancePx: Double = 24.0,
)

/**
 * A garland on a tree, a column or a wall, and a camera that walks around it.
 *
 * The image model is the one the decoder was designed against: every LED is a Gaussian core plus a wide faint
 * halo, summed in linear light on a uniform ambient level, clipped, encoded with the sRGB curve, with Gaussian
 * noise on the luma. Everything random (the irregularities of the garland, flicker, hand shake, noise) is a
 * function of the seed and of the arguments, never of the order of the calls.
 *
 * Rendering costs what the lit area costs: the dark part of a frame is copied row by row from a strip of
 * ready-made noisy background, and only the windows the LEDs were drawn in are computed pixel by pixel.
 */
internal class SyntheticGarland(
    override val options: SimOptions,
    private val imperfections: SimImperfections = SimImperfections(),
) : GarlandSimulator {

    init {
        require(options.ledCount >= 1) { "ledCount must be positive, got ${options.ledCount}" }
        require(options.width > 0 && options.height > 0 && options.focalPx > 0) { "empty camera" }
        require(options.spotSigmaPx > 0) { "spotSigmaPx must be positive" }
    }

    override val intrinsics: CameraIntrinsics = CameraIntrinsics.centered(options.width, options.height, options.focalPx)

    private val layout: Layout = when (options.shape) {
        SimShape.CONE_HELIX -> helix(options.ledCount, CONE_RADIUS_BOTTOM, CONE_RADIUS_TOP, CONE_Z_BOTTOM, CONE_Z_TOP, options.seed)
        SimShape.CYLINDER_HELIX -> helix(options.ledCount, COLUMN_RADIUS, COLUMN_RADIUS, COLUMN_Z_BOTTOM, COLUMN_Z_TOP, options.seed)
        SimShape.PLANE_ZIGZAG -> zigzag(options.ledCount, options.seed)
    }

    override val truth: List<Vec3> = layout.positions

    /** The point on the vertical through the origin at half the height of the garland: what the stations look at. */
    internal val center: Vec3

    /** Distance of the default station from the vertical through the origin; the LED brightness refers to it. */
    internal val defaultDistance: Double

    private val lock = Any()

    private val width = options.width
    private val height = options.height

    /** linear light added by the LEDs; all zero between two renderings */
    private val light = FloatArray(width * height)

    /** the windows of [light] that were drawn into: x0, y0, x1, y1 each */
    private var windows = IntArray(4 * 256)
    private var windowCount = 0

    private val coreReach = max(3, (CORE_REACH_SIGMAS * options.spotSigmaPx).roundToInt())
    private val glowReach = (GLOW_REACH_SIGMAS * imperfections.glowSigmaPx).roundToInt()
    private val glintReach = max(3, (CORE_REACH_SIGMAS * imperfections.glintSigmaPx).roundToInt())
    private val profile = FloatArray(2 * max(max(HALO_REACH, glintReach), max(coreReach, glowReach)) + 1)

    /** standard normal values, zero mean and unit variance over the table */
    private val unitGauss = FloatArray(NOISE_SIZE)

    /** the sensor noise in luma units: [unitGauss] scaled, continued by its own beginning for a row's length */
    private val noiseStrip = FloatArray(NOISE_SIZE + width)

    /** unlit pixels: the ambient level with the noise of [noiseStrip], as luma */
    private val darkStrip = ByteArray(NOISE_SIZE + width)

    /** where in the strips each row of the frame being rendered starts */
    private val rowStart = IntArray(height)

    private val ambientLuma = options.background.coerceIn(0, 255).toFloat()
    private val ambient = Srgb.decode(ambientLuma / 255.0).toFloat()

    /** brightness of each LED relative to the nominal one, and where its glow is */
    private val gain: DoubleArray
    private val glowDx: FloatArray
    private val glowDy: FloatArray

    /** where the glints of LED i are: entries i * glintsPerLed until (i + 1) * glintsPerLed */
    private val glintDx: FloatArray
    private val glintDy: FloatArray

    /** tx, ty, roll of the hand at frame 0, 1, 2, ... as far as they were asked for */
    private var walk = DoubleArray(0)
    private var walkFrames = 0
    private val walkRandom = SplitMix(mix(options.seed, SALT_SHAKE))

    init {
        var z0 = Double.MAX_VALUE
        var z1 = -Double.MAX_VALUE
        // the garland inside a vertical cylinder around the Z axis: from any azimuth its nearest top edge and
        // its silhouette must stay inside the frame, with a margin
        var around = 0.05
        for (p in truth) {
            z0 = min(z0, p.z)
            z1 = max(z1, p.z)
            around = max(around, sqrt(p.x * p.x + p.y * p.y))
        }
        center = Vec3(0.0, 0.0, (z0 + z1) / 2)
        val halfHeight = max(0.05, (z1 - z0) / 2)
        val tanV = FRAME_FILL * (options.height / 2.0) / options.focalPx
        val tanH = FRAME_FILL * (options.width / 2.0) / options.focalPx
        defaultDistance = max(around + halfHeight / tanV, around / sin(atan(tanH)))

        val random = SplitMix(mix(options.seed, SALT_NOISE))
        var sum = 0.0
        var sum2 = 0.0
        val raw = DoubleArray(NOISE_SIZE) { random.nextGaussian() }
        for (v in raw) {
            sum += v
            sum2 += v * v
        }
        val mean = sum / raw.size
        val deviation = sqrt(sum2 / raw.size - mean * mean)
        for (i in raw.indices) unitGauss[i] = ((raw[i] - mean) / deviation).toFloat()
        for (i in noiseStrip.indices) {
            noiseStrip[i] = (unitGauss[i and (NOISE_SIZE - 1)] * options.noise).toFloat()
            darkStrip[i] = toLuma(ambientLuma + noiseStrip[i])
        }

        val spread = SplitMix(mix(options.seed, SALT_SPREAD))
        gain = DoubleArray(options.ledCount) {
            if (imperfections.brightnessSpread > 0.0) exp(imperfections.brightnessSpread * spread.nextGaussian()) else 1.0
        }
        glowDx = FloatArray(options.ledCount) { (imperfections.glowOffsetPx * spread.nextGaussian()).toFloat() }
        glowDy = FloatArray(options.ledCount) { (imperfections.glowOffsetPx * spread.nextGaussian()).toFloat() }

        // a generator of their own: the glints leave every other imperfection as it was
        val glints = SplitMix(mix(options.seed, SALT_GLINT))
        val n = options.ledCount * max(0, imperfections.glintsPerLed)
        glintDx = FloatArray(n)
        glintDy = FloatArray(n)
        for (i in 0 until n) {
            val angle = 2 * Math.PI * glints.nextDouble()
            val distance = imperfections.glintMinDistancePx +
                (imperfections.glintMaxDistancePx - imperfections.glintMinDistancePx) * glints.nextDouble()
            glintDx[i] = (distance * cos(angle)).toFloat()
            glintDy[i] = (distance * sin(angle)).toFloat()
        }
    }

    override fun station(azimuthDeg: Double, distance: Double, cameraHeight: Double): SimStation {
        val d = if (distance.isNaN()) defaultDistance else distance
        val h = if (cameraHeight.isNaN()) center.z else cameraHeight
        val azimuth = Math.toRadians(azimuthDeg)
        val position = Vec3(d * cos(azimuth), d * sin(azimuth), h)
        val pose = Pose.lookAt(position, center)
        var up = (pose.r * Vec3.Z).normalized()
        if (options.gravityErrorDeg > 0.0) {
            // the accelerometer is off by a small tilt in a random direction, RMS gravityErrorDeg
            val random = SplitMix(mix(mix(options.seed, SALT_GRAVITY), stationKey(pose)))
            val e1 = (up cross (if (abs(up.x) < 0.9) Vec3.X else Vec3.Y)).normalized()
            val e2 = up cross e1
            val s = tan(Math.toRadians(options.gravityErrorDeg)) / sqrt(2.0)
            up = (up + e1 * (s * random.nextGaussian()) + e2 * (s * random.nextGaussian())).normalized()
        }
        return SimStation(pose, up)
    }

    override fun visible(led: Int, station: SimStation): Boolean {
        if (led !in 0 until options.ledCount) return false
        val p = intrinsics.project(station.pose.apply(truth[led])) ?: return false
        if (!intrinsics.contains(p)) return false
        return !options.opaque || faces(led, station.pose.center)
    }

    /**
     * Where the LED is in the frame [frameIndex] of the station (the hand shake included), whether or not it is
     * visible; null when it is behind the camera. The ground truth of the decoder tests.
     */
    internal fun imagePosition(led: Int, station: SimStation, frameIndex: Int): Vec2? {
        val p = intrinsics.project(station.pose.apply(truth[led])) ?: return null
        val shake = shake(frameIndex)
        return Vec2(shake.x(p.x, p.y), shake.y(p.x, p.y))
    }

    /** The image motion of the hand at a frame: a shift and a small roll around the image centre. */
    internal fun shake(frameIndex: Int): Affine {
        if (options.handShakePx <= 0.0) return Affine.IDENTITY
        val frame = max(0, frameIndex)
        val tx: Double
        val ty: Double
        val roll: Double
        synchronized(lock) {
            extendWalk(frame)
            tx = walk[3 * frame]
            ty = walk[3 * frame + 1]
            roll = walk[3 * frame + 2]
        }
        val c = cos(roll)
        val s = sin(roll)
        val cx = intrinsics.cx
        val cy = intrinsics.cy
        return Affine(c, -s, cx - c * cx + s * cy + tx, s, c, cy - s * cx - c * cy + ty)
    }

    override fun render(mask: ByteArray, level: Int, station: SimStation, frameIndex: Int): LumaFrame {
        val out = ByteArray(width * height)
        val pose = station.pose
        val camera = pose.center
        val key = stationKey(pose)
        val shake = shake(frameIndex)
        val brightness = options.ledGain * level.coerceIn(0, 255)
        val flickerSeed = mix(mix(mix(options.seed, SALT_FLICKER), key), frameIndex.toLong())
        var maskHash = level.toLong()
        for (b in mask) maskHash = maskHash * 31 + b

        synchronized(lock) {
            if (brightness > 0.0) {
                val reach = profile.size / 2
                for (led in 0 until options.ledCount) {
                    if (led shr 3 >= mask.size) break
                    if ((mask[led shr 3].toInt() shr (led and 7)) and 1 == 0) continue
                    if (options.opaque && !faces(led, camera)) continue
                    val pc = pose.apply(truth[led])
                    if (pc.z < NEAR_PLANE) continue
                    val px = intrinsics.fx * pc.x / pc.z + intrinsics.cx
                    val py = intrinsics.fy * pc.y / pc.z + intrinsics.cy
                    val u = shake.x(px, py)
                    val v = shake.y(px, py)
                    if (u < -reach || v < -reach || u > width + reach || v > height + reach) continue
                    // the light collected in one exposure varies with the phase of the LED's PWM against it
                    val g = unitGauss[(mix(flickerSeed, led.toLong()) ushr (64 - NOISE_BITS)).toInt()].coerceIn(-2.5f, 2.5f)
                    val amplitude = brightness * gain[led] * (defaultDistance * defaultDistance / pc.norm2) *
                        max(0.2, 1.0 + options.flicker * g)
                    draw(u, v, amplitude, options.spotSigmaPx, coreReach)
                    if (options.haloShare > 0.0) draw(u, v, amplitude * options.haloShare, HALO_SIGMA_PX, HALO_REACH)
                    if (imperfections.glowShare > 0.0) {
                        draw(u + glowDx[led], v + glowDy[led], amplitude * imperfections.glowShare, imperfections.glowSigmaPx, glowReach)
                    }
                    for (g in 0 until imperfections.glintsPerLed) {
                        val k = led * imperfections.glintsPerLed + g
                        draw(u + glintDx[k], v + glintDy[k], amplitude * imperfections.glintShare, imperfections.glintSigmaPx, glintReach)
                    }
                }
            }
            encode(out, mix(mix(mix(mix(options.seed, SALT_NOISE), key), frameIndex.toLong()), maskHash))
        }
        return LumaFrame(width, height, out)
    }

    /** Adds a Gaussian spot to [light]: the disc of radius [reach] around it, cut by the frame. */
    private fun draw(u: Double, v: Double, amplitude: Double, sigma: Double, reach: Int) {
        val ix = u.roundToInt()
        val iy = v.roundToInt()
        val x0 = max(ix - reach, 0)
        val x1 = min(ix + reach, width - 1)
        val y0 = max(iy - reach, 0)
        val y1 = min(iy + reach, height - 1)
        if (x0 > x1 || y0 > y1) return
        val k = -0.5 / (sigma * sigma)
        for (x in x0..x1) {
            val d = x - u
            profile[x - x0] = exp(k * d * d).toFloat()
        }
        for (y in y0..y1) {
            val d = y - v
            val a = (amplitude * exp(k * d * d)).toFloat()
            // a disc, not a square: its corners are a fifth of the pixels and hold nothing worth drawing
            val half = sqrt((reach * reach - (y - iy) * (y - iy)).toDouble()).toInt()
            val xa = max(ix - half, x0)
            val xb = min(ix + half, x1)
            var i = y * width + xa
            for (j in xa - x0..xb - x0) {
                light[i] += a * profile[j]
                i++
            }
        }
        if (4 * windowCount == windows.size) windows = windows.copyOf(2 * windows.size)
        val w = 4 * windowCount++
        windows[w] = x0
        windows[w + 1] = y0
        windows[w + 2] = x1
        windows[w + 3] = y1
    }

    /** Ambient level plus [light] -> clipped sRGB luma with sensor noise; leaves [light] zero again. */
    private fun encode(out: ByteArray, seed: Long) {
        // The noise of a row is a stretch of the noise strip that starts at a place drawn for this frame and
        // row: no generator call per pixel, and the dark pixels of the row are a plain copy.
        for (y in 0 until height) {
            val start = (SplitMix.finish(seed + y * SplitMix.GAMMA) ushr (64 - NOISE_BITS)).toInt()
            rowStart[y] = start
            System.arraycopy(darkStrip, start, out, y * width, width)
        }
        // Windows overlap: the first one to come by a pixel finishes it, the others find it done.
        for (n in 0 until windowCount) {
            val x0 = windows[4 * n]
            val x1 = windows[4 * n + 2]
            for (y in windows[4 * n + 1]..windows[4 * n + 3]) {
                var i = y * width + x0
                var k = rowStart[y] + x0
                val end = y * width + x1
                while (i <= end) {
                    val added = light[i]
                    if (added != 0f) {
                        light[i] = 0f
                        val p = (ambient + added) * ENCODE_STEPS
                        val luma = if (p >= ENCODE_STEPS) {
                            255f
                        } else {
                            val cell = p.toInt()
                            ENCODE[cell] + (ENCODE[cell + 1] - ENCODE[cell]) * (p - cell)
                        }
                        out[i] = toLuma(luma + noiseStrip[k])
                    }
                    i++
                    k++
                }
            }
        }
        windowCount = 0
    }

    /** Whether the side of the shape the LED sits on is turned towards the camera, grazing views excluded. */
    private fun faces(led: Int, camera: Vec3): Boolean {
        val toCamera = camera - truth[led]
        return (layout.normals[led] dot toCamera) > GRAZING * toCamera.norm
    }

    /**
     * The hand as a random walk that is pulled back gently (or it would leave the frame during a long preview):
     * steps of handShakePx per frame and axis, a roll that moves the edge of the image about as much.
     */
    private fun extendWalk(frame: Int) {
        if (frame < walkFrames) return
        if (walk.size < 3 * (frame + 1)) walk = walk.copyOf(max(3 * (frame + 1), max(96, walk.size * 2)))
        val rollStep = ROLL_SHARE * options.handShakePx / options.focalPx
        while (walkFrames <= frame) {
            val f = walkFrames
            if (f == 0) {
                walk[0] = 0.0
                walk[1] = 0.0
                walk[2] = 0.0
            } else {
                walk[3 * f] = WALK_MEMORY * walk[3 * f - 3] + options.handShakePx * walkRandom.nextGaussian()
                walk[3 * f + 1] = WALK_MEMORY * walk[3 * f - 2] + options.handShakePx * walkRandom.nextGaussian()
                walk[3 * f + 2] = WALK_MEMORY * walk[3 * f - 1] + rollStep * walkRandom.nextGaussian()
            }
            walkFrames++
        }
    }

    private class Layout(val positions: List<Vec3>, val normals: List<Vec3>)

    companion object {
        // the tree: a cone, metres
        private const val CONE_RADIUS_BOTTOM = 0.55
        private const val CONE_RADIUS_TOP = 0.06
        private const val CONE_Z_BOTTOM = 0.25
        private const val CONE_Z_TOP = 1.75

        // the column
        private const val COLUMN_RADIUS = 0.22
        private const val COLUMN_Z_BOTTOM = 0.3
        private const val COLUMN_Z_TOP = 2.0

        // the curtain on a wall: the plane y = 0, seen from the side of negative y
        private const val WALL_HALF_WIDTH = 1.0
        private const val WALL_Z_BOTTOM = 0.4
        private const val WALL_Z_TOP = 1.8

        /** Distance between the turns of a helix (the rows of a zigzag) in LED pitches. */
        private const val TURN_SPACING_PITCHES = 2.5
        private const val ROW_SPACING_PITCHES = 2.0

        /** Irregularities: pitch (share of the pitch), radius (share and metres), height (metres), sag (share of the turn spacing). */
        private const val PITCH_JITTER = 0.12
        private const val RADIUS_JITTER = 0.03
        private const val RADIUS_JITTER_M = 0.006
        private const val HEIGHT_JITTER_M = 0.004
        private const val SAG_SHARE = 0.15
        private const val SUPPORTS_PER_TURN = 5.0
        private const val SUPPORTS_PER_ROW = 4.0

        /** The default station leaves the garland this share of the half-frame. */
        private const val FRAME_FILL = 0.88

        /** A LED whose surface is turned less than this (cosine) towards the camera is hidden by the shape. */
        private const val GRAZING = 0.08

        private const val NEAR_PLANE = 0.05

        /** The halo of SimOptions.haloShare. */
        private const val HALO_SIGMA_PX = 7.0
        private const val HALO_REACH = 21
        private const val CORE_REACH_SIGMAS = 4.6

        /** Each step of the hand keeps this much of where it was. */
        private const val WALK_MEMORY = 0.97

        /** Roll per frame, as a share of the angle the shift per frame stands for. */
        private const val ROLL_SHARE = 0.4

        /** The glow of [SimImperfections] is drawn out to this many of its sigmas. */
        private const val GLOW_REACH_SIGMAS = 3.0

        private const val NOISE_BITS = 16
        private const val NOISE_SIZE = 1 shl NOISE_BITS

        private const val SALT_SHAKE = 0x5348414BL
        private const val SALT_NOISE = 0x4E4F4953L
        private const val SALT_FLICKER = 0x464C4943L
        private const val SALT_GRAVITY = 0x47524156L
        private const val SALT_LAYOUT = 0x4C41594FL
        private const val SALT_SPREAD = 0x53505244L
        private const val SALT_GLINT = 0x474C4E54L

        /** linear light 0..1 in [ENCODE_STEPS] steps -> sRGB luma 0..255, to be interpolated */
        private const val ENCODE_STEPS = 4096
        private val ENCODE = FloatArray(ENCODE_STEPS + 2) { (255.0 * Srgb.encode(min(1.0, it.toDouble() / ENCODE_STEPS))).toFloat() }

        /** Rounds to a luma code. */
        private fun toLuma(value: Float): Byte {
            val q = (value + 0.5f).toInt()
            return (if (value < 0f) 0 else if (q > 255) 255 else q).toByte()
        }

        private fun stationKey(pose: Pose): Long {
            var key = 17L
            for (v in pose.r.toArray()) key = mix(key, v.toRawBits())
            key = mix(key, pose.t.x.toRawBits())
            key = mix(key, pose.t.y.toRawBits())
            return mix(key, pose.t.z.toRawBits())
        }

        /** A wire wound upwards around a cone (or a cylinder), LEDs at equal distances along it, then disturbed. */
        private fun helix(n: Int, radiusBottom: Double, radiusTop: Double, zBottom: Double, zTop: Double, seed: Long): Layout {
            val random = SplitMix(mix(seed, SALT_LAYOUT))
            val rise = zTop - zBottom
            val meanRadius = (radiusBottom + radiusTop) / 2
            val turns = max(1.5, sqrt(rise * n / (TURN_SPACING_PITCHES * 2 * Math.PI * meanRadius)))
            val phase = 2 * Math.PI * random.nextDouble()
            val sagPhase = 2 * Math.PI * random.nextDouble()
            val slope = atan2(radiusBottom - radiusTop, rise)

            // arc length along the undisturbed helix
            val steps = max(2000, (turns * 500).toInt())
            val length = DoubleArray(steps + 1)
            var px = radiusBottom * cos(phase)
            var py = radiusBottom * sin(phase)
            var pz = zBottom
            for (s in 1..steps) {
                val t = s.toDouble() / steps
                val r = radiusBottom + (radiusTop - radiusBottom) * t
                val a = phase + 2 * Math.PI * turns * t
                val x = r * cos(a)
                val y = r * sin(a)
                val z = zBottom + rise * t
                length[s] = length[s - 1] + sqrt((x - px) * (x - px) + (y - py) * (y - py) + (z - pz) * (z - pz))
                px = x; py = y; pz = z
            }
            val total = length[steps]
            val pitch = if (n > 1) total / (n - 1) else 0.0
            val sag = SAG_SHARE * rise / turns

            val positions = ArrayList<Vec3>(n)
            val normals = ArrayList<Vec3>(n)
            var cell = 0
            for (i in 0 until n) {
                val along = if (n == 1) total / 2 else ((i + (PITCH_JITTER * random.nextGaussian()).coerceIn(-0.3, 0.3)) * pitch).coerceIn(0.0, total)
                while (cell < steps - 1 && length[cell + 1] < along) cell++
                val span = length[cell + 1] - length[cell]
                val t = (cell + (if (span > 0) (along - length[cell]) / span else 0.0)) / steps
                val a = phase + 2 * Math.PI * turns * t
                val r = (radiusBottom + (radiusTop - radiusBottom) * t) * (1 + RADIUS_JITTER * random.nextGaussian()) +
                    RADIUS_JITTER_M * random.nextGaussian()
                // the wire hangs between the branches that carry it
                val hang = sin(SUPPORTS_PER_TURN * a / 2 + sagPhase)
                val z = zBottom + rise * t - sag * hang * hang + HEIGHT_JITTER_M * random.nextGaussian()
                positions += Vec3(r * cos(a), r * sin(a), z)
                normals += Vec3(cos(a) * cos(slope), sin(a) * cos(slope), sin(slope))
            }
            return Layout(positions, normals)
        }

        /** A wire laid in horizontal rows on a wall, from the bottom up, alternating direction. */
        private fun zigzag(n: Int, seed: Long): Layout {
            val random = SplitMix(mix(seed, SALT_LAYOUT))
            val rise = WALL_Z_TOP - WALL_Z_BOTTOM
            val span = 2 * WALL_HALF_WIDTH
            val rows = max(1, sqrt(rise * n / (ROW_SPACING_PITCHES * span)).roundToInt())
            val rowStep = if (rows > 1) rise / (rows - 1) else 0.0
            val total = rows * span + (rows - 1) * rowStep
            val pitch = if (n > 1) total / (n - 1) else 0.0
            val sag = SAG_SHARE * (if (rows > 1) rowStep else rise / 4)
            val period = span + rowStep

            val positions = ArrayList<Vec3>(n)
            val normals = ArrayList<Vec3>(n)
            for (i in 0 until n) {
                val along = if (n == 1) span / 2 else ((i + (PITCH_JITTER * random.nextGaussian()).coerceIn(-0.3, 0.3)) * pitch).coerceIn(0.0, total)
                val row = min(rows - 1, (along / period).toInt())
                val inRow = along - row * period
                val leftToRight = row % 2 == 0
                val baseZ = if (rows > 1) WALL_Z_BOTTOM + row * rowStep else (WALL_Z_BOTTOM + WALL_Z_TOP) / 2
                var x: Double
                var z: Double
                if (inRow <= span) {
                    val u = inRow / span
                    x = if (leftToRight) -WALL_HALF_WIDTH + inRow else WALL_HALF_WIDTH - inRow
                    val hang = sin(Math.PI * SUPPORTS_PER_ROW * u)
                    z = baseZ - sag * hang * hang
                } else {
                    // the piece of wire that climbs to the next row
                    x = if (leftToRight) WALL_HALF_WIDTH else -WALL_HALF_WIDTH
                    z = baseZ + (inRow - span)
                }
                x += RADIUS_JITTER_M * random.nextGaussian()
                z += HEIGHT_JITTER_M * random.nextGaussian()
                positions += Vec3(x, -abs(RADIUS_JITTER_M * random.nextGaussian()), z)
                normals += Vec3(0.0, -1.0, 0.0)
            }
            return Layout(positions, normals)
        }
    }
}

/** SplitMix64: a small generator whose sequence is the same on every platform. */
internal class SplitMix(seed: Long) {
    private var state = seed

    fun nextLong(): Long {
        state += GAMMA
        return finish(state)
    }

    /** uniform in [0, 1) */
    fun nextDouble(): Double = (nextLong() ushr 11) * (1.0 / (1L shl 53))

    /** standard normal (Box-Muller) */
    fun nextGaussian(): Double {
        val u = 1.0 - nextDouble()
        val v = nextDouble()
        return sqrt(-2.0 * ln(u)) * cos(2 * Math.PI * v)
    }

    companion object {
        const val GAMMA = -0x61c8864680b583ebL

        fun finish(value: Long): Long {
            var z = value
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }
    }
}

/** A well-mixed combination of two numbers: the seed of whatever depends on both. */
internal fun mix(a: Long, b: Long): Long = SplitMix.finish(SplitMix.finish(a + SplitMix.GAMMA) xor (b + SplitMix.GAMMA * 2))

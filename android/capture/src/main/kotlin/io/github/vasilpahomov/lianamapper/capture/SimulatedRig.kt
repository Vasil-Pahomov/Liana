package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulator
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.SimStation
import io.github.vasilpahomov.lianamapper.base.rig.FrameMeta
import io.github.vasilpahomov.lianamapper.base.rig.FrameSource
import io.github.vasilpahomov.lianamapper.base.rig.GravityReading
import io.github.vasilpahomov.lianamapper.base.rig.GravitySource
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperRig
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The simulated unit, network, camera and sensors; the defaults are an ordinary phone next to an ESP8266. */
data class SimRigConfig(
    // ---- the unit ----
    /** the configured brightness of the unit: levels above it are clamped */
    val maxLevel: Int = 100,
    /** how long after the acknowledgement the last LED has changed, milliseconds */
    val showMs: Int = 1,
    /** the watchdog of the mapping mode, milliseconds */
    val timeoutMs: Int = 15_000,
    val firmware: String = "simulated",
    /** the largest map the unit has room for, LEDs; 0: it cannot store one */
    val mapMaxCount: Int = 1024,

    // ---- the network ----
    /** a command and its acknowledgement take a random time between these, milliseconds */
    val roundTripMinMs: Int = 3,
    val roundTripMaxMs: Int = 12,
    /** how long an unanswered command takes to fail, resends included */
    val commandTimeoutMs: Long = 9_000L,
    val connectTimeoutMs: Long = 5_000L,

    // ---- the camera ----
    val framePeriodNs: Long = 33_333_333L,
    /**
     * How far the camera may lower its frame rate for a consumer that cannot keep up: by halves, down to
     * 1 / this of the rate of [framePeriodNs]. It halves the rate when the consumer missed the next frame
     * (asked for it after it was gone) in 3 of its last 8 requests for the next frame, and never raises it again.
     * A phone camera does not do this: the capture of a slow phone misses frames, and FrameGate measures no toggle
     * with a frame missing (GAP). 1: a fixed rate.
     */
    val maxFrameRateDivider: Int = 1,
    /** from the start of an exposure to the delivery of the frame; never less than the exposure time */
    val pipelineLatencyNs: Long = 70_000_000L,
    /** what the camera adds to the true start of the exposure when it stamps a frame; 0: honest */
    val timestampOffsetNs: Long = 0L,
    val exposureNs: Long = 10_000_000L,
    val iso: Int = 100,
    val focalLengthMm: Double = 4.4,
    val physicalCameraId: String = "sim",

    // ---- the sensors ----
    /** spread of the accelerometer while the phone is held still, degrees */
    val gravitySpreadDeg: Double = 0.3,
    val hasAccelerometer: Boolean = true,
    val hasGyroscope: Boolean = true,
    /** where the camera stands at first, see [SimulatedRig.moveCamera] */
    val startAzimuthDeg: Double = -90.0,
    /**
     * The phone stands on a tripod and the object is turned instead (CaptureMethod.TURN_OBJECT). Turning the
     * object by t is the camera going around it by -t: [SimulatedRig.walk] and [SimulatedRig.moveCamera] give the
     * same frames and the same accelerometer as before, but the gyroscope keeps the heading of [startAzimuthDeg].
     */
    val fixedPhone: Boolean = false,

    /** of the network delays and the phase of the frames */
    val seed: Long = 1L,
)

/**
 * A whole rig that exists only in memory, built on a [GarlandSimulator]: the unit ([link]), the camera
 * ([camera]) looking at the garland from a viewpoint that [moveCamera] changes, and the motion sensors
 * ([gravity]). The camera shows what is really on the garland while a frame is exposed, so a capture that
 * takes frames at the wrong moment gets the wrong picture, as it would from a real one.
 *
 * Used by the demo mode of the app and by end-to-end tests. All waiting goes through delay() and all time
 * through [clock], so it runs under the virtual time of kotlinx-coroutines-test (give it a clock that reads
 * the test scheduler) as well as in real time.
 *
 * @param scope runs the watchdog of the simulated unit
 * @param renderDispatcher where frames are rendered: a frame of a real simulator takes milliseconds
 */
class SimulatedRig(
    val simulator: GarlandSimulator,
    val clock: MapperClock,
    scope: CoroutineScope,
    val config: SimRigConfig = SimRigConfig(),
    renderDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val lock = Any()
    private var view = View(config.startAzimuthDeg, Double.NaN, Double.NaN, simulator.station(config.startAzimuthDeg))
    private var moves = 0

    private class View(val azimuthDeg: Double, val distance: Double, val cameraHeight: Double, val station: SimStation)

    /** The unit. Its extra members let a test or a demo make things go wrong. */
    val link = SimulatedLink(simulator.ledCount, clock, scope, config)

    /** The camera at the present viewpoint. */
    val camera = SimulatedCamera(simulator, link, clock, config, renderDispatcher) { station }

    /** The accelerometer and the gyroscope of the phone that holds the camera. */
    val gravity: GravitySource = Sensors()

    /** Where the camera is: atan2(y, x) of its position around the garland, degrees. */
    val azimuthDeg: Double get() = synchronized(lock) { view.azimuthDeg }

    /** The present viewpoint as the simulator describes it. */
    val station: SimStation get() = synchronized(lock) { view.station }

    /**
     * Carries the camera to another point of the ring around the garland, looking at its middle. [distance]
     * and [cameraHeight] are metres; NaN leaves the default of the simulator, which frames the whole garland.
     * Moving while a station is being shot shows in the gravity reading of that station as a large spread.
     */
    fun moveCamera(azimuthDeg: Double, distance: Double = Double.NaN, cameraHeight: Double = Double.NaN) {
        val station = simulator.station(azimuthDeg, distance, cameraHeight)
        synchronized(lock) {
            view = View(azimuthDeg, distance, cameraHeight, station)
            moves++
        }
        camera.restartShake()
    }

    /**
     * Walks around the garland by [degrees], counter-clockwise seen from above when positive. With
     * [SimRigConfig.fixedPhone] the garland is turned instead, by as much clockwise: the same view.
     */
    fun walk(degrees: Double) {
        val now = synchronized(lock) { view }
        moveCamera(now.azimuthDeg + degrees, now.distance, now.cameraHeight)
    }

    /** The three interfaces and the clock, as the capture takes them. */
    fun toMapperRig(): MapperRig = MapperRig(link, camera, gravity, clock)

    private inner class Sensors : GravitySource {
        private var movesAtBegin = -1
        private var beganNs = 0L

        override fun begin() = synchronized(lock) {
            movesAtBegin = moves
            beganNs = clock.nowNs()
        }

        override fun end(): GravityReading? = synchronized(lock) {
            if (!config.hasAccelerometer || movesAtBegin < 0) return null
            val moved = moves != movesAtBegin
            movesAtBegin = -1
            val samples = ((clock.nowNs() - beganNs) / ACCELEROMETER_PERIOD_NS).toInt().coerceAtLeast(1)
            GravityReading(view.station.upInCamera, if (moved) MOVED_SPREAD_DEG else config.gravitySpreadDeg, samples)
        }

        // The camera keeps looking at the garland, so its heading turns by exactly the angle walked around it; a
        // phone that stands while the object turns does not turn at all.
        override fun headingDeg(): Double = when {
            !config.hasGyroscope -> Double.NaN
            config.fixedPhone -> config.startAzimuthDeg
            else -> azimuthDeg
        }
    }

    companion object {
        /** A clock for running the rig in real time (the demo mode). */
        fun realTimeClock(): MapperClock = MapperClock { System.nanoTime() }

        private const val ACCELEROMETER_PERIOD_NS = 20_000_000L
        private const val MOVED_SPREAD_DEG = 15.0
    }
}

/**
 * The camera of a [SimulatedRig]: a stream of frames at a fixed period, each rendered from the state of the
 * garland while it was exposed. A frame whose exposure straddles a change of the garland shows a mixture of
 * the light of the two states, in proportion to the time each was shown.
 *
 * Frames are stamped with the start of their exposure plus [SimRigConfig.timestampOffsetNs] and delivered
 * [SimRigConfig.pipelineLatencyNs] after it. As with a real camera, only somebody waiting in [frameAfter] gets
 * a frame: those delivered between two calls are gone. A consumer that keeps missing frames that way may get a
 * lower frame rate ([SimRigConfig.maxFrameRateDivider]).
 *
 * The simulator knows no exposure time. A longer exposure or a higher sensitivity is rendered as a
 * proportionally higher LED level; the ambient light of the simulator does not follow.
 */
class SimulatedCamera internal constructor(
    private val simulator: GarlandSimulator,
    private val link: SimulatedLink,
    private val clock: MapperClock,
    private val config: SimRigConfig,
    private val renderDispatcher: CoroutineDispatcher,
    private val station: () -> SimStation,
) : FrameSource {

    private val renderLock = Any()

    /** exposure start of frame 0: the stream starts with the rig, at a phase that depends on the seed */
    private val startNs = clock.nowNs() + Math.floorMod(config.seed * 7_919_333L, config.framePeriodNs)

    /** frames exposed before this moment were taken with other settings and are not handed out */
    @Volatile
    private var notBeforeNs = Long.MIN_VALUE

    /** the frame at which the hand shake of the simulator starts over */
    @Volatile
    private var shakeBase = 0L

    override val intrinsics: CameraIntrinsics get() = simulator.intrinsics

    override val framePeriodNs: Long get() = config.framePeriodNs * divider

    override val meta: FrameMeta
        get() = FrameMeta(exposureNs, iso, manual = true, focalLengthMm = focalLengthMm, physicalCameraId = physicalCameraId)

    /** Exposure time and sensitivity in use; [stepExposure] changes them. */
    @Volatile
    var exposureNs: Long = config.exposureNs.coerceIn(MIN_EXPOSURE_NS, MAX_EXPOSURE_NS)
        private set

    @Volatile
    var iso: Int = config.iso.coerceIn(MIN_ISO, MAX_ISO)
        private set

    /** What the frames report about the lens; a test changes them to play a logical camera that switched lenses. */
    @Volatile
    var focalLengthMm: Double = config.focalLengthMm

    @Volatile
    var physicalCameraId: String = config.physicalCameraId

    /** true: the camera delivers nothing, [frameAfter] waits */
    @Volatile
    var stalled: Boolean = false

    /** Frames handed out so far. */
    @Volatile
    var framesDelivered: Int = 0
        private set

    /** frames come at the rate of [SimRigConfig.framePeriodNs] divided by this: only the frames k % divider == 0 */
    @Volatile
    private var divider = 1

    /** the number of the last frame handed out, -1 before the first */
    @Volatile
    private var lastHanded = -1L

    /** whether each of the latest requests for the next frame came after it was gone; touched by frameAfter only */
    private val misses = ArrayDeque<Boolean>()

    override suspend fun frameAfter(afterNs: Long): LumaFrame {
        val period = config.framePeriodNs
        val offset = config.timestampOffsetNs
        // keeps the arithmetic below from overflowing on "any frame" (Long.MIN_VALUE) and the like
        val after = afterNs.coerceIn(startNs + offset - period, startNs + offset + FAR_NS)
        // the first frame stamped later than asked; the one after the last handed out when the consumer goes on
        val afterK = Math.floorDiv(after - offset - startNs, period) + 1
        while (true) {
            if (stalled) {
                delay(STALL_POLL_MS)
                continue
            }
            val exposure = exposureNs
            val gain = gain()
            val step = divider.toLong()
            // a frame cannot leave the camera before its exposure is over
            val latency = maxOf(config.pipelineLatencyNs, exposure)
            // the first frame that is delivered after this call ...
            var k = Math.floorDiv(clock.nowNs() - latency - startNs, period) + 1
            // ... is stamped later than asked ...
            k = maxOf(k, afterK)
            // ... was exposed with the present settings ...
            val notBefore = notBeforeNs
            if (notBefore > startNs) k = maxOf(k, Math.floorDiv(notBefore - 1 - startNs, period) + 1)
            k = maxOf(k, 0L)
            // ... and is one of the present frame rate
            k = Math.floorDiv(k + step - 1, step) * step
            val exposedNs = startNs + k * period
            waitUntil(exposedNs + latency)
            // the settings changed while waiting: this frame is not the one to hand out
            if (stalled || exposureNs != exposure || notBeforeNs != notBefore) continue
            val frame = withContext(renderDispatcher) { render(k, exposedNs, exposure, gain) }
            val last = lastHanded
            // asked for the frame after the last one: was that frame still to come?
            if (last >= 0 && afterK == last + 1) noteRequest(missed = k > Math.floorDiv(last + step, step) * step)
            lastHanded = k
            framesDelivered++
            return frame
        }
    }

    /** One request for the frame after the last one; the frame rate is halved when too many came too late. */
    private fun noteRequest(missed: Boolean) {
        val max = config.maxFrameRateDivider
        if (divider >= max) return
        misses.addLast(missed)
        if (misses.size > MISS_WINDOW) misses.removeFirst()
        if (misses.count { it } >= MISSES_TO_SLOW_DOWN) {
            divider = minOf(divider * 2, max)
            misses.clear()
        }
    }

    /**
     * By exposure time between 5 and 33 ms first, then by sensitivity, a factor of two a step (less at the ends).
     */
    override suspend fun stepExposure(direction: Int): Boolean {
        if (direction == 0) return false
        synchronized(renderLock) {
            val e = exposureNs
            val s = iso
            when {
                direction > 0 && e < MAX_EXPOSURE_NS -> exposureNs = minOf(MAX_EXPOSURE_NS, e * 2)
                direction > 0 && s < MAX_ISO -> iso = minOf(MAX_ISO, s * 2)
                direction < 0 && s > MIN_ISO -> iso = maxOf(MIN_ISO, s / 2)
                direction < 0 && e > MIN_EXPOSURE_NS -> exposureNs = maxOf(MIN_EXPOSURE_NS, e / 2)
                else -> return false
            }
            notBeforeNs = clock.nowNs()
        }
        return true
    }

    internal fun restartShake() {
        shakeBase = maxOf(0L, Math.floorDiv(clock.nowNs() - startNs, config.framePeriodNs))
    }

    /** How much brighter than the nominal 10 ms at ISO 100 the LEDs come out. */
    private fun gain(): Double = exposureNs.toDouble() / NOMINAL_EXPOSURE_NS * iso / NOMINAL_ISO

    private fun render(k: Long, exposedNs: Long, exposure: Long, gain: Double): LumaFrame = synchronized(renderLock) {
        val view = station()
        val index = Math.floorMod(k - shakeBase, FRAME_INDEX_WRAP).toInt()
        val timestampNs = exposedNs + config.timestampOffsetNs
        val before = link.shownAt(exposedNs)
        val after = link.shownAt(exposedNs + exposure)
        val first = simulator.render(before.mask, renderLevel(before.level, gain), view, index)
        if (after === before) return LumaFrame(first.width, first.height, first.data, timestampNs)
        // The garland changed during the exposure: the sensor collected light of both states. Light adds up in
        // linear terms; the frames of the simulator are sRGB-encoded, so the mixture is taken between the decoded
        // values and encoded again (an average of encoded values would make a half-lit LED look much too dim).
        val second = simulator.render(after.mask, renderLevel(after.level, gain), view, index)
        val share = ((exposedNs + exposure - after.fromNs).toDouble() / exposure).coerceIn(0.0, 1.0)
        val a = first.data
        val b = second.data
        val mixed = ByteArray(a.size)
        for (i in mixed.indices) {
            val old = LINEAR[a[i].toInt() and 0xFF]
            val new = LINEAR[b[i].toInt() and 0xFF]
            mixed[i] = encodeSrgb(old + (new - old) * share)
        }
        LumaFrame(first.width, first.height, mixed, timestampNs)
    }

    private fun renderLevel(level: Int, gain: Double): Int =
        if (level <= 0) 0 else (level * gain).roundToInt().coerceIn(1, 255)

    private suspend fun waitUntil(timeNs: Long) {
        while (true) {
            val left = timeNs - clock.nowNs()
            if (left <= 0) return
            delay((left + NS_PER_MS - 1) / NS_PER_MS)
        }
    }

    companion object {
        const val MIN_EXPOSURE_NS = 5_000_000L
        const val MAX_EXPOSURE_NS = 33_000_000L
        const val MIN_ISO = 50
        const val MAX_ISO = 3200

        /** the exposure the LED brightness of the simulator is defined for */
        const val NOMINAL_EXPOSURE_NS = 10_000_000L
        const val NOMINAL_ISO = 100

        private const val NS_PER_MS = 1_000_000L
        private const val STALL_POLL_MS = 100L

        /** the latest requests for the next frame that [SimRigConfig.maxFrameRateDivider] looks at */
        private const val MISS_WINDOW = 8
        private const val MISSES_TO_SLOW_DOWN = 3
        private const val FAR_NS = 1_000_000_000_000_000L

        /** the hand shake of the simulator is a walk it remembers frame by frame: start over now and then */
        private const val FRAME_INDEX_WRAP = 20_000L

        /** an encoded luma value in linear light, 0..1 */
        private val LINEAR = DoubleArray(256) { srgbToLinear(it / 255.0) }

        /** encoded luma by linear light in steps of 1 / [ENCODE_STEPS]: fine enough for the darkest values */
        private const val ENCODE_STEPS = 16_384
        private val ENCODED = ByteArray(ENCODE_STEPS + 1) { (linearToSrgb(it.toDouble() / ENCODE_STEPS) * 255.0).roundToInt().toByte() }

        private fun encodeSrgb(linear: Double): Byte = ENCODED[(linear.coerceIn(0.0, 1.0) * ENCODE_STEPS).roundToInt()]

        internal fun srgbToLinear(c: Double): Double = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

        internal fun linearToSrgb(l: Double): Double = if (l <= 0.0031308) 12.92 * l else 1.055 * l.pow(1.0 / 2.4) - 0.055
    }
}

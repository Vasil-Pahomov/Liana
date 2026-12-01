package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulator
import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulatorFactory
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.SimOptions
import io.github.vasilpahomov.lianamapper.base.model.SimShape
import io.github.vasilpahomov.lianamapper.capture.SimRigConfig
import io.github.vasilpahomov.lianamapper.capture.SimulatedCamera
import io.github.vasilpahomov.lianamapper.capture.SimulatedRig
import kotlin.math.roundToInt

/**
 * The simulated garland of the demo mode, chosen so that it runs in real time on a phone or an emulator.
 *
 * The aiming loop of the capture looks at every camera frame (the timing calibration needs consecutive frames
 * across each toggle), so rendering a frame plus its analysis must stay well inside one frame period, or frames
 * are skipped and the calibration never completes. Measured on the JVM of a desktop (HotSpot, a 150-LED cone,
 * the real-time rig with the real decoder, analyzer and reconstructor): one render of the simulator takes
 * 0.7..1.0 ms at both 960 x 720 and 1280 x 960 (one decoder submit 0.5 ms and 1.3 ms, one preview analysis
 * 1.4 ms and 2.6 ms); a camera frame, the mixing of two states included, is ready 2.6 ms after it is due at
 * 960 x 720 (median; p95 5.1 ms, max 11 ms) against 2.9 ms (p95 8.0 ms, max 28 ms) at 1280 x 960; the capture
 * then spends 1.2 ms on it (median; p95 16 ms) against 2.0 ms (p95 22 ms). A phone or an emulator is several
 * times slower, so the demo takes the smaller frame and a 20 fps stream (50 ms between frames) instead of
 * 30 fps: about thirteen times the desktop median per frame. On the desktop the timing is calibrated 2.1..2.3 s
 * after the camera starts and a station takes 1.9..2.2 s. None of this was measured on a phone.
 *
 * An emulator whose host is busy (a build running beside it) can still fall behind the frames: a capture that
 * asks for the next frame more than a frame period after the last one misses it, FrameGate refuses every toggle
 * with a frame missing (GAP), and the timing was never calibrated ("settled=true calibrated=false"). So the demo
 * camera halves its frame rate, down to 5 fps, for a capture that keeps missing frames
 * ([SimRigConfig.maxFrameRateDivider]). The rule of FrameGate is the one a phone gets; only the simulated camera
 * is more forgiving than a real one.
 */
object DemoSetup {
    /** what the demo unit calls itself, and the unit name its sessions are stored under */
    const val UNIT_NAME = "demo"

    const val LED_COUNT = 150

    val simOptions = SimOptions(
        ledCount = LED_COUNT,
        shape = SimShape.CONE_HELIX,
        width = 960,
        height = 720,
        // the field of view of the default 1280 x 960 / 1000 px camera of the simulator
        focalPx = 750.0,
        seed = 1L,
    )

    /** 20 fps, down to 5 fps for a capture that cannot keep up (see above) */
    val rigConfig = SimRigConfig(framePeriodNs = 50_000_000L, maxFrameRateDivider = 4)

    /** The preview of the demo is refreshed this often: enough to see the garland blink, cheap to render. */
    const val PREVIEW_INTERVAL_MS = 300L

    /** Each side of the preview frame is this much smaller than the camera frame. */
    const val PREVIEW_SCALE = 2

    fun simulator(factory: GarlandSimulatorFactory = AppGraph.simulators): GarlandSimulator = factory.create(simOptions)
}

/**
 * What the simulated camera sees now, small, for the screen of the demo mode: the demo has no camera preview.
 *
 * [frame] is [DemoSetup.PREVIEW_SCALE] times smaller than the camera frames; an overlay drawn in the coordinates
 * of the camera frames is placed with [sourceWidth] x [sourceHeight] (and a rotation of 0: the simulated camera
 * is held upright), the image itself is drawn scaled into the same box.
 */
class DemoPreview(val frame: LumaFrame, val sourceWidth: Int, val sourceHeight: Int, val azimuthDeg: Double) {
    val rotationDegrees: Int get() = 0
}

/**
 * Renders [DemoPreview]s of a [SimulatedRig] without touching its camera: the capture is the only consumer of
 * the camera, and a frame taken from it here would be missing from the stream there.
 *
 * It has a simulator of its own, built from the same options (so the same garland): a simulator renders one frame
 * at a time, and sharing the camera's would hold up the frames of the capture.
 */
class DemoPreviewRenderer(private val rig: SimulatedRig, private val simulator: GarlandSimulator) {
    private var index = 0

    fun render(): DemoPreview {
        val shown = rig.link.shownAt(rig.clock.nowNs())
        val camera = rig.camera
        // the simulated camera renders a longer exposure or a higher sensitivity as a brighter LED level
        val gain = camera.exposureNs.toDouble() / SimulatedCamera.NOMINAL_EXPOSURE_NS * camera.iso / SimulatedCamera.NOMINAL_ISO
        val level = if (shown.level <= 0) 0 else (shown.level * gain).roundToInt().coerceIn(1, 255)
        val full = simulator.render(shown.mask, level, rig.station, index++ and 0xFFFF)
        return DemoPreview(downscaleMax(full, DemoSetup.PREVIEW_SCALE), full.width, full.height, rig.azimuthDeg)
    }
}

/**
 * The frame [factor] times smaller on each side, every pixel the brightest of the block it stands for: a LED a
 * pixel or two across stays visible, which an average would wash out.
 */
fun downscaleMax(frame: LumaFrame, factor: Int): LumaFrame {
    require(factor >= 1) { "factor $factor" }
    if (factor == 1) return frame
    val w = maxOf(1, frame.width / factor)
    val h = maxOf(1, frame.height / factor)
    val out = ByteArray(w * h)
    val src = frame.data
    for (y in 0 until h) {
        for (x in 0 until w) {
            var best = 0
            for (dy in 0 until factor) {
                val sy = y * factor + dy
                if (sy >= frame.height) break
                val row = sy * frame.width
                for (dx in 0 until factor) {
                    val sx = x * factor + dx
                    if (sx >= frame.width) break
                    val v = src[row + sx].toInt() and 0xFF
                    if (v > best) best = v
                }
            }
            out[y * w + x] = best.toByte()
        }
    }
    return LumaFrame(w, h, out, frame.timestampNs)
}

/** Opaque grey ARGB pixels of a luma frame, row by row: what Bitmap.createBitmap and ImageBitmap take. */
fun lumaToArgb(frame: LumaFrame, out: IntArray = IntArray(frame.width * frame.height)): IntArray {
    require(out.size >= frame.width * frame.height) { "${out.size} pixels for a ${frame.width}x${frame.height} frame" }
    val src = frame.data
    for (i in 0 until frame.width * frame.height) {
        val v = src[i].toInt() and 0xFF
        out[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
    return out
}

package io.github.vasilpahomov.lianamapper.base.model

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3

/** The shape the simulated garland is laid on. */
enum class SimShape {
    /** wound around a cone (a tree), with some sag and jitter */
    CONE_HELIX,

    /** wound around a cylinder (a column) */
    CYLINDER_HELIX,

    /** zigzag on a vertical plane (a curtain of lights on a wall) */
    PLANE_ZIGZAG,
}

data class SimOptions(
    val ledCount: Int = 200,
    val shape: SimShape = SimShape.CONE_HELIX,
    val width: Int = 1280,
    val height: Int = 960,
    /** focal length of the simulated camera, pixels */
    val focalPx: Double = 1000.0,
    /**
     * Peak of the image of one LED in linear light, as a share of the full scale, per unit of LED level at the
     * default viewing distance: 0.06 makes level 8 about half scale and clips from level 17 up, like bare
     * WS2812B at a 10 ms exposure. It falls with the square of the distance.
     */
    val ledGain: Double = 0.06,
    /** standard deviation of the core of a LED image, pixels */
    val spotSigmaPx: Double = 1.3,
    /** light of a LED scattered into a wide halo (sigma 7 px), as a share of its peak */
    val haloShare: Double = 0.01,
    /** relative spread of the light collected from a LED from frame to frame (PWM against the exposure) */
    val flicker: Double = 0.08,
    /** standard deviation of the sensor noise, luma units */
    val noise: Double = 1.5,
    /** ambient level of the frames, luma 0..255 */
    val background: Int = 12,
    /** random walk of the image from frame to frame (hand shake), pixels per frame, standard deviation */
    val handShakePx: Double = 0.0,
    /** LEDs on the far side of the shape are hidden by it (a dense tree) */
    val opaque: Boolean = true,
    /** error of the measured gravity direction at each station, degrees */
    val gravityErrorDeg: Double = 0.0,
    val seed: Long = 1L,
)

/** A viewpoint of the simulated camera. */
data class SimStation(
    /** simulation world -> camera */
    val pose: Pose,
    /** "up" as the accelerometer would report it, in the camera frame of the raw image */
    val upInCamera: Vec3,
)

/**
 * A synthetic garland and a synthetic camera. Used by the tests of the whole pipeline and by the demo mode of
 * the app. The simulation world has +Z up and its origin on the ground under the garland; lengths are metres.
 * Frames are rendered in linear light, clipped at the full scale and encoded with the sRGB curve.
 */
interface GarlandSimulator {
    val options: SimOptions
    val ledCount: Int get() = options.ledCount
    val intrinsics: CameraIntrinsics

    /** Ground-truth positions of the LEDs. */
    val truth: List<Vec3>

    /**
     * The camera on a ring around the garland, looking at its middle. [azimuthDeg] is atan2(y, x) of the camera
     * position; the defaults of [distance] and [cameraHeight] (metres) frame the whole garland.
     */
    fun station(azimuthDeg: Double, distance: Double = Double.NaN, cameraHeight: Double = Double.NaN): SimStation

    /** Whether the LED is visible from the station (inside the image and not hidden by the shape). */
    fun visible(led: Int, station: SimStation): Boolean

    /**
     * What the camera at [station] sees while the LEDs of [mask] are lit at [level] (0..255).
     * [frameIndex] numbers the frames of one station: it seeds the noise and advances the hand shake.
     */
    fun render(mask: ByteArray, level: Int, station: SimStation, frameIndex: Int): LumaFrame
}

interface GarlandSimulatorFactory {
    fun create(options: SimOptions = SimOptions()): GarlandSimulator
}

package io.github.vasilpahomov.lianamapper.base.rig

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import kotlinx.coroutines.flow.Flow

/*
 * The seam between the capture logic (pure Kotlin, module :capture) and the things it drives: the Liana unit,
 * the camera and the motion sensors. The app implements these with OkHttp, CameraX and SensorManager; the
 * simulated rig of :capture implements them on a synthetic garland, for the tests and for the demo mode.
 */

/**
 * The one clock of a rig: frame timestamps ([LumaFrame.timestampNs]) and the times returned by
 * [MapperLink.frame] are both read from it, so they can be compared. Monotonic, nanoseconds.
 * On Android it is SystemClock.elapsedRealtimeNanos().
 */
fun interface MapperClock {
    fun nowNs(): Long
}

/** What a unit says about itself (GET /api/info). */
data class DeviceInfo(
    /** host name of the unit, "liana-a1b2c3"; "demo" for the simulated one */
    val name: String,
    /** LEDs of the strip as configured in the unit */
    val ledCount: Int,
    /** version of the mapping API, 1 */
    val api: Int = 1,
    val firmware: String = "",
    /** a map file is stored in the unit, with this many LEDs */
    val mapPresent: Boolean = false,
    val mapCount: Int = 0,
    /** the largest map (in LEDs) the unit has room for; 0 when it cannot store one */
    val mapMaxCount: Int = 0,
)

/** The answer to "begin": what the unit will do during mapping. */
data class MappingParams(
    val ledCount: Int,
    /** the highest LED level the unit accepts (its configured brightness), 1..255 */
    val maxLevel: Int,
    /** how long after the acknowledgement of a frame command the LEDs have all changed, milliseconds */
    val showMs: Int,
    /** the unit leaves the mapping mode when it hears nothing for this long, milliseconds */
    val timeoutMs: Int,
)

enum class LinkFailure {
    /** no connection to the address */
    UNREACHABLE,

    /** something answers there, but it is not a Liana unit with the mapping API (old firmware included) */
    NOT_A_UNIT,

    /** the unit refused to start mapping; [MapperLinkException.detail] is its reason: "ota", "nostrip", "dark" */
    REFUSED,

    /** no answer to a command in time, after the retries */
    TIMEOUT,

    /** the unit is not (or no longer) in the mapping mode; [MapperLinkException.detail] is the reason it gave */
    MAPPING_ENDED,

    /** the unit has no room for the map file */
    NO_ROOM,

    /** an answer that makes no sense */
    PROTOCOL,
}

class MapperLinkException(
    val failure: LinkFailure,
    val detail: String = "",
    cause: Throwable? = null,
) : Exception(if (detail.isEmpty()) failure.name else "${failure.name}: $detail", cause)

/** Things the unit or the network do on their own. */
sealed interface LinkEvent {
    /**
     * The unit left the mapping mode without being asked: "timeout", "player" (somebody chose an effect or
     * switched the garland off), "preempted" (another client started mapping), "settings" (the strip was
     * reconfigured).
     */
    data class MappingEnded(val reason: String) : LinkEvent

    /** the connection to the unit is gone; the unit leaves the mapping mode by itself */
    data object Disconnected : LinkEvent
}

/**
 * A connection to one unit. All functions throw [MapperLinkException]; they are safe to call from any
 * coroutine, one command at a time.
 */
interface MapperLink {
    suspend fun info(): DeviceInfo

    /** Enters the mapping mode (connecting first when needed). Calling it again while mapping is harmless. */
    suspend fun begin(): MappingParams

    /**
     * Shows a pattern: the LEDs of [mask] (see LedPattern) at [level], the others off. Returns when the unit has
     * acknowledged it; the value is the time the acknowledgement arrived, on the clock of the rig. The LEDs have
     * all changed [MappingParams.showMs] later. A lost command is repeated a few times before TIMEOUT.
     */
    suspend fun frame(mask: ByteArray, level: Int): Long

    /** Keeps the mapping mode alive without changing the LEDs; needed at least every third of the timeout. */
    suspend fun hold()

    /** Leaves the mapping mode; the unit returns to what it was playing. Harmless when not mapping. */
    suspend fun end()

    /** Stores the map file (the bytes of ledmap.bin) in the unit. */
    suspend fun uploadMap(lmap: ByteArray)

    /** The map file stored in the unit, null when there is none. */
    suspend fun downloadMap(): ByteArray?

    suspend fun deleteMap()

    val events: Flow<LinkEvent>

    /** Typical time from sending a frame command to its acknowledgement, milliseconds; NaN before the first one. */
    val roundTripMs: Double

    /** Ends the mapping mode if it is on and closes the connection. */
    fun close()
}

/** How the camera is taking the frames it delivers now. */
data class FrameMeta(
    /** exposure time and sensitivity, 0 when unknown */
    val exposureNs: Long = 0L,
    val iso: Int = 0,
    /** true when exposure and focus are set manually, false when they are only locked (or not controlled) */
    val manual: Boolean = false,
    /** millimetres, NaN when unknown */
    val focalLengthMm: Double = Double.NaN,
    /** the physical camera that delivers the frames; empty when unknown */
    val physicalCameraId: String = "",
)

/**
 * A running camera that delivers luma frames with exposure, focus and white balance held fixed.
 * Frames are raw (not rotated for display) and all of the same size.
 */
interface FrameSource {
    /** of the delivered frames; the focal length is approximate */
    val intrinsics: CameraIntrinsics

    /** nominal time between frames */
    val framePeriodNs: Long

    val meta: FrameMeta

    /**
     * The first frame whose exposure started later than [afterNs] on the clock of the rig. Frames that were
     * delivered before the call are not returned twice. Suspends until such a frame arrives.
     */
    suspend fun frameAfter(afterNs: Long): LumaFrame

    /** Gives the buffer of a frame back for reuse; the frame must not be touched afterwards. Optional. */
    fun recycle(frame: LumaFrame) {}

    /**
     * Makes the frames brighter ([direction] > 0) or darker (< 0) by about a factor of two, by exposure time
     * within 5..33 ms and then by sensitivity. Returns false when the camera is at its limit or cannot do it.
     * The change is in effect in the frames delivered after the call returns.
     */
    suspend fun stepExposure(direction: Int): Boolean = false
}

data class GravityReading(
    /** unit vector "up" in the camera frame of the raw image (x right, y down, z forward) */
    val upInCamera: Vec3,
    /** spread of the samples around the mean, degrees: large when the phone moved */
    val spreadDeg: Double,
    val samples: Int,
)

/** The accelerometer (and the gyroscope when there is one). */
interface GravitySource {
    /** Starts averaging. */
    fun begin()

    /** The mean since [begin]; null when there is no accelerometer or no sample arrived. */
    fun end(): GravityReading?

    /**
     * Heading of the camera around the vertical, degrees, arbitrary zero, growing when the phone turns to the
     * left (counter-clockwise seen from above); NaN when there is no gyroscope. While the garland stays in the
     * middle of the frame, the change of the heading equals the angle walked around the garland.
     */
    fun headingDeg(): Double = Double.NaN
}

/** Everything a capture needs. */
class MapperRig(
    val link: MapperLink,
    val frames: FrameSource,
    val gravity: GravitySource,
    val clock: MapperClock,
)

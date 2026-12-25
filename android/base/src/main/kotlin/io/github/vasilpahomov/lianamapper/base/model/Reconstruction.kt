package io.github.vasilpahomov.lianamapper.base.model

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3

/** How the viewpoints of a session are reached. */
enum class CaptureMethod {
    /** the garland stays where it is and the user walks around it with the phone */
    WALK_AROUND,

    /**
     * The phone stays on a tripod and the object is turned about a vertical axis between stations (by hand, on a
     * turntable or a rotating stand). To the model this is the camera going around the object the other way: the
     * same geometry, provided the axis is vertical and the object is rigid and still during a station. The
     * gyroscope of the phone sees nothing of the turn. The accelerometer reads the same "up" at every station; a
     * tilted axis shows only through the model, as a spread of the stations' "up" of about twice the tilt
     * ([ReconWarning.GRAVITY_INCONSISTENT], with a looser limit than for a phone carried round the garland).
     */
    TURN_OBJECT,
}

/** How a station was shot; kept with the session so that a capture can be examined afterwards. */
data class StationMeta(
    /** LED level the patterns were shown at, 1..255 */
    val level: Int = 0,
    /** exposure time and sensitivity of the frames, 0 when unknown */
    val exposureNs: Long = 0L,
    val iso: Int = 0,
    /** true when exposure and focus were set manually (not merely locked) */
    val manualExposure: Boolean = false,
    /** focal length reported for the frames, millimetres; NaN when unknown */
    val focalLengthMm: Double = Double.NaN,
    /** the physical camera that delivered the frames (logical multi-cameras may switch); empty when unknown */
    val physicalCameraId: String = "",
    /** spread of the accelerometer readings during the capture, degrees; NaN when unknown */
    val gravitySpreadDeg: Double = Double.NaN,
    /** heading of the camera around the vertical from the gyroscope, degrees, arbitrary zero; NaN when unknown */
    val headingDeg: Double = Double.NaN,
    /** how long the sequence took, milliseconds */
    val durationMs: Long = 0L,
    /** camera frames taken, including the rejected ones */
    val framesTaken: Int = 0,
    /** how this viewpoint was reached: the phone carried to it, or the object turned in front of a fixed phone */
    val method: CaptureMethod = CaptureMethod.WALK_AROUND,
)

/** Everything one viewpoint contributed. */
data class StationCapture(
    /** unique within a session; stations are numbered in the order they were shot */
    val id: Int,
    val observations: List<LedObservation>,
    /**
     * The unit vector that points up (against gravity) in the camera frame of the raw image (x right, y down,
     * z forward), from the accelerometer; null when unknown (the top of the raw image is then taken for "up").
     */
    val upInCamera: Vec3?,
    val diagnostics: StationDiagnostics = StationDiagnostics(),
    val meta: StationMeta = StationMeta(),
)

data class ReconOptions(
    /** refine the shared focal length when there are three or more registered stations */
    val refineFocal: Boolean = true,
    /** give LEDs that were never triangulated a position interpolated along the wire */
    val interpolateUnseen: Boolean = true,
)

data class ReconstructionInput(
    val ledCount: Int,
    /** the camera of every station (one phone, fixed focus); the focal length is approximate */
    val intrinsics: CameraIntrinsics,
    val stations: List<StationCapture>,
    val options: ReconOptions = ReconOptions(),
)

/** How the position of a LED was obtained. [code] is the "quality" byte of the map file. */
enum class LedStatus(val code: Int) {
    /** no position */
    UNKNOWN(0),

    /** never seen (or every sighting rejected): placed between its neighbours along the wire */
    INTERPOLATED(1),

    /** one viewing ray: the point of the ray nearest to the position expected from the neighbours along the wire */
    SINGLE_VIEW(2),

    /** triangulated from two stations: not verified by a third one */
    TWO_VIEWS(3),

    /** triangulated from three or more stations that agree */
    MULTI_VIEW(4);

    val triangulated: Boolean get() = this == TWO_VIEWS || this == MULTI_VIEW

    companion object {
        fun ofCode(code: Int): LedStatus = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

data class LedPoint(
    val index: Int,
    /** in the canonical frame of [Reconstruction]; null iff [status] is UNKNOWN */
    val position: Vec3?,
    val status: LedStatus,
    /** stations that decoded this LED */
    val seenBy: Int = 0,
    /** observations used for the position (after outlier rejection) */
    val usedViews: Int = 0,
    /** RMS reprojection error over the used observations, pixels; NaN when not triangulated */
    val reprojErrorPx: Double = Double.NaN,
    /** estimated standard error of the position in model units; NaN when unknown */
    val sigma: Double = Double.NaN,
)

data class StationPose(
    val stationId: Int,
    /** false: the station could not be attached to the model (too few LEDs shared with the others) */
    val registered: Boolean,
    /** canonical world -> camera; null when not registered */
    val pose: Pose? = null,
    /** azimuth of the camera around the Z axis, atan2(y, x) of its centre, degrees in (-180, 180]; null when not registered */
    val azimuthDeg: Double? = null,
    val observations: Int = 0,
    /** LEDs this station shares with the other stations (the most it shares with a single one) */
    val sharedLeds: Int = 0,
    /** observations consistent with the model */
    val inliers: Int = 0,
    /** RMS reprojection error of the inliers, pixels */
    val rmsPx: Double = Double.NaN,
)

/**
 * The vertical axis fitted to the triangulated LEDs (a garland wound around a tree or a column). Present only
 * when the fit is good; the Z axis of the canonical frame is then this axis.
 */
data class AxisFit(
    /** distance of the LEDs from the axis as a function of height, radius(z) = c0 + c1 z + c2 z^2; a diagnostic */
    val c0: Double,
    val c1: Double,
    val c2: Double,
    /** RMS of (distance from the axis - radius(z)) over the triangulated LEDs, relative to their mean radius */
    val relativeResidual: Double,
    /**
     * Direction in which the wire goes around the axis as the LED index grows: +1 counter-clockwise seen from
     * above, -1 clockwise, 0 when it does not wind consistently (a zigzag).
     */
    val winding: Int,
) {
    fun radius(z: Double): Double = c0 + c1 * z + c2 * z * z
}

/** Why a model should not be trusted. */
enum class ReconWarning {
    /** the reprojection error is large: wrong decodes, a moved garland, or a wrong focal length */
    HIGH_RESIDUAL,

    /** many observations were rejected (reflections, wrong decodes) */
    MANY_REJECTED,

    /** a registered station agrees with the model in too few of its observations */
    WEAK_STATION,

    /**
     * The "up" directions of the stations disagree: the accelerometer data cannot be trusted. With stations shot
     * by [CaptureMethod.TURN_OBJECT] the phone does not move, and what disagrees is the axis the object was turned
     * about: a tilted turntable, or an object set down differently after each turn.
     */
    GRAVITY_INCONSISTENT,
}

data class ReconStats(
    val ledCount: Int = 0,
    /** LEDs decoded at one station or more */
    val seen: Int = 0,
    /** LEDs by [LedStatus] */
    val multiView: Int = 0,
    val twoViews: Int = 0,
    val singleView: Int = 0,
    val interpolated: Int = 0,
    val unknown: Int = 0,
    val stationsTotal: Int = 0,
    val stationsRegistered: Int = 0,
    val observationsTotal: Int = 0,
    /** observations dropped as outliers */
    val rejectedObservations: Int = 0,
    /** robust RMS reprojection error of the used observations, pixels; NaN without a model */
    val rmsReprojPx: Double = Double.NaN,
    /**
     * Median and 90th percentile of twice [LedPoint.sigma] over the triangulated LEDs, relative to the model
     * height: the expected random error. Gross errors do not show here; see [twoViews] and [warnings].
     */
    val medianRelError: Double = Double.NaN,
    val p90RelError: Double = Double.NaN,
    /** extent of the model along Z, model units */
    val modelHeight: Double = Double.NaN,
    /** the focal length the model was computed with and the one it started from, pixels */
    val focalPx: Double = Double.NaN,
    val focalInitialPx: Double = Double.NaN,
    /** the largest angle between the "up" directions of the registered stations, degrees; NaN without a model */
    val gravitySpreadDeg: Double = Double.NaN,
    /** empty when the model can be trusted */
    val warnings: List<ReconWarning> = emptyList(),
) {
    /** LEDs triangulated from two or more stations. */
    val triangulated: Int get() = multiView + twoViews

    /** LEDs that have a position of any kind. */
    val placed: Int get() = ledCount - unknown

    /** A model exists and nothing speaks against it. */
    val reliable: Boolean get() = stationsRegistered >= 2 && warnings.isEmpty()
}

enum class AdviceKind {
    /** nothing shot yet */
    SHOOT_FIRST_STATION,

    /** one station: a second one about [Advice.degrees] around the garland is needed before anything can be computed */
    SHOOT_SECOND_STATION,

    /**
     * Move around the garland by [Advice.degrees]: positive = to the right (counter-clockwise seen from above).
     * When the latest registered station was shot by [CaptureMethod.TURN_OBJECT], turn the object by that angle
     * instead, the other way: positive = clockwise seen from above. The angle is then the turn from where the object
     * stands now (the latest registered station, [Advice.stationId]) to the advised position, both counted as the
     * net turn of the object from where it stood for the first registered turned station, and not wrapped: it may
     * exceed 180 in magnitude, the way back past the start, so that the cable from the controller twists by half a
     * turn at most. A registered station walked to in between moved the phone, not the object: the net turn does not
     * change there, and the next turned station counts as shot from a tripod where that walked station stood.
     */
    MOVE_AROUND,

    /** the stations are too close together: the angle between the views is small, depth is poorly determined */
    MORE_PARALLAX,

    /**
     * Station [Advice.stationId] shares too few LEDs with the others and is not part of the model: the step to
     * it was too large. Shoot from a point between it and the nearest registered station.
     */
    STATION_NOT_REGISTERED,

    /** the model is not trustworthy ([ReconStats.warnings]); shoot again from other points or start over */
    MODEL_UNRELIABLE,

    /** the map is complete enough; further stations only refine it */
    COMPLETE,

    /**
     * Optional: one more station [Advice.degrees] away, counted as for [MOVE_AROUND] (beyond 180 in magnitude
     * when the object is turned), would verify or improve the weakest part.
     */
    IMPROVE_ACCURACY,
}

/**
 * [degrees]: the angle to the next station, signed as [AdviceKind.MOVE_AROUND] says; NaN when the advice has none.
 * It lies in (-180, 180], except for [AdviceKind.MOVE_AROUND] and [AdviceKind.IMPROVE_ACCURACY] when the object is
 * turned ([CaptureMethod.TURN_OBJECT]): those are the difference of net turns (from the first registered turned
 * station), not wrapped, and may exceed 180 in magnitude. [stationId]: the station the advice is about or is
 * measured from; -1 when none.
 */
data class Advice(val kind: AdviceKind, val degrees: Double = Double.NaN, val stationId: Int = -1)

/** Number of azimuth sectors of [Guidance.sectorCoverage]. */
const val GUIDANCE_SECTORS = 36

/** Where the map stands and where to shoot from next. */
data class Guidance(
    /** most important first; never empty */
    val advice: List<Advice>,
    /** true when the map is good enough to finish */
    val complete: Boolean,
    /**
     * [GUIDANCE_SECTORS] values: sector k covers the azimuths [-180 + 10 k, -170 + 10 k) degrees around the Z axis.
     * Each value is the share (0..1) of the LEDs facing that sector that are verified (three or more views), NaN
     * where no LED faces it or there is no model yet.
     */
    val sectorCoverage: DoubleArray = DoubleArray(GUIDANCE_SECTORS) { Double.NaN },
    /** canonical azimuth, degrees, of the best next viewpoint; null when there is no model or nothing to gain */
    val recommendedAzimuthDeg: Double? = null,
    /** the largest advisable angle between neighbouring stations, degrees */
    val maxStepDeg: Double = 40.0,
)

/**
 * The map and how it was obtained.
 *
 * Canonical frame: +Z is up (against gravity). The Z axis is the fitted vertical axis when [axis] is present,
 * otherwise it passes through the centroid of the LEDs; z = 0 is the middle of the height. The first registered
 * station is on the -Y side (azimuth -90 degrees), so a front view has X to the right. One scale for all axes:
 * the largest |coordinate| of a placed LED is 1.
 */
data class Reconstruction(
    val ledCount: Int,
    /** [ledCount] entries, entry i is LED i */
    val leds: List<LedPoint>,
    /** one entry per input station, in input order */
    val stations: List<StationPose>,
    val axis: AxisFit?,
    val stats: ReconStats,
    val guidance: Guidance,
) {
    companion object {
        /** The result for an input from which nothing can be computed yet. */
        fun empty(ledCount: Int, stations: List<StationCapture>, guidance: Guidance): Reconstruction {
            val seenBy = IntArray(ledCount)
            var observations = 0
            for (s in stations) for (o in s.observations) if (o.led in 0 until ledCount) {
                seenBy[o.led]++
                observations++
            }
            return Reconstruction(
                ledCount = ledCount,
                leds = List(ledCount) { LedPoint(it, null, LedStatus.UNKNOWN, seenBy = seenBy[it]) },
                stations = stations.map { StationPose(it.id, registered = false, observations = it.observations.size) },
                axis = null,
                stats = ReconStats(
                    ledCount = ledCount,
                    seen = seenBy.count { it > 0 },
                    unknown = ledCount,
                    stationsTotal = stations.size,
                    observationsTotal = observations,
                ),
                guidance = guidance,
            )
        }
    }
}

/**
 * Computes camera poses and LED positions from the stations shot so far. Stateless: it is called again with the
 * whole list after every new station. Never throws on poor input: what cannot be computed is reported through
 * [Reconstruction.stats], [StationPose.registered] and [Reconstruction.guidance].
 */
interface Reconstructor {
    fun reconstruct(input: ReconstructionInput): Reconstruction
}

package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.FrameMeta
import kotlin.math.abs

/** What one station added to the session, for the list of stations and the message after a capture. */
data class StationSummary(
    val stationId: Int,
    /** LEDs decoded at this station */
    val ledsDecoded: Int,
    /** of them, LEDs no earlier station of the list had decoded */
    val newLeds: Int,
    /** of them, LEDs some earlier station of the list had decoded too */
    val sharedWithEarlier: Int,
    /**
     * The most LEDs this station shares with a single earlier one: what ties it to the model. Fewer than about 8
     * means the step from the nearest station was too large. 0 for the first station.
     */
    val bestOverlap: Int,
    /** what the decoder complained about, most important first (a usable station may still have some) */
    val problems: List<StationProblem>,
    /** the accelerometer readings spread widely during the capture: the phone was not held still */
    val phoneMoved: Boolean,
    /** spread of the accelerometer readings, degrees; NaN when unknown */
    val gravitySpreadDeg: Double,
    /** how far the constellation moved between the first and the last reference frame, pixels */
    val driftPx: Double,
    /**
     * The angle walked around the garland since the previous station of the list by the gyroscope, degrees in
     * (-180, 180], positive counter-clockwise seen from above: a step to the right of the garland, as the phone
     * turns to the left to keep it in view - the sense of Advice.degrees; null when unknown.
     */
    val headingChangeDeg: Double?,
)

/** The LED indices a station decoded. */
fun ledsOf(station: StationCapture): Set<Int> = station.observations.mapTo(HashSet()) { it.led }

/** How many LEDs two stations have both decoded: the correspondences that can tie them together. */
fun sharedLeds(a: StationCapture, b: StationCapture): Int {
    val inA = ledsOf(a)
    return ledsOf(b).count { it in inA }
}

/** The difference of two headings, degrees, wrapped to (-180, 180]; NaN when either is unknown. */
fun headingChangeDeg(fromDeg: Double, toDeg: Double): Double {
    if (!fromDeg.isFinite() || !toDeg.isFinite()) return Double.NaN
    var d = (toDeg - fromDeg) % 360.0
    if (d > 180.0) d -= 360.0
    if (d <= -180.0) d += 360.0
    return d
}

/**
 * The summaries of [stations] in list order. "New" and "shared" are relative to the stations before each one,
 * so the whole list is summarised again when a station is removed.
 *
 * @param headingReferences one per station (see [StationRecord.headingReference]): the turn from the previous
 *   station is given only when both have the same non-null reference. Null: every heading is comparable.
 */
fun summarizeStations(
    stations: List<StationCapture>,
    maxGravitySpreadDeg: Double,
    headingReferences: List<Int?>? = null,
): List<StationSummary> {
    require(headingReferences == null || headingReferences.size == stations.size) {
        "${headingReferences?.size} heading references for ${stations.size} stations"
    }
    val seen = HashSet<Int>()
    val sets = ArrayList<Set<Int>>(stations.size)
    return stations.mapIndexed { index, station ->
        val leds = ledsOf(station)
        val shared = leds.count { it in seen }
        val best = sets.maxOfOrNull { earlier -> leds.count { it in earlier } } ?: 0
        val spread = station.meta.gravitySpreadDeg
        val comparable = index > 0 &&
            (headingReferences == null || (headingReferences[index] != null && headingReferences[index] == headingReferences[index - 1]))
        val turn = if (!comparable) Double.NaN
        else headingChangeDeg(stations[index - 1].meta.headingDeg, station.meta.headingDeg)
        seen += leds
        sets += leds
        StationSummary(
            stationId = station.id,
            ledsDecoded = leds.size,
            newLeds = leds.size - shared,
            sharedWithEarlier = shared,
            bestOverlap = best,
            problems = station.diagnostics.problems,
            phoneMoved = spread.isFinite() && spread > maxGravitySpreadDeg,
            gravitySpreadDeg = spread,
            driftPx = station.diagnostics.driftPx,
            headingChangeDeg = turn.takeIf { it.isFinite() },
        )
    }
}

/**
 * True when frames described by [now] come from the same physical camera at the same focal length as a station
 * described by [first]. One set of intrinsics is shared by all stations of a session, so a logical camera that
 * switched lenses in between would silently bend the model.
 */
fun sameCamera(first: StationMeta, now: FrameMeta, focalToleranceMm: Double = 0.01): Boolean {
    if (first.physicalCameraId != now.physicalCameraId) return false
    val a = first.focalLengthMm
    val b = now.focalLengthMm
    return if (a.isNaN() || b.isNaN()) a.isNaN() && b.isNaN() else abs(a - b) <= focalToleranceMm
}

/** True when two streams have the same geometry: the image size and, within one percent, the focal length. */
fun sameGeometry(a: CameraIntrinsics, b: CameraIntrinsics): Boolean =
    a.width == b.width && a.height == b.height &&
        abs(a.fx - b.fx) <= 0.01 * abs(a.fx) && abs(a.fy - b.fy) <= 0.01 * abs(a.fy)

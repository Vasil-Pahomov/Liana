package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.FrameMeta
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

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
     * turns to the left to keep it in view - the sense of Advice.degrees; null when unknown, as it is for a station
     * shot by turning the object (it has no heading reference, see [StationRecord.headingReference]).
     */
    val headingChangeDeg: Double?,
    /**
     * The id of the first earlier station of the list that shows nearly the same view: most of their LEDs in
     * common, at nearly the same pixels once the shift and the roll of the whole picture are taken out (see
     * [summarizeStations]). The object was not turned, or the phone not carried on, between the two, and this
     * station adds hardly anything to the model. Null when there is none.
     */
    val duplicateOf: Int? = null,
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
 * A station is a duplicate of an earlier one ([StationSummary.duplicateOf]) when the two share at least 8 LEDs
 * and 60 % of the LEDs of the smaller one, and the shared LEDs moved alike in the image. All stations of a session
 * share one camera, so their pixels can be compared. A phone aimed a little differently, or held at another roll,
 * shifts and turns the whole picture: the rigid motion (a shift and a rotation, no scale) that best takes the LEDs
 * of the earlier station to those of this one is taken out. What is left is the parallax of a step around the
 * garland, the LEDs nearer to the camera moving more, and it must stay under a limit in the median; a few LEDs far
 * off the fit (decoded at a reflection) are left out of it. The limit is 3 px when either station was shot walking
 * around, where it forgives a phone aimed again by hand. Between two stations shot by turning the object, the phone
 * on one tripod, it is twice the scatter the decoder gives the shared LEDs, 1.5 to 3 px: a flat or a small object
 * turned by 10 degrees may leave less than 3 px. Either way this is a station shot again without a turn (or a step),
 * which adds hardly anything to the model.
 *
 * @param maxGravitySpreadDeg a larger spread of the accelerometer is [StationSummary.phoneMoved]
 * @param headingReferences one per station (see [StationRecord.headingReference]): the turn from the previous
 *   station is given only when both have the same non-null reference. Null: every heading is comparable.
 * @param gravitySpreadLimitsDeg one per station: its own limit in place of [maxGravitySpreadDeg] (it depends on
 *   how still the camera was said to be, [CaptureConfig.gravitySpreadLimitDeg]). Null: [maxGravitySpreadDeg] for all.
 */
fun summarizeStations(
    stations: List<StationCapture>,
    maxGravitySpreadDeg: Double,
    headingReferences: List<Int?>? = null,
    gravitySpreadLimitsDeg: List<Double>? = null,
): List<StationSummary> {
    require(headingReferences == null || headingReferences.size == stations.size) {
        "${headingReferences?.size} heading references for ${stations.size} stations"
    }
    require(gravitySpreadLimitsDeg == null || gravitySpreadLimitsDeg.size == stations.size) {
        "${gravitySpreadLimitsDeg?.size} gravity limits for ${stations.size} stations"
    }
    val seen = HashSet<Int>()
    val sets = ArrayList<Set<Int>>(stations.size)
    val positions = ArrayList<Map<Int, LedObservation>>(stations.size)
    return stations.mapIndexed { index, station ->
        val leds = ledsOf(station)
        val shared = leds.count { it in seen }
        val best = sets.maxOfOrNull { earlier -> leds.count { it in earlier } } ?: 0
        val spread = station.meta.gravitySpreadDeg
        val comparable = index > 0 &&
            (headingReferences == null || (headingReferences[index] != null && headingReferences[index] == headingReferences[index - 1]))
        val turn = if (!comparable) Double.NaN
        else headingChangeDeg(stations[index - 1].meta.headingDeg, station.meta.headingDeg)
        val at = positionsOf(station)
        val turned = station.meta.method == CaptureMethod.TURN_OBJECT
        val duplicate = positions.indices.firstOrNull {
            sameView(positions[it], at, tripod = turned && stations[it].meta.method == CaptureMethod.TURN_OBJECT)
        }
        seen += leds
        sets += leds
        positions += at
        StationSummary(
            stationId = station.id,
            ledsDecoded = leds.size,
            newLeds = leds.size - shared,
            sharedWithEarlier = shared,
            bestOverlap = best,
            problems = station.diagnostics.problems,
            phoneMoved = spread.isFinite() && spread > (gravitySpreadLimitsDeg?.get(index) ?: maxGravitySpreadDeg),
            gravitySpreadDeg = spread,
            driftPx = station.diagnostics.driftPx,
            headingChangeDeg = turn.takeIf { it.isFinite() },
            duplicateOf = duplicate?.let { stations[it].id },
        )
    }
}

/**
 * Stations of nearly the same view ([StationSummary.duplicateOf]) share at least so many LEDs: fewer do not tie
 * two stations together at all.
 */
private const val DUPLICATE_MIN_LEDS = 8

/** Stations of nearly the same view share at least this share of the LEDs of the smaller of the two. */
private const val DUPLICATE_MIN_SHARE = 0.6

/**
 * The LEDs shared by stations of nearly the same view stand off the rigid motion of the picture by less than this,
 * median, pixels; the limit of a pair of stations of which at least one was shot walking around. A turn of one
 * degree moves the LEDs at the front of an object about 5 px (0.3 m from its axis, 1.5 m from the camera, a focal
 * length of 1300 px in the analysis frames of 1600 x 1200), those at its sides less, and those at its back the
 * other way: with the common part taken out, about 2.4 px are left in the median of the LEDs in sight. The decoder
 * places a LED to about 0.5 px, so two stations of one view differ by about 1 px; so does the perspective of a
 * phone panned by a degree or two, which a rigid motion of the picture does not quite follow. A real step of 15 to
 * 40 degrees leaves tens of pixels, or takes the LEDs out of sight. The parallax in pixels goes with the size of
 * the object in the frame: see [TURNED_DUPLICATE_SCATTER_FACTOR] for a flat or a small one.
 */
private const val DUPLICATE_MAX_RESIDUAL_PX = 3.0

/**
 * Between two stations of [CaptureMethod.TURN_OBJECT] the limit of the median residual is so many times the
 * scatter of the decoder - the median, over the shared LEDs kept in the fit, of hypot of the sigmaPx of the two
 * observations - and no less than [TURNED_DUPLICATE_MIN_RESIDUAL_PX] nor more than [DUPLICATE_MAX_RESIDUAL_PX].
 * The phone of both stood on one tripod: there is no perspective of a phone aimed again by hand to forgive, and a
 * forgotten turn leaves the scatter alone, about 0.8 px in the median for LEDs placed to 0.5 px and rarely over
 * 1.2 px. A turned object may show little parallax: a wreath 0.4 m across, standing face-on 2 m from the camera,
 * leaves about 1.6 px after a turn of 10 degrees and about 3 px after 15, which the limit of a walk around would
 * call a repeat. With compact spots the limit is 1.5 px, and turns of such a wreath from about 10 degrees on count
 * as another view; with clipped or diffuse spots, placed less exactly, it grows up to 3 px.
 */
private const val TURNED_DUPLICATE_SCATTER_FACTOR = 2.0

/** See [TURNED_DUPLICATE_SCATTER_FACTOR]: the lowest limit for two stations of a turned object, pixels. */
private const val TURNED_DUPLICATE_MIN_RESIDUAL_PX = 1.5

/**
 * A LED that stands off the first fit by more than so many times the median, and by more than
 * [DUPLICATE_OUTLIER_MIN_PX], is left out of the second one: a LED decoded at a reflection elsewhere would pull
 * the fit away from the others.
 */
private const val DUPLICATE_OUTLIER_FACTOR = 3.0

/** See [DUPLICATE_OUTLIER_FACTOR]: a LED this close to the first fit always stays, pixels. */
private const val DUPLICATE_OUTLIER_MIN_PX = 3.0

/** The position of every LED of [station]: the first observation of it. */
private fun positionsOf(station: StationCapture): Map<Int, LedObservation> {
    val out = HashMap<Int, LedObservation>()
    for (o in station.observations) if (o.led !in out) out[o.led] = o
    return out
}

/**
 * Whether two stations, given by [positionsOf], show nearly the same view: see [summarizeStations]. The rigid
 * motion is fitted to all shared LEDs, then once more without those that stand far off it. [tripod]: both were shot
 * by turning the object, and the limit follows the scatter of the decoder ([TURNED_DUPLICATE_SCATTER_FACTOR]).
 */
private fun sameView(a: Map<Int, LedObservation>, b: Map<Int, LedObservation>, tripod: Boolean): Boolean {
    val needed = maxOf(DUPLICATE_MIN_LEDS.toDouble(), DUPLICATE_MIN_SHARE * minOf(a.size, b.size))
    val from = ArrayList<LedObservation>()
    val to = ArrayList<LedObservation>()
    for ((led, p) in a) {
        val q = b[led] ?: continue
        from += p
        to += q
    }
    if (from.isEmpty() || from.size < needed) return false
    val first = rigidResiduals(from, to, from.indices.toList())
    val cut = maxOf(DUPLICATE_OUTLIER_FACTOR * medianOf(first.asList()), DUPLICATE_OUTLIER_MIN_PX)
    val kept = from.indices.filter { first[it] <= cut }
    if (kept.isEmpty()) return false
    val second = rigidResiduals(from, to, kept)
    return medianOf(kept.map { second[it] }) < duplicateLimitPx(from, to, kept, tripod)
}

/** The limit of the median residual of [sameView] for the pairs [kept] of [from] and [to], pixels. */
private fun duplicateLimitPx(
    from: List<LedObservation>,
    to: List<LedObservation>,
    kept: List<Int>,
    tripod: Boolean,
): Double {
    if (!tripod) return DUPLICATE_MAX_RESIDUAL_PX
    val scatter = medianOf(kept.map { hypot(from[it].sigmaPx, to[it].sigmaPx) })
    // observations without a usable error leave the limit of a walk around
    if (!scatter.isFinite()) return DUPLICATE_MAX_RESIDUAL_PX
    return (TURNED_DUPLICATE_SCATTER_FACTOR * scatter)
        .coerceIn(TURNED_DUPLICATE_MIN_RESIDUAL_PX, DUPLICATE_MAX_RESIDUAL_PX)
}

/**
 * Fits the rigid motion of the image (a rotation and a shift, no scale) that takes the pairs [use] of [from] to
 * their partners in [to] best in the least squares, and returns how far every pair stands off it, pixels. The
 * rotation is the one about the centroids of the pairs used (the 2D Procrustes solution).
 */
private fun rigidResiduals(from: List<LedObservation>, to: List<LedObservation>, use: List<Int>): DoubleArray {
    var ax = 0.0
    var ay = 0.0
    var bx = 0.0
    var by = 0.0
    for (i in use) {
        ax += from[i].x
        ay += from[i].y
        bx += to[i].x
        by += to[i].y
    }
    val n = use.size.toDouble()
    ax /= n
    ay /= n
    bx /= n
    by /= n
    var dot = 0.0
    var cross = 0.0
    for (i in use) {
        val px = from[i].x - ax
        val py = from[i].y - ay
        val qx = to[i].x - bx
        val qy = to[i].y - by
        dot += px * qx + py * qy
        cross += px * qy - py * qx
    }
    // pairs that all stand at their centroids (LEDs found at one pixel) give atan2(0, 0): no rotation
    val angle = atan2(cross, dot)
    val c = cos(angle)
    val s = sin(angle)
    return DoubleArray(from.size) { i ->
        val px = from[i].x - ax
        val py = from[i].y - ay
        hypot(bx + c * px - s * py - to[i].x, by + s * px + c * py - to[i].y)
    }
}

/** The median of [values], the upper one of an even count; [values] must not be empty. */
private fun medianOf(values: List<Double>): Double = values.sorted()[values.size / 2]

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

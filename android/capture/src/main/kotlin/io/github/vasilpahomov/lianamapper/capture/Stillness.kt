package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.Blob
import kotlin.math.sqrt

/** How the spots of a preview pair stand against those of the pair before it; see [spotShift]. */
internal class SpotShift(
    /** spots of this pair that were looked for: the brightest, at most as many as asked */
    val compared: Int,
    /** of them, the spots with a spot of the pair before close enough */
    val matched: Int,
    /** [matched] over the spots compared in this pair or in the pair before, whichever are more; 0 without spots */
    val matchedShare: Double,
    /** median distance of the matched spots from their partners, pixels; NaN when none matched */
    val medianShiftPx: Double,
)

/**
 * Looks for the brightest [maxSpots] spots of [current] among the spots of [previous]: each is matched to the
 * nearest one within [matchRadiusPx]. All of [previous] are searched, so that a LED just below the cut of the
 * brightest in the pair before still finds itself there.
 */
internal fun spotShift(previous: List<Blob>, current: List<Blob>, maxSpots: Int, matchRadiusPx: Double): SpotShift {
    val compared = if (current.size <= maxSpots) current else current.sortedByDescending { it.peak }.take(maxSpots)
    val radius2 = matchRadiusPx * matchRadiusPx
    val shifts = ArrayList<Double>(compared.size)
    for (spot in compared) {
        var nearest = Double.POSITIVE_INFINITY
        for (other in previous) {
            val dx = spot.x - other.x
            val dy = spot.y - other.y
            nearest = minOf(nearest, dx * dx + dy * dy)
        }
        if (nearest <= radius2) shifts += sqrt(nearest)
    }
    // spots that vanished count as well as spots that appeared
    val base = maxOf(compared.size, minOf(previous.size, maxSpots))
    shifts.sort()
    return SpotShift(
        compared = compared.size,
        matched = shifts.size,
        matchedShare = if (base == 0) 0.0 else shifts.size.toDouble() / base,
        medianShiftPx = if (shifts.isEmpty()) Double.NaN else shifts[shifts.size / 2],
    )
}

/** True when spots that moved by [shift] stood still, by the limits of [config] ([CaptureConfig.settledShiftPx]). */
internal fun stoodStill(shift: SpotShift, config: CaptureConfig): Boolean =
    shift.matched >= MIN_STILL_SPOTS && shift.matchedShare >= config.settledMatchedShare &&
        shift.medianShiftPx < config.settledShiftPx

/** True when the spots of [current] stand where those of [previous] stood: nothing in front of the camera moved. */
internal fun spotsStill(previous: List<Blob>, current: List<Blob>, config: CaptureConfig): Boolean =
    stoodStill(spotShift(previous, current, config.settledSpots, config.settledMatchPx), config)

/**
 * True when spots that moved by [shift] since the picture of a station still stand where they stood, by the limits
 * of [config] ([CaptureConfig.turnedShiftPx]): the object was not turned and the camera not moved since. See
 * [CaptureState.objectMoved].
 */
internal fun sameSpots(shift: SpotShift, config: CaptureConfig): Boolean =
    shift.matched >= MIN_STILL_SPOTS && shift.matchedShare >= config.settledMatchedShare &&
        shift.medianShiftPx < config.turnedShiftPx

/** True when the spots of [current] stand where those of [reference], the picture of a station, stood. */
internal fun sameSpots(reference: List<Blob>, current: List<Blob>, config: CaptureConfig): Boolean =
    sameSpots(spotShift(reference, current, config.settledSpots, config.settledMatchPx), config)

/**
 * Fewer matched spots tell nothing: the preview analysis sees no garland with fewer than three. A picture of fewer
 * spots is no reference for [CaptureState.objectMoved] either.
 */
internal const val MIN_STILL_SPOTS = 3

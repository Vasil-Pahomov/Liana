package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.ReconstructionInput
import io.github.vasilpahomov.lianamapper.base.model.Reconstructor
import io.github.vasilpahomov.lianamapper.base.model.StationPose
import kotlin.math.max

/**
 * Camera poses and LED positions from the decoded stations.
 *
 * The pipeline: rays levelled by the accelerometer; a two-view start found by a search over the one unknown
 * angle; stations attached one by one through ray coplanarity with everything registered; bundle adjustment;
 * outlier rejection by reprojection, by the wire (neighbours along the wire are at most a pitch apart) and by
 * distance from the axis (mirror images); the canonical frame; positions along the wire for the LEDs that were
 * not triangulated; statistics and guidance. See docs/mapping.md, section 7.
 *
 * Stateless and thread-safe: every call works on its own data. Never throws.
 */
class DefaultReconstructor internal constructor(private val tuning: Tuning) : Reconstructor {

    constructor() : this(Tuning())

    override fun reconstruct(input: ReconstructionInput): Reconstruction =
        try {
            compute(input)
        } catch (e: Exception) {
            // Nothing is known to get here; but a map that cannot be computed must not take the capture down
            // with it. The result says "no model, do not trust this" instead.
            val ledCount = max(0, input.ledCount)
            Reconstruction.empty(
                ledCount,
                input.stations,
                Guidance(
                    listOf(Advice(AdviceKind.MODEL_UNRELIABLE)),
                    complete = false,
                    maxStepDeg = GuidanceBuilder.maxStepDeg(ledCount),
                ),
            )
        }

    /** The reconstruction proper; the tests call it directly so that no failure hides behind the catch above. */
    internal fun compute(input: ReconstructionInput): Reconstruction {
        val ledCount = max(0, input.ledCount)
        val camera = Camera.of(input.intrinsics)
        val stations = Stations.prepare(input.stations, ledCount, camera)
        val m = stations.size

        val seenBy = IntArray(ledCount)
        for (s in stations) for (j in s.led) seenBy[j]++
        // the most LEDs each station shares with a single other one
        val sharedLeds = IntArray(m)
        for (a in 0 until m) for (b in a + 1 until m) {
            var shared = 0
            for (j in stations[a].led) if (stations[b].slot[j] >= 0) shared++
            sharedLeds[a] = max(sharedLeds[a], shared)
            sharedLeds[b] = max(sharedLeds[b], shared)
        }

        val solver = Solver(stations, ledCount, camera.fx, input.options.refineFocal)
        var model: Reconstruction? = null
        if (m >= 2 && solver.start()) {
            solver.attachAll()
            solver.rejectOutliers()
            if (tuning.wireRule) Wire.apply(solver)
            if (tuning.radialFilter) RadialFilter.apply(solver, Frames.of(solver))
            solver.finish()
            model = Finish(solver, camera, input.options.interpolateUnseen, seenBy, sharedLeds).build()
        }
        if (model != null) return model

        val guidance = GuidanceBuilder.withoutModel(
            ledCount = ledCount,
            stationIds = IntArray(m) { stations[it].id },
            sawOverlap = solver.sawOverlap,
            isolated = BooleanArray(m) { sharedLeds[it] < Solver.MIN_SHARED },
        )
        return Reconstruction(
            ledCount = ledCount,
            leds = List(ledCount) { LedPoint(it, null, LedStatus.UNKNOWN, seenBy = seenBy[it]) },
            stations = List(m) { StationPose(stations[it].id, registered = false, observations = stations[it].size, sharedLeds = sharedLeds[it]) },
            axis = null,
            stats = ReconStats(
                ledCount = ledCount,
                seen = seenBy.count { it > 0 },
                unknown = ledCount,
                stationsTotal = m,
                observationsTotal = stations.sumOf { it.size },
                focalInitialPx = camera.fx,
            ),
            guidance = guidance,
        )
    }
}

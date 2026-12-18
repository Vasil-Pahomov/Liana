package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.GUIDANCE_SECTORS
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** Where the map stands and where to shoot from next. */
internal object GuidanceBuilder {
    /** the share of the seen LEDs that must be verified by three views before the map counts as complete */
    private const val COMPLETE_SHARE = 0.9

    /** below this median angle between the views of a LED its depth is poor */
    private const val MIN_PARALLAX_DEG = 20.0
    private const val CANDIDATE_STEP_DEG = 10.0

    /** a station this close in azimuth to one that saw a LED adds no independent view of it */
    private const val MIN_NEW_VIEW_DEG = 10.0

    /** a candidate must be expected to share this many LEDs with the model, or it could not be attached */
    private const val MIN_PREDICTED_SHARED = 15

    /** candidates with at least this share of the largest gain count as equally good */
    private const val NEAR_BEST_GAIN = 0.8
    private const val MIN_HALF_WIDTH_DEG = 30.0
    private const val MAX_HALF_WIDTH_DEG = 90.0
    private const val DEFAULT_HALF_WIDTH_DEG = 75.0

    /**
     * A turned object is not sent farther than this from where it stood for the first registered turned station,
     * either way, degrees (the net turn, corrected for the phone carried to the stations walked to in between). The
     * cable from the controller then twists by less than half a turn, and no station is advised where +180 and -180
     * meet: there the model cannot tell which way round the object went.
     */
    const val MAX_NET_TURN_DEG = 160.0

    /**
     * A turned station whose net turn is beyond this, either way, degrees, is taken to have gone on past 180, to the
     * side of the turned station before it (when that side is nearer). The advice stops at [MAX_NET_TURN_DEG]; a turn
     * the long way back past the start may overshoot it by the user's few degrees and the model's few, and that must
     * not flip the side: only a station past 170 is taken as gone on past 180, one within it stays on its own side.
     */
    private const val SEAM_DEG = 170.0

    /** A small garland gives few shared LEDs per step, so the steps must be shorter. */
    fun maxStepDeg(ledCount: Int): Double = if (ledCount <= 100) 30.0 else 40.0

    /** The step to advise while there is no model to compute one from. */
    fun advisedStepDeg(ledCount: Int): Double = if (ledCount <= 100) 25.0 else 30.0

    /** Canonical azimuth of candidate [c], degrees in (-180, 180]: the first one is 180, not -180. */
    private fun candidateDeg(c: Int): Double = Frames.wrapDeg(-180.0 + CANDIDATE_STEP_DEG * c)

    /**
     * Guidance when nothing could be reconstructed. [sawOverlap]: some pair of stations shares enough LEDs, so
     * what is missing is parallax. [isolated]: stations that share too few LEDs with every other one.
     */
    fun withoutModel(ledCount: Int, stationIds: IntArray, sawOverlap: Boolean, isolated: BooleanArray): Guidance {
        val step = advisedStepDeg(ledCount)
        val advice = ArrayList<Advice>()
        when {
            stationIds.isEmpty() -> advice += Advice(AdviceKind.SHOOT_FIRST_STATION)
            stationIds.size == 1 -> advice += Advice(AdviceKind.SHOOT_SECOND_STATION, degrees = step)
            sawOverlap -> {
                advice += Advice(AdviceKind.MORE_PARALLAX, degrees = step)
                for (i in stationIds.indices) {
                    if (isolated[i]) advice += Advice(AdviceKind.STATION_NOT_REGISTERED, stationId = stationIds[i])
                }
            }
            // nothing ties any two stations together; the first one is the place to come back to
            else -> for (i in 1 until stationIds.size) {
                advice += Advice(AdviceKind.STATION_NOT_REGISTERED, stationId = stationIds[i])
            }
        }
        return Guidance(advice, complete = false, maxStepDeg = maxStepDeg(ledCount))
    }

    fun withModel(
        ledCount: Int,
        leds: List<LedPoint>,
        stationIds: IntArray,
        registered: BooleanArray,
        /** canonical azimuth of the registered stations, by input index */
        azimuthDeg: DoubleArray,
        /** [station][led]: the station contributed to the position of the LED */
        contributes: Array<BooleanArray>,
        warnings: List<ReconWarning>,
        medianParallaxDeg: Double,
        /** LEDs decoded at one station or more */
        seen: Int,
        /** the station was shot by turning the object (CaptureMethod.TURN_OBJECT), by input index */
        turned: BooleanArray = BooleanArray(stationIds.size),
    ): Guidance {
        val m = stationIds.size
        val maxStep = maxStepDeg(ledCount)
        val ledAzimuth = DoubleArray(ledCount) { Double.NaN }
        val verified = BooleanArray(ledCount)
        var verifiedCount = 0
        for (led in leds) {
            val p = led.position ?: continue
            ledAzimuth[led.index] = Frames.azimuthDeg(p.x, p.y)
            verified[led.index] = led.status == LedStatus.MULTI_VIEW
            if (verified[led.index]) verifiedCount++
        }

        val coverage = DoubleArray(GUIDANCE_SECTORS) { Double.NaN }
        val facing = IntArray(GUIDANCE_SECTORS)
        val facingVerified = IntArray(GUIDANCE_SECTORS)
        for (j in 0 until ledCount) {
            if (ledAzimuth[j].isNaN()) continue
            // azimuths are in (-180, 180]: 180 itself is -180, the start of sector 0
            val k = ((ledAzimuth[j] + 180.0) / 10.0).toInt() % GUIDANCE_SECTORS
            facing[k]++
            if (verified[j]) facingVerified[k]++
        }
        for (k in 0 until GUIDANCE_SECTORS) if (facing[k] > 0) coverage[k] = facingVerified[k].toDouble() / facing[k]

        val allRegistered = registered.all { it }
        val complete = allRegistered && warnings.isEmpty() && seen > 0 && verifiedCount >= COMPLETE_SHARE * seen

        // how far round the garland a station sees: measured, because it depends on how dense the tree is
        val spans = ArrayList<Double>()
        var latest = -1
        for (a in 0 until m) {
            if (!registered[a]) continue
            latest = a
            for (j in 0 until ledCount) {
                if (contributes[a][j] && !ledAzimuth[j].isNaN()) spans += abs(Frames.wrapDeg(azimuthDeg[a] - ledAzimuth[j]))
            }
        }
        val halfWidth = if (spans.isEmpty()) {
            DEFAULT_HALF_WIDTH_DEG
        } else {
            val sorted = spans.toDoubleArray()
            LinAlg.percentile(sorted, sorted.size, 90.0).coerceIn(MIN_HALF_WIDTH_DEG, MAX_HALF_WIDTH_DEG)
        }

        // A turned object takes the cable from the controller with it: where it stands is its net turn from where
        // it stood for the first registered turned station, and the short way round can be the way that twists the
        // cable. A registered station walked to after that moved the phone, not the object: the azimuth of no net
        // turn moves with the phone, and the next turned station is taken as shot from a tripod where the walked
        // station before it stood. net() is in (-180, 180]: an azimuth says nothing of how often the object went
        // round. A turned station beyond SEAM_DEG (gone on past 180 on the user's own, or put by the model a
        // little past it) is taken to be on the side of the turned station before it; objectDeg, where the object
        // stands now, may then be beyond 180.
        val turnedObject = latest >= 0 && turned[latest]
        val start = if (turnedObject) (0 until m).first { registered[it] && turned[it] } else -1
        // the azimuth of a station shot from where the phone stands now, the object as it stood at the start
        var reference = if (turnedObject) azimuthDeg[start] else 0.0
        fun net(azimuth: Double): Double = Frames.wrapDeg(azimuth - reference)
        var objectDeg = Double.NaN
        if (turnedObject) {
            var previous = start
            for (a in start..latest) {
                if (!registered[a]) continue
                if (turned[a]) {
                    val deg = net(azimuthDeg[a])
                    val other = deg - 360.0 * sign(deg)
                    val nearer = abs(other - objectDeg) < abs(deg - objectDeg)
                    objectDeg = if (abs(deg) > SEAM_DEG && nearer) other else deg
                } else {
                    // the phone carried round the garland, the object and the cable as they were
                    reference += Frames.wrapDeg(azimuthDeg[a] - azimuthDeg[previous])
                }
                previous = a
            }
        }

        // candidates every 10 degrees: the gain is the number of unverified LEDs the candidate would add a view to
        var inModel = 0
        for (j in 0 until ledCount) if (!ledAzimuth[j].isNaN() && leds[j].usedViews > 0) inModel++
        val needShared = min(MIN_PREDICTED_SHARED, max(Solver.MIN_SHARED, inModel / 4))
        val advised = advisedStepDeg(ledCount)
        val candidates = (360.0 / CANDIDATE_STEP_DEG).toInt()
        val gains = IntArray(candidates)
        val spacing = DoubleArray(candidates)
        var bestGain = 0
        for (c in 0 until candidates) {
            val theta = candidateDeg(c)
            if (turnedObject && abs(net(theta)) > MAX_NET_TURN_DEG) continue
            var nearest = Double.POSITIVE_INFINITY
            for (a in 0 until m) if (registered[a]) nearest = min(nearest, abs(Frames.wrapDeg(theta - azimuthDeg[a])))
            // a station must overlap its neighbours, or it cannot be attached
            if (nearest > maxStep) continue
            var shared = 0
            var gain = 0
            for (j in 0 until ledCount) {
                if (ledAzimuth[j].isNaN() || abs(Frames.wrapDeg(theta - ledAzimuth[j])) >= halfWidth) continue
                if (leds[j].usedViews > 0) shared++
                if (verified[j]) continue
                var fresh = true
                for (a in 0 until m) {
                    if (registered[a] && contributes[a][j] && abs(Frames.wrapDeg(theta - azimuthDeg[a])) < MIN_NEW_VIEW_DEG) {
                        fresh = false
                        break
                    }
                }
                if (fresh) gain++
            }
            if (shared < needShared) continue
            gains[c] = gain
            // the candidates lie on a 10 degree grid and the stations anywhere: within half a grid step of the
            // advised step is a full step (a station 29.9 degrees away must not lose to one 30 degrees away)
            spacing[c] = if (nearest >= advised - CANDIDATE_STEP_DEG / 2.0) advised else nearest
            if (gain > bestGain) bestGain = gain
        }
        // Among the candidates that gain about as much as the best one: a full step from the nearest station
        // first, then the shortest walk from the latest station. Chasing the last LED of gain would send the
        // user to the far side for nothing. A turned object is walked by its net turn: past the start it is a
        // long way back, never the short way on round the circle.
        var recommended = Double.NaN
        var bestSpacing = -1.0
        var bestWalk = Double.POSITIVE_INFINITY
        for (c in 0 until candidates) {
            if (gains[c] == 0 || gains[c] < NEAR_BEST_GAIN * bestGain) continue
            val theta = candidateDeg(c)
            val walk = when {
                latest < 0 -> 0.0
                turnedObject -> abs(net(theta) - objectDeg)
                else -> abs(Frames.wrapDeg(theta - azimuthDeg[latest]))
            }
            if (spacing[c] > bestSpacing || (spacing[c] == bestSpacing && walk < bestWalk)) {
                bestSpacing = spacing[c]
                bestWalk = walk
                recommended = theta
            }
        }

        val advice = ArrayList<Advice>()
        for (a in 0 until m) if (!registered[a]) advice += Advice(AdviceKind.STATION_NOT_REGISTERED, stationId = stationIds[a])
        val leftOut = advice.isNotEmpty()
        if (warnings.isNotEmpty()) advice += Advice(AdviceKind.MODEL_UNRELIABLE)
        if (medianParallaxDeg < MIN_PARALLAX_DEG) advice += Advice(AdviceKind.MORE_PARALLAX, degrees = advised)
        val turn = when {
            recommended.isNaN() || latest < 0 -> Double.NaN
            // not wrapped: the way back past the start may be more than half a turn
            turnedObject -> net(recommended) - objectDeg
            else -> Frames.wrapDeg(recommended - azimuthDeg[latest])
        }
        if (complete) {
            advice += Advice(AdviceKind.COMPLETE)
            if (!turn.isNaN()) advice += Advice(AdviceKind.IMPROVE_ACCURACY, degrees = turn, stationId = stationIds[latest])
        } else if (!leftOut) {
            // with a station left out the way on is between it and the model, not where the gain is largest
            if (!turn.isNaN()) {
                advice += Advice(AdviceKind.MOVE_AROUND, degrees = turn, stationId = stationIds[latest])
            } else if (advice.isEmpty()) {
                advice += Advice(AdviceKind.IMPROVE_ACCURACY)
            }
        }
        return Guidance(
            advice = advice,
            complete = complete,
            sectorCoverage = coverage,
            recommendedAzimuthDeg = if (recommended.isNaN()) null else recommended,
            maxStepDeg = maxStep,
        )
    }
}

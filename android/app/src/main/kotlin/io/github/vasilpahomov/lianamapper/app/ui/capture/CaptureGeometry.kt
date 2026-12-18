package io.github.vasilpahomov.lianamapper.app.ui.capture

import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import kotlin.math.abs
import kotlin.math.floor

/*
 * Pure helpers behind the capture components: where the phone is around the garland, which advice applies and
 * how far the user has walked towards it. Angles are canonical azimuths (Reconstruction): degrees around +Z,
 * counter-clockwise seen from above, the first registered station at -90; a positive turn is a step to the right
 * around the garland, the sense of Advice.degrees and CaptureState.headingChangeDeg.
 */

/** [deg] wrapped to (-180, 180]. NaN and infinities stay as they are. */
fun wrapDeg(deg: Double): Double {
    if (!deg.isFinite()) return deg
    var d = deg % 360.0
    if (d > 180.0) d -= 360.0
    if (d <= -180.0) d += 360.0
    return d
}

/** |[deg]| rounded to the nearest multiple of 5 (halves up): what the user is told to walk. -1 when unknown. */
fun roundDegrees(deg: Double): Int =
    if (!deg.isFinite()) -1 else (floor(abs(deg) / 5.0 + 0.5) * 5.0).toInt()

/**
 * The turn walked since the last station ([CaptureState.headingChangeDeg]); null when unknown, and while the
 * object is turned in front of a phone on a tripod ([CaptureMethod.TURN_OBJECT]): the gyroscope then measures
 * nothing, and there is no "you" around the garland to show.
 */
fun walkedDeg(state: CaptureState): Double? {
    if (state.method == CaptureMethod.TURN_OBJECT) return null
    return state.headingChangeDeg?.takeIf { it.isFinite() }
}

/**
 * The azimuth of every station of [state] that can be placed: the registered ones from the model, the others
 * carried from a neighbour through the turn the gyroscope measured between them (StationSummary.headingChangeDeg).
 * Empty without a model. The model may be the previous one while a new one is computed: stations are matched
 * by id, so a removed station is simply missing.
 */
fun estimateStationAzimuthsDeg(state: CaptureState): Map<Int, Double> {
    val recon = state.reconstruction ?: return emptyMap()
    val known = HashMap<Int, Double>()
    for (pose in recon.stations) {
        val azimuth = pose.azimuthDeg
        if (pose.registered && azimuth != null && azimuth.isFinite()) known[pose.stationId] = azimuth
    }
    if (known.isEmpty()) return emptyMap()
    val records = state.stations
    val n = records.size
    val azimuth = arrayOfNulls<Double>(n)
    for (i in 0 until n) azimuth[i] = known[records[i].summary.stationId]
    // the turn of a summary is measured from the station before it in the list
    for (i in 1 until n) {
        if (azimuth[i] != null) continue
        val before = azimuth[i - 1] ?: continue
        val turn = records[i].summary.headingChangeDeg ?: continue
        azimuth[i] = wrapDeg(before + turn)
    }
    for (i in n - 2 downTo 0) {
        if (azimuth[i] != null) continue
        val after = azimuth[i + 1] ?: continue
        val turn = records[i + 1].summary.headingChangeDeg ?: continue
        azimuth[i] = wrapDeg(after - turn)
    }
    val result = LinkedHashMap<Int, Double>()
    for (i in 0 until n) azimuth[i]?.let { result[records[i].summary.stationId] = it }
    return result
}

/**
 * Where the phone is now, canonical azimuth in (-180, 180]: the azimuth of the last station plus the turn walked
 * since it ([CaptureState.headingChangeDeg] is measured from the last station of the list). That station is
 * normally registered; when it is not, its azimuth is carried from the last registered one through the turns
 * measured between them. Null without a gyroscope reading ([walkedDeg]), a model or a way to place the last
 * station.
 */
fun estimateCurrentAzimuthDeg(state: CaptureState): Double? {
    val walked = walkedDeg(state) ?: return null
    val last = state.stations.lastOrNull() ?: return null
    val base = estimateStationAzimuthsDeg(state)[last.summary.stationId] ?: return null
    return wrapDeg(base + walked)
}

/**
 * The step to advise while there is no model to compute one from: the rule of the reconstruction's guidance
 * (shorter steps for a small garland, which gives fewer shared LEDs per step), repeated here because the model
 * that carries it may not exist yet.
 */
fun advisedStepDeg(ledCount: Int): Double = if (ledCount <= 100) 25.0 else 30.0

/** The advice that applies to [state], most important first; never empty. */
fun currentAdvice(state: CaptureState): List<Advice> {
    val guidance = state.reconstruction?.guidance
    if (guidance != null && guidance.advice.isNotEmpty()) return guidance.advice
    return listOf(staticAdvice(state))
}

/** What to do before a model exists (none shot, the first one being computed, or the computation failed). */
fun staticAdvice(state: CaptureState): Advice {
    val ledCount = state.sessionLedCount.takeIf { it > 0 } ?: state.params?.ledCount ?: state.device?.ledCount ?: 0
    val step = advisedStepDeg(ledCount)
    return when (state.stations.size) {
        0 -> Advice(AdviceKind.SHOOT_FIRST_STATION)
        1 -> Advice(AdviceKind.SHOOT_SECOND_STATION, degrees = step)
        else -> {
            // keep walking the way the user has been going
            val last = state.stations.last().summary
            val sense = if ((last.headingChangeDeg ?: 0.0) < 0.0) -1.0 else 1.0
            Advice(AdviceKind.MOVE_AROUND, degrees = sense * step, stationId = last.stationId)
        }
    }
}

/** How far the user has walked since the last station ([walkedDeg]) against the advised turn ([targetDeg], signed). */
data class WalkProgress(val walkedDeg: Double, val targetDeg: Double) {
    /** what is left to walk in the advised direction; negative when the user went past it */
    val remainingDeg: Double get() = abs(targetDeg) - walkedDeg * sense

    /** degrees walked in the advised direction; negative when going the other way */
    val alongDeg: Double get() = walkedDeg * sense

    private val sense: Double get() = if (targetDeg < 0.0) -1.0 else 1.0

    val wrongWay: Boolean get() = alongDeg < -WRONG_WAY_DEG
    val arrived: Boolean get() = !wrongWay && abs(remainingDeg) <= ARRIVED_DEG
    val tooFar: Boolean get() = !wrongWay && remainingDeg < -ARRIVED_DEG

    companion object {
        /** closer to the advised point than this counts as there: the gyroscope and the advice are both rough */
        const val ARRIVED_DEG = 5.0

        /** a turn this large against the advice is not a wobble of the hand */
        const val WRONG_WAY_DEG = 10.0
    }
}

/** The advice that sends the user walking, and so has a [WalkProgress]. */
internal val WALK_KINDS = setOf(
    AdviceKind.SHOOT_SECOND_STATION, AdviceKind.MOVE_AROUND, AdviceKind.MORE_PARALLAX, AdviceKind.IMPROVE_ACCURACY,
)

/**
 * The walked turn against the advised one, when both are known and measured from the same station: the
 * gyroscope counts from the last station of the list, the advice of a model from the latest registered station
 * ([Advice.stationId]). Null while not aiming, while the model is being recomputed (its advice is stale) and
 * without a walked turn ([walkedDeg]: none while the object is turned instead). The advised turn is taken the
 * shorter way round, as [CaptureTexts.advice] tells it for a walk: after a turned station the model may count
 * more than half a turn.
 */
fun walkProgress(state: CaptureState): WalkProgress? {
    if (state.phase != CapturePhase.Aiming || state.reconstructing) return null
    val walked = walkedDeg(state) ?: return null
    val last = state.stations.lastOrNull()?.summary ?: return null
    val advice = currentAdvice(state).firstOrNull { it.kind in WALK_KINDS && it.degrees.isFinite() } ?: return null
    val degrees = wrapDeg(advice.degrees)
    val target = when (advice.kind) {
        AdviceKind.MOVE_AROUND, AdviceKind.IMPROVE_ACCURACY ->
            if (advice.stationId == last.stationId) degrees else return null
        AdviceKind.SHOOT_SECOND_STATION -> if (state.stations.size == 1) degrees else return null
        // "further the same way": the direction is the one already walked
        AdviceKind.MORE_PARALLAX -> if (walked < 0.0) -abs(degrees) else abs(degrees)
        else -> return null
    }
    if (abs(target) < 1.0) return null
    return WalkProgress(walked, target)
}

package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.annotation.StringRes
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.AimHint
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
import io.github.vasilpahomov.lianamapper.base.model.StationDiagnostics
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.capture.CaptureNotice
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.InterruptReason
import io.github.vasilpahomov.lianamapper.capture.StationRejection
import io.github.vasilpahomov.lianamapper.capture.StationResult
import io.github.vasilpahomov.lianamapper.capture.StationSummary
import kotlin.math.roundToInt

/** How the guidance card colours its headline. */
enum class GuidanceTone {
    /** something stopped the session: the user has to act (reconnect, resume, start over) */
    PROBLEM,

    /** the app is busy (connecting, adjusting, shooting): nothing to do but wait */
    WAIT,

    /** the user should do something: aim, move, shoot */
    ACTION,

    /** the map is complete */
    DONE,
}

/** The one instruction for now and the small lines under it. */
data class GuidanceTexts(val headline: UiText, val tone: GuidanceTone, val details: List<UiText> = emptyList())

/**
 * Why the screen cannot give the session a camera, which the session itself does not know: it only stands by
 * without one. [text] says what to do; [failed]: the camera broke down (else something the user is asked for,
 * such as the permission).
 */
data class CameraIssue(val text: UiText, val failed: Boolean)

/**
 * The words of the capture screen. Every text says what to do, not what went wrong inside; the typed states of
 * :capture and :base are turned into text only here.
 *
 * Station ids start at 0 in the session; the user sees them counted from 1 ([stationNumber]).
 */
object CaptureTexts {
    /** Preview hints that the automatic level is still dealing with while it has not settled. */
    private val LEVEL_HINTS = setOf(AimHint.NO_LEDS_VISIBLE, AimHint.FEW_LEDS_VISIBLE, AimHint.TOO_BRIGHT, AimHint.TOO_DIM)

    /** The advice that sends a turned object to a new position: the walk to a new view, and the gap to fill. */
    private val TURN_KINDS = WALK_KINDS + AdviceKind.STATION_NOT_REGISTERED

    /** The number the user sees for the station with [id]. */
    fun stationNumber(id: Int): Int = id + 1

    fun phase(phase: CapturePhase): UiText = UiText.Res(
        when (phase) {
            CapturePhase.Idle -> R.string.capture_phase_idle
            CapturePhase.Connecting -> R.string.capture_phase_connecting
            CapturePhase.Standby -> R.string.capture_phase_standby
            CapturePhase.Aiming -> R.string.capture_phase_aiming
            CapturePhase.Capturing -> R.string.capture_phase_capturing
            is CapturePhase.Interrupted ->
                if (phase.reason == InterruptReason.PAUSED) R.string.capture_phase_paused else R.string.capture_phase_interrupted
            is CapturePhase.Failed -> R.string.capture_phase_failed
        },
    )

    /** The one most important instruction right now. */
    fun headline(state: CaptureState): UiText = guidance(state).headline

    /**
     * The headline with its tone and the small lines under it. Priority of the headline: a failure or an
     * interruption (with what to do), connecting, shooting (with the progress), a changed LED count, a complete
     * map, the camera, the aim hints, waiting for the level and the timing, for a turned object to stop swaying,
     * a model being computed, and then the first advice of the model (or the advice for a session without one),
     * worded for the capture method of the moment ([CaptureState.method]).
     *
     * Two lines go by the stations rather than by the method of the moment: a complete map of a session with a
     * station shot by turning the object ([anyStationTurned]) ends with the reminder to turn the object back to
     * where it stood for the front station; and before the first station the instruction to put the phone on a
     * tripod keeps the headline, with the wait for a still picture under it. Once the picture of a turned object
     * has moved and come to rest again ([CaptureState.objectMoved], [CaptureState.objectSettled]), the headline
     * says it may be shot, with the advice under it as the reminder of how far to turn.
     *
     * [cameraIssue]: what keeps the screen from attaching the camera. A session standing by without a camera
     * would otherwise say "waiting for the camera", with a spinner, while the camera has failed or the
     * permission is missing and only the user can change that.
     */
    fun guidance(state: CaptureState, cameraIssue: CameraIssue? = null): GuidanceTexts {
        when (val phase = state.phase) {
            is CapturePhase.Failed -> return GuidanceTexts(linkFailure(phase.failure, phase.detail), GuidanceTone.PROBLEM)
            is CapturePhase.Interrupted -> {
                val details = if (phase.stationDropped) listOf(UiText.Res(R.string.capture_station_dropped)) else emptyList()
                // a pause the user asked for is not a problem: nothing went wrong, and nothing was lost
                val asked = phase.reason == InterruptReason.PAUSED && !phase.stationDropped
                return GuidanceTexts(interruption(phase), if (asked) GuidanceTone.ACTION else GuidanceTone.PROBLEM, details)
            }
            CapturePhase.Idle -> return GuidanceTexts(UiText.Res(R.string.capture_headline_idle), GuidanceTone.ACTION)
            CapturePhase.Connecting -> return GuidanceTexts(UiText.Res(R.string.capture_headline_connecting), GuidanceTone.WAIT)
            CapturePhase.Capturing -> return GuidanceTexts(capturing(state), GuidanceTone.WAIT)
            CapturePhase.Standby, CapturePhase.Aiming -> Unit
        }
        ledCountChanged(state)?.let { return GuidanceTexts(it, GuidanceTone.PROBLEM) }

        val method = state.method
        val advice = currentAdvice(state)
        val first = advice.first()
        val hints = actionableHints(state)
        val hint = hints.firstOrNull()
        val complete = first.kind == AdviceKind.COMPLETE && !state.reconstructing
        var hintInHeadline = false
        var adviceInHeadline = false
        val headline: UiText
        val tone: GuidanceTone
        when {
            // a complete map makes aiming optional: "open it" is the thing to say, whatever the camera sees
            complete -> {
                headline = advice(first, method)
                tone = GuidanceTone.DONE
                adviceInHeadline = true
            }
            state.phase == CapturePhase.Standby && state.shownPattern == null && !state.cameraAttached && cameraIssue != null -> {
                headline = cameraIssue.text
                tone = if (cameraIssue.failed) GuidanceTone.PROBLEM else GuidanceTone.ACTION
            }
            state.phase == CapturePhase.Standby -> {
                headline = UiText.Res(
                    if (state.shownPattern != null) R.string.capture_headline_pattern else R.string.capture_headline_no_camera,
                )
                tone = GuidanceTone.WAIT
            }
            state.preview == null -> {
                headline = UiText.Res(R.string.capture_headline_point)
                tone = GuidanceTone.ACTION
            }
            hint != null -> {
                headline = aimHint(hint)
                tone = GuidanceTone.ACTION
                hintInHeadline = true
            }
            !state.levelSettled -> {
                headline = UiText.Res(R.string.capture_headline_adjusting)
                tone = GuidanceTone.WAIT
            }
            !state.link.timingCalibrated -> {
                headline = UiText.Res(R.string.capture_headline_syncing)
                tone = GuidanceTone.WAIT
            }
            // A turned object sways for a while: the shutter waits until its LEDs stay put (readyToCapture). Before
            // the first station the phone may still be in the hand: putting it on a tripod keeps the headline.
            method == CaptureMethod.TURN_OBJECT && !state.objectSettled && state.stations.isNotEmpty() -> {
                headline = UiText.Res(R.string.capture_headline_swaying)
                tone = GuidanceTone.WAIT
            }
            // the advice of the previous model is stale: it was computed without the station just shot
            state.reconstructing -> {
                headline = UiText.Res(R.string.capture_headline_updating)
                tone = GuidanceTone.WAIT
            }
            else -> {
                headline = advice(first, method)
                tone = GuidanceTone.ACTION
                adviceInHeadline = true
            }
        }

        // Arrived where the advice sends the user: "walk 75° to the right" over "about there" would contradict
        // itself, so the arrival takes the headline (the walk line under it would only repeat it).
        val progress = walkProgress(state)
        val arrived = adviceInHeadline && tone == GuidanceTone.ACTION && first.kind in WALK_KINDS &&
            progress != null && progress.arrived
        // Nothing measures the turn of an object, but the picture moved during this aim and is still again: most
        // likely the object was turned and has stopped swaying. A hand in the picture moves it too, so the headline
        // only says the shutter may go, and the advice stays under it as the reminder of how far to turn.
        val turnDone = adviceInHeadline && tone == GuidanceTone.ACTION && method == CaptureMethod.TURN_OBJECT &&
            first.kind in TURN_KINDS && state.objectSettled && state.objectMoved

        val details = ArrayList<UiText>()
        if (turnDone) details += advice(first, method)
        (state.lastStation as? StationResult.Rejected)?.let { rejected(it) }?.let { details += it }
        lastStationDuplicate(state)?.let { details += it }
        if (!arrived) progress?.let { details += walk(it) }
        if (!state.reconstructing) {
            if (adviceInHeadline) {
                advice.getOrNull(1)?.let { details += advice(it, method) }
            } else {
                details += UiText.Res(R.string.capture_next, listOf(advice(first, method)))
            }
        }
        // The front of the map is the side that faced the phone at the front station. The object goes back there at
        // the end, not before the optional station of the advice above, which counts from where it stands now.
        if (complete) returnToFront(state)?.let { details += it }
        // the instruction to put the phone on a tripod has the headline; the shutter still waits for a still picture
        val firstOnTripod = method == CaptureMethod.TURN_OBJECT && state.stations.isEmpty()
        if (adviceInHeadline && firstOnTripod && !state.objectSettled) {
            details += UiText.Res(R.string.capture_headline_swaying)
        }
        for (h in hints) if (!(hintInHeadline && h == hint)) details += aimHint(h)
        val shown = when {
            arrived -> UiText.Res(R.string.capture_walk_arrived)
            turnDone -> UiText.Res(R.string.capture_turn_done)
            else -> headline
        }
        return GuidanceTexts(shown, tone, details)
    }

    /**
     * The reminder of a complete map to turn the object back to where it stood for the front station, when some
     * station was shot by turning it ([anyStationTurned]), whatever the method of the moment; null otherwise. The
     * front station is the first one the model registered (the canonical frame puts it at the front), and at a
     * complete map every station is registered: the first of the list.
     */
    private fun returnToFront(state: CaptureState): UiText? {
        if (!anyStationTurned(state)) return null
        val registered = registeredStationIds(state)
        val front = state.stations.firstOrNull { it.summary.stationId in registered } ?: state.stations.first()
        return UiText.Res(R.string.capture_turn_return_front, listOf(stationNumber(front.summary.stationId)))
    }

    /**
     * The aim hints of the last preview worth telling, most important first. While the level is still moving,
     * the hints it is about to fix (no LEDs, few LEDs, too bright, too faint) are left out: they are the start of
     * the automatic adjustment, not something for the user to do.
     */
    fun actionableHints(state: CaptureState): List<AimHint> {
        val hints = state.preview?.hints ?: return emptyList()
        return hints.filter { it != AimHint.LOOKS_GOOD && (state.levelSettled || it !in LEVEL_HINTS) }.distinct()
    }

    private fun capturing(state: CaptureState): UiText {
        val progress = state.progress
        return if (progress != null && progress.framesTotal > 0) {
            UiText.Res(R.string.capture_headline_capturing_progress, listOf(progress.framesDone, progress.framesTotal))
        } else {
            UiText.Res(R.string.capture_headline_capturing)
        }
    }

    /** Stations shot with another LED count cannot be continued: every new station would be rejected. */
    private fun ledCountChanged(state: CaptureState): UiText? {
        val actual = state.params?.ledCount ?: return null
        val expected = state.sessionLedCount
        if (expected == 0 || state.stations.isEmpty() || actual == expected) return null
        return UiText.Res(R.string.capture_headline_led_count, listOf(expected, actual))
    }

    /**
     * The station just added nearly repeats an earlier view ([StationSummary.duplicateOf]): the object or the phone
     * is back where an earlier station was shot. Read from the list, which is summarised again when a station is
     * removed; null when it is not there.
     */
    private fun lastStationDuplicate(state: CaptureState): UiText? {
        val added = state.lastStation as? StationResult.Added ?: return null
        val record = state.stations.lastOrNull { it.summary.stationId == added.summary.stationId } ?: return null
        val earlier = record.summary.duplicateOf ?: return null
        return duplicate(earlier, record.capture.meta.method)
    }

    fun interruption(phase: CapturePhase.Interrupted): UiText = UiText.Res(
        when (phase.reason) {
            InterruptReason.PLAYER -> R.string.capture_interrupted_player
            InterruptReason.WATCHDOG -> R.string.capture_interrupted_watchdog
            InterruptReason.PREEMPTED -> R.string.capture_interrupted_preempted
            InterruptReason.SETTINGS -> R.string.capture_interrupted_settings
            InterruptReason.DISCONNECTED ->
                if (phase.possibleBrownOut) R.string.capture_interrupted_brown_out else R.string.capture_interrupted_disconnected
            InterruptReason.PAUSED -> R.string.capture_interrupted_paused
            InterruptReason.OTHER -> R.string.capture_interrupted_other
        },
    )

    /**
     * [advice] with its turn rounded to 5 degrees; a positive turn is to the right (counter-clockwise from above).
     * With [CaptureMethod.TURN_OBJECT] the phone stays and the object is turned instead: see [turnAdvice].
     */
    fun advice(advice: Advice, method: CaptureMethod = CaptureMethod.WALK_AROUND): UiText {
        if (method == CaptureMethod.TURN_OBJECT) return turnAdvice(advice)
        // After a turned station the model counts the net turn of the object, which may be more than half a turn
        // (see turnAdvice). Walking, the shorter way round reaches the same view.
        val degrees = wrapDeg(advice.degrees)
        val rounded = roundDegrees(degrees)
        val right = degrees > 0.0
        return when (advice.kind) {
            AdviceKind.SHOOT_FIRST_STATION -> UiText.Res(R.string.capture_advice_first)
            AdviceKind.SHOOT_SECOND_STATION ->
                if (rounded <= 0) {
                    UiText.Res(R.string.capture_advice_second)
                } else {
                    turn(if (right) R.string.capture_advice_second_right else R.string.capture_advice_second_left, rounded)
                }
            AdviceKind.MOVE_AROUND -> when {
                rounded < 0 -> UiText.Res(R.string.capture_advice_move)
                rounded == 0 -> UiText.Res(R.string.capture_advice_move_here)
                else -> turn(if (right) R.string.capture_advice_move_right else R.string.capture_advice_move_left, rounded)
            }
            // the model knows the stations are too close, not which way the user has been walking
            AdviceKind.MORE_PARALLAX ->
                if (rounded <= 0) UiText.Res(R.string.capture_advice_parallax) else turn(R.string.capture_advice_parallax_degrees, rounded)
            AdviceKind.STATION_NOT_REGISTERED ->
                if (advice.stationId < 0) {
                    UiText.Res(R.string.capture_advice_not_registered_any)
                } else {
                    UiText.Res(R.string.capture_advice_not_registered, listOf(stationNumber(advice.stationId)))
                }
            AdviceKind.MODEL_UNRELIABLE -> UiText.Res(R.string.capture_advice_unreliable)
            AdviceKind.COMPLETE -> UiText.Res(R.string.capture_advice_complete)
            AdviceKind.IMPROVE_ACCURACY ->
                if (rounded <= 0) {
                    UiText.Res(R.string.capture_advice_improve)
                } else {
                    turn(if (right) R.string.capture_advice_improve_right else R.string.capture_advice_improve_left, rounded)
                }
        }
    }

    /**
     * [advice] for a phone on a tripod and an object turned between stations. The camera going to the right around
     * the object (a positive turn) is the object turned clockwise seen from above by as much: its side facing the
     * phone goes to the left.
     *
     * After a turned station the model counts the net turn of the object, so that its cable twists by half a turn
     * at most: a turn may then be more than half a turn, back past where the object started ("about 210 degrees
     * anticlockwise"), and it is told as it is. A complete map is told as for a walk; the reminder to turn the
     * object back comes under it (see [guidance]).
     */
    private fun turnAdvice(advice: Advice): UiText {
        val rounded = roundDegrees(advice.degrees)
        val clockwise = advice.degrees > 0.0
        return when (advice.kind) {
            AdviceKind.SHOOT_FIRST_STATION -> UiText.Res(R.string.capture_advice_turn_first)
            AdviceKind.SHOOT_SECOND_STATION -> when {
                rounded <= 0 -> UiText.Res(R.string.capture_advice_turn_second)
                clockwise -> turn(R.string.capture_advice_turn_second_cw, rounded)
                else -> turn(R.string.capture_advice_turn_second_ccw, rounded)
            }
            AdviceKind.MOVE_AROUND -> when {
                rounded < 0 -> UiText.Res(R.string.capture_advice_turn_move)
                rounded == 0 -> UiText.Res(R.string.capture_advice_turn_move_here)
                clockwise -> turn(R.string.capture_advice_turn_move_cw, rounded)
                else -> turn(R.string.capture_advice_turn_move_ccw, rounded)
            }
            AdviceKind.MORE_PARALLAX ->
                if (rounded <= 0) {
                    UiText.Res(R.string.capture_advice_turn_parallax)
                } else {
                    turn(R.string.capture_advice_turn_parallax_degrees, rounded)
                }
            AdviceKind.STATION_NOT_REGISTERED ->
                if (advice.stationId < 0) {
                    UiText.Res(R.string.capture_advice_turn_not_registered_any)
                } else {
                    UiText.Res(R.string.capture_advice_turn_not_registered, listOf(stationNumber(advice.stationId)))
                }
            AdviceKind.MODEL_UNRELIABLE -> UiText.Res(R.string.capture_advice_turn_unreliable)
            AdviceKind.COMPLETE -> UiText.Res(R.string.capture_advice_complete)
            // counted from where the object stands now, the latest station: it goes back to the front only at the end
            AdviceKind.IMPROVE_ACCURACY -> when {
                rounded <= 0 -> UiText.Res(R.string.capture_advice_improve)
                clockwise -> turn(R.string.capture_advice_turn_improve_cw, rounded)
                else -> turn(R.string.capture_advice_turn_improve_ccw, rounded)
            }
        }
    }

    private fun turn(id: Int, degrees: Int): UiText = UiText.Res(id, listOf(degrees))

    fun aimHint(hint: AimHint): UiText = UiText.Res(
        when (hint) {
            AimHint.NO_LEDS_VISIBLE -> R.string.capture_hint_no_leds
            AimHint.FEW_LEDS_VISIBLE -> R.string.capture_hint_few_leds
            AimHint.DIM_THE_ROOM -> R.string.capture_hint_dim_room
            AimHint.STRAY_LIGHT -> R.string.capture_hint_stray_light
            AimHint.TOO_BRIGHT -> R.string.capture_hint_too_bright
            AimHint.TOO_DIM -> R.string.capture_hint_too_dim
            AimHint.STEP_BACK -> R.string.capture_hint_step_back
            AimHint.COME_CLOSER -> R.string.capture_hint_come_closer
            AimHint.LOOKS_GOOD -> R.string.capture_hint_looks_good
        },
    )

    /**
     * What to do about [problem], as a sentence. A moved camera is told by [method] and [motion], how the station
     * was shot ([StationResult.method], [StationResult.motion]): with the object turned in front of the phone, the
     * object was still swaying or the tripod was touched; on a tripod the tripod was knocked; held steadily, the
     * loosest setting is one way out; held freely, only a steadier hold is. Too few LEDs is told with the counts
     * of the decoder when its [diagnostics] have them: how many were recognised, how many were needed and how many
     * bright spots the frame had (far more spots than LEDs is the garland's light on the branches).
     */
    fun problem(
        problem: StationProblem,
        motion: MotionTolerance = MotionTolerance.STEADY,
        method: CaptureMethod = CaptureMethod.WALK_AROUND,
        diagnostics: StationDiagnostics? = null,
    ): UiText {
        if (problem == StationProblem.TOO_FEW_LEDS && diagnostics != null && diagnostics.ledsNeeded > 0) {
            val decoded = diagnostics.ledsDecoded
            return UiText.Plural(
                R.plurals.capture_problem_too_few_counts,
                decoded,
                listOf(decoded, diagnostics.ledsNeeded, diagnostics.peaksInReference),
            )
        }
        return problemText(problem, motion, method)
    }

    private fun problemText(problem: StationProblem, motion: MotionTolerance, method: CaptureMethod): UiText = UiText.Res(
        when (problem) {
            StationProblem.NO_LEDS_FOUND -> R.string.capture_problem_no_leds
            StationProblem.TOO_FEW_LEDS -> R.string.capture_problem_too_few
            StationProblem.CAMERA_MOVED -> if (method == CaptureMethod.TURN_OBJECT) {
                R.string.capture_problem_moved_turn
            } else {
                when (motion) {
                    MotionTolerance.TRIPOD -> R.string.capture_problem_moved_tripod
                    MotionTolerance.STEADY -> R.string.capture_problem_moved
                    MotionTolerance.HANDHELD -> R.string.capture_problem_moved_handheld
                }
            }
            StationProblem.FRAME_TIMING -> R.string.capture_problem_timing
            StationProblem.BRIGHT_BACKGROUND -> R.string.capture_problem_bright_background
            StationProblem.OVEREXPOSED -> R.string.capture_problem_overexposed
            StationProblem.UNDEREXPOSED -> R.string.capture_problem_underexposed
            StationProblem.OUT_OF_FRAME -> R.string.capture_problem_out_of_frame
            StationProblem.REFLECTIONS -> R.string.capture_problem_reflections
        },
    )

    /** [problem] in two or three words, for the list of stations; [method]: how the station was shot. */
    fun problemShort(problem: StationProblem, method: CaptureMethod = CaptureMethod.WALK_AROUND): UiText = UiText.Res(
        when (problem) {
            StationProblem.NO_LEDS_FOUND -> R.string.capture_problem_short_no_leds
            StationProblem.TOO_FEW_LEDS -> R.string.capture_problem_short_too_few
            StationProblem.CAMERA_MOVED -> when (method) {
                CaptureMethod.WALK_AROUND -> R.string.capture_problem_short_moved
                CaptureMethod.TURN_OBJECT -> R.string.capture_problem_short_moved_turn
            }
            StationProblem.FRAME_TIMING -> R.string.capture_problem_short_timing
            StationProblem.BRIGHT_BACKGROUND -> R.string.capture_problem_short_bright_background
            StationProblem.OVEREXPOSED -> R.string.capture_problem_short_overexposed
            StationProblem.UNDEREXPOSED -> R.string.capture_problem_short_underexposed
            StationProblem.OUT_OF_FRAME -> R.string.capture_problem_short_out_of_frame
            StationProblem.REFLECTIONS -> R.string.capture_problem_short_reflections
        },
    )

    fun rejection(rejection: StationRejection): UiText = UiText.Res(
        when (rejection) {
            StationRejection.ABORTED -> R.string.capture_rejection_aborted
            StationRejection.UNUSABLE -> R.string.capture_rejection_unusable
            StationRejection.CAMERA_CHANGED -> R.string.capture_rejection_camera_changed
            StationRejection.LED_COUNT_CHANGED -> R.string.capture_rejection_led_count
            StationRejection.LINK_TIMEOUT -> R.string.capture_rejection_link_timeout
            StationRejection.MAPPING_ENDED -> R.string.capture_rejection_mapping_ended
            StationRejection.DISCONNECTED -> R.string.capture_rejection_disconnected
            StationRejection.CAMERA_STALLED -> R.string.capture_rejection_camera_stalled
            StationRejection.CANCELLED -> R.string.capture_rejection_cancelled
            StationRejection.INTERNAL_ERROR -> R.string.capture_rejection_internal
        },
    )

    /**
     * What to do about [warning]. [objectTurned]: some station the model registered was shot by turning the object
     * ([registeredStationTurned]); a disagreeing "up" is then the axis the object was turned about, not the hold of
     * the phone, and only removing the stations shot on the tilted stand clears it.
     */
    fun warning(warning: ReconWarning, objectTurned: Boolean = false): UiText = UiText.Res(
        when (warning) {
            ReconWarning.HIGH_RESIDUAL -> R.string.capture_warning_high_residual
            ReconWarning.MANY_REJECTED -> R.string.capture_warning_many_rejected
            ReconWarning.WEAK_STATION -> R.string.capture_warning_weak_station
            ReconWarning.GRAVITY_INCONSISTENT ->
                if (objectTurned) R.string.capture_warning_gravity_turn else R.string.capture_warning_gravity
        },
    )

    /**
     * Some station of [state] the model ([CaptureState.reconstruction]) registered was shot by turning the object
     * in front of the phone (StationMeta.method): the test of the reconstruction for the looser limit on the
     * spread of "up" (mapping.md 7, p. 7), which words [warning]. False without a model.
     */
    fun registeredStationTurned(state: CaptureState): Boolean {
        val registered = registeredStationIds(state)
        return state.stations.any {
            it.capture.meta.method == CaptureMethod.TURN_OBJECT && it.summary.stationId in registered
        }
    }

    /**
     * Some station of [state] was shot by turning the object in front of the phone (StationMeta.method), whether
     * or not the model registered it: the object may stand turned from where it was for the front station.
     */
    fun anyStationTurned(state: CaptureState): Boolean =
        state.stations.any { it.capture.meta.method == CaptureMethod.TURN_OBJECT }

    /** The ids of the stations the model of [state] registered; empty without a model. */
    private fun registeredStationIds(state: CaptureState): Set<Int> =
        state.reconstruction?.stations?.filter { it.registered }?.mapTo(HashSet<Int>()) { it.stationId }.orEmpty()

    /** [detail] matters only for REFUSED, where the unit names its reason ("ota", "nostrip", "dark"). */
    fun linkFailure(failure: LinkFailure, detail: String): UiText = UiText.Res(
        when (failure) {
            LinkFailure.UNREACHABLE -> R.string.capture_failure_unreachable
            LinkFailure.NOT_A_UNIT -> R.string.capture_failure_not_a_unit
            LinkFailure.REFUSED -> when (detail.trim().lowercase()) {
                "ota" -> R.string.capture_failure_refused_ota
                "nostrip" -> R.string.capture_failure_refused_no_strip
                "dark" -> R.string.capture_failure_refused_dark
                else -> R.string.capture_failure_refused
            }
            LinkFailure.TIMEOUT -> R.string.capture_failure_timeout
            LinkFailure.MAPPING_ENDED -> R.string.capture_failure_mapping_ended
            LinkFailure.NO_ROOM -> R.string.capture_failure_no_room
            LinkFailure.PROTOCOL -> R.string.capture_failure_protocol
        },
    )

    /** The snackbar for [notice]; null: nothing worth one. */
    fun notice(notice: CaptureNotice): UiText? = when (notice) {
        is CaptureNotice.StationFinished -> stationResult(notice.result)
        is CaptureNotice.PossibleBrownOut -> UiText.Res(
            R.string.capture_notice_brown_out,
            listOf(notice.level, notice.estimatedCurrentA, notice.suggestedLevel),
        )
        CaptureNotice.LinkTimeout -> UiText.Res(R.string.capture_notice_link_timeout)
        CaptureNotice.CameraStalled -> UiText.Res(R.string.capture_notice_camera_stalled)
        is CaptureNotice.CameraError -> UiText.Res(R.string.capture_notice_camera_error)
        is CaptureNotice.ExposureStepped -> when {
            notice.direction > 0 -> UiText.Res(R.string.capture_notice_exposure_up)
            notice.direction < 0 -> UiText.Res(R.string.capture_notice_exposure_down)
            else -> null
        }
        is CaptureNotice.ReconstructionFailed -> UiText.Res(R.string.capture_notice_reconstruction_failed)
        is CaptureNotice.LedCountChanged -> UiText.Res(R.string.capture_notice_led_count, listOf(notice.expected, notice.actual))
        is CaptureNotice.InternalError -> UiText.Res(R.string.capture_notice_internal)
    }

    /**
     * How a station ended, for the snackbar and the guidance card; null for a cancelled one (the user did it).
     * Worded by how the station was shot, see [problem]: walking around with steady hands when that is not known.
     */
    fun stationResult(result: StationResult): UiText? = when (result) {
        is StationResult.Added ->
            added(result.summary, result.motion ?: MotionTolerance.STEADY, result.method ?: CaptureMethod.WALK_AROUND)
        is StationResult.Rejected -> rejected(result)
    }

    /**
     * The note on a station that shows nearly the same view as station [earlierId] ([StationSummary.duplicateOf]):
     * shot by [method] TURN_OBJECT, the object is to be turned to a position not shot yet; walking around, the
     * phone is to go to one side.
     */
    fun duplicate(earlierId: Int, method: CaptureMethod): UiText = UiText.Res(
        when (method) {
            CaptureMethod.WALK_AROUND -> R.string.capture_duplicate_walk
            CaptureMethod.TURN_OBJECT -> R.string.capture_duplicate_turn
        },
        listOf(stationNumber(earlierId)),
    )

    private fun added(summary: StationSummary, motion: MotionTolerance, method: CaptureMethod): UiText {
        val text = UiText.Plural(
            R.plurals.capture_notice_added,
            summary.newLeds,
            listOf(stationNumber(summary.stationId), summary.newLeds, summary.sharedWithEarlier),
        )
        // usable, but something to do better next time. A repeated view adds nothing, so it comes first, then the
        // decoder's own complaint. The sway of the accelerometer is only advice: the decoder took the frames, so it
        // is not told as a moved camera.
        val advice = summary.duplicateOf?.let { duplicate(it, method) }
            ?: summary.problems.firstOrNull()?.let { problem(it, motion, method) }
            ?: if (summary.phoneMoved) shaken(method) else null
        return if (advice == null) text else UiText.Res(R.string.capture_two_sentences, listOf(text, advice))
    }

    /** The accelerometer swayed during a station: the phone in the hand, or the tripod of a turned object. */
    private fun shaken(method: CaptureMethod): UiText = UiText.Res(
        when (method) {
            CaptureMethod.WALK_AROUND -> R.string.capture_problem_shaken
            CaptureMethod.TURN_OBJECT -> R.string.capture_problem_shaken_tripod
        },
    )

    private fun rejected(result: StationResult.Rejected): UiText? {
        if (result.reason == StationRejection.CANCELLED) return null
        val motion = result.motion ?: MotionTolerance.STEADY
        val method = result.method ?: CaptureMethod.WALK_AROUND
        val problem = result.problems.firstOrNull()
        // for a station the decoder gave up on, its complaint says more than the verdict
        val why = if (problem != null && (result.reason == StationRejection.UNUSABLE || result.reason == StationRejection.ABORTED)) {
            problem(problem, motion, method, result.diagnostics)
        } else {
            rejection(result.reason)
        }
        return UiText.Res(R.string.capture_notice_rejected, listOf(why))
    }

    /** The walked turn against the advised one ("walked 18 of ~35 degrees", "too far", "wrong way"). */
    fun walk(progress: WalkProgress): UiText = when {
        progress.wrongWay ->
            UiText.Res(if (progress.targetDeg > 0.0) R.string.capture_walk_wrong_way_right else R.string.capture_walk_wrong_way_left)
        progress.arrived -> UiText.Res(R.string.capture_walk_arrived)
        progress.tooFar -> UiText.Res(R.string.capture_walk_too_far, listOf(roundDegrees(progress.remainingDeg).coerceAtLeast(5)))
        else -> UiText.Res(
            R.string.capture_walk_progress,
            listOf(progress.alongDeg.roundToInt().coerceAtLeast(0), roundDegrees(progress.targetDeg)),
        )
    }

    /** A canonical azimuth as the user sees it: the angle from the front (the first station), right or left. */
    fun azimuth(azimuthDeg: Double): UiText {
        val fromFront = wrapDeg(azimuthDeg + 90.0)
        val rounded = roundDegrees(fromFront)
        return when {
            rounded < 0 -> UiText.Res(R.string.capture_none)
            rounded == 0 -> UiText.Res(R.string.capture_azimuth_front)
            rounded >= 180 -> UiText.Res(R.string.capture_azimuth_back)
            fromFront > 0.0 -> UiText.Res(R.string.capture_azimuth_right, listOf(rounded))
            else -> UiText.Res(R.string.capture_azimuth_left, listOf(rounded))
        }
    }

    /**
     * The demo camera at the canonical [azimuthDeg] told as the virtual garland turned in front of a fixed camera
     * ([CaptureMethod.TURN_OBJECT]): the camera to the right of the front is the garland turned clockwise by as
     * much. Within half a turn either way: the demo camera walks on without wrapping, but the model sees only where
     * it stands.
     */
    fun demoTurned(azimuthDeg: Double): UiText {
        val turned = wrapDeg(azimuthDeg - FRONT_AZIMUTH_DEG)
        val rounded = roundDegrees(turned)
        return when {
            rounded < 0 -> UiText.Res(R.string.capture_none)
            rounded == 0 -> UiText.Res(R.string.capture_demo_turned_none)
            turned > 0.0 -> UiText.Res(R.string.capture_demo_turned_cw, listOf(rounded))
            else -> UiText.Res(R.string.capture_demo_turned_ccw, listOf(rounded))
        }
    }

    /**
     * The phrase for [verdict] ([MapVerdict.of]). Each one names its noun ("excellent accuracy", "incomplete
     * map"), so that the adjective agrees in Russian wherever the phrase stands.
     */
    fun verdict(verdict: MapVerdict): UiText = UiText.Res(
        when (verdict) {
            MapVerdict.EXCELLENT -> R.string.capture_verdict_excellent
            MapVerdict.GOOD -> R.string.capture_verdict_good
            MapVerdict.FAIR -> R.string.capture_verdict_fair
            MapVerdict.ROUGH -> R.string.capture_verdict_rough
            MapVerdict.INCOMPLETE -> R.string.capture_verdict_incomplete
            MapVerdict.UNRELIABLE -> R.string.capture_verdict_unreliable
        },
    )

    /** The name of a status of a LED position, for the statistics. */
    fun ledStatus(status: LedStatus): UiText = UiText.Res(ledStatusRes(status))

    /**
     * The one name of each status of a LED position: the statistics of the capture, the legend of the viewer and
     * its LED details all use it. It fits one LED as well as a count of them.
     */
    @StringRes
    fun ledStatusRes(status: LedStatus): Int = when (status) {
        LedStatus.MULTI_VIEW -> R.string.capture_status_multi_view
        LedStatus.TWO_VIEWS -> R.string.capture_status_two_views
        LedStatus.SINGLE_VIEW -> R.string.capture_status_single_view
        LedStatus.INTERPOLATED -> R.string.capture_status_interpolated
        LedStatus.UNKNOWN -> R.string.capture_status_unknown
    }
}

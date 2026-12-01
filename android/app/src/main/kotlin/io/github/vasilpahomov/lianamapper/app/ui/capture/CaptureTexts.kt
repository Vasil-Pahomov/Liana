package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.annotation.StringRes
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.AimHint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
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
     * map, the camera, the aim hints, waiting for the level and the timing, a model being computed, and then the
     * first advice of the model (or the advice for a session without one).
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

        val advice = currentAdvice(state)
        val first = advice.first()
        val hints = actionableHints(state)
        val hint = hints.firstOrNull()
        var hintInHeadline = false
        var adviceInHeadline = false
        val headline: UiText
        val tone: GuidanceTone
        when {
            // a complete map makes aiming optional: "open it" is the thing to say, whatever the camera sees
            first.kind == AdviceKind.COMPLETE && !state.reconstructing -> {
                headline = advice(first)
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
            // the advice of the previous model is stale: it was computed without the station just shot
            state.reconstructing -> {
                headline = UiText.Res(R.string.capture_headline_updating)
                tone = GuidanceTone.WAIT
            }
            else -> {
                headline = advice(first)
                tone = GuidanceTone.ACTION
                adviceInHeadline = true
            }
        }

        // Arrived where the advice sends the user: "walk 75° to the right" over "about there" would contradict
        // itself, so the arrival takes the headline (the walk line under it would only repeat it).
        val progress = walkProgress(state)
        val arrived = adviceInHeadline && tone == GuidanceTone.ACTION && first.kind in WALK_KINDS &&
            progress != null && progress.arrived

        val details = ArrayList<UiText>()
        (state.lastStation as? StationResult.Rejected)?.let { rejected(it) }?.let { details += it }
        if (!arrived) progress?.let { details += walk(it) }
        if (!state.reconstructing) {
            if (adviceInHeadline) {
                advice.getOrNull(1)?.let { details += advice(it) }
            } else {
                details += UiText.Res(R.string.capture_next, listOf(advice(first)))
            }
        }
        for (h in hints) if (!(hintInHeadline && h == hint)) details += aimHint(h)
        return GuidanceTexts(if (arrived) UiText.Res(R.string.capture_walk_arrived) else headline, tone, details)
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

    /** [advice] with its turn rounded to 5 degrees; a positive turn is to the right (counter-clockwise from above). */
    fun advice(advice: Advice): UiText {
        val degrees = advice.degrees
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

    private fun turn(id: Int, degrees: Int): UiText = UiText.Res(id, listOf(degrees))

    fun aimHint(hint: AimHint): UiText = UiText.Res(
        when (hint) {
            AimHint.NO_LEDS_VISIBLE -> R.string.capture_hint_no_leds
            AimHint.FEW_LEDS_VISIBLE -> R.string.capture_hint_few_leds
            AimHint.DIM_THE_ROOM -> R.string.capture_hint_dim_room
            AimHint.TOO_BRIGHT -> R.string.capture_hint_too_bright
            AimHint.TOO_DIM -> R.string.capture_hint_too_dim
            AimHint.STEP_BACK -> R.string.capture_hint_step_back
            AimHint.COME_CLOSER -> R.string.capture_hint_come_closer
            AimHint.LOOKS_GOOD -> R.string.capture_hint_looks_good
        },
    )

    /** What to do about [problem], as a sentence. */
    fun problem(problem: StationProblem): UiText = UiText.Res(
        when (problem) {
            StationProblem.NO_LEDS_FOUND -> R.string.capture_problem_no_leds
            StationProblem.TOO_FEW_LEDS -> R.string.capture_problem_too_few
            StationProblem.CAMERA_MOVED -> R.string.capture_problem_moved
            StationProblem.FRAME_TIMING -> R.string.capture_problem_timing
            StationProblem.BRIGHT_BACKGROUND -> R.string.capture_problem_bright_background
            StationProblem.OVEREXPOSED -> R.string.capture_problem_overexposed
            StationProblem.UNDEREXPOSED -> R.string.capture_problem_underexposed
            StationProblem.OUT_OF_FRAME -> R.string.capture_problem_out_of_frame
            StationProblem.REFLECTIONS -> R.string.capture_problem_reflections
        },
    )

    /** [problem] in two or three words, for the list of stations. */
    fun problemShort(problem: StationProblem): UiText = UiText.Res(
        when (problem) {
            StationProblem.NO_LEDS_FOUND -> R.string.capture_problem_short_no_leds
            StationProblem.TOO_FEW_LEDS -> R.string.capture_problem_short_too_few
            StationProblem.CAMERA_MOVED -> R.string.capture_problem_short_moved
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

    fun warning(warning: ReconWarning): UiText = UiText.Res(
        when (warning) {
            ReconWarning.HIGH_RESIDUAL -> R.string.capture_warning_high_residual
            ReconWarning.MANY_REJECTED -> R.string.capture_warning_many_rejected
            ReconWarning.WEAK_STATION -> R.string.capture_warning_weak_station
            ReconWarning.GRAVITY_INCONSISTENT -> R.string.capture_warning_gravity
        },
    )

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

    /** How a station ended, for the snackbar and the guidance card; null for a cancelled one (the user did it). */
    fun stationResult(result: StationResult): UiText? = when (result) {
        is StationResult.Added -> added(result.summary)
        is StationResult.Rejected -> rejected(result)
    }

    private fun added(summary: StationSummary): UiText {
        val text = UiText.Plural(
            R.plurals.capture_notice_added,
            summary.newLeds,
            listOf(stationNumber(summary.stationId), summary.newLeds, summary.sharedWithEarlier),
        )
        // usable, but something to do better next time; the decoder's own complaint first
        val advice = summary.problems.firstOrNull()?.let(::problem)
            ?: if (summary.phoneMoved) problem(StationProblem.CAMERA_MOVED) else null
        return if (advice == null) text else UiText.Res(R.string.capture_two_sentences, listOf(text, advice))
    }

    private fun rejected(result: StationResult.Rejected): UiText? {
        if (result.reason == StationRejection.CANCELLED) return null
        val problem = result.problems.firstOrNull()
        // for a station the decoder gave up on, its complaint says more than the verdict
        val why = if (problem != null && (result.reason == StationRejection.UNUSABLE || result.reason == StationRejection.ABORTED)) {
            problem(problem)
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

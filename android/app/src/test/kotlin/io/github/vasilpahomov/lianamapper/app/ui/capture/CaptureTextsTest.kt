package io.github.vasilpahomov.lianamapper.app.ui.capture

import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.pose
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.preview
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.ready
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.reconstruction
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.record
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.summary
import io.github.vasilpahomov.lianamapper.app.ui.viewer.statusLabelRes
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
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import io.github.vasilpahomov.lianamapper.capture.CaptureNotice
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.InterruptReason
import io.github.vasilpahomov.lianamapper.capture.LinkHealth
import io.github.vasilpahomov.lianamapper.capture.ShownPattern
import io.github.vasilpahomov.lianamapper.capture.StationProgress
import io.github.vasilpahomov.lianamapper.capture.StationRejection
import io.github.vasilpahomov.lianamapper.capture.StationResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptureTextsTest {
    private fun res(id: Int, vararg args: Any) = UiText.Res(id, args.toList())

    private fun idOf(text: UiText): Int = when (text) {
        is UiText.Res -> text.id
        is UiText.Plural -> text.id
    }

    private fun <T> assertDistinct(values: Collection<T>, text: (T) -> UiText) {
        val ids = values.map { idOf(text(it)) }
        assertEquals(values.size, ids.toSet().size, "two values share a text: ${values.zip(ids)}")
    }

    // ---- every value has a text of its own ----

    @Test
    fun `every enum value has a text of its own`() {
        assertDistinct(AimHint.entries, CaptureTexts::aimHint)
        for (motion in MotionTolerance.entries) assertDistinct(StationProblem.entries) { CaptureTexts.problem(it, motion) }
        // a moved camera has its own words for each mode, and for a turned object
        assertDistinct(MotionTolerance.entries) { CaptureTexts.problem(StationProblem.CAMERA_MOVED, it) }
        assertDistinct(StationProblem.entries) { CaptureTexts.problem(it, method = CaptureMethod.TURN_OBJECT) }
        val turned = CaptureTexts.problem(StationProblem.CAMERA_MOVED, method = CaptureMethod.TURN_OBJECT)
        for (motion in MotionTolerance.entries) {
            assertTrue(turned != CaptureTexts.problem(StationProblem.CAMERA_MOVED, motion), "$motion")
        }
        for (method in CaptureMethod.entries) {
            assertDistinct(StationProblem.entries) { CaptureTexts.problemShort(it, method) }
        }
        assertDistinct(StationRejection.entries, CaptureTexts::rejection)
        for (objectTurned in listOf(false, true)) {
            assertDistinct(ReconWarning.entries) { CaptureTexts.warning(it, objectTurned) }
        }
        assertDistinct(LinkFailure.entries) { CaptureTexts.linkFailure(it, "") }
        assertDistinct(InterruptReason.entries) { CaptureTexts.interruption(CapturePhase.Interrupted(it)) }
        assertDistinct(LedStatus.entries, CaptureTexts::ledStatus)
        for (method in CaptureMethod.entries) {
            assertDistinct(AdviceKind.entries) { CaptureTexts.advice(Advice(it, 30.0, stationId = 2), method) }
        }
        assertDistinct(CaptureMethod.entries) { CaptureTexts.duplicate(1, it) }
    }

    @Test
    fun `every phase has a text`() {
        val phases = listOf(
            CapturePhase.Idle, CapturePhase.Connecting, CapturePhase.Standby, CapturePhase.Aiming, CapturePhase.Capturing,
        ) + InterruptReason.entries.map { CapturePhase.Interrupted(it) } + LinkFailure.entries.map { CapturePhase.Failed(it) }
        for (phase in phases) {
            assertNotNull(CaptureTexts.phase(phase))
            assertNotNull(CaptureTexts.headline(CaptureState(phase = phase)))
        }
        assertEquals(res(R.string.capture_phase_paused), CaptureTexts.phase(CapturePhase.Interrupted(InterruptReason.PAUSED)))
        assertEquals(res(R.string.capture_phase_interrupted), CaptureTexts.phase(CapturePhase.Interrupted(InterruptReason.PLAYER)))
    }

    @Test
    fun `the refusal names its reason`() {
        assertEquals(res(R.string.capture_failure_refused_ota), CaptureTexts.linkFailure(LinkFailure.REFUSED, "ota"))
        assertEquals(res(R.string.capture_failure_refused_no_strip), CaptureTexts.linkFailure(LinkFailure.REFUSED, "nostrip"))
        assertEquals(res(R.string.capture_failure_refused_dark), CaptureTexts.linkFailure(LinkFailure.REFUSED, "dark"))
        assertEquals(res(R.string.capture_failure_refused), CaptureTexts.linkFailure(LinkFailure.REFUSED, "something new"))
    }

    @Test
    fun `every notice has a text except a cancelled station`() {
        val notices = listOf(
            CaptureNotice.StationFinished(StationResult.Added(summary(0))),
            CaptureNotice.PossibleBrownOut(level = 40, estimatedCurrentA = 9.4, suggestedLevel = 20),
            CaptureNotice.LinkTimeout,
            CaptureNotice.CameraStalled,
            CaptureNotice.CameraError("boom"),
            CaptureNotice.ExposureStepped(+1),
            CaptureNotice.ExposureStepped(-1),
            CaptureNotice.ReconstructionFailed("boom"),
            CaptureNotice.LedCountChanged(200, 150),
            CaptureNotice.InternalError("boom"),
        ) + StationRejection.entries.filter { it != StationRejection.CANCELLED }
            .map { CaptureNotice.StationFinished(StationResult.Rejected(it)) }
        for (notice in notices) assertNotNull(CaptureTexts.notice(notice), "no text for $notice")
        assertNull(CaptureTexts.notice(CaptureNotice.StationFinished(StationResult.Rejected(StationRejection.CANCELLED))))
        assertNull(CaptureTexts.notice(CaptureNotice.ExposureStepped(0)))
    }

    @Test
    fun `an added station tells the new and the shared LEDs`() {
        val added = CaptureTexts.notice(CaptureNotice.StationFinished(StationResult.Added(summary(2, new = 1, shared = 77))))
        assertEquals(UiText.Plural(R.plurals.capture_notice_added, 1, listOf(3, 1, 77)), added)

        // a usable station with a complaint: the complaint is what to do better next time
        val withProblem = CaptureTexts.notice(
            CaptureNotice.StationFinished(StationResult.Added(summary(0, new = 50, shared = 0, problems = listOf(StationProblem.BRIGHT_BACKGROUND)))),
        )
        assertEquals(
            res(
                R.string.capture_two_sentences,
                UiText.Plural(R.plurals.capture_notice_added, 50, listOf(1, 50, 0)),
                res(R.string.capture_problem_bright_background),
            ),
            withProblem,
        )
        // the sway of the accelerometer is advice of its own, not the decoder's moved camera, whatever the mode
        for (motion in listOf<MotionTolerance?>(null) + MotionTolerance.entries) {
            val moved = CaptureTexts.notice(CaptureNotice.StationFinished(StationResult.Added(summary(0, moved = true), motion)))
            assertEquals(res(R.string.capture_problem_shaken), (moved as UiText.Res).args[1], "$motion")
        }
    }

    @Test
    fun `a rejected station tells the top problem or the reason`() {
        val unusable = StationResult.Rejected(StationRejection.UNUSABLE, listOf(StationProblem.CAMERA_MOVED, StationProblem.TOO_FEW_LEDS))
        assertEquals(
            res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved)),
            CaptureTexts.notice(CaptureNotice.StationFinished(unusable)),
        )
        // a moved camera is told by how still the station was shot: a knocked tripod, or a hold to make steadier
        assertEquals(
            res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved_tripod)),
            CaptureTexts.notice(CaptureNotice.StationFinished(unusable.copy(motion = MotionTolerance.TRIPOD))),
        )
        assertEquals(
            res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved_handheld)),
            CaptureTexts.notice(CaptureNotice.StationFinished(unusable.copy(motion = MotionTolerance.HANDHELD))),
        )
        // the guidance card says the same as the snackbar
        val shown = ready().copy(motion = MotionTolerance.TRIPOD, lastStation = unusable.copy(motion = MotionTolerance.TRIPOD))
        assertTrue(res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved_tripod)) in CaptureTexts.guidance(shown).details)
        val timeout = StationResult.Rejected(StationRejection.LINK_TIMEOUT)
        assertEquals(
            res(R.string.capture_notice_rejected, res(R.string.capture_rejection_link_timeout)),
            CaptureTexts.notice(CaptureNotice.StationFinished(timeout)),
        )
        val brownOut = CaptureTexts.notice(CaptureNotice.PossibleBrownOut(level = 40, estimatedCurrentA = 9.4, suggestedLevel = 20))
        assertEquals(res(R.string.capture_notice_brown_out, 40, 9.4, 20), brownOut)
    }

    @Test
    fun `too few LEDs is told with how many were recognised, how many were needed and how many spots there were`() {
        val diagnostics = StationDiagnostics(
            peaksInReference = 340, ledsDecoded = 12, ledsNeeded = 20, problems = listOf(StationProblem.TOO_FEW_LEDS),
        )
        val rejected = StationResult.Rejected(StationRejection.UNUSABLE, diagnostics.problems, diagnostics = diagnostics)
        val counted = UiText.Plural(R.plurals.capture_problem_too_few_counts, 12, listOf(12, 20, 340))
        assertEquals(res(R.string.capture_notice_rejected, counted), CaptureTexts.notice(CaptureNotice.StationFinished(rejected)))
        // the guidance card says the same as the snackbar
        val shown = ready().copy(lastStation = rejected)
        assertTrue(res(R.string.capture_notice_rejected, counted) in CaptureTexts.guidance(shown).details)
        // without the counts (no diagnostics, or none from the end of the sequence): the plain advice
        assertEquals(
            res(R.string.capture_notice_rejected, res(R.string.capture_problem_too_few)),
            CaptureTexts.notice(CaptureNotice.StationFinished(rejected.copy(diagnostics = null))),
        )
        assertEquals(
            res(R.string.capture_problem_too_few),
            CaptureTexts.problem(StationProblem.TOO_FEW_LEDS, diagnostics = diagnostics.copy(ledsNeeded = 0)),
        )
        // the counts belong to too few LEDs alone
        assertEquals(
            res(R.string.capture_problem_moved),
            CaptureTexts.problem(StationProblem.CAMERA_MOVED, diagnostics = diagnostics),
        )
    }

    @Test
    fun `a rejected station is worded by the steadiness it was shot with, not by the setting of the moment`() {
        // shot with steady hands, then the user switched to hand-held before reading what became of it
        val steady = StationResult.Rejected(StationRejection.ABORTED, listOf(StationProblem.CAMERA_MOVED), motion = MotionTolerance.STEADY)
        val expected = res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved))
        val state = ready().copy(motion = MotionTolerance.HANDHELD, lastStation = steady)
        assertTrue(expected in CaptureTexts.guidance(state).details)
        assertEquals(expected, CaptureTexts.notice(CaptureNotice.StationFinished(steady)))
        // and the other way round: shot hand-held, the setting back on steady hands
        val handHeld = steady.copy(motion = MotionTolerance.HANDHELD)
        val shaken = res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved_handheld))
        assertTrue(shaken in CaptureTexts.guidance(ready().copy(motion = MotionTolerance.STEADY, lastStation = handHeld)).details)
        // a station that never got far enough to have a mode is worded as one shot with steady hands
        assertEquals(expected, CaptureTexts.notice(CaptureNotice.StationFinished(steady.copy(motion = null))))
    }

    // ---- the headline: one instruction, by priority ----

    @Test
    fun `a failure comes first, with what to do`() {
        val state = ready().copy(phase = CapturePhase.Failed(LinkFailure.UNREACHABLE, "no route"))
        assertEquals(res(R.string.capture_failure_unreachable), CaptureTexts.headline(state))
        assertEquals(GuidanceTone.PROBLEM, CaptureTexts.guidance(state).tone)
    }

    @Test
    fun `an interruption names the reason and the way back`() {
        val player = CaptureState(phase = CapturePhase.Interrupted(InterruptReason.PLAYER, "player"))
        assertEquals(res(R.string.capture_interrupted_player), CaptureTexts.headline(player))

        val brownOut = CaptureState(
            phase = CapturePhase.Interrupted(InterruptReason.DISCONNECTED, stationDropped = true, possibleBrownOut = true),
        )
        val guidance = CaptureTexts.guidance(brownOut)
        assertEquals(res(R.string.capture_interrupted_brown_out), guidance.headline)
        assertEquals(listOf<UiText>(res(R.string.capture_station_dropped)), guidance.details)

        val disconnected = CaptureState(phase = CapturePhase.Interrupted(InterruptReason.DISCONNECTED))
        assertEquals(res(R.string.capture_interrupted_disconnected), CaptureTexts.headline(disconnected))
    }

    @Test
    fun `connecting and shooting say so`() {
        assertEquals(res(R.string.capture_headline_connecting), CaptureTexts.headline(CaptureState(phase = CapturePhase.Connecting)))
        assertEquals(res(R.string.capture_headline_idle), CaptureTexts.headline(CaptureState()))
        val shooting = ready().copy(phase = CapturePhase.Capturing, progress = StationProgress(12, 25), preview = null)
        assertEquals(res(R.string.capture_headline_capturing_progress, 12, 25), CaptureTexts.headline(shooting))
        assertEquals(GuidanceTone.WAIT, CaptureTexts.guidance(shooting).tone)
    }

    @Test
    fun `without a camera the session waits for it`() {
        val standby = ready().copy(phase = CapturePhase.Standby, cameraAttached = false, preview = null)
        assertEquals(res(R.string.capture_headline_no_camera), CaptureTexts.headline(standby))
        val pattern = standby.copy(shownPattern = ShownPattern(litLeds = 1, level = 50))
        assertEquals(res(R.string.capture_headline_pattern), CaptureTexts.headline(pattern))
    }

    @Test
    fun `a camera that cannot come is not waited for`() {
        val standby = ready().copy(phase = CapturePhase.Standby, cameraAttached = false, preview = null)
        val broken = CameraIssue(res(R.string.camera_error_unavailable), failed = true)
        val failed = CaptureTexts.guidance(standby, broken)
        assertEquals(broken.text, failed.headline)
        assertEquals(GuidanceTone.PROBLEM, failed.tone)
        // the permission is asked of the user: something to do, not a failure
        val permission = CameraIssue(res(R.string.camera_error_no_permission), failed = false)
        val asked = CaptureTexts.guidance(standby, permission)
        assertEquals(permission.text, asked.headline)
        assertEquals(GuidanceTone.ACTION, asked.tone)
        // a camera that is running, or a pattern the viewer shows, has nothing to do with it
        assertEquals(res(R.string.capture_headline_point), CaptureTexts.guidance(ready().copy(preview = null), broken).headline)
        val pattern = standby.copy(shownPattern = ShownPattern(litLeds = 1, level = 50))
        assertEquals(res(R.string.capture_headline_pattern), CaptureTexts.guidance(pattern, broken).headline)
        // and a session that has stopped says that first
        val interrupted = standby.copy(phase = CapturePhase.Interrupted(InterruptReason.WATCHDOG))
        assertEquals(res(R.string.capture_interrupted_watchdog), CaptureTexts.guidance(interrupted, broken).headline)
    }

    @Test
    fun `aiming starts with pointing the camera`() {
        assertEquals(res(R.string.capture_headline_point), CaptureTexts.headline(ready().copy(preview = null, levelSettled = false)))
    }

    @Test
    fun `a hint about the room or the framing beats waiting for the level`() {
        val state = ready().copy(levelSettled = false, preview = preview(AimHint.DIM_THE_ROOM, AimHint.STEP_BACK))
        val guidance = CaptureTexts.guidance(state)
        assertEquals(res(R.string.capture_hint_dim_room), guidance.headline)
        assertTrue(res(R.string.capture_hint_step_back) in guidance.details)
    }

    @Test
    fun `hints the level is still fixing do not show while it moves`() {
        val moving = ready().copy(levelSettled = false, preview = preview(AimHint.NO_LEDS_VISIBLE))
        assertEquals(res(R.string.capture_headline_adjusting), CaptureTexts.headline(moving))
        assertTrue(CaptureTexts.guidance(moving).details.none { it == res(R.string.capture_hint_no_leds) })

        val settled = moving.copy(levelSettled = true)
        assertEquals(res(R.string.capture_hint_no_leds), CaptureTexts.headline(settled))
    }

    @Test
    fun `not ready until the timing is calibrated`() {
        val state = ready().copy(link = LinkHealth(roundTripMs = 6.0, timingCalibrated = false))
        assertEquals(res(R.string.capture_headline_syncing), CaptureTexts.headline(state))
        assertEquals(GuidanceTone.WAIT, CaptureTexts.guidance(state).tone)
    }

    @Test
    fun `ready without stations - shoot the first one`() {
        val guidance = CaptureTexts.guidance(ready())
        assertEquals(res(R.string.capture_advice_first), guidance.headline)
        assertEquals(GuidanceTone.ACTION, guidance.tone)
    }

    @Test
    fun `one station and no model yet - the static step for the second`() {
        val state = ready(stations = listOf(record(0)))
        // 200 LEDs: the guidance of the reconstruction advises 30 degrees for more than 100 LEDs
        assertEquals(res(R.string.capture_advice_second_right, 30), CaptureTexts.headline(state))
    }

    @Test
    fun `with a model the first advice is the headline and the second one follows`() {
        val recon = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0)),
            listOf(Advice(AdviceKind.MOVE_AROUND, degrees = -33.0, stationId = 1), Advice(AdviceKind.IMPROVE_ACCURACY)),
        )
        val guidance = CaptureTexts.guidance(ready(listOf(record(0), record(1, 30.0)), recon))
        assertEquals(res(R.string.capture_advice_move_left, 35), guidance.headline)
        assertEquals(listOf<UiText>(res(R.string.capture_advice_improve)), guidance.details)
    }

    @Test
    fun `a model being computed is waited for`() {
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), listOf(Advice(AdviceKind.MOVE_AROUND, 30.0, 1)))
        val state = ready(listOf(record(0), record(1, 30.0), record(2, 30.0)), recon).copy(reconstructing = true)
        val guidance = CaptureTexts.guidance(state)
        assertEquals(res(R.string.capture_headline_updating), guidance.headline)
        // the advice of the previous model is stale
        assertTrue(guidance.details.isEmpty())
    }

    @Test
    fun `a complete map says so even when the camera points away`() {
        val recon = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0), pose(2, -30.0)),
            listOf(Advice(AdviceKind.COMPLETE), Advice(AdviceKind.IMPROVE_ACCURACY, 40.0, 2)),
            complete = true,
        )
        val state = ready(listOf(record(0), record(1, 30.0), record(2, 30.0)), recon).copy(preview = preview(AimHint.NO_LEDS_VISIBLE))
        val guidance = CaptureTexts.guidance(state)
        assertEquals(res(R.string.capture_advice_complete), guidance.headline)
        assertEquals(GuidanceTone.DONE, guidance.tone)
        assertTrue(res(R.string.capture_advice_improve_right, 40) in guidance.details)
        assertTrue(res(R.string.capture_hint_no_leds) in guidance.details)
    }

    @Test
    fun `a changed LED count blocks everything but a failure`() {
        val state = ready(listOf(record(0))).copy(params = MappingParams(150, 100, 1, 15_000), sessionLedCount = 200)
        assertEquals(res(R.string.capture_headline_led_count, 200, 150), CaptureTexts.headline(state))
        assertEquals(GuidanceTone.PROBLEM, CaptureTexts.guidance(state).tone)
    }

    @Test
    fun `a rejected station stays in the card until the next one`() {
        val rejected = StationResult.Rejected(StationRejection.ABORTED, listOf(StationProblem.FRAME_TIMING))
        val guidance = CaptureTexts.guidance(ready(listOf(record(0))).copy(lastStation = rejected))
        assertEquals(res(R.string.capture_notice_rejected, res(R.string.capture_problem_timing)), guidance.details.first())
    }

    @Test
    fun `the walked turn is shown against the advised one`() {
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), listOf(Advice(AdviceKind.MOVE_AROUND, 35.0, 1)))
        val walking = ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = 18.2)
        assertTrue(res(R.string.capture_walk_progress, 18, 35) in CaptureTexts.guidance(walking).details)
    }

    @Test
    fun `once there, the arrival replaces the advice that sent the user`() {
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), listOf(Advice(AdviceKind.MOVE_AROUND, 35.0, 1)))
        val there = CaptureTexts.guidance(ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = 33.0))
        assertEquals(res(R.string.capture_walk_arrived), there.headline)
        assertEquals(GuidanceTone.ACTION, there.tone)
        assertTrue(res(R.string.capture_walk_arrived) !in there.details)
        // the wrong way round keeps the advice up
        val wrong = CaptureTexts.guidance(ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = -20.0))
        assertEquals(res(R.string.capture_advice_move_right, 35), wrong.headline)
    }

    @Test
    fun `a pause the user asked for is not shown as a problem`() {
        val paused = CaptureTexts.guidance(CaptureState(phase = CapturePhase.Interrupted(InterruptReason.PAUSED)))
        assertEquals(res(R.string.capture_interrupted_paused), paused.headline)
        assertEquals(GuidanceTone.ACTION, paused.tone)
        val dropped = CaptureState(phase = CapturePhase.Interrupted(InterruptReason.PAUSED, stationDropped = true))
        assertEquals(GuidanceTone.PROBLEM, CaptureTexts.guidance(dropped).tone)
        assertEquals(GuidanceTone.PROBLEM, CaptureTexts.guidance(CaptureState(phase = CapturePhase.Interrupted(InterruptReason.PLAYER))).tone)
    }

    // ---- advice: rounded to 5 degrees, positive = right ----

    @Test
    fun `advice degrees are rounded to 5 and positive is to the right`() {
        fun move(deg: Double) = CaptureTexts.advice(Advice(AdviceKind.MOVE_AROUND, degrees = deg, stationId = 0))
        assertEquals(res(R.string.capture_advice_move_right, 35), move(33.0))
        assertEquals(res(R.string.capture_advice_move_left, 35), move(-33.0))
        assertEquals(res(R.string.capture_advice_move_right, 30), move(32.4))
        assertEquals(res(R.string.capture_advice_move_right, 5), move(2.5))
        assertEquals(res(R.string.capture_advice_move_left, 180), move(-178.0))
        assertEquals(res(R.string.capture_advice_move_here), move(2.4))
        assertEquals(res(R.string.capture_advice_move), move(Double.NaN))
    }

    @Test
    fun `every advice kind with its degrees, direction and station`() {
        fun advice(kind: AdviceKind, deg: Double = Double.NaN, id: Int = -1) = CaptureTexts.advice(Advice(kind, deg, id))
        assertEquals(res(R.string.capture_advice_first), advice(AdviceKind.SHOOT_FIRST_STATION))
        assertEquals(res(R.string.capture_advice_second_right, 25), advice(AdviceKind.SHOOT_SECOND_STATION, 25.0))
        assertEquals(res(R.string.capture_advice_second_left, 25), advice(AdviceKind.SHOOT_SECOND_STATION, -25.0))
        assertEquals(res(R.string.capture_advice_second), advice(AdviceKind.SHOOT_SECOND_STATION))
        assertEquals(res(R.string.capture_advice_parallax_degrees, 30), advice(AdviceKind.MORE_PARALLAX, 30.0))
        assertEquals(res(R.string.capture_advice_parallax), advice(AdviceKind.MORE_PARALLAX))
        // station ids start at 0, the user counts from 1
        assertEquals(res(R.string.capture_advice_not_registered, 4), advice(AdviceKind.STATION_NOT_REGISTERED, id = 3))
        assertEquals(res(R.string.capture_advice_not_registered_any), advice(AdviceKind.STATION_NOT_REGISTERED))
        assertEquals(res(R.string.capture_advice_unreliable), advice(AdviceKind.MODEL_UNRELIABLE))
        assertEquals(res(R.string.capture_advice_complete), advice(AdviceKind.COMPLETE))
        assertEquals(res(R.string.capture_advice_improve_right, 40), advice(AdviceKind.IMPROVE_ACCURACY, 41.0, 2))
        assertEquals(res(R.string.capture_advice_improve_left, 40), advice(AdviceKind.IMPROVE_ACCURACY, -38.0, 2))
        assertEquals(res(R.string.capture_advice_improve), advice(AdviceKind.IMPROVE_ACCURACY))
    }

    // ---- the object turned in front of a phone on a tripod ----

    @Test
    fun `turning the object, the camera to the right is the object turned clockwise`() {
        fun advice(kind: AdviceKind, deg: Double = Double.NaN, id: Int = -1) =
            CaptureTexts.advice(Advice(kind, deg, id), CaptureMethod.TURN_OBJECT)
        // positive degrees send the camera to the right around the object (counter-clockwise seen from above);
        // with the phone fixed the same view comes from the object turned clockwise, its near side to the left
        assertEquals(res(R.string.capture_advice_turn_move_cw, 35), advice(AdviceKind.MOVE_AROUND, 33.0, 0))
        assertEquals(res(R.string.capture_advice_turn_move_ccw, 35), advice(AdviceKind.MOVE_AROUND, -33.0, 0))
        assertEquals(res(R.string.capture_advice_turn_move_here), advice(AdviceKind.MOVE_AROUND, 2.4, 0))
        assertEquals(res(R.string.capture_advice_turn_move), advice(AdviceKind.MOVE_AROUND))
        assertEquals(res(R.string.capture_advice_turn_second_cw, 25), advice(AdviceKind.SHOOT_SECOND_STATION, 25.0))
        assertEquals(res(R.string.capture_advice_turn_second_ccw, 25), advice(AdviceKind.SHOOT_SECOND_STATION, -25.0))
        assertEquals(res(R.string.capture_advice_turn_second), advice(AdviceKind.SHOOT_SECOND_STATION))
        assertEquals(res(R.string.capture_advice_turn_improve_cw, 40), advice(AdviceKind.IMPROVE_ACCURACY, 41.0, 2))
        assertEquals(res(R.string.capture_advice_turn_improve_ccw, 40), advice(AdviceKind.IMPROVE_ACCURACY, -38.0, 2))
        assertEquals(res(R.string.capture_advice_improve), advice(AdviceKind.IMPROVE_ACCURACY))
        assertEquals(res(R.string.capture_advice_turn_parallax_degrees, 30), advice(AdviceKind.MORE_PARALLAX, 30.0))
        assertEquals(res(R.string.capture_advice_turn_parallax), advice(AdviceKind.MORE_PARALLAX))
        assertEquals(res(R.string.capture_advice_turn_first), advice(AdviceKind.SHOOT_FIRST_STATION))
        val notRegistered = advice(AdviceKind.STATION_NOT_REGISTERED, id = 3)
        assertEquals(res(R.string.capture_advice_turn_not_registered, 4), notRegistered)
        assertEquals(res(R.string.capture_advice_turn_not_registered_any), advice(AdviceKind.STATION_NOT_REGISTERED))
        assertEquals(res(R.string.capture_advice_turn_unreliable), advice(AdviceKind.MODEL_UNRELIABLE))
        // the reminder to turn the object back is a line of its own, under the general headline
        assertEquals(res(R.string.capture_advice_complete), advice(AdviceKind.COMPLETE))
    }

    @Test
    fun `a turn of the object beyond half a turn is told as it is, a walk the shorter way`() {
        // the model counts the net turn of a turned object: back past the start rather than on round the circle
        val turning = CaptureMethod.TURN_OBJECT
        val back = Advice(AdviceKind.MOVE_AROUND, degrees = -208.0, stationId = 4)
        assertEquals(res(R.string.capture_advice_turn_move_ccw, 210), CaptureTexts.advice(back, turning))
        val improve = Advice(AdviceKind.IMPROVE_ACCURACY, degrees = 199.0, stationId = 4)
        assertEquals(res(R.string.capture_advice_turn_improve_cw, 200), CaptureTexts.advice(improve, turning))
        // walking, the other way round reaches the same view in fewer steps
        assertEquals(res(R.string.capture_advice_move_right, 150), CaptureTexts.advice(back))
        assertEquals(res(R.string.capture_advice_improve_left, 160), CaptureTexts.advice(improve))
    }

    @Test
    fun `the method of the moment words the guidance, without a walked turn`() {
        val advice = listOf(Advice(AdviceKind.MOVE_AROUND, 35.0, 1))
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), advice)
        val two = listOf(record(0, method = CaptureMethod.TURN_OBJECT), record(1, method = CaptureMethod.TURN_OBJECT))
        val turning = ready(two, recon).copy(method = CaptureMethod.TURN_OBJECT, objectSettled = true)
        val guidance = CaptureTexts.guidance(turning)
        assertEquals(res(R.string.capture_advice_turn_move_cw, 35), guidance.headline)
        assertEquals(GuidanceTone.ACTION, guidance.tone)
        // the gyroscope of a phone on a tripod measures nothing: no "walked", no "about there"
        val headed = CaptureTexts.guidance(turning.copy(headingChangeDeg = 33.0))
        assertEquals(res(R.string.capture_advice_turn_move_cw, 35), headed.headline)
        assertTrue(headed.details.none { idOf(it) == R.string.capture_walk_progress })
        // the same stations, walking again
        val walking = turning.copy(method = CaptureMethod.WALK_AROUND)
        assertEquals(res(R.string.capture_advice_move_right, 35), CaptureTexts.headline(walking))
    }

    @Test
    fun `a turned object is waited for until it stops swaying`() {
        val one = listOf(record(0, method = CaptureMethod.TURN_OBJECT))
        val swaying = ready(one).copy(method = CaptureMethod.TURN_OBJECT, objectSettled = false)
        val guidance = CaptureTexts.guidance(swaying)
        assertEquals(res(R.string.capture_headline_swaying), guidance.headline)
        assertEquals(GuidanceTone.WAIT, guidance.tone)
        val second = res(R.string.capture_advice_turn_second_cw, 30)
        assertTrue(res(R.string.capture_next, second) in guidance.details)
        assertEquals(second, CaptureTexts.headline(swaying.copy(objectSettled = true)))
        // walking around, the picture moves with the hand: the shutter does not wait for still LEDs
        val walking = swaying.copy(method = CaptureMethod.WALK_AROUND)
        assertEquals(res(R.string.capture_advice_second_right, 30), CaptureTexts.headline(walking))
        // the level and the timing come first, as before
        val adjusting = swaying.copy(levelSettled = false)
        assertEquals(res(R.string.capture_headline_adjusting), CaptureTexts.headline(adjusting))
    }

    @Test
    fun `before the first station the tripod keeps the headline and the wait goes under it`() {
        // the phone may still be in the hand: "put it on a tripod" says more than "wait"
        val swaying = ready().copy(method = CaptureMethod.TURN_OBJECT, objectSettled = false)
        val guidance = CaptureTexts.guidance(swaying)
        assertEquals(res(R.string.capture_advice_turn_first), guidance.headline)
        assertEquals(GuidanceTone.ACTION, guidance.tone)
        assertEquals(listOf<UiText>(res(R.string.capture_headline_swaying)), guidance.details)
        // still: nothing to wait for
        assertEquals(emptyList<UiText>(), CaptureTexts.guidance(swaying.copy(objectSettled = true)).details)
        // walking, the shutter does not wait for a still picture
        val walking = CaptureTexts.guidance(swaying.copy(method = CaptureMethod.WALK_AROUND))
        assertEquals(emptyList<UiText>(), walking.details)
    }

    @Test
    fun `once the picture has moved and is still again, the turn is taken as done`() {
        val advice = listOf(Advice(AdviceKind.MOVE_AROUND, 35.0, 1), Advice(AdviceKind.IMPROVE_ACCURACY))
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), advice)
        val two = listOf(record(0, method = CaptureMethod.TURN_OBJECT), record(1, method = CaptureMethod.TURN_OBJECT))
        val still = ready(two, recon).copy(method = CaptureMethod.TURN_OBJECT, objectSettled = true)
        // nothing has moved since the last station: the object is still to be turned
        assertEquals(res(R.string.capture_advice_turn_move_cw, 35), CaptureTexts.headline(still))
        // the spots moved and stand still again: shoot, with how far to turn under it as the reminder
        val turned = CaptureTexts.guidance(still.copy(objectMoved = true))
        assertEquals(res(R.string.capture_turn_done), turned.headline)
        assertEquals(GuidanceTone.ACTION, turned.tone)
        assertEquals(
            listOf<UiText>(res(R.string.capture_advice_turn_move_cw, 35), res(R.string.capture_advice_improve)),
            turned.details,
        )
        // still moving: the wait comes first
        val moving = still.copy(objectMoved = true, objectSettled = false)
        assertEquals(res(R.string.capture_headline_swaying), CaptureTexts.headline(moving))
        // a station that did not fit in is filled by a turn as well
        val gap = reconstruction(
            listOf(pose(0, -90.0), pose(1, null)),
            listOf(Advice(AdviceKind.STATION_NOT_REGISTERED, stationId = 1)),
        )
        val filled = CaptureTexts.guidance(still.copy(reconstruction = gap, objectMoved = true))
        assertEquals(res(R.string.capture_turn_done), filled.headline)
        assertEquals(res(R.string.capture_advice_turn_not_registered, 2), filled.details.first())
        // walking, the picture moves with the hand all the time: the advice stays
        val walking = still.copy(method = CaptureMethod.WALK_AROUND, objectMoved = true)
        assertEquals(res(R.string.capture_advice_move_right, 35), CaptureTexts.headline(walking))
        // the first station needs no turn
        val first = ready().copy(method = CaptureMethod.TURN_OBJECT, objectSettled = true, objectMoved = true)
        assertEquals(res(R.string.capture_advice_turn_first), CaptureTexts.headline(first))
    }

    @Test
    fun `a complete map of a turned object ends with turning it back to the front`() {
        val recon = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0), pose(2, -30.0)),
            listOf(Advice(AdviceKind.COMPLETE), Advice(AdviceKind.IMPROVE_ACCURACY, 40.0, 2)),
            complete = true,
        )
        val turned = (0..2).map { record(it, method = CaptureMethod.TURN_OBJECT) }
        val state = ready(turned, recon).copy(
            method = CaptureMethod.TURN_OBJECT,
            objectSettled = true,
            preview = preview(AimHint.STRAY_LIGHT),
        )
        val guidance = CaptureTexts.guidance(state)
        assertEquals(res(R.string.capture_advice_complete), guidance.headline)
        assertEquals(GuidanceTone.DONE, guidance.tone)
        // the optional station counts from where the object stands now; the way back to the front comes after
        // it, the last of the advice
        val back = res(R.string.capture_turn_return_front, 1)
        val improve = res(R.string.capture_advice_turn_improve_cw, 40)
        assertEquals(listOf<UiText>(improve, back, res(R.string.capture_hint_stray_light)), guidance.details)
        // after a turned station the object stands turned, whatever the method of the moment
        val walking = state.copy(method = CaptureMethod.WALK_AROUND)
        assertEquals(res(R.string.capture_advice_complete), CaptureTexts.headline(walking))
        assertTrue(back in CaptureTexts.guidance(walking).details)
        val mixed = ready(listOf(record(0), record(1), record(2, method = CaptureMethod.TURN_OBJECT)), recon)
        assertTrue(back in CaptureTexts.guidance(mixed).details)
        // nothing was turned: nothing to turn back, even with turning chosen now
        val walked = ready(listOf(record(0), record(1), record(2)), recon)
            .copy(method = CaptureMethod.TURN_OBJECT, objectSettled = true)
        assertTrue(CaptureTexts.guidance(walked).details.none { idOf(it) == R.string.capture_turn_return_front })
        // the front is the first station of the model: after station 1 was removed, station 2
        val removed = reconstruction(
            listOf(pose(1, -90.0), pose(2, -60.0)),
            listOf(Advice(AdviceKind.COMPLETE)),
            complete = true,
        )
        val rest = state.copy(stations = turned.drop(1), reconstruction = removed, preview = preview())
        assertEquals(res(R.string.capture_turn_return_front, 2), CaptureTexts.guidance(rest).details.last())
        // not while a new model is computed: the map may not be complete any more
        assertTrue(CaptureTexts.guidance(state.copy(reconstructing = true)).details.none { it == back })
    }

    @Test
    fun `a moved camera of a turned object is the object swaying or the tripod touched`() {
        val moved = StationResult.Rejected(
            StationRejection.UNUSABLE,
            listOf(StationProblem.CAMERA_MOVED),
            motion = MotionTolerance.STEADY,
            method = CaptureMethod.TURN_OBJECT,
        )
        val expected = res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved_turn))
        assertEquals(expected, CaptureTexts.notice(CaptureNotice.StationFinished(moved)))
        // worded by how the station was shot, not by the setting of the moment
        assertTrue(expected in CaptureTexts.guidance(ready().copy(lastStation = moved)).details)
        val walked = moved.copy(method = CaptureMethod.WALK_AROUND)
        assertEquals(
            res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved)),
            CaptureTexts.notice(CaptureNotice.StationFinished(walked)),
        )
        assertEquals(
            res(R.string.capture_problem_short_moved_turn),
            CaptureTexts.problemShort(StationProblem.CAMERA_MOVED, CaptureMethod.TURN_OBJECT),
        )

        // the sway of the accelerometer: the tripod, not the hand
        val shaken = StationResult.Added(summary(0, moved = true), method = CaptureMethod.TURN_OBJECT)
        val onTripod = CaptureTexts.notice(CaptureNotice.StationFinished(shaken)) as UiText.Res
        assertEquals(res(R.string.capture_problem_shaken_tripod), onTripod.args[1])
        val inHand = CaptureTexts.notice(CaptureNotice.StationFinished(shaken.copy(method = null))) as UiText.Res
        assertEquals(res(R.string.capture_problem_shaken), inHand.args[1])
    }

    @Test
    fun `a view that repeats an earlier one is pointed out`() {
        val repeated = summary(2, new = 0, shared = 118, duplicateOf = 1)
        val turned = StationResult.Added(repeated, method = CaptureMethod.TURN_OBJECT)
        assertEquals(
            res(
                R.string.capture_two_sentences,
                UiText.Plural(R.plurals.capture_notice_added, 0, listOf(3, 0, 118)),
                res(R.string.capture_duplicate_turn, 2),
            ),
            CaptureTexts.notice(CaptureNotice.StationFinished(turned)),
        )
        val walked = CaptureTexts.notice(CaptureNotice.StationFinished(turned.copy(method = CaptureMethod.WALK_AROUND)))
        assertEquals(res(R.string.capture_duplicate_walk, 2), (walked as UiText.Res).args[1])
        // it adds nothing, so it comes before the decoder's complaint
        val complained = turned.copy(summary = repeated.copy(problems = listOf(StationProblem.REFLECTIONS)))
        val both = CaptureTexts.notice(CaptureNotice.StationFinished(complained)) as UiText.Res
        assertEquals(res(R.string.capture_duplicate_turn, 2), both.args[1])

        // the guidance card keeps it until the next station, worded by how the station was shot
        val stations = listOf(
            record(0, method = CaptureMethod.TURN_OBJECT),
            record(1, method = CaptureMethod.TURN_OBJECT),
            record(2, method = CaptureMethod.TURN_OBJECT, duplicateOf = 1),
        )
        val state = ready(stations).copy(method = CaptureMethod.TURN_OBJECT, objectSettled = true, lastStation = turned)
        val note = res(R.string.capture_duplicate_turn, 2)
        assertTrue(note in CaptureTexts.guidance(state).details)
        assertTrue(note in CaptureTexts.guidance(state.copy(method = CaptureMethod.WALK_AROUND)).details)
        // not once the station is removed, nor when the list summarised again finds no repeat
        assertTrue(note !in CaptureTexts.guidance(state.copy(stations = stations.take(2))).details)
        val summarisedAgain = stations.take(2) + record(2, method = CaptureMethod.TURN_OBJECT)
        assertTrue(note !in CaptureTexts.guidance(state.copy(stations = summarisedAgain)).details)
    }

    @Test
    fun `the gravity warning of a turned object is about the axis it turns on`() {
        val gravity = ReconWarning.GRAVITY_INCONSISTENT
        assertEquals(res(R.string.capture_warning_gravity_turn), CaptureTexts.warning(gravity, objectTurned = true))
        assertEquals(res(R.string.capture_warning_gravity), CaptureTexts.warning(gravity))
        val advice = listOf(Advice(AdviceKind.MOVE_AROUND, 30.0, 1))
        val both = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), advice)
        val mixed = listOf(record(0), record(1, method = CaptureMethod.TURN_OBJECT))
        assertTrue(CaptureTexts.registeredStationTurned(ready(mixed, both)))
        assertFalse(CaptureTexts.registeredStationTurned(ready(listOf(record(0), record(1)), both)))
        // as in the reconstruction, a turned station the model left out does not loosen the limit: the warning
        // is then about the hold of the phone
        val leftOut = reconstruction(listOf(pose(0, -90.0), pose(1, null)), advice)
        assertFalse(CaptureTexts.registeredStationTurned(ready(mixed, leftOut)))
        assertFalse(CaptureTexts.registeredStationTurned(ready(mixed)))
        // the reminder to turn the object back counts every turned station, registered or not
        assertTrue(CaptureTexts.anyStationTurned(ready(mixed, leftOut)))
        assertFalse(CaptureTexts.anyStationTurned(ready(listOf(record(0), record(1)), both)))
        // the setting alone says nothing about the stations already shot
        val choice = ready().copy(method = CaptureMethod.TURN_OBJECT)
        assertFalse(CaptureTexts.registeredStationTurned(choice))
        assertFalse(CaptureTexts.anyStationTurned(choice))
    }

    @Test
    fun `walk texts`() {
        assertEquals(res(R.string.capture_walk_progress, 18, 35), CaptureTexts.walk(WalkProgress(18.0, 35.0)))
        assertEquals(res(R.string.capture_walk_progress, 18, 35), CaptureTexts.walk(WalkProgress(-18.0, -35.0)))
        assertEquals(res(R.string.capture_walk_arrived), CaptureTexts.walk(WalkProgress(32.0, 35.0)))
        assertEquals(res(R.string.capture_walk_arrived), CaptureTexts.walk(WalkProgress(39.0, 35.0)))
        assertEquals(res(R.string.capture_walk_too_far, 15), CaptureTexts.walk(WalkProgress(50.0, 35.0)))
        assertEquals(res(R.string.capture_walk_wrong_way_right), CaptureTexts.walk(WalkProgress(-15.0, 35.0)))
        assertEquals(res(R.string.capture_walk_wrong_way_left), CaptureTexts.walk(WalkProgress(15.0, -35.0)))
        // a wobble against the advice is not the wrong way yet
        assertEquals(res(R.string.capture_walk_progress, 0, 35), CaptureTexts.walk(WalkProgress(-6.0, 35.0)))
    }

    @Test
    fun `azimuths are told from the front`() {
        assertEquals(res(R.string.capture_azimuth_front), CaptureTexts.azimuth(-90.0))
        assertEquals(res(R.string.capture_azimuth_right, 35), CaptureTexts.azimuth(-56.0))
        assertEquals(res(R.string.capture_azimuth_left, 40), CaptureTexts.azimuth(-130.0))
        assertEquals(res(R.string.capture_azimuth_back), CaptureTexts.azimuth(90.0))
        assertEquals(res(R.string.capture_azimuth_left, 170), CaptureTexts.azimuth(100.0))
        assertEquals(res(R.string.capture_none), CaptureTexts.azimuth(Double.NaN))
    }

    @Test
    fun `the demo garland is turned clockwise where the camera would stand to the right`() {
        assertEquals(res(R.string.capture_demo_turned_none), CaptureTexts.demoTurned(-90.0))
        assertEquals(res(R.string.capture_demo_turned_none), CaptureTexts.demoTurned(-88.0))
        assertEquals(res(R.string.capture_demo_turned_cw, 30), CaptureTexts.demoTurned(-60.0))
        assertEquals(res(R.string.capture_demo_turned_ccw, 30), CaptureTexts.demoTurned(-120.0))
        // the demo camera walks on without wrapping; the turn is told within half a turn, as the model sees it
        assertEquals(res(R.string.capture_demo_turned_ccw, 150), CaptureTexts.demoTurned(120.0))
        assertEquals(res(R.string.capture_demo_turned_cw, 30), CaptureTexts.demoTurned(300.0))
        assertEquals(res(R.string.capture_none), CaptureTexts.demoTurned(Double.NaN))
    }

    @Test
    fun `every verdict has a phrase of its own`() {
        assertDistinct(MapVerdict.entries, CaptureTexts::verdict)
        assertEquals(res(R.string.capture_verdict_excellent), CaptureTexts.verdict(MapVerdict.EXCELLENT))
        assertEquals(res(R.string.capture_verdict_incomplete), CaptureTexts.verdict(MapVerdict.INCOMPLETE))
        assertEquals(res(R.string.capture_verdict_unreliable), CaptureTexts.verdict(MapVerdict.UNRELIABLE))
    }

    @Test
    fun `the statuses have one name, the one the viewer uses`() {
        for (status in LedStatus.entries) {
            assertEquals(res(CaptureTexts.ledStatusRes(status)), CaptureTexts.ledStatus(status))
            assertEquals(CaptureTexts.ledStatusRes(status), statusLabelRes(status))
        }
        assertEquals(R.string.capture_status_interpolated, CaptureTexts.ledStatusRes(LedStatus.INTERPOLATED))
        assertEquals(R.string.capture_status_unknown, CaptureTexts.ledStatusRes(LedStatus.UNKNOWN))
    }
}

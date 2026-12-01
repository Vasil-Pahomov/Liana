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
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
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
        assertDistinct(StationProblem.entries, CaptureTexts::problem)
        assertDistinct(StationProblem.entries, CaptureTexts::problemShort)
        assertDistinct(StationRejection.entries, CaptureTexts::rejection)
        assertDistinct(ReconWarning.entries, CaptureTexts::warning)
        assertDistinct(LinkFailure.entries) { CaptureTexts.linkFailure(it, "") }
        assertDistinct(InterruptReason.entries) { CaptureTexts.interruption(CapturePhase.Interrupted(it)) }
        assertDistinct(LedStatus.entries, CaptureTexts::ledStatus)
        assertDistinct(AdviceKind.entries) { CaptureTexts.advice(Advice(it, degrees = 30.0, stationId = 2)) }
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
        val moved = CaptureTexts.notice(CaptureNotice.StationFinished(StationResult.Added(summary(0, moved = true))))
        assertEquals(res(R.string.capture_problem_moved), (moved as UiText.Res).args[1])
    }

    @Test
    fun `a rejected station tells the top problem or the reason`() {
        val unusable = StationResult.Rejected(StationRejection.UNUSABLE, listOf(StationProblem.CAMERA_MOVED, StationProblem.TOO_FEW_LEDS))
        assertEquals(
            res(R.string.capture_notice_rejected, res(R.string.capture_problem_moved)),
            CaptureTexts.notice(CaptureNotice.StationFinished(unusable)),
        )
        val timeout = StationResult.Rejected(StationRejection.LINK_TIMEOUT)
        assertEquals(
            res(R.string.capture_notice_rejected, res(R.string.capture_rejection_link_timeout)),
            CaptureTexts.notice(CaptureNotice.StationFinished(timeout)),
        )
        val brownOut = CaptureTexts.notice(CaptureNotice.PossibleBrownOut(level = 40, estimatedCurrentA = 9.4, suggestedLevel = 20))
        assertEquals(res(R.string.capture_notice_brown_out, 40, 9.4, 20), brownOut)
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

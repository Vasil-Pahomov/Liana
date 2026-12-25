package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.MappingController
import io.github.vasilpahomov.lianamapper.capture.StationResult
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

enum class AutorunStep { STARTING, AIMING, CAPTURING, WALKING, RECONSTRUCTING, DONE, FAILED }

/** Where an autorun stands, for the screen. */
data class AutorunProgress(
    val stationsWanted: Int,
    /** stations added so far */
    val stationsDone: Int,
    /** stations that were shot and rejected (each is shot again) */
    val rejected: Int,
    val step: AutorunStep,
    /** the line logged at the end: the result, or "autorun: FAILED <reason>" */
    val line: String? = null,
)

/** The autorun could not finish; [message] is the reason for the log. */
class AutorunFailure(reason: String) : Exception(reason)

/** What an autorun ended with. */
class AutorunResult(
    val model: Reconstruction,
    /** stations in the session */
    val stations: Int,
    val rejections: List<StationResult.Rejected>,
    /** measured against the simulator; null when the truth was not given */
    val errors: TruthErrors?,
    val elapsedMs: Long,
) {
    /** The one line for the log: "autorun: stations=8 registered=8 placed=150/150 verified=... medianErr=0.42% ...". */
    fun line(): String {
        val s = model.stats
        return "autorun: stations=$stations registered=${s.stationsRegistered} placed=${s.placed}/${model.ledCount} " +
            "verified=${s.multiView} medianErr=${percent(errors?.medianPct)}% p90Err=${percent(errors?.p90Pct)}% " +
            "complete=${model.guidance.complete} elapsedMs=$elapsedMs"
    }

    private fun percent(v: Double?): String = if (v == null || !v.isFinite()) "nan" else String.format(Locale.ROOT, "%.2f", v)

    companion object {
        fun failedLine(reason: String): String = "autorun: FAILED ${reason.replace('\n', ' ')}"
    }
}

/**
 * Shoots a whole demo session without anybody at the controls, for agents and CI: waits for a calibrated aim,
 * shoots a station, walks [stepDeg] around the garland, and again, then waits for the model of all of them.
 * The same loop runs in the app (MapperViewModel.runDemoAutorun) and, in virtual time, in the end-to-end test.
 *
 * After every walk it tells the controller (MappingController.cameraMoved), so that CaptureState.readyToCapture
 * waits for a preview of the new view; after a station the controller sees to that by itself.
 *
 * @param walk carries the simulated camera around the garland, counter-clockwise seen from above when positive
 * @param truth where the LEDs really are, for [AutorunResult.errors]; null to skip the comparison
 * @param nowMs a clock in milliseconds for the elapsed time
 * @param ensureCamera called before each aim: the camera may have been detached by a screen that went away
 */
class DemoAutorun(
    private val controller: MappingController,
    private val walk: (Double) -> Unit,
    private val truth: List<Vec3>?,
    private val nowMs: () -> Long,
    private val ensureCamera: () -> Unit = {},
    private val limits: Limits = Limits(),
    private val onProgress: (AutorunProgress) -> Unit = {},
) {
    data class Limits(
        /** from a walk to a calibrated aim */
        val aimTimeoutMs: Long = 60_000L,
        /** from the shutter to the beginning of the sequence */
        val startTimeoutMs: Long = 10_000L,
        val stationTimeoutMs: Long = 120_000L,
        val reconstructionTimeoutMs: Long = 300_000L,
        /** a rejected station is shot again this many times before the run gives up */
        val retries: Int = 2,
    )

    /** @throws AutorunFailure when a step does not happen in time or the session breaks */
    suspend fun run(stations: Int, stepDeg: Double): AutorunResult {
        require(stations >= 1) { "stations $stations" }
        val startMs = nowMs()
        val rejections = ArrayList<StationResult.Rejected>()
        var added = 0
        fun progress(step: AutorunStep) = onProgress(AutorunProgress(stations, added, rejections.size, step))

        progress(AutorunStep.STARTING)
        for (i in 0 until stations) {
            if (i > 0) {
                progress(AutorunStep.WALKING)
                walk(stepDeg)
                controller.cameraMoved()
            }
            var tries = 0
            while (true) {
                ensureCamera()
                progress(AutorunStep.AIMING)
                awaitReady()
                progress(AutorunStep.CAPTURING)
                when (val result = shoot()) {
                    is StationResult.Added -> {
                        added++
                        break
                    }
                    is StationResult.Rejected -> {
                        rejections += result
                        if (++tries > limits.retries) {
                            throw AutorunFailure("station ${i + 1} rejected ${tries}x, last ${result.reason} ${result.problems} ${result.detail}".trim())
                        }
                        progress(AutorunStep.AIMING)
                    }
                }
            }
        }
        progress(AutorunStep.RECONSTRUCTING)
        val final = withTimeoutOrNull(limits.reconstructionTimeoutMs) {
            controller.state.first { s ->
                check(s)
                !s.reconstructing && s.reconstruction != null && s.stations.size == added
            }
        } ?: throw AutorunFailure("no model after ${limits.reconstructionTimeoutMs} ms: ${describe(controller.state.value)}")
        val model = final.reconstruction!!
        return AutorunResult(model, final.stations.size, rejections, truth?.let { TruthErrors.of(model, it) }, nowMs() - startMs)
    }

    /**
     * Waits for a calibrated, settled aim. After a station or a walk readyToCapture is false until a preview of the
     * view there is now has been analysed, so this never takes the level of the view before.
     */
    private suspend fun awaitReady() {
        withTimeoutOrNull(limits.aimTimeoutMs) {
            controller.state.first { s ->
                check(s)
                s.readyToCapture
            }
        } ?: throw AutorunFailure("no calibrated aim after ${limits.aimTimeoutMs} ms: ${describe(controller.state.value)}")
    }

    private suspend fun shoot(): StationResult {
        val before = controller.state.value.lastStation
        controller.captureStation()
        // A station that cannot even begin (another LED count) ends without passing through Capturing.
        withTimeoutOrNull(limits.startTimeoutMs) {
            controller.state.first { s ->
                check(s)
                s.phase == CapturePhase.Capturing || (s.lastStation != null && s.lastStation !== before)
            }
        } ?: throw AutorunFailure("the station did not start: ${describe(controller.state.value)}")
        val done = withTimeoutOrNull(limits.stationTimeoutMs) {
            controller.state.first { s ->
                if (s.phase != CapturePhase.Capturing) check(s)
                s.phase != CapturePhase.Capturing && s.lastStation != null && s.lastStation !== before
            }
        } ?: throw AutorunFailure("the station did not end: ${describe(controller.state.value)}")
        return done.lastStation!!
    }

    /** the controller has been seen out of Idle: Idle from now on means it was closed */
    private var started = false

    /** A session that has left the mapping mode does not come back by itself. */
    private fun check(s: CaptureState) {
        when (val phase = s.phase) {
            is CapturePhase.Failed -> throw AutorunFailure("the link failed: ${phase.failure} ${phase.detail}".trim())
            is CapturePhase.Interrupted -> throw AutorunFailure("the mapping mode ended: ${phase.reason} ${phase.detail}".trim())
            // the connection is posted, not yet carried out, when the run begins
            CapturePhase.Idle -> if (started) throw AutorunFailure("the session is closed")
            else -> started = true
        }
    }

    private fun describe(s: CaptureState): String =
        "phase=${s.phase} level=${s.level}/${s.levelCap} settled=${s.levelSettled} calibrated=${s.link.timingCalibrated} " +
            "camera=${s.cameraAttached} stations=${s.stations.size} reconstructing=${s.reconstructing}"
}

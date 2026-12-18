package io.github.vasilpahomov.lianamapper.app.ui.capture

import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AimHint
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.model.StationPose
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.LinkHealth
import io.github.vasilpahomov.lianamapper.capture.StationRecord
import io.github.vasilpahomov.lianamapper.capture.StationSummary

/** Small builders for the states the capture components are tested on. */
internal object CaptureFixtures {
    const val LEDS = 200

    fun summary(
        id: Int,
        turnDeg: Double? = null,
        decoded: Int = 120,
        new: Int = 40,
        shared: Int = 80,
        problems: List<StationProblem> = emptyList(),
        moved: Boolean = false,
        duplicateOf: Int? = null,
    ) = StationSummary(
        stationId = id,
        ledsDecoded = decoded,
        newLeds = new,
        sharedWithEarlier = shared,
        bestOverlap = shared,
        problems = problems,
        phoneMoved = moved,
        gravitySpreadDeg = 0.4,
        driftPx = 0.2,
        headingChangeDeg = turnDeg,
        duplicateOf = duplicateOf,
    )

    /** [method]: how the station was shot (StationMeta.method). */
    fun record(
        id: Int,
        turnDeg: Double? = null,
        method: CaptureMethod = CaptureMethod.WALK_AROUND,
        duplicateOf: Int? = null,
    ) = StationRecord(
        StationCapture(id, emptyList(), null, meta = StationMeta(method = method)),
        summary(id, turnDeg, duplicateOf = duplicateOf),
    )

    /** [azimuthDeg] null: not registered. */
    fun pose(id: Int, azimuthDeg: Double?) = StationPose(id, registered = azimuthDeg != null, azimuthDeg = azimuthDeg)

    fun reconstruction(
        poses: List<StationPose>,
        advice: List<Advice>,
        recommendedDeg: Double? = null,
        complete: Boolean = false,
        stats: ReconStats = ReconStats(ledCount = LEDS),
        sectors: DoubleArray = DoubleArray(36) { Double.NaN },
    ) = Reconstruction(
        ledCount = LEDS,
        leds = emptyList(),
        stations = poses,
        axis = null,
        stats = stats,
        guidance = Guidance(advice, complete, sectors, recommendedDeg),
    )

    fun preview(vararg hints: AimHint) = PreviewStats(
        blobs = emptyList(),
        backgroundLevel = 12.0,
        clippedShare = 0.0,
        medianPeak = 0.4,
        bounds = null,
        suggestedLevel = 8,
        hints = hints.toList(),
    )

    /** Aiming, ready to shoot: the level settled, the timing calibrated, the preview looks good. */
    fun ready(
        stations: List<StationRecord> = emptyList(),
        reconstruction: Reconstruction? = null,
        headingChangeDeg: Double? = null,
    ) = CaptureState(
        phase = CapturePhase.Aiming,
        params = MappingParams(ledCount = LEDS, maxLevel = 100, showMs = 1, timeoutMs = 15_000),
        cameraAttached = true,
        level = 8,
        levelSettled = true,
        levelCap = 100,
        preview = preview(AimHint.LOOKS_GOOD),
        stations = stations,
        sessionLedCount = if (stations.isEmpty()) 0 else LEDS,
        reconstruction = reconstruction,
        link = LinkHealth(roundTripMs = 6.0, pipelineLagMs = 40.0, timingCalibrated = true),
        headingChangeDeg = headingChangeDeg,
    )
}

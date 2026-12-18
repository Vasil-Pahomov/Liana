package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.DecodeOptions
import io.github.vasilpahomov.lianamapper.base.model.FrameVerdict
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationDecoderFactory
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.rig.FrameMeta
import io.github.vasilpahomov.lianamapper.base.rig.FrameSource
import io.github.vasilpahomov.lianamapper.base.rig.GravityReading
import io.github.vasilpahomov.lianamapper.base.rig.GravitySource
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How a station sequence ended: a capture to add, or the reason there is none. Exactly one is non-null. */
internal class StationOutcome(val capture: StationCapture?, val rejected: StationResult.Rejected?)

/**
 * Shoots one station: shows the patterns the decoder asks for and hands it one camera frame per pattern, the
 * first that [FrameGate] lets through after the acknowledgement (docs/mapping.md, section 5.3). The first frame
 * waits [CaptureConfig.stationSettleMs] ([CaptureConfig.turnSettleMs] for [CaptureMethod.TURN_OBJECT]): the phone
 * still rocks from the press of the shutter.
 *
 * Link failures and cancellation propagate to the caller; everything about the station itself comes back as a
 * [StationOutcome].
 */
internal class StationRunner(
    private val link: MapperLink,
    private val clock: MapperClock,
    private val frames: FrameSource,
    private val gravity: GravitySource,
    private val decoders: StationDecoderFactory,
    private val gate: FrameGate,
    private val worker: CoroutineDispatcher,
    private val config: CaptureConfig,
    /** the options of this station's decoder: [CaptureConfig.decodeOptions] with the mode the station started in */
    private val options: DecodeOptions,
    private val params: MappingParams,
    /** fixed for the whole sequence: ALL, the patterns and their complements are compared with each other */
    private val level: Int,
    /** how the viewpoint was reached ([CaptureState.method] when the station started), for StationMeta.method */
    private val method: CaptureMethod = CaptureMethod.WALK_AROUND,
    private val log: CaptureLog = CaptureLog.NONE,
    private val onProgress: (StationProgress) -> Unit,
) {
    /**
     * @param first the meta of the first station of the session, null when this is the first
     * @param sessionIntrinsics the camera the earlier stations were shot with, null when there are none
     */
    suspend fun run(stationId: Int, first: StationMeta?, sessionIntrinsics: CameraIntrinsics?): StationOutcome {
        val camera = frames.meta
        // One set of intrinsics serves every station: a station through another lens would bend the model.
        if (first != null && !sameCamera(first, camera, config.focalToleranceMm)) {
            return rejected(StationRejection.CAMERA_CHANGED, describe(camera))
        }
        if (sessionIntrinsics != null && !sameGeometry(sessionIntrinsics, frames.intrinsics)) {
            return rejected(StationRejection.CAMERA_CHANGED, "${frames.intrinsics}")
        }

        // The touch on the shutter rocks the phone: the reference frames, which every other frame is compared
        // with, wait until it has calmed down. Nothing is sent meanwhile; the garland shows what aiming left on it.
        // A phone on a tripod rocks longer.
        val settleMs = if (method == CaptureMethod.TURN_OBJECT) config.turnSettleMs else config.stationSettleMs
        if (settleMs > 0) delay(settleMs)
        val decoder = withContext(worker) { decoders.create(params.ledCount, options) }
        val total = decoder.framesTotal.coerceAtLeast(0)
        // A decoder that never finishes must not keep the garland flashing for ever. The bound leaves room for
        // every retry the motion tolerance allows (retries + 1 frames per pattern), and for every pattern shown
        // again after a failed pair (once per pair: pattern, complement, pattern, complement).
        val frameLimit = 2 * (options.retriesInRow + 1) * total + 16
        var taken = 0
        var aborted = false
        onProgress(StationProgress(0, total, 0))
        val startNs = clock.nowNs()
        gravity.begin()
        val reading: GravityReading?
        try {
            while (true) {
                val pattern = decoder.currentPattern() ?: break
                // After ABORTED the sequence is over and currentPattern() is expected to say so; a decoder that
                // does not must still not be fed further.
                if (aborted) break
                val ackNs = link.frame(pattern.mask, level)
                var afterNs = gate.thresholdNs(ackNs, params.showMs)
                // the pattern on show stands as long as the decoder stays at it
                val shownAt = decoder.framesDone
                do {
                    // The lag is not time to wait: most of it is the offset of the camera clock (minutes, with a
                    // timestamp base other than the rig's), and the frame that passes it is exposed and delivered
                    // about one pipeline latency after the acknowledgement whatever the offset. Waiting for the lag
                    // would outlast the watchdog of the unit before a stalled camera was noticed.
                    val frame = withTimeoutOrNull(config.frameTimeoutMs) { frames.frameAfter(afterNs) }
                        ?: return rejected(StationRejection.CAMERA_STALLED)
                    taken++
                    // Not recycled: the decoder may keep its reference frames by reference.
                    val feedback = withContext(worker) { decoder.submit(frame) }
                    log.line("station $stationId frame ${decoder.framesDone}/$total ${pattern.role} taken $taken: ${CaptureLog.feedback(feedback)}")
                    // RETRY: mostly the pattern still stands and the next frame of the camera will do. A complement
                    // that failed twice may be the fault of its pattern, though: the decoder then goes back to that
                    // one, which the outer loop shows again, with a fresh acknowledgement and frame gate.
                    afterNs = maxOf(afterNs, frame.timestampNs)
                    onProgress(StationProgress(decoder.framesDone.coerceIn(0, total), total, taken))
                    if (feedback.verdict == FrameVerdict.ABORTED) aborted = true
                    if (taken >= frameLimit && feedback.verdict == FrameVerdict.RETRY) {
                        return rejected(StationRejection.INTERNAL_ERROR, "the decoder does not finish")
                    }
                } while (feedback.verdict == FrameVerdict.RETRY && decoder.framesDone == shownAt)
            }
        } finally {
            // also when the sequence is cut short: the sensor must not go on averaging
            reading = gravity.end()
        }
        val durationMs = (clock.nowNs() - startNs) / NS_PER_MS
        val result = withContext(worker) { decoder.result() }
        val diagnostics = result.diagnostics
        log.line(
            "station $stationId level $level $method ${options.motion}" +
                " ${if (aborted) "aborted" else "decoded"} in $durationMs ms, frames $taken," +
                " gravity spread ${CaptureLog.num(reading?.spreadDeg ?: Double.NaN, 1)} deg:" +
                " ${CaptureLog.diagnostics(diagnostics)}",
        )
        if (aborted) {
            return StationOutcome(null, StationResult.Rejected(StationRejection.ABORTED, diagnostics.problems, "", diagnostics))
        }
        if (!diagnostics.usable) {
            return StationOutcome(null, StationResult.Rejected(StationRejection.UNUSABLE, diagnostics.problems, "", diagnostics))
        }
        val meta = StationMeta(
            level = level,
            exposureNs = camera.exposureNs,
            iso = camera.iso,
            manualExposure = camera.manual,
            focalLengthMm = camera.focalLengthMm,
            physicalCameraId = camera.physicalCameraId,
            gravitySpreadDeg = reading?.spreadDeg ?: Double.NaN,
            headingDeg = gravity.headingDeg(),
            durationMs = durationMs,
            framesTaken = taken,
            method = method,
        )
        // A logical camera may have switched lenses while the patterns ran.
        val cameraAfter = frames.meta
        if (!sameCamera(meta, cameraAfter, config.focalToleranceMm)) {
            return rejected(StationRejection.CAMERA_CHANGED, describe(cameraAfter))
        }
        return StationOutcome(
            StationCapture(
                id = stationId,
                observations = result.observations,
                upInCamera = reading?.upInCamera,
                diagnostics = diagnostics,
                meta = meta,
            ),
            rejected = null,
        )
    }

    private fun rejected(reason: StationRejection, detail: String = "") =
        StationOutcome(null, StationResult.Rejected(reason, detail = detail))

    private fun describe(camera: FrameMeta) = "camera \"${camera.physicalCameraId}\", ${camera.focalLengthMm} mm"

    private companion object {
        const val NS_PER_MS = 1_000_000L
    }
}

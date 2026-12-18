package io.github.vasilpahomov.lianamapper.app.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.google.common.util.concurrent.ListenableFuture
import io.github.vasilpahomov.lianamapper.app.AndroidClock
import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.rig.FrameMeta
import io.github.vasilpahomov.lianamapper.base.rig.FrameSource
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.sensor.defaultIntrinsics
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Why the camera delivers no frames. */
class CameraException(val reason: Reason, detail: String = "", cause: Throwable? = null) :
    Exception(if (detail.isEmpty()) reason.name else "${reason.name}: $detail", cause) {

    enum class Reason {
        /** the CAMERA permission is not granted; asking for it is the business of the UI */
        NO_PERMISSION,

        /** the device has no back camera */
        NO_CAMERA,

        /** the camera could not be set up: CameraX failed to start, the lifecycle is over, the streams were refused */
        UNAVAILABLE,

        /** the camera was bound but no frame came: the lifecycle is not started, or another app holds the camera */
        NO_FRAMES,

        /** [CameraFrameSource.close] was called */
        CLOSED,
    }
}

/**
 * The back camera as a source of luma frames with exposure, focus and white balance held still
 * (docs/mapping.md, section 5.1).
 *
 * CameraX runs a Preview for the screen and an ImageAnalysis stream of about 1600 x 1200 for the capture, both
 * 4:3 and with no view port, so that both show the same field of view ([PreviewMapping] relies on it). The
 * analysis frames are never rotated: the reconstruction and the gravity vector work in the frame of the raw image.
 *
 * Control goes through the Camera2 interop of CameraX. With a camera that offers manual sensor control the
 * auto-exposure is off: 10 ms at the lowest sensitivity, changed only by [stepExposure]. Otherwise the
 * auto-exposure is left to settle, two stops under what it would choose, and is then locked; [stepExposure]
 * moves the compensation, which a locked auto-exposure still follows. The focus is set to 2.5 m where the lens
 * has a calibrated scale and is locked after one autofocus run where it has not. What the camera really did is
 * read back from the capture results ([lastCapture], [meta], [controlApplied], [captureFor]): keys a camera does
 * not support are ignored by it without a word.
 *
 * Frame timestamps are put on the clock of the rig by a [TimestampAligner]: unchanged when the camera stamps in
 * the elapsedRealtime base, moved over from the uptime clock otherwise, and anchored to the arrival of the
 * frames when they fit neither ([timestampBase]).
 *
 * [open] and [close] belong to the screen that shows the preview: open when it starts, close when it stops.
 * Everything else may be called from any thread.
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraFrameSource(
    context: Context,
    /** the clock of the rig: frame timestamps are put on it */
    private val clock: MapperClock = AndroidClock,
) : FrameSource {

    private val appContext: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val handoff = FrameHandoff(BUFFER_POOL)
    private val controlMutex = Mutex()

    /**
     * The last reason a step of the exposure was not even tried, as logged; set under [controlMutex], cleared when
     * a step is tried and when a session is configured. The aiming loop asks again on every pair while it is
     * stuck at the end of the ladder: that is said once, not twice a second until the log has no room left for
     * the stations.
     */
    @Volatile
    private var loggedRefusal: String? = null
    private val captureFlow = MutableStateFlow<CaptureInfo?>(null)
    private val streamingFlow = MutableStateFlow(false)
    private val intrinsicsLock = Any()

    /** the latest capture results, for [captureFor]; guarded by itself */
    private val recent = ArrayDeque<CaptureInfo>()

    @Volatile
    private var session: Session? = null

    /** main thread only */
    private var opening = false

    /** main thread only: counts the calls of [close], so that an [open] still waiting for CameraX sees one */
    private var closings = 0

    @Volatile
    private var cachedIntrinsics: CameraIntrinsics? = null

    init {
        // no camera yet: a consumer that asks for a frame is told so instead of waiting for ever
        handoff.close(CameraException(CameraException.Reason.CLOSED))
    }

    // ---- what the UI, the gravity source and the session file need to know ----

    val isOpen: Boolean get() = session != null

    /** Size of the frames, as they come: not rotated. 0 before the first frame. */
    @Volatile
    var frameWidth: Int = 0
        private set

    @Volatile
    var frameHeight: Int = 0
        private set

    /**
     * The clockwise turn that makes a frame upright on a device held in its natural orientation, as the frames
     * themselves report it (the target rotation of the stream is fixed to ROTATION_0). It is the sensor
     * orientation that SensorGravitySource and [PreviewMapping] ask for, taken from the pipeline that made the
     * frame rather than from a characteristic that a folding phone may change.
     */
    @Volatile
    var rotationDegrees: Int = 0
        private set

    /** SENSOR_ORIENTATION of the camera; the same as [rotationDegrees] unless the device says otherwise. */
    @Volatile
    var sensorOrientationDeg: Int = 0
        private set

    /**
     * True when the camera says it stamps its frames on the clock of the rig (timestamp source REALTIME). When
     * false the stamps are moved over from the uptime clock, which the camera only "roughly" keeps to: the
     * capture then has to measure the lag of the frames instead of trusting the stamps.
     */
    @Volatile
    var timestampsRealtime: Boolean = false
        private set

    /** How the timestamps of the frames were put on the clock of the rig, as far as the frames so far tell. */
    val timestampBase: TimestampBase
        get() = session?.aligner?.base ?: if (timestampsRealtime) TimestampBase.REALTIME else TimestampBase.UPTIME

    /** True when the exposure is set by hand (auto-exposure off), false when it is only locked. */
    @Volatile
    var manualControl: Boolean = false
        private set

    @Volatile
    var focusControl: FocusControl = FocusControl.FIXED_LENS
        private set

    /** True when the capture results confirmed what was last asked of the camera. */
    @Volatile
    var controlApplied: Boolean = false
        private set

    /** The camera in use; empty before [open]. */
    @Volatile
    var cameraId: String = ""
        private set

    /** The lens and sensor data behind [intrinsics], to be kept with a session; null when the camera reports none. */
    @Volatile
    var lensData: LensData? = null
        private set

    /** Where the focal length of [intrinsics] comes from. */
    @Volatile
    var intrinsicsSource: IntrinsicsSource = IntrinsicsSource.TYPICAL_PHONE
        private set

    /** Frames of the stream that went missing (a step of more than 1.5 frame periods between two timestamps). */
    val timestampGaps: Int get() = session?.periods?.gaps ?: 0

    /** The latest capture result of the stream; null until the first one. */
    val lastCapture: StateFlow<CaptureInfo?> = captureFlow.asStateFlow()

    /** True while the camera device is open and streaming; false while another app has it or the screen is stopped. */
    val streaming: StateFlow<Boolean> = streamingFlow.asStateFlow()

    /**
     * What the frames are expected to report now, for [checkCapture]: the exposure that was set (or the locks
     * that the camera has confirmed at least once), and the physical camera and focal length of the capture
     * result that confirmed the control when the camera was opened.
     */
    val controlTarget: ControlTarget
        get() {
            val s = session ?: return ControlTarget()
            val manual = s.plan.manualExposure
            val reference = s.reference
            return ControlTarget(
                manual = manual,
                exposure = if (manual) s.exposure else null,
                aeLock = !manual && s.aeLocked && s.aeLockSeen,
                awbLock = s.awbLocked && s.awbLockSeen,
                physicalCameraId = reference?.physicalCameraId.orEmpty(),
                focalLengthMm = reference?.focalLengthMm ?: Double.NaN,
            )
        }

    /**
     * The capture result of a frame this source delivered, matched by its timestamp; null when it is not among
     * the latest results (about a second of them) or the camera has been closed since.
     */
    fun captureFor(frame: LumaFrame): CaptureInfo? {
        val s = session ?: return null
        val sensorNs = frame.timestampNs - s.aligner.offsetNs
        return synchronized(recent) { recent.lastOrNull { it.sensorTimestampNs == sensorNs } }
    }

    /** What is wrong with a delivered frame as a frame of the capture; null when its capture result is not known. */
    fun checkFrame(frame: LumaFrame): Set<CaptureIssue>? = captureFor(frame)?.let { checkCapture(controlTarget, it) }

    // ---- FrameSource ----

    override val intrinsics: CameraIntrinsics
        get() = cachedIntrinsics ?: defaultIntrinsics(maxOf(frameWidth, 1), maxOf(frameHeight, 1))

    override val framePeriodNs: Long
        get() {
            val reported = captureFlow.value?.frameDurationNs ?: 0L
            if (reported in MIN_FRAME_PERIOD_NS..MAX_FRAME_PERIOD_NS) return reported
            return session?.periods?.periodNs ?: FRAME_DURATION_NS
        }

    override val meta: FrameMeta
        get() {
            val capture = captureFlow.value ?: return FrameMeta()
            val plan = session?.plan
            return FrameMeta(
                exposureNs = capture.exposureNs,
                iso = capture.iso,
                // what the camera says it did, not what it was asked to do
                manual = plan != null && plan.manualExposure && capture.aeOff && plan.focus != FocusControl.AUTO_LOCK,
                focalLengthMm = capture.focalLengthMm,
                physicalCameraId = capture.physicalCameraId,
            )
        }

    /**
     * The first frame that reaches the analyzer after the call and whose exposure started later than [afterNs]
     * on the clock of the rig. Its luma plane is copied only then; give it back with [recycle].
     *
     * @throws CameraException with the reason CLOSED when the camera is (or gets) closed before a frame comes
     * @throws IllegalStateException when another call is waiting already
     */
    override suspend fun frameAfter(afterNs: Long): LumaFrame = handoff.frameAfter(afterNs)

    override fun recycle(frame: LumaFrame) = handoff.recycle(frame)

    override suspend fun stepExposure(direction: Int): Boolean {
        val s = session ?: return false
        if (direction == 0) return false
        return controlMutex.withLock {
            if (session !== s) return false
            // the capture result number before each request: only later results can confirm it
            var mark = 0L
            val ladder = s.plan.ladder
            if (ladder != null) {
                val before = s.exposure
                val next = ladder.step(before, direction)
                if (next == null) {
                    logRefusal("step $direction from ${CameraLog.setting(before)}: end of the ladder")
                    return false
                }
                if (s.refused.refuses(next, System.nanoTime())) {
                    logRefusal("step $direction to ${CameraLog.setting(next)}: refused lately, not tried")
                    return false
                }
                loggedRefusal = null
                val taken = stepConfirmed(
                    before,
                    next,
                    // the field always holds the last value requested, whatever happens after
                    set = { e ->
                        mark = captureFlow.value?.number ?: 0L
                        s.exposure = e
                        s.apply()
                    },
                    confirm = { verify(s, mark) != null },
                )
                s.refused.record(next, taken, System.nanoTime())
                CameraLog.i(
                    "step $direction ${CameraLog.setting(before)} -> ${CameraLog.setting(next)}: " +
                        if (taken) "taken" else "not confirmed, back at ${CameraLog.setting(s.exposure)}",
                )
                taken
            } else {
                val before = s.compensationIndex
                val next = stepCompensation(before, direction, s.compensationRange, s.compensationStepEv)
                if (next == null) {
                    logRefusal("step $direction from compensation $before: end of the range ${s.compensationRange}")
                    return false
                }
                if (s.refused.refuses(next, System.nanoTime())) {
                    logRefusal("step $direction to compensation $next: refused lately, not tried")
                    return false
                }
                loggedRefusal = null
                val taken = stepConfirmed(
                    before,
                    next,
                    // CameraX keeps the index as soon as it is asked for, so the field follows every request: a
                    // step cancelled while it waits leaves both at the same value. The wait for the auto-exposure
                    // is the confirmation's, from the capture results.
                    set = { i ->
                        mark = captureFlow.value?.number ?: 0L
                        s.compensationIndex = i
                        s.requestCompensation(i)
                    },
                    confirm = { i ->
                        // a locked auto-exposure follows the compensation, and says SEARCHING until it is there
                        val settled = awaitCapture(AE_STEP_TIMEOUT_MS, mark) { it.exposureCompensation == i && !it.aeSearching }
                        controlApplied = settled != null
                        (settled ?: captureFlow.value)?.let { handoff.notBefore(s.rigTime(it.sensorTimestampNs)) }
                        settled != null
                    },
                )
                s.refused.record(next, taken, System.nanoTime())
                CameraLog.i(
                    "step $direction compensation $before -> $next: " +
                        if (taken) "taken" else "not confirmed, back at ${s.compensationIndex}",
                )
                taken
            }
        }
    }

    /** Logs why a step was not tried, unless that was the last thing logged about steps. Under [controlMutex]. */
    private fun logRefusal(text: String) {
        if (text == loggedRefusal) return
        loggedRefusal = text
        CameraLog.i(text)
    }

    // ---- lifetime ----

    /**
     * Binds the camera to [lifecycleOwner] and returns when frames are coming and the exposure, the focus and
     * the white balance have settled and are held; that takes a second or two. The lifecycle has to be started
     * (the screen visible), or no frame ever comes.
     *
     * @param surfaceProvider where the preview goes (PreviewView.surfaceProvider); null for no preview
     * @throws CameraException NO_PERMISSION, NO_CAMERA, UNAVAILABLE, NO_FRAMES, or CLOSED when [close] was called
     *   before it returned
     * @throws IllegalStateException when the camera is open already
     */
    suspend fun open(lifecycleOwner: LifecycleOwner, surfaceProvider: Preview.SurfaceProvider?) {
        withContext(Dispatchers.Main.immediate) {
            check(session == null && !opening) { "the camera is open already" }
            opening = true
            try {
                openOnMain(lifecycleOwner, surfaceProvider, closings)
            } finally {
                opening = false
            }
        }
    }

    /**
     * Unbinds the camera. A consumer waiting in [frameAfter] fails with CLOSED, and so does an [open] that has
     * not returned yet. Harmless when not open.
     */
    fun close() {
        if (Looper.myLooper() == Looper.getMainLooper()) closeNow() else main.post { closeNow() }
    }

    private fun closeNow() {
        closings++
        closeOnMain(session)
    }

    /**
     * Lets exposure (where it is not manual), white balance and autofocus settle on what the camera sees now and
     * holds them again. For a camera without manual control this is worth doing while the garland is lit:
     * the lock taken in [open] was metered on whatever the scene was then.
     *
     * @return [controlApplied]
     */
    suspend fun remeter(): Boolean {
        val s = session ?: return false
        settle(s)
        return controlApplied
    }

    /** Everything about the camera and its control in one line, for the diagnostic export. */
    fun describe(): String {
        val s = session ?: return "camera closed"
        val c = captureFlow.value
        val lens = lensData
        return buildString {
            append("camera ").append(cameraId)
            if (c != null && c.physicalCameraId.isNotEmpty() && c.physicalCameraId != cameraId) append(" (physical ").append(c.physicalCameraId).append(')')
            append(", ").append(frameWidth).append('x').append(frameHeight).append(" rotation ").append(rotationDegrees)
            append(", sensor orientation ").append(sensorOrientationDeg)
            append(", timestamps ").append(if (timestampsRealtime) "realtime" else "unknown").append(" as ").append(timestampBase)
            append(", exposure ").append(if (s.plan.manualExposure) "manual" else "locked")
            append(", focus ").append(s.plan.focus)
            append(", applied ").append(controlApplied)
            if (c != null) {
                append(", ").append(c.exposureNs / 1e6).append(" ms ISO ").append(c.iso)
                append(", f ").append(c.focalLengthMm).append(" mm, focus ").append(c.focusDioptres).append(" dpt")
            }
            append(", intrinsics ").append(intrinsicsSource)
            if (lens != null) {
                append(", sensor ").append(lens.sensorWidthMm).append(" mm / ").append(lens.pixelArrayWidth).append(" px")
                append(", active ").append(lens.activeArrayWidth).append('x').append(lens.activeArrayHeight)
            }
            append(", gaps ").append(timestampGaps)
        }
    }

    // ---- inside ----

    /** One opening of the camera: everything that goes away with [close]. */
    private inner class Session(val provider: ProcessCameraProvider) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val executor: ExecutorService = Executors.newSingleThreadExecutor { task -> Thread(task, "liana-analyzer") }
        val firstFrame = CompletableDeferred<Unit>()
        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        val periods = FramePeriodEstimator(FRAME_DURATION_NS)

        var camera: Camera? = null
        var preview: Preview? = null
        var analysis: ImageAnalysis? = null
        var stateLive: LiveData<CameraState>? = null

        @Volatile
        var plan: ControlPlan = planControl(CameraTraits())

        @Volatile
        var aligner = TimestampAligner(realtimeSource = false)

        /** a logical camera made of several: which of them delivers is in the capture results, from Android 10 on */
        @Volatile
        var logical = false

        // control state; guarded by controlMutex once the session is running, read by controlTarget
        @Volatile
        var exposure = ExposureSetting(ExposureLadder.DEFAULT_EXPOSURE_NS, 100)
        var exposureFree = false

        @Volatile
        var aeLocked = false

        @Volatile
        var awbLocked = false
        var compensationRange: IntRange = IntRange.EMPTY
        var compensationStepEv = 0.0
        var compensationIndex = 0

        /** the exposure step this camera did not show lately; forgotten when it settles again */
        val refused = RefusedStep(REFUSED_STEP_RETRY_NS)

        /** the capture result that confirmed the control when the camera was opened */
        @Volatile
        var reference: CaptureInfo? = null

        /** a capture result has shown the lock in effect since it was asked for: the camera reports its state */
        @Volatile
        var aeLockSeen = false

        @Volatile
        var awbLockSeen = false

        // main thread
        var settledOnce = false
        var needsSettle = false

        // analyzer thread
        private var rebasesSeen = 0

        // camera thread
        private var captureCount = 0L
        private var lastLensKey = ""
        private var traceModes = ""
        private var traceAtNs = 0L
        private var traceExposureNs = 0L
        private var traceIso = 0

        private val lenses = HashMap<String, LensData?>()

        val stateObserver = Observer<CameraState> { state ->
            CameraLog.i("state ${state.type}" + (state.error?.let { " error ${it.code}" } ?: "") + " settled $settledOnce")
            val open = state.type == CameraState.Type.OPEN
            if (session === this) streamingFlow.value = open
            if (open) {
                // The camera came back after the screen was stopped or another app had it. What was locked then
                // was metered on a scene that may be gone, and a lock set from the first frame on holds nothing
                // sensible; let it all settle again.
                if (needsSettle) {
                    needsSettle = false
                    scope.launch { settle(this@Session) }
                }
            } else if (settledOnce) {
                needsSettle = true
            }
        }

        val captureTap = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                onCapture(result)
            }
        }

        /** Reads what the camera can do and decides how to hold it; before the streams start. */
        fun configure(id: String) {
            cameraId = id
            val chars = characteristics(id)
            if (chars != null) {
                val traits = readTraits(chars)
                plan = planControl(traits)
                CameraLog.i(CameraLog.traits(id, chars, traits))
                val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                logical = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    capabilities?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
                sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                timestampsRealtime = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            } else {
                plan = planControl(CameraTraits())
                logical = false
                sensorOrientationDeg = 0
                timestampsRealtime = false
            }
            aligner = TimestampAligner(timestampsRealtime)
            CameraLog.i(CameraLog.plan(plan))
            loggedRefusal = null
            plan.ladder?.let { exposure = it.initial }
            manualControl = plan.manualExposure
            focusControl = plan.focus
        }

        fun characteristics(id: String): CameraCharacteristics? = try {
            manager?.getCameraCharacteristics(id)
        } catch (e: Exception) {
            // the camera is gone or disabled by a device policy: go on with what works without knowing it
            null
        }

        /** The lens and sensor data of the camera behind the frames; [physicalId] is the id from a capture result. */
        fun lens(physicalId: String): LensData? = synchronized(lenses) {
            val id = physicalId.ifEmpty { cameraId }
            if (!lenses.containsKey(id)) lenses[id] = characteristics(id)?.let(::readLens)
            lenses[id] ?: if (id != cameraId) lens("") else null
        }

        /** [cameraNs], a timestamp of the camera, on the clock of the rig. */
        fun rigTime(cameraNs: Long): Long = cameraNs + aligner.offsetNs

        fun analyze(image: ImageProxy) {
            try {
                if (session !== this) return
                val arrivedNs = clock.nowNs()
                val width = image.width
                val height = image.height
                val rotation = image.imageInfo.rotationDegrees
                // System.nanoTime() is the uptime clock on Android, the base of cameras that are not REALTIME
                val timestampNs = aligner.toRig(image.imageInfo.timestamp, arrivedNs, System.nanoTime())
                val rebases = aligner.rebases
                if (rebases != rebasesSeen) {
                    // the stamps of this camera fit neither clock and were re-anchored: an older floor is meaningless
                    rebasesSeen = rebases
                    handoff.clearFloor()
                    periods.reset()
                }
                if (width != frameWidth || height != frameHeight || rotation != rotationDegrees || cachedIntrinsics == null) {
                    frameWidth = width
                    frameHeight = height
                    rotationDegrees = rotation
                    refreshIntrinsics(this)
                }
                periods.add(timestampNs)
                firstFrame.complete(Unit)
                val plane = image.planes[0]
                handoff.offer(timestampNs, width, height) { dst ->
                    copyLumaPlane(plane.buffer, plane.rowStride, plane.pixelStride, width, height, dst)
                }
            } catch (e: RuntimeException) {
                // nothing thrown here may reach CameraX: it would stop the stream
            } finally {
                // always: an image that is not closed stalls the stream after a few frames
                image.close()
            }
        }

        private fun onCapture(result: TotalCaptureResult) {
            if (session !== this) return
            val physical = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            } else {
                null
            }
            val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
            val awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
            val info = CaptureInfo(
                sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L,
                number = ++captureCount,
                exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L,
                aeOff = result.get(CaptureResult.CONTROL_AE_MODE) == CameraMetadata.CONTROL_AE_MODE_OFF,
                aeSearching = aeState == CameraMetadata.CONTROL_AE_STATE_SEARCHING,
                aeConverged = aeState == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
                    aeState == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED,
                aeLocked = aeState == CameraMetadata.CONTROL_AE_STATE_LOCKED,
                awbConverged = awbState == CameraMetadata.CONTROL_AWB_STATE_CONVERGED,
                awbLocked = awbState == CameraMetadata.CONTROL_AWB_STATE_LOCKED,
                lensMoving = result.get(CaptureResult.LENS_STATE) == CameraMetadata.LENS_STATE_MOVING,
                exposureCompensation = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0,
                focalLengthMm = result.get(CaptureResult.LENS_FOCAL_LENGTH)?.toDouble() ?: Double.NaN,
                focusDioptres = result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.toDouble() ?: Double.NaN,
                // Which camera of a logical one delivers cannot be known before Android 10: said so with an
                // empty id rather than with the id of the logical camera, which would never be seen to change.
                physicalCameraId = physical ?: if (logical) "" else cameraId,
            )
            if (aeLocked && info.aeLocked) aeLockSeen = true
            if (awbLocked && info.awbLocked) awbLockSeen = true
            synchronized(recent) {
                recent.addLast(info)
                while (recent.size > RECENT_RESULTS) recent.removeFirst()
            }
            captureFlow.value = info
            val lensKey = "${info.physicalCameraId}/${info.focalLengthMm}"
            if (lensKey != lastLensKey) {
                lastLensKey = lensKey
                refreshIntrinsics(this)
            }
            trace(result, info)
        }

        /** A line in the log when what the camera reports changed (see [CameraLog]). */
        private fun trace(result: TotalCaptureResult, info: CaptureInfo) {
            try {
                val nowNs = System.nanoTime()
                val modes = CameraLog.modes(result)
                val moved = abs(info.exposureNs - traceExposureNs) > TRACE_CHANGE * traceExposureNs ||
                    abs(info.iso - traceIso) > TRACE_CHANGE * traceIso
                val due = modes != traceModes ||
                    (moved && nowNs - traceAtNs >= TRACE_MIN_GAP_NS) ||
                    nowNs - traceAtNs >= TRACE_HEARTBEAT_NS
                if (!due) return
                traceModes = modes
                traceAtNs = nowNs
                traceExposureNs = info.exposureNs
                traceIso = info.iso
                val target = expected()
                val wanted = when {
                    target.manual -> "manual " + (target.exposure?.let(CameraLog::setting) ?: "?")
                    exposureFree -> "auto (focusing)"
                    else -> "lock $aeLocked comp $compensationIndex"
                }
                CameraLog.i(
                    "capture #${info.number} ${CameraLog.ms(info.exposureNs)} ms ISO ${info.iso}" +
                        " frame ${CameraLog.ms(info.frameDurationNs)} ms $modes cam ${info.physicalCameraId}" +
                        " | want $wanted awbLock $awbLocked applied $controlApplied",
                )
            } catch (e: RuntimeException) {
                // a log line is not worth a broken capture callback
            }
        }

        /** The frames are expected to show this when what [options] asks for is in effect. */
        fun expected(): ControlTarget {
            val manual = plan.manualExposure && !exposureFree
            return ControlTarget(manual = manual, exposure = if (manual) exposure else null, aeLock = !manual && aeLocked)
        }

        fun options(): CaptureRequestOptions {
            val p = plan
            val b = CaptureRequestOptions.Builder()
            if (p.manualExposure && !exposureFree) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure.exposureNs)
                b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, exposure.iso)
                b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, FRAME_DURATION_NS)
            } else {
                if (aeLocked) b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
                // a fixed rate keeps the auto-exposure from stretching the frames in a dark room
                p.fixedFps?.let { b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it, it)) }
            }
            if (p.focus == FocusControl.MANUAL_DISTANCE) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, p.focusDioptres)
            }
            if (awbLocked) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            p.noiseReductionMode?.let { b.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            p.edgeMode?.let { b.setCaptureRequestOption(CaptureRequest.EDGE_MODE, it) }
            if (p.srgbToneCurve) {
                // one known curve for every frame: the decoder undoes it, and a curve the camera adapts from
                // frame to frame would change the picture between a pattern and its complement
                b.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                b.setCaptureRequestOption(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
            }
            b.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && p.rotateAndCropNone) {
                // on a folding phone or in a window the system may turn and crop the buffers by itself
                b.setCaptureRequestOption(CaptureRequest.SCALER_ROTATE_AND_CROP, CameraMetadata.SCALER_ROTATE_AND_CROP_NONE)
            }
            return b.build()
        }

        /**
         * Hands the whole set of options to the camera: setting replaces what was set before, so a partial set
         * would drop the rest. True when the camera took it.
         */
        suspend fun apply(): Boolean {
            val control = camera?.cameraControl ?: return false
            return try {
                val done = Camera2CameraControl.from(control).setCaptureRequestOptions(options())
                withTimeoutOrNull(APPLY_TIMEOUT_MS) {
                    done.await()
                    true
                } == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // replaced by a newer set, or the camera closed meanwhile
                false
            }
        }

        /**
         * Asks for an exposure compensation without waiting for it. CameraX completes the future of the request
         * only once the auto-exposure has converged at the new value, which can take longer than any fixed wait:
         * a timeout there says nothing about the request. Only a future that has already failed (an index out of
         * range, the camera not active) means it was not taken; whether the frames got there is for the capture
         * results to show.
         */
        fun requestCompensation(index: Int): Boolean {
            val control = camera?.cameraControl ?: return false
            return try {
                val done = control.setExposureCompensationIndex(index)
                if (done.isDone) done.get()
                true
            } catch (e: ExecutionException) {
                false
            } catch (e: RuntimeException) {
                // a cancelled future, or a control that throws instead of failing its future
                false
            }
        }

        suspend fun compensate(index: Int): Boolean {
            val control = camera?.cameraControl ?: return false
            return try {
                val done = control.setExposureCompensationIndex(index)
                withTimeoutOrNull(APPLY_TIMEOUT_MS) {
                    done.await()
                    true
                } == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }

        /** One autofocus run at the centre; the lens then stays where the run ended until the camera is closed. */
        suspend fun lockFocus() {
            val cam = camera ?: return
            try {
                val centre = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
                val action = FocusMeteringAction.Builder(centre, FocusMeteringAction.FLAG_AF).disableAutoCancel().build()
                if (!cam.cameraInfo.isFocusMeteringSupported(action)) return
                withTimeoutOrNull(FOCUS_TIMEOUT_MS) { cam.cameraControl.startFocusAndMetering(action).await() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // a run that failed leaves the lens somewhere, held all the same
            }
        }
    }

    /** @param closingsBefore [closings] when [open] was called */
    private suspend fun openOnMain(lifecycleOwner: LifecycleOwner, surfaceProvider: Preview.SurfaceProvider?, closingsBefore: Int) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw CameraException(CameraException.Reason.NO_PERMISSION)
        }
        val provider = try {
            ProcessCameraProvider.awaitInstance(appContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CameraException(CameraException.Reason.UNAVAILABLE, e.message.orEmpty(), e)
        }
        // A close() while CameraX was starting found no session to close: binding now would leave the camera
        // open behind the back of a screen that has stopped, and the next open() refused.
        if (closings != closingsBefore) throw CameraException(CameraException.Reason.CLOSED)
        val id = try {
            if (!provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) throw CameraException(CameraException.Reason.NO_CAMERA)
            Camera2CameraInfo.from(provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)).cameraId
        } catch (e: CameraException) {
            throw e
        } catch (e: Exception) {
            throw CameraException(CameraException.Reason.NO_CAMERA, e.message.orEmpty(), e)
        }

        val s = Session(provider)
        captureFlow.value = null
        synchronized(recent) { recent.clear() }
        cachedIntrinsics = null
        lensData = null
        intrinsicsSource = IntrinsicsSource.TYPICAL_PHONE
        frameWidth = 0
        frameHeight = 0
        rotationDegrees = 0
        controlApplied = false
        handoff.reopen()
        session = s
        try {
            s.configure(id)

            val fourByThree = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            val analysisBuilder = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(fourByThree)
                        // whatever the camera has nearest to it: a little more rather than less
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(ANALYSIS_WIDTH, ANALYSIS_HEIGHT), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                        )
                        .build()
                )
                // frames nobody waits for are dropped by the camera, not queued
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                // fixed, so that rotationDegrees of the frames does not follow the display
                .setTargetRotation(Surface.ROTATION_0)
            // only to see the capture results: the request options go through Camera2CameraControl
            Camera2Interop.Extender(analysisBuilder).setSessionCaptureCallback(s.captureTap)
            val analysis = analysisBuilder.build()
            analysis.setAnalyzer(s.executor) { image -> s.analyze(image) }
            val preview = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(fourByThree).build())
                .build()
            preview.setSurfaceProvider(surfaceProvider)
            s.analysis = analysis
            s.preview = preview

            val camera = try {
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                throw CameraException(CameraException.Reason.UNAVAILABLE, e.message.orEmpty(), e)
            }
            s.camera = camera
            val exposureState = camera.cameraInfo.exposureState
            if (exposureState.isExposureCompensationSupported) {
                val range = exposureState.exposureCompensationRange
                s.compensationRange = range.lower..range.upper
                s.compensationStepEv = exposureState.exposureCompensationStep.toDouble()
                s.compensationIndex = initialCompensation(s.compensationRange, s.compensationStepEv)
            }
            val states = camera.cameraInfo.cameraState
            s.stateLive = states
            // for ever, not with the lifecycle: the transitions of a stopped screen are the ones that matter
            states.observeForever(s.stateObserver)

            // In the scope of the session, which close() cancels: otherwise an open() that close() overtook would
            // sit out every timeout of the settle before it noticed, and refuse the next open() meanwhile.
            val settled = s.scope.async {
                // from the first frame on, so that nothing has to settle twice
                s.apply()
                withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MS) { s.firstFrame.await() }
                    ?: throw CameraException(CameraException.Reason.NO_FRAMES)
                settle(s)
            }
            s.reference = try {
                settled.await()
            } catch (e: CancellationException) {
                // close() cancelled the scope of the session, while the caller itself goes on
                if (session !== s) throw CameraException(CameraException.Reason.CLOSED)
                throw e
            }
            if (session !== s) throw CameraException(CameraException.Reason.CLOSED)
            s.settledOnce = true
        } catch (e: Throwable) {
            closeOnMain(s)
            throw e
        }
    }

    private fun closeOnMain(s: Session?) {
        if (s == null || session !== s) return
        session = null
        streamingFlow.value = false
        s.scope.cancel()
        s.stateLive?.removeObserver(s.stateObserver)
        // an open() that is still waiting for its first frame
        s.firstFrame.completeExceptionally(CameraException(CameraException.Reason.CLOSED))
        try {
            s.analysis?.clearAnalyzer()
            val bound = listOfNotNull(s.preview, s.analysis)
            if (bound.isNotEmpty()) s.provider.unbind(*bound.toTypedArray())
        } catch (e: RuntimeException) {
            // never bound, or the provider was shut down
        }
        s.executor.shutdown()
        handoff.close(CameraException(CameraException.Reason.CLOSED))
    }

    /**
     * Lets what is automatic find its values, then holds everything.
     *
     * An autofocus run needs a picture it can see, and at 10 ms and the lowest sensitivity a room is black: with
     * a lens that has to be focused that way the exposure stays automatic until the focus is locked.
     *
     * Meanwhile no frame goes to a consumer: a settle also runs when the camera comes back in the middle of a
     * capture, with the locks off and the controls of the frames ([controlTarget]) relaxed.
     *
     * @return the capture result that confirmed the control; the latest one when none did in time
     */
    private suspend fun settle(s: Session): CaptureInfo? = controlMutex.withLock {
        if (session !== s) return@withLock null
        handoff.hold()
        CameraLog.i("settle: begin, exposure ${CameraLog.setting(s.exposure)} compensation ${s.compensationIndex}")
        try {
            val plan = s.plan
            // a camera that comes back may take what it did not before
            s.refused.clear()
            s.aeLocked = false
            s.awbLocked = false
            s.aeLockSeen = false
            s.awbLockSeen = false
            s.exposureFree = plan.manualExposure && plan.focus == FocusControl.AUTO_LOCK
            var mark = captureFlow.value?.number ?: 0L
            s.apply()
            if (!plan.manualExposure) s.compensate(s.compensationIndex)
            if (!plan.manualExposure || s.exposureFree) {
                awaitCapture(AE_SETTLE_TIMEOUT_MS, mark) { it.aeConverged }
            }
            if (plan.awbLock) {
                awaitCapture(AWB_SETTLE_TIMEOUT_MS, mark) { it.awbConverged }
            }
            if (plan.focus == FocusControl.AUTO_LOCK) s.lockFocus()

            s.exposureFree = false
            s.aeLocked = !plan.manualExposure && plan.aeLock
            s.awbLocked = plan.awbLock
            mark = captureFlow.value?.number ?: 0L
            val taken = s.apply()
            // sets the floor below which the frames are not handed out once released
            val seen = verify(s, mark)
            if (!taken) controlApplied = false
            CameraLog.i("settle: end, options taken $taken, confirmed ${seen != null}")
            seen ?: captureFlow.value
        } finally {
            // runs before the mutex is given back, so a settle that follows holds the frames again after this
            handoff.release()
        }
    }

    /**
     * Waits for a capture result that shows what was asked for, and keeps the frames from before it away from
     * the capture.
     *
     * @return the result that showed it; null when none did in time
     */
    private suspend fun verify(s: Session, mark: Long): CaptureInfo? {
        val target = s.expected()
        val seen = awaitCapture(VERIFY_TIMEOUT_MS, mark) { checkCapture(target, it).isEmpty() }
        controlApplied = seen != null
        if (seen == null) {
            val last = captureFlow.value
            CameraLog.w(
                "verify: not confirmed in ${VERIFY_TIMEOUT_MS} ms, want $target, last " +
                    (last?.let { "#${it.number} ${CameraLog.ms(it.exposureNs)} ms ISO ${it.iso} aeOff ${it.aeOff} " + checkCapture(target, it) } ?: "none"),
            )
        }
        (seen ?: captureFlow.value)?.let { handoff.notBefore(s.rigTime(it.sensorTimestampNs)) }
        return seen
    }

    /** The first capture result after number [after] that satisfies [wanted]; null when none comes in time. */
    private suspend fun awaitCapture(timeoutMs: Long, after: Long, wanted: (CaptureInfo) -> Boolean): CaptureInfo? =
        withTimeoutOrNull(timeoutMs) { captureFlow.first { it != null && it.number > after && wanted(it) } }

    private fun refreshIntrinsics(s: Session) = synchronized(intrinsicsLock) {
        val width = frameWidth
        val height = frameHeight
        if (width <= 0 || height <= 0) return@synchronized
        val capture = captureFlow.value
        val characteristics = s.lens(capture?.physicalCameraId.orEmpty())
        // the focal length of the frames themselves: a zoom lens or a switch of the physical camera changes it
        val focal = capture?.focalLengthMm ?: Double.NaN
        val lens = if (characteristics != null && focal.isFinite() && focal > 0.0) characteristics.copy(focalLengthMm = focal) else characteristics
        val estimate = estimateIntrinsics(lens, width, height)
        lensData = lens
        intrinsicsSource = estimate.source
        cachedIntrinsics = estimate.intrinsics
    }

    private companion object {
        const val ANALYSIS_WIDTH = 1600
        const val ANALYSIS_HEIGHT = 1200
        const val BUFFER_POOL = 4
        const val RECENT_RESULTS = 32
        const val MIN_FRAME_PERIOD_NS = 4_000_000L
        const val MAX_FRAME_PERIOD_NS = 250_000_000L
        const val FIRST_FRAME_TIMEOUT_MS = 8000L
        const val APPLY_TIMEOUT_MS = 2000L
        const val AE_SETTLE_TIMEOUT_MS = 2500L
        const val AWB_SETTLE_TIMEOUT_MS = 1500L
        /** the auto-exposure following a compensation step, as long as it may take to settle at all */
        const val AE_STEP_TIMEOUT_MS = AE_SETTLE_TIMEOUT_MS
        const val FOCUS_TIMEOUT_MS = 4000L
        const val VERIFY_TIMEOUT_MS = 1500L

        /** a refused exposure step is tried again after this long at most once */
        const val REFUSED_STEP_RETRY_NS = 10_000_000_000L

        /** the log: an exposure or sensitivity change worth a line, the least time between such lines, the heartbeat */
        const val TRACE_CHANGE = 0.03
        const val TRACE_MIN_GAP_NS = 500_000_000L
        const val TRACE_HEARTBEAT_NS = 5_000_000_000L

        val DIRECT = Executor { it.run() }

        fun readTraits(c: CameraCharacteristics) = CameraTraits(
            capabilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty(),
            aeModes = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.toList().orEmpty(),
            afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty(),
            exposureRangeNs = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { it.lower..it.upper },
            sensitivityRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { it.lower..it.upper },
            minFocusDioptres = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE),
            focusCalibration = c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION),
            focusDistanceSettable = c.availableCaptureRequestKeys.contains(CaptureRequest.LENS_FOCUS_DISTANCE),
            aeLockAvailable = c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true,
            awbLockAvailable = c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true,
            noiseReductionModes = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty(),
            edgeModes = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList().orEmpty(),
            tonemapModes = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toList().orEmpty(),
            rotateAndCropModes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                c.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES)?.toList().orEmpty()
            } else {
                emptyList()
            },
            fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.map { it.lower..it.upper }.orEmpty(),
        )

        /** The geometry of a camera; the focal length is that of the lens list, the capture results replace it. */
        fun readLens(c: CameraCharacteristics): LensData? {
            val physical = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
            val pixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return null
            val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
            val preCorrection = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
            return LensData(
                focalLengthMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.toDouble() ?: Double.NaN,
                sensorWidthMm = physical.width.toDouble(),
                sensorHeightMm = physical.height.toDouble(),
                pixelArrayWidth = pixels.width,
                pixelArrayHeight = pixels.height,
                activeArrayWidth = active.width(),
                activeArrayHeight = active.height(),
                preCorrectionWidth = preCorrection?.width() ?: 0,
                preCorrectionHeight = preCorrection?.height() ?: 0,
                calibration = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.map { it.toDouble() }.orEmpty(),
            )
        }

        /**
         * Waits for a future of CameraX. Giving up the wait does not cancel the camera operation, which runs to
         * its end by itself; a future that was cancelled fails the wait like any other failure, so that it is
         * not taken for the cancellation of the coroutine.
         */
        suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { continuation ->
            addListener(
                {
                    try {
                        continuation.resume(get())
                    } catch (e: ExecutionException) {
                        continuation.resumeWithException(e.cause ?: e)
                    } catch (e: Exception) {
                        continuation.resumeWithException(IllegalStateException("the camera operation was cancelled", e))
                    }
                },
                DIRECT,
            )
        }
    }
}

package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.DecodeOptions
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import io.github.vasilpahomov.lianamapper.base.model.ReconOptions
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationDiagnostics
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.DeviceInfo
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams

/** Why the unit is no longer in the mapping mode although the session wants it to be. */
enum class InterruptReason {
    /** somebody chose an effect, switched the garland off or started an update */
    PLAYER,

    /** the unit heard nothing for its timeout */
    WATCHDOG,

    /** another client started mapping */
    PREEMPTED,

    /** the strip was reconfigured: the LED count may have changed */
    SETTINGS,

    /** the connection to the unit is gone */
    DISCONNECTED,

    /** [MappingController.pause] (the app went to the background) or [MappingController.pauseByUser] was called */
    PAUSED,

    /** the unit says it is not mapping and did not say why */
    OTHER,
}

sealed interface CapturePhase {
    /** nothing started yet, or the controller is closed */
    data object Idle : CapturePhase

    /** asking the unit who it is and entering the mapping mode */
    data object Connecting : CapturePhase

    /**
     * In the mapping mode without blinking: no camera is attached, or a viewer pattern is shown
     * ([CaptureState.shownPattern]). The mode is kept alive.
     */
    data object Standby : CapturePhase

    /** the garland blinks ALL / NONE, the level and the frame timing are being calibrated */
    data object Aiming : CapturePhase

    /** a station sequence is running, see [CaptureState.progress] */
    data object Capturing : CapturePhase

    /**
     * The mapping mode ended; [MappingController.resumeByUser] enters it again, and so does [MappingController.resume]
     * when it was [MappingController.pause] that ended it.
     */
    data class Interrupted(
        val reason: InterruptReason,
        /** the reason in the words of the unit ("player", "inactive", ...), for a log */
        val detail: String = "",
        /** a station was being shot and is lost */
        val stationDropped: Boolean = false,
        /** the connection dropped in the middle of a station: the power supply may have sagged, lower the level */
        val possibleBrownOut: Boolean = false,
    ) : CapturePhase

    /** Connecting failed, or the link broke its contract; [MappingController.connect] tries again. */
    data class Failed(val failure: LinkFailure, val detail: String = "") : CapturePhase
}

/** Why a station was not added to the session. */
enum class StationRejection {
    /** the decoder gave up after too many unusable frames in a row */
    ABORTED,

    /** decoded, but not good enough to use (see the problems) */
    UNUSABLE,

    /** the focal length, the physical camera or the frame size differ from the first station */
    CAMERA_CHANGED,

    /** the unit has another number of LEDs than the stations shot so far */
    LED_COUNT_CHANGED,

    /** the unit did not answer a command */
    LINK_TIMEOUT,

    /** the mapping mode ended during the sequence */
    MAPPING_ENDED,

    /** the connection dropped during the sequence */
    DISCONNECTED,

    /** the camera delivered no frame in time */
    CAMERA_STALLED,

    /** the camera went away, the app was paused or the session was cleared during the sequence */
    CANCELLED,

    /** the decoder or the camera threw */
    INTERNAL_ERROR,
}

/** How an attempt to shoot a station ended. */
sealed interface StationResult {
    /**
     * The steadiness the station was shot with ([CaptureState.motion] when it started; [MotionTolerance.TRIPOD]
     * for a station of [CaptureMethod.TURN_OBJECT]). Set when the station ran to its end: [Added], or [Rejected] by
     * the station itself (ABORTED, UNUSABLE, CAMERA_CHANGED, CAMERA_STALLED, a decoder that does not finish). Null
     * when it was cut short from outside (LINK_TIMEOUT, DISCONNECTED, MAPPING_ENDED, CANCELLED, a decoder or a
     * camera that threw) or never started (LED_COUNT_CHANGED); such a rejection names no problem of the decoder.
     * Advice about the station is worded by it, not by the setting of the moment: the user may change the setting
     * while the station runs, or before reading what became of it.
     */
    val motion: MotionTolerance?

    /**
     * How the viewpoint of the station was reached ([CaptureState.method] when it started); set and null exactly
     * as [motion]. Like [motion], it words the advice about the station: turn the object, or move the phone.
     */
    val method: CaptureMethod?

    /** the station is in [CaptureState.stations] */
    data class Added(
        val summary: StationSummary,
        override val motion: MotionTolerance? = null,
        override val method: CaptureMethod? = null,
    ) : StationResult

    /** the station was not added */
    data class Rejected(
        val reason: StationRejection,
        /** what the decoder complained about, most important first; empty when it did not get to say */
        val problems: List<StationProblem> = emptyList(),
        /** for a log, not for the user */
        val detail: String = "",
        /** the measurements of the decoder, when the sequence ran to its end */
        val diagnostics: StationDiagnostics? = null,
        override val motion: MotionTolerance? = null,
        override val method: CaptureMethod? = null,
    ) : StationResult
}

/** Something to tell the user once. Typed: the UI chooses the words. */
sealed interface CaptureNotice {
    /** a station sequence ended, one way or the other */
    data class StationFinished(val result: StationResult) : CaptureNotice

    /** The connection dropped while the garland was lit for a station: advise [suggestedLevel]. */
    data class PossibleBrownOut(val level: Int, val estimatedCurrentA: Double, val suggestedLevel: Int) : CaptureNotice

    /** the unit did not answer while aiming or idling; the session goes on */
    data object LinkTimeout : CaptureNotice

    /** the camera delivers no frames */
    data object CameraStalled : CaptureNotice

    /** the camera or the preview analysis threw; aiming goes on */
    data class CameraError(val detail: String) : CaptureNotice

    /** the exposure of the camera was changed because the LED level alone could not fix the brightness */
    data class ExposureStepped(val direction: Int) : CaptureNotice

    /** the reconstruction threw; there is no model for the present stations */
    data class ReconstructionFailed(val detail: String) : CaptureNotice

    /** the unit now has [actual] LEDs, the stations were shot with [expected]: clear the session to go on */
    data class LedCountChanged(val expected: Int, val actual: Int) : CaptureNotice

    /** a bug in the session logic was caught; the session goes on */
    data class InternalError(val detail: String) : CaptureNotice
}

data class StationProgress(
    /** patterns decoded so far and patterns of the whole sequence; 0 <= framesDone <= framesTotal */
    val framesDone: Int,
    val framesTotal: Int,
    /** camera frames handed to the decoder, the rejected ones included */
    val framesTaken: Int = 0,
)

/**
 * A station of the session with what it added.
 *
 * [headingReference]: the zero [StationCapture.meta]'s headingDeg was measured from. Every camera attached to the
 * controller counts as a new one (a rotation vector sensor registered again may have another zero), so the
 * headings of two stations are compared only when both references are non-null and equal. Null for a station
 * that came in by [MappingController.restore]: its zero is not known any more. Null as well for a station of
 * [CaptureMethod.TURN_OBJECT]: the object turned, not the phone, so its heading tells nothing of the view.
 *
 * [motion]: how still the camera was said to be when the station was shot ([CaptureState.motion] then; always
 * [MotionTolerance.TRIPOD] for a station of [CaptureMethod.TURN_OBJECT], whose phone stands on a tripod); it sets
 * how much sway of the accelerometer [StationSummary.phoneMoved] forgives. Null for a restored station of
 * [CaptureMethod.WALK_AROUND], whose mode is not saved: it is judged as [MotionTolerance.STEADY]. A restored station
 * of [CaptureMethod.TURN_OBJECT] is [MotionTolerance.TRIPOD] again.
 *
 * How the viewpoint was reached is in the meta of [capture] (StationMeta.method), for a restored station too.
 */
data class StationRecord(
    val capture: StationCapture,
    val summary: StationSummary,
    val headingReference: Int? = null,
    val motion: MotionTolerance? = null,
)

data class LinkHealth(
    /** typical time from a frame command to its acknowledgement, milliseconds; NaN before the first one */
    val roundTripMs: Double = Double.NaN,
    /**
     * What is added to "acknowledgement + showMs" before a frame is taken, milliseconds: a few for a camera with
     * honest timestamps, the measured offset of the camera clock otherwise (negative when its timestamps run
     * behind). NaN without a camera.
     */
    val pipelineLagMs: Double = Double.NaN,
    /** enough ALL/NONE toggles were seen by the camera to trust [pipelineLagMs] */
    val timingCalibrated: Boolean = false,
)

/** A pattern shown for the viewer. */
data class ShownPattern(val litLeds: Int, val level: Int)

/** Everything a UI shows of a mapping session. Immutable; a new value for every change. */
data class CaptureState(
    val phase: CapturePhase = CapturePhase.Idle,
    val device: DeviceInfo? = null,
    val params: MappingParams? = null,
    val cameraAttached: Boolean = false,

    /** the LED level in use, 0 before the unit told its limits; constant while [phase] is Capturing */
    val level: Int = 0,
    /**
     * The last preview asked for no other level. False until a preview was analysed at [level], and false again
     * after a station and after [MappingController.cameraMoved], until a preview of the view there is now says so.
     */
    val levelSettled: Boolean = false,
    /**
     * The spots of the garland stood where they stood over the last [CaptureConfig.settledPairs] previews: nothing
     * in front of the camera moves. An object turned a moment ago sways for a while, and a hand in the picture
     * changes the spots. Computed with either [method]; [readyToCapture] waits for it with
     * [CaptureMethod.TURN_OBJECT] only. False while not aiming, after a station and after
     * [MappingController.cameraMoved], until enough previews of the view there is now say so.
     */
    val objectSettled: Boolean = false,
    /**
     * The spots of the latest preview pair do not stand where they stood just before the latest station that was
     * added: the object was turned since that station, or the camera moved, or something stands in front of it.
     * They are compared with the last pair analysed before the shutter of that station
     * ([CaptureConfig.turnedShiftPx]), whatever happened in between: a station that was not added, an aim begun
     * anew (a link timeout, a pause, the camera attached again) or a jump of the view
     * ([MappingController.cameraMoved], the demo's walk or turn) does not make it forget the station. With
     * [objectSettled] it says that the object has been turned and has come to rest since. False when there is
     * nothing to compare with: before the first station, and after [MappingController.restore],
     * [MappingController.clear] or [MappingController.removeStation] until a station is added again (the
     * reference is the latest station added, never an earlier one); also when the last pair before that station
     * showed fewer than three spots or a view from before a jump. False while not aiming and right after a station,
     * until a preview says otherwise. Computed with either [method].
     */
    val objectMoved: Boolean = false,
    /** the level fixed by the user, null when it is chosen automatically */
    val levelOverride: Int? = null,
    /** the highest level the current budget and the unit allow with every LED lit; 0 before the unit told its limits */
    val levelCap: Int = 0,
    /** total LED current the user allows, amperes */
    val currentBudgetA: Double = PowerBudget.DEFAULT_BUDGET_A,
    /** estimated current with every LED lit at [level], amperes */
    val estimatedCurrentA: Double = 0.0,
    /**
     * How still the user says the camera is held ([MappingController.setMotionTolerance]): how much motion the
     * decoder forgives, and how much sway of the accelerometer a station may show before it is called moved.
     * A station takes the value it had when it started; a change during one counts from the next. A station of
     * [CaptureMethod.TURN_OBJECT] is shot as [MotionTolerance.TRIPOD] whatever this says.
     */
    val motion: MotionTolerance = MotionTolerance.STEADY,
    /**
     * How the viewpoints are reached ([MappingController.setCaptureMethod]): the phone carried around the garland,
     * or the object turned in front of a phone on a tripod. A station takes the value it had when it started; a
     * change during one counts from the next. With [CaptureMethod.TURN_OBJECT] a station is decoded as from a
     * tripod, waits [CaptureConfig.turnSettleMs] after the shutter, and gets no heading reference
     * ([StationRecord.headingReference] is null): StationMeta.headingDeg still holds the gyroscope's heading of the
     * phone on its tripod, kept for the record and never compared. [headingChangeDeg] is null and [readyToCapture]
     * waits for [objectSettled].
     */
    val method: CaptureMethod = CaptureMethod.WALK_AROUND,

    /** what the camera saw in the last ALL / NONE pair; null before the first one and while not aiming */
    val preview: PreviewStats? = null,
    /** non-null exactly while [phase] is Capturing */
    val progress: StationProgress? = null,

    val stations: List<StationRecord> = emptyList(),
    /** how the last attempt to shoot a station ended; null before the first, during one and after clear / restore */
    val lastStation: StationResult? = null,
    /** LEDs of the garland the stations were shot with; 0 while there are none */
    val sessionLedCount: Int = 0,
    /** the camera all stations share; null while there are none */
    val intrinsics: CameraIntrinsics? = null,
    /** the model of [stations]; null when there are none, while the first one is computed, or after a failure */
    val reconstruction: Reconstruction? = null,
    /** [stations] changed and a model of them is being computed; [reconstruction] is the previous one meanwhile */
    val reconstructing: Boolean = false,

    val link: LinkHealth = LinkHealth(),
    /**
     * How far the camera has turned since the last station by the gyroscope, degrees in (-180, 180]: "you have
     * walked about N degrees". Positive counter-clockwise seen from above - the phone turned left, its holder
     * walked to the right around the garland - the same sense as Advice.degrees. Null without a gyroscope,
     * without a station, while not aiming, and when the last station was shot with another heading reference
     * ([StationRecord.headingReference]: before the camera was attached again, restored, or shot by turning the
     * object): never a guess. Null while [method] is [CaptureMethod.TURN_OBJECT]: the phone stands still and the
     * gyroscope sees nothing of the turn of the object.
     */
    val headingChangeDeg: Double? = null,
    /** the viewer pattern on the garland; non-null only while [phase] is Standby */
    val shownPattern: ShownPattern? = null,

    /** the latest thing to tell the user; [noticeSeq] grows with every new one, the same notice included */
    val notice: CaptureNotice? = null,
    val noticeSeq: Long = 0L,
) {
    val captures: List<StationCapture> get() = stations.map { it.capture }

    /**
     * True when [MappingController.captureStation] would start a station now. A careful UI also waits for
     * [levelSettled] and [LinkHealth.timingCalibrated]: a few seconds of aiming.
     */
    val canCapture: Boolean get() = phase == CapturePhase.Aiming && cameraAttached

    /**
     * [canCapture], the level has settled and the frame timing is calibrated: the moment to offer the shutter.
     * With [CaptureMethod.TURN_OBJECT] the object must also be at rest ([objectSettled]): it sways after a turn.
     * False right after a station and after [MappingController.cameraMoved] until fresh previews confirm it.
     */
    val readyToCapture: Boolean
        get() = canCapture && levelSettled && link.timingCalibrated &&
            (method == CaptureMethod.WALK_AROUND || objectSettled)

    /** The unit is in the mapping mode as far as the session knows. */
    val mapping: Boolean
        get() = phase == CapturePhase.Standby || phase == CapturePhase.Aiming || phase == CapturePhase.Capturing
}

/** Tunables of a session; the defaults are meant to work. */
data class CaptureConfig(
    val currentBudgetA: Double = PowerBudget.DEFAULT_BUDGET_A,
    /** current of one LED at full white, amperes */
    val ledCurrentA: Double = PowerBudget.LED_FULL_WHITE_A,
    /** the level aiming starts from: bare WS2812B clip a sensor from about 15 */
    val initialLevel: Int = 8,
    /** how long ALL and NONE are each shown while aiming: 200 ms is 2.5 blinks a second */
    val blinkHalfPeriodMs: Long = 200L,
    /**
     * How long a half-blink may be stretched to wait for the camera to show the change, when the camera saw
     * the garland change a moment ago. Camera pipelines up to about this slow can be measured.
     */
    val transitionWaitMs: Long = 1000L,
    /** how often the mode is kept alive while nothing else is sent; never more than a third of the unit's timeout */
    val holdIntervalMs: Long = 4000L,
    /**
     * No frame from the camera for this long is a stalled camera: none at all while aiming, none for the pattern
     * on show during a station. Keep it well below the timeout of the unit: nothing is sent while waiting.
     */
    val frameTimeoutMs: Long = 3000L,
    /** how long leaving the mapping mode may take when pausing or shutting down */
    val endTimeoutMs: Long = 1500L,
    /**
     * After the shutter is pressed the phone still rocks from the touch: the first frame of a station (NONE, the
     * dark half of its reference) is taken only after this pause, and the accelerometer starts to listen then.
     * Nothing is sent to the unit meanwhile; keep it well below [holdIntervalMs].
     */
    val stationSettleMs: Long = 700L,
    /**
     * [stationSettleMs] for a station of [CaptureMethod.TURN_OBJECT]: the touch rocks a phone on a tripod longer
     * than one held in the hands, a light tripod most of all.
     */
    val turnSettleMs: Long = 1500L,
    /**
     * [CaptureState.objectSettled] compares the spots of a preview pair with those of the pair before: the
     * brightest so many of them are looked for. The brightest are the LEDs, not the garland's light elsewhere,
     * and their positions are the most exact ones (sub-pixel: the top of a parabola through the logarithms of the
     * smoothed difference, good to 0.1 to 0.3 px for a well exposed spot).
     */
    val settledSpots: Int = 32,
    /**
     * A spot is matched to the nearest spot of the pair before within this distance, pixels: a pixel or two of
     * sway is matched and measured, a spot that moved farther counts as unmatched.
     */
    val settledMatchPx: Double = 4.0,
    /**
     * A pair is still when its matched spots moved less than this, median, pixels. Two pictures of a still object
     * differ by 0.2 to 0.5 px; 1 px is the registration residual the decoder forgives a tripod.
     */
    val settledShiftPx: Double = 1.0,
    /**
     * A pair is still only when at least 3 spots, and at least this share of the spots compared in either pair,
     * were matched: a hand in the picture hides some spots and adds others.
     */
    val settledMatchedShare: Double = 0.7,
    /** so many still pairs in a row make a settled object: about 1.2 s at 2.5 pairs a second */
    val settledPairs: Int = 3,
    /**
     * [CaptureState.objectMoved]: the spots of a preview stand where they stood before the latest station when they
     * are matched as for [CaptureState.objectSettled] ([settledSpots], [settledMatchPx], [settledMatchedShare]) and
     * moved less than this, median, pixels. More than [settledShiftPx]: a forgotten turn leaves the scatter of the
     * previews and whatever the touch of the shutter did to a phone on a tripod, a pixel or two. A turn of even
     * 5 degrees moves the LEDs at the front of an object 0.3 m from its axis, 1.5 m from the camera, some 25 px, out
     * of [settledMatchPx]. An object with little depth in sight shows a turn less: a wreath 0.4 m across standing
     * face-on 2 m away keeps most of its spots within reach up to about 15 degrees, and a turn of 30 is told.
     */
    val turnedShiftPx: Double = 3.0,
    /**
     * A larger spread of the accelerometer during a station means the phone was moving: the station is kept, with
     * the advice that it may be a little less accurate. This is the limit of a station shot as
     * [MotionTolerance.STEADY] and of a restored walk-around station, whose mode is not saved; see
     * [gravitySpreadLimitDeg].
     */
    val maxGravitySpreadDeg: Double = 2.0,
    /**
     * The limit for [MotionTolerance.TRIPOD]: a camera on a tripod that sways this much was knocked. Stations of
     * [CaptureMethod.TURN_OBJECT] are judged by it.
     */
    val tripodGravitySpreadDeg: Double = 1.0,
    /** the limit for [MotionTolerance.HANDHELD]: a free hand always sways, only a real swing is worth a word */
    val handheldGravitySpreadDeg: Double = 5.0,
    /** stations whose focal lengths differ by more were not shot through the same lens */
    val focalToleranceMm: Double = 0.01,
    /**
     * The options of every station's decoder; its [DecodeOptions.motion] is the mode a session starts in. A
     * station of [CaptureMethod.TURN_OBJECT] is decoded with [MotionTolerance.TRIPOD].
     */
    val decodeOptions: DecodeOptions = DecodeOptions(),
    val reconOptions: ReconOptions = ReconOptions(),
    val timing: FrameGate.Options = FrameGate.Options(),
) {
    /** The spread of the accelerometer above which a station shot as [motion] counts as moved; null: not known. */
    fun gravitySpreadLimitDeg(motion: MotionTolerance?): Double = when (motion) {
        MotionTolerance.TRIPOD -> tripodGravitySpreadDeg
        MotionTolerance.HANDHELD -> handheldGravitySpreadDeg
        MotionTolerance.STEADY, null -> maxGravitySpreadDeg
    }
}

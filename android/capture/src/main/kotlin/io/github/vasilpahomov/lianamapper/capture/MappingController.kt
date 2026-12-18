package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.Blob
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.PreviewAnalyzer
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.ReconstructionInput
import io.github.vasilpahomov.lianamapper.base.model.Reconstructor
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationDecoderFactory
import io.github.vasilpahomov.lianamapper.base.rig.DeviceInfo
import io.github.vasilpahomov.lianamapper.base.rig.FrameSource
import io.github.vasilpahomov.lianamapper.base.rig.GravitySource
import io.github.vasilpahomov.lianamapper.base.rig.LinkEvent
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One mapping session against one unit: drives the unit and the camera, decides which frame belongs to which
 * pattern and keeps everything a UI shows in [state].
 *
 * The link and the clock are given for the whole life of the controller. The camera side comes and goes with
 * the capture screen: [attachCamera] / [detachCamera]. Without a camera the session stays in the mapping mode
 * (kept alive with "hold"), so the viewer can light LEDs with [showPattern].
 *
 * Every command is fire-and-forget: it returns at once, never throws, and what it led to shows in [state]
 * (the phase, the list of stations, [CaptureState.lastStation], [CaptureState.notice]). Commands are carried
 * out one after another by a single coroutine of [scope], so they may be called from any thread; [cameraMoved]
 * alone takes effect in [state] before it returns. Cancelling [scope] stops everything and leaves the mapping
 * mode; [close] does the same and then closes the link.
 *
 * Two kinds of pause keep the mapping mode off, and each is undone only by its own resume: the app in the
 * background ([pause] / [resume]) and the user ([pauseByUser] / [resumeByUser]). The mode is entered again when
 * neither holds any more.
 *
 * @param scope runs the session; its dispatcher only shuffles messages (the main thread will do)
 * @param worker where frames are decoded and analysed; never the caller's thread
 * @param reconWorker where the reconstruction runs; it must not be a single thread shared with [worker], or a
 *   slow reconstruction would hold up the decoding of the next station
 */
class MappingController(
    private val link: MapperLink,
    private val clock: MapperClock,
    private val decoders: StationDecoderFactory,
    private val analyzer: PreviewAnalyzer,
    private val reconstructor: Reconstructor,
    scope: CoroutineScope,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    private val config: CaptureConfig = CaptureConfig(),
    private val reconWorker: CoroutineDispatcher = worker,
    private val log: CaptureLog = CaptureLog.NONE,
) {
    private val _state = MutableStateFlow(CaptureState(currentBudgetA = config.currentBudgetA, motion = config.decodeOptions.motion))

    /** The one source of truth for the UI. */
    val state: StateFlow<CaptureState> = _state.asStateFlow()

    // ---- commands (all fire-and-forget) ----

    /**
     * Asks the unit who it is and enters the mapping mode; aiming starts when a camera is attached. Also the
     * way out of [CapturePhase.Failed], and it ends a [pauseByUser]. Ignored while the mapping mode is on.
     */
    fun connect() = post(Msg.Connect)

    /**
     * The app is in the foreground again: undoes [pause]. The mapping mode is entered again only when it was
     * [pause] that left it - not after [pauseByUser], and not when something else had ended it (an effect chosen
     * on the web page, another client, the watchdog) unless [resumeByUser] came meanwhile: coming back to the app
     * is not a request to take the garland back. Does nothing in any other phase, so the app may call it whenever
     * it comes to the foreground.
     */
    fun resume() = post(Msg.Resume)

    /**
     * The app goes to the background: leaves the mapping mode and stops the loops until [resume]. A running
     * station is lost.
     */
    fun pause() = post(Msg.Pause)

    /**
     * The user pauses the session: leaves the mapping mode and stops the loops until [resumeByUser] (or
     * [connect]); the app going to the background and coming back does not end it. A running station is lost.
     */
    fun pauseByUser() = post(Msg.UserPause)

    /**
     * The user takes the session up again: ends [pauseByUser] and enters the mapping mode again after any
     * interruption ([CapturePhase.Interrupted]). While the app is in the background ([pause]) the mode is
     * entered at its [resume]. Not a retry of [CapturePhase.Failed]: that is [connect].
     */
    fun resumeByUser() = post(Msg.UserResume)

    /**
     * The capture screen is visible: the camera is running. Aiming starts if the mapping mode is on.
     *
     * The headings of [gravity] are not compared with those of the stations shot before this call: a rotation
     * vector sensor registered again may count from another zero. So [CaptureState.headingChangeDeg] is null,
     * and the turn to the next station unknown, until a station has been shot with this camera.
     */
    fun attachCamera(frames: FrameSource, gravity: GravitySource) = post(Msg.Attach(frames, gravity))

    /**
     * The camera was carried to another view at once (the demo's walk, or its turn of the garland):
     * [CaptureState.levelSettled] and [CaptureState.objectSettled], and with them [CaptureState.readyToCapture], are
     * false when this returns and stay so until previews whose pairs began after this call say otherwise.
     * [CaptureState.objectMoved] is left to the previews: it compares the spots with those of the latest station,
     * and the new view moves them. A phone walked by hand, or an object turned by hand, needs no call: the previews
     * follow it.
     */
    fun cameraMoved() {
        if (!closed) views.moved()
    }

    /** The camera is going away. A running station is lost; the mapping mode stays on. */
    fun detachCamera() = post(Msg.Detach)

    /** Shoots a station from where the camera is now. Ignored unless [CaptureState.canCapture]. */
    fun captureStation() = post(Msg.Capture)

    /** Takes a station out; the others are summarised and modelled again. An unknown id is ignored. */
    fun removeStation(id: Int) = post(Msg.Remove(id))

    /** Forgets every station. */
    fun clear() = post(Msg.Clear)

    /**
     * Continues a saved session: [stations] replace the present ones and the model is computed again.
     * [intrinsics] and [ledCount] are those the stations were shot with.
     */
    fun restore(stations: List<StationCapture>, intrinsics: CameraIntrinsics, ledCount: Int) =
        post(Msg.Restore(stations.toList(), intrinsics, ledCount))

    fun restore(session: MappingSession) = restore(session.stations, session.intrinsics, session.ledCount)

    /** The total LED current the patterns may draw, amperes. Takes effect after a running station. */
    fun setCurrentBudget(amperes: Double) = post(Msg.Budget(amperes))

    /** Fixes the LED level (still capped by the budget); null gives it back to the calibration. */
    fun setLevelOverride(level: Int?) = post(Msg.Override(level))

    /**
     * How still the camera is held ([CaptureState.motion]): how much motion the decoder forgives and how much sway
     * of the accelerometer a station may show before it is called moved. Takes effect at the next station; the
     * stations shot so far keep the mode they were shot in.
     */
    fun setMotionTolerance(motion: MotionTolerance) = post(Msg.Motion(motion))

    /**
     * How the viewpoints are reached ([CaptureState.method]): the phone carried around the garland, or the object
     * turned in front of a phone on a tripod. Takes effect at the next station; the stations shot so far keep the
     * method they were shot with (StationMeta.method). [CaptureState.headingChangeDeg] is null from the moment
     * [CaptureMethod.TURN_OBJECT] is chosen.
     */
    fun setCaptureMethod(method: CaptureMethod) = post(Msg.Method(method))

    /**
     * Shows a pattern for the viewer (one LED, a plane) and keeps it shown; needs no camera. Aiming stops while
     * it is shown. The level is capped by the current budget for the LEDs of [mask]. Calling it again replaces
     * the pattern; when calls come faster than the unit answers, the latest wins. Asked for while the mapping
     * mode is off, the pattern appears when the mode is entered. Ignored while a station is being shot and when
     * [mask] does not have the size the unit expects (one given before the unit told its LED count is dropped
     * then, if it does not fit).
     */
    fun showPattern(mask: ByteArray, level: Int) = post(Msg.Show(mask.copyOf(), level))

    /** Ends [showPattern]: the garland goes dark, or back to blinking when a camera is attached. */
    fun stopPattern() = post(Msg.Hide)

    /**
     * Ends the session: leaves the mapping mode (sends "end" itself, within [CaptureConfig.endTimeoutMs]), then
     * closes the link. Returns at once; the controller is useless afterwards.
     */
    fun close() {
        if (closed) return
        closed = true
        actor.cancel()
        // The actor leaves the mode on its way out (shutdown); the link is closed after that, or at once when the
        // actor is over already (its scope was cancelled before). A link whose close() also says "end" has nothing
        // left to say then: OkHttpMapperLink sends it only for a mode it still believes on.
        actor.invokeOnCompletion {
            try {
                link.close()
            } catch (e: Exception) {
                // nothing to do about a link that cannot even close
            }
        }
    }

    // ---- the actor ----

    private enum class Kind { NONE, CONNECT, STANDBY, PATTERN, AIMING, STATION }

    private sealed interface Msg {
        data object Connect : Msg
        data object Resume : Msg
        data object Pause : Msg
        data object UserPause : Msg
        data object UserResume : Msg
        class Attach(val frames: FrameSource, val gravity: GravitySource) : Msg
        data object Detach : Msg
        data object Capture : Msg
        class Remove(val id: Int) : Msg
        data object Clear : Msg
        class Restore(val stations: List<StationCapture>, val intrinsics: CameraIntrinsics, val ledCount: Int) : Msg
        class Budget(val amperes: Double) : Msg
        class Override(val level: Int?) : Msg
        class Motion(val motion: MotionTolerance) : Msg
        class Method(val method: CaptureMethod) : Msg
        class Show(val mask: ByteArray, val level: Int) : Msg
        data object Hide : Msg
        class Link(val event: LinkEvent) : Msg
        class Connected(val gen: Int, val info: DeviceInfo, val params: MappingParams) : Msg
        class LinkFailed(val gen: Int, val kind: Kind, val error: MapperLinkException) : Msg
        class Crashed(val gen: Int, val kind: Kind, val error: Throwable) : Msg
        class StationDone(
            val gen: Int,
            val outcome: StationOutcome,
            val intrinsics: CameraIntrinsics,
            val headingReference: Int?,
            val motion: MotionTolerance,
            val method: CaptureMethod,
        ) : Msg
        class ReconDone(val wanted: Int, val result: Result<Reconstruction>) : Msg
    }

    /** [headingReference]: see [StationRecord.headingReference]; a new one for every camera attached */
    private class Camera(val frames: FrameSource, val gravity: GravitySource, val headingReference: Int)

    /** what the viewer asked for */
    private class Pattern(val mask: ByteArray, val level: Int)

    /** what goes to the unit: the level capped; a new object for every command to send */
    private class Shown(val mask: ByteArray, val level: Int)

    private val inbox = Channel<Msg>(Channel.UNLIMITED)

    @Volatile
    private var closed = false

    /** the level the calibration arrived at; the level in use is this or the override, capped */
    @Volatile
    private var autoLevel = config.initialLevel.coerceIn(1, 255)

    /** read by the pattern activity, written by the actor */
    private val shownFlow = MutableStateFlow<Shown?>(null)

    /** grows with every [cameraMoved]; a preview counts only when its pair began under the present number */
    private val views = ViewGeneration(_state)

    /**
     * The view ([views]) the pair of [CaptureState.preview] began under: a preview of the view before a jump does
     * not show where the spots stand for a station shot now. Written by the aiming loop with the preview.
     */
    @Volatile
    private var previewView = -1

    /**
     * The spots of the last pair analysed before the shutter of the latest station added, which
     * [CaptureState.objectMoved] compares the previews with; null when there is no such station (none yet, or the
     * list restored, cleared or shortened since) or no such pair. Written by the actor, read by the aiming loop.
     */
    @Volatile
    private var turnReference: List<Blob>? = null

    // Everything below is touched by the actor coroutine only; the activities it starts get what they need as
    // arguments and report back through the inbox.
    private lateinit var actorScope: CoroutineScope
    private var camera: Camera? = null
    private var gate: FrameGate? = null
    private var mapping = false
    private var activity: Job? = null
    private var activityKind = Kind.NONE
    private var activityGen = 0
    private var pattern: Pattern? = null
    private var nextStationId = 0
    private var reconJob: Job? = null
    private var reconWanted = 0

    /** [pauseByUser] holds: only [resumeByUser] or [connect] enter the mode again */
    private var userPaused = false

    /** [pause] holds (the app is in the background): the mode is entered at [resume], not before */
    private var backgrounded = false

    /** [resumeByUser] came while [backgrounded]: [resume] enters the mode whatever interrupted it */
    private var resumeAsked = false

    /** the [Camera.headingReference] of the latest camera attached */
    private var headingReferences = 0

    /** the spots before the shutter of the running station: [turnReference] once it is added */
    private var shotSpots: List<Blob>? = null

    // Started undispatched and declared last: the subscription to the link events exists before the constructor
    // returns, and every field above is initialised when the body runs.
    private val actor: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        supervisorScope {
            actorScope = this
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    link.events.collect { inbox.trySend(Msg.Link(it)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // A failed child of a supervisor goes to the uncaught-exception handler: on Android, a crash.
                    // Without the events the session still notices a lost unit by its failing commands.
                    notify(CaptureNotice.InternalError("link events: $e"))
                }
            }
            try {
                for (msg in inbox) {
                    try {
                        handle(msg)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        notify(CaptureNotice.InternalError(e.toString()))
                    }
                }
            } finally {
                shutdown()
            }
        }
    }

    private fun post(msg: Msg) {
        if (!closed) inbox.trySend(msg)
    }

    private suspend fun handle(msg: Msg) {
        when (msg) {
            Msg.Connect -> {
                userPaused = false
                startConnect()
            }
            Msg.Resume -> {
                backgrounded = false
                val asked = resumeAsked
                resumeAsked = false
                // only a mode that a pause left: the user's pause holds, an interruption waits for the user
                val phase = _state.value.phase
                if (!userPaused && phase is CapturePhase.Interrupted && (asked || phase.reason == InterruptReason.PAUSED)) {
                    startConnect()
                }
            }
            Msg.Pause -> {
                backgrounded = true
                pauseNow()
            }
            Msg.UserPause -> {
                userPaused = true
                resumeAsked = false
                pauseNow()
            }
            Msg.UserResume -> {
                userPaused = false
                // nobody looks at a garland blinking in the background: the app's resume enters the mode
                if (_state.value.phase is CapturePhase.Interrupted) {
                    if (backgrounded) resumeAsked = true else startConnect()
                }
            }
            is Msg.Attach -> {
                dropStation(StationRejection.CANCELLED)
                stopModeActivity()
                val g = FrameGate(config.timing)
                camera = Camera(msg.frames, msg.gravity, ++headingReferences)
                gate = g
                _state.update {
                    it.copy(
                        cameraAttached = true, preview = null, levelSettled = false, objectSettled = false,
                        objectMoved = false, headingChangeDeg = null, link = health(g),
                    )
                }
                enterMode()
            }
            Msg.Detach -> {
                // forgotten first: a station dropped here ends in standby, not in aiming without a camera
                camera = null
                gate = null
                dropStation(StationRejection.CANCELLED)
                stopModeActivity()
                _state.update {
                    // without a camera a session in the mapping mode can only stand by
                    val phase = if (it.phase == CapturePhase.Aiming || it.phase == CapturePhase.Capturing) CapturePhase.Standby else it.phase
                    leveled(
                        it.copy(
                            cameraAttached = false, phase = phase, progress = null, preview = null,
                            levelSettled = false, objectSettled = false, objectMoved = false, headingChangeDeg = null,
                            link = health(null),
                        )
                    )
                }
                enterMode()
            }
            Msg.Capture -> startStation()
            is Msg.Remove -> {
                val s = _state.value
                val kept = s.stations.filter { it.capture.id != msg.id }
                if (kept.size != s.stations.size) {
                    forgetTurnReference()
                    setStations(
                        kept.map { it.capture }, kept.map { it.headingReference }, kept.map { it.motion },
                        s.intrinsics, s.sessionLedCount,
                    )
                }
            }
            Msg.Clear -> replaceStations(emptyList(), null, 0)
            is Msg.Restore -> replaceStations(msg.stations, msg.intrinsics, msg.ledCount)
            is Msg.Budget -> if (msg.amperes.isFinite()) {
                _state.update { leveled(it.copy(currentBudgetA = msg.amperes.coerceIn(MIN_BUDGET_A, MAX_BUDGET_A))) }
                val params = _state.value.params
                // the cap of the pattern on show has changed with the budget
                if (activityKind == Kind.PATTERN && params != null) {
                    publishPattern(params)?.let { shown -> _state.update { it.copy(shownPattern = shown) } }
                }
            }
            is Msg.Override -> {
                _state.update { leveled(it.copy(levelOverride = msg.level?.coerceIn(1, 255))) }
            }
            // read when a station starts: a running one keeps the mode it started in
            is Msg.Motion -> _state.update { it.copy(motion = msg.motion) }
            // the same; and the gyroscope has nothing to say about an object turned in front of a still phone
            is Msg.Method -> _state.update {
                val turning = msg.method == CaptureMethod.TURN_OBJECT
                it.copy(method = msg.method, headingChangeDeg = if (turning) null else it.headingChangeDeg)
            }
            is Msg.Show -> if (activityKind != Kind.STATION && fits(msg.mask)) {
                pattern = Pattern(msg.mask, msg.level)
                val params = _state.value.params
                if (mapping && params != null) {
                    // A pattern on show is replaced without stopping the loop that keeps the mode alive.
                    val shown = if (activityKind == Kind.PATTERN) publishPattern(params) else null
                    if (shown != null) _state.update { it.copy(shownPattern = shown) } else restartMode()
                }
            }
            Msg.Hide -> {
                pattern = null
                shownFlow.value = null
                if (activityKind == Kind.PATTERN) restartMode()
            }
            is Msg.Link -> if (mapping) {
                val during = activityKind == Kind.STATION
                stopModeActivity()
                when (val event = msg.event) {
                    is LinkEvent.MappingEnded -> interrupted(reasonOf(event.reason), event.reason, during)
                    LinkEvent.Disconnected -> interrupted(InterruptReason.DISCONNECTED, "", during)
                }
            } else {
                nameInterruption(msg.event)
            }
            is Msg.Connected -> if (finished(msg.gen)) {
                mapping = true
                _state.update { leveled(it.copy(device = msg.info, params = msg.params)) }
                val expected = _state.value.sessionLedCount
                if (expected != 0 && expected != msg.params.ledCount) {
                    notify(CaptureNotice.LedCountChanged(expected, msg.params.ledCount))
                }
                enterMode()
            }
            is Msg.LinkFailed -> if (finished(msg.gen)) linkFailed(msg.kind, msg.error)
            is Msg.Crashed -> if (finished(msg.gen)) {
                when (msg.kind) {
                    // a decoder or a camera that throws costs the station, not the session
                    Kind.STATION -> {
                        finishStation(StationResult.Rejected(StationRejection.INTERNAL_ERROR, detail = msg.error.toString()))
                        enterMode()
                    }
                    // only a link that throws something it has not promised gets here
                    else -> giveUp(LinkFailure.PROTOCOL, msg.error.toString())
                }
            }
            is Msg.StationDone -> if (finished(msg.gen)) {
                stationDone(msg.outcome, msg.intrinsics, msg.headingReference, msg.motion, msg.method)
            }
            is Msg.ReconDone -> reconDone(msg)
        }
    }

    /** True when the message comes from the activity that is current: its job is then over. */
    private fun finished(gen: Int): Boolean {
        if (gen != activityGen) return false
        activity = null
        activityKind = Kind.NONE
        return true
    }

    private fun launchActivity(kind: Kind, block: suspend (gen: Int) -> Unit) {
        val gen = ++activityGen
        activityKind = kind
        activity = actorScope.launch {
            try {
                block(gen)
            } catch (e: CancellationException) {
                throw e
            } catch (e: MapperLinkException) {
                inbox.trySend(Msg.LinkFailed(gen, kind, e))
            } catch (e: Throwable) {
                inbox.trySend(Msg.Crashed(gen, kind, e))
            }
        }
    }

    /** Stops whatever is running, a connection attempt included; what it may have posted is ignored. */
    private suspend fun stopActivity() {
        val job = activity
        activityGen++
        activity = null
        activityKind = Kind.NONE
        job?.cancelAndJoin()
    }

    private suspend fun stopModeActivity() {
        if (activityKind != Kind.CONNECT) stopActivity()
    }

    private suspend fun restartMode() {
        stopModeActivity()
        enterMode()
    }

    /**
     * Starts what the session does while nothing else is asked of it: the viewer pattern, aiming, or keeping
     * the mode alive in the dark. Does nothing while the mode is off or something is still running.
     */
    private fun enterMode() {
        val params = _state.value.params
        if (!mapping || params == null || activity != null) return
        val cam = camera
        val g = gate
        val shown = publishPattern(params)
        // The phase and the level change in one step, and before the loops start: they read the level.
        when {
            shown != null -> {
                _state.update {
                    leveled(
                        it.copy(
                            phase = CapturePhase.Standby, progress = null, shownPattern = shown, preview = null,
                            levelSettled = false, objectSettled = false, objectMoved = false, headingChangeDeg = null,
                        )
                    )
                }
                launchActivity(Kind.PATTERN) { showPatterns(params) }
            }
            cam != null && g != null -> {
                // A new aim has no pair before its first one to compare the spots with. objectMoved compares them
                // with the latest station instead: it is false already when aiming starts from another phase, and
                // an aim begun anew while aiming (a link timeout) keeps what the last pair said, as the preview.
                _state.update {
                    leveled(
                        it.copy(
                            phase = CapturePhase.Aiming, progress = null, shownPattern = null, objectSettled = false,
                        )
                    )
                }
                launchActivity(Kind.AIMING) {
                    AimingLoop(link, clock, cam.frames, analyzer, g, worker, config, params, AimHost(cam, g), log).run()
                }
            }
            else -> {
                _state.update {
                    leveled(
                        it.copy(
                            phase = CapturePhase.Standby, progress = null, shownPattern = null, preview = null,
                            levelSettled = false, objectSettled = false, objectMoved = false, headingChangeDeg = null,
                        )
                    )
                }
                launchActivity(Kind.STANDBY) {
                    // the garland is not left lit by whatever was shown last
                    link.frame(LedPattern.none(params.ledCount), 0)
                    while (true) {
                        delay(holdIntervalMs(params))
                        link.hold()
                    }
                }
            }
        }
    }

    /** A viewer mask the unit would take; before the unit told its LED count any is kept, and checked later. */
    private fun fits(mask: ByteArray): Boolean {
        val params = _state.value.params ?: return true
        return mask.size == LedPattern.maskSize(params.ledCount)
    }

    /**
     * Hands the viewer pattern to the pattern activity, its level capped for the LEDs it lights, and returns
     * what the state should say about it. Null when there is none (a mask of the wrong size is dropped).
     */
    private fun publishPattern(params: MappingParams): ShownPattern? {
        val p = pattern ?: return null
        if (p.mask.size != LedPattern.maskSize(params.ledCount)) {
            pattern = null
            shownFlow.value = null
            return null
        }
        val lit = PowerBudget.litCount(p.mask, params.ledCount)
        val cap = PowerBudget.levelCap(lit, _state.value.currentBudgetA, params.maxLevel, config.ledCurrentA)
        val level = p.level.coerceIn(0, cap)
        shownFlow.value = Shown(p.mask, level)
        return ShownPattern(lit, level)
    }

    /** Sends every new viewer pattern, the latest when several came meanwhile, and "hold" in between. */
    private suspend fun showPatterns(params: MappingParams): Nothing {
        val interval = holdIntervalMs(params)
        var sent: Shown? = null
        while (true) {
            val want = shownFlow.value
            if (want != null && want !== sent) {
                link.frame(want.mask, want.level)
                sent = want
            } else {
                link.hold()
            }
            withTimeoutOrNull(interval) { shownFlow.first { it != null && it !== sent } }
        }
    }

    private fun holdIntervalMs(params: MappingParams): Long =
        minOf(config.holdIntervalMs, params.timeoutMs / 3L).coerceAtLeast(MIN_HOLD_INTERVAL_MS)

    /**
     * One aim: a new one for every aiming loop, so the spots of a pair are compared with those of the pair before
     * only within one aim ([CaptureState.objectSettled]). [CaptureState.objectMoved] compares them with those of the
     * latest station ([turnReference]) in every aim.
     */
    private inner class AimHost(private val cam: Camera, private val g: FrameGate) : AimingLoop.Host {
        // Touched by the aiming loop only, one preview after another.
        /** the spots of the pair before and the view it began under; null before the first pair of this aim */
        private var lastBlobs: List<Blob>? = null
        private var lastView = 0

        /** pairs in a row whose spots stood where those of the pair before them stood */
        private var stillPairs = 0

        /** what the log last said about the object: settled or not */
        private var loggedSettled = false

        /** what the log last said about the spots against the latest station: moved or not; null: nothing yet */
        private var loggedMoved: Boolean? = null

        override fun level(): Int = _state.value.level.coerceAtLeast(1)

        override fun levelCap(): Int = _state.value.levelCap.coerceAtLeast(1)

        override fun view(): Int = views.current

        override fun onPreview(stats: PreviewStats, level: Int, exposureStep: Int, view: Int) {
            val heading = cam.gravity.headingDeg()
            val settled = objectSettledAfter(stats, view)
            val reference = turnReference
            val moved = reference != null && movedSince(reference, stats)
            // A pair that began before a jump (cameraMoved) may show the old view: it does not settle the aim.
            views.publish(view) { s, sameView ->
                if (s.phase != CapturePhase.Aiming) return@publish s
                previewView = view
                val cap = s.levelCap.coerceAtLeast(1)
                val next = (s.levelOverride ?: stats.suggestedLevel).coerceIn(1, cap)
                // a heading of another zero would give an arbitrary angle: none rather than a wrong one
                val last = s.stations.lastOrNull()?.takeIf { it.headingReference == cam.headingReference }
                val from = last?.capture?.meta?.headingDeg ?: Double.NaN
                // the phone stands still while the object is turned: the gyroscope says nothing of the turn
                val turn = if (s.method == CaptureMethod.TURN_OBJECT) Double.NaN else headingChangeDeg(from, heading)
                // Written before the state it belongs to is published: the actor computes the level from it, and
                // on a scope with several threads an update of the budget in between would undo this one.
                if (s.levelOverride == null) autoLevel = next
                s.copy(
                    preview = stats,
                    level = next,
                    estimatedCurrentA = currentAt(s.params, next),
                    levelSettled = sameView && next == level && exposureStep == 0,
                    objectSettled = sameView && settled,
                    // Whatever the view: the spots of this pair against those of the latest station. Not when the
                    // station compared with is no longer the reference (taken out meanwhile).
                    objectMoved = moved && turnReference === reference,
                    headingChangeDeg = turn.takeIf { it.isFinite() },
                )
            }
        }

        /** Whether the spots of [stats] no longer stand where they stood before the latest station: [reference]. */
        private fun movedSince(reference: List<Blob>, stats: PreviewStats): Boolean {
            val shift = spotShift(reference, stats.blobs, config.settledSpots, config.settledMatchPx)
            val moved = !sameSpots(shift, config)
            // Said when it changes, with a turned object only, as whether it is settled.
            if (moved != loggedMoved && _state.value.method == CaptureMethod.TURN_OBJECT) {
                log.line(
                    if (moved) {
                        "aim spots moved since the last station: matched ${shift.matched}/${shift.compared}" +
                            " median ${CaptureLog.num(shift.medianShiftPx)} px"
                    } else {
                        "aim spots stand as at the last station"
                    },
                )
                loggedMoved = moved
            }
            return moved
        }

        /**
         * Compares the spots of the pair just analysed with those of the pair before it and tells whether they have
         * stood still for [CaptureConfig.settledPairs] pairs in a row. Pairs that began under different views (a
         * [cameraMoved] in between) are not compared: the count starts again.
         */
        private fun objectSettledAfter(stats: PreviewStats, view: Int): Boolean {
            val before = lastBlobs
            val shift = if (before != null && lastView == view) {
                spotShift(before, stats.blobs, config.settledSpots, config.settledMatchPx)
            } else {
                null
            }
            val still = shift != null && stoodStill(shift, config)
            stillPairs = if (still) stillPairs + 1 else 0
            lastBlobs = stats.blobs
            lastView = view
            val settled = stillPairs >= config.settledPairs
            // Said when it changes, with a turned object only: a phone in the hand never stands still for long.
            if (settled != loggedSettled && _state.value.method == CaptureMethod.TURN_OBJECT) {
                log.line(
                    if (settled) {
                        "aim object settled"
                    } else {
                        "aim object moving: matched ${shift?.matched ?: 0}/${shift?.compared ?: 0}" +
                            " median ${CaptureLog.num(shift?.medianShiftPx ?: Double.NaN)} px"
                    },
                )
                loggedSettled = settled
            }
            return settled
        }

        override fun onTiming() = _state.update { if (it.cameraAttached) it.copy(link = health(g)) else it }

        override fun onNotice(notice: CaptureNotice) = notify(notice)
    }

    // ---- connecting, interruptions ----

    private suspend fun startConnect() {
        if (mapping || activityKind == Kind.CONNECT) return
        stopActivity()
        _state.update { quiet(it).copy(phase = CapturePhase.Connecting) }
        launchActivity(Kind.CONNECT) { gen ->
            val info = link.info()
            val params = link.begin()
            inbox.trySend(Msg.Connected(gen, info, params))
        }
    }

    private suspend fun linkFailed(kind: Kind, e: MapperLinkException) {
        val station = kind == Kind.STATION
        when {
            kind == Kind.CONNECT -> giveUp(e.failure, e.detail)
            e.failure == LinkFailure.MAPPING_ENDED -> interrupted(reasonOf(e.detail), e.detail, station)
            // a command that was in flight when the connection broke
            e.failure == LinkFailure.UNREACHABLE -> interrupted(InterruptReason.DISCONNECTED, e.detail, station)
            e.failure == LinkFailure.TIMEOUT -> {
                // The unit is slow or a command got lost for good; the mode may still be on, so go on. If it is
                // not, the next command says MAPPING_ENDED.
                if (station) {
                    finishStation(StationResult.Rejected(StationRejection.LINK_TIMEOUT, detail = e.detail))
                } else {
                    notify(CaptureNotice.LinkTimeout)
                }
                enterMode()
            }
            else -> giveUp(
                e.failure, e.detail,
                if (station) StationResult.Rejected(StationRejection.INTERNAL_ERROR, detail = e.message ?: "") else null,
            )
        }
    }

    /** The session cannot go on by itself. Nothing is running. [station]: how the station that was running ended. */
    private suspend fun giveUp(failure: LinkFailure, detail: String, station: StationResult? = null) {
        val wasOn = mapping
        mapping = false
        // do not leave the garland in the mapping mode until its watchdog notices
        if (wasOn) endQuietly()
        _state.update { s ->
            val failed = quiet(s).copy(phase = CapturePhase.Failed(failure, detail))
            if (station == null) failed else told(failed, station, CaptureNotice.StationFinished(station))
        }
    }

    /** The mapping mode is off and nothing is running. The phase and the fate of a station change in one emission. */
    private fun interrupted(reason: InterruptReason, detail: String, duringStation: Boolean) {
        mapping = false
        val brownOut = duringStation && reason == InterruptReason.DISCONNECTED
        _state.update { s ->
            val next = quiet(s).copy(phase = CapturePhase.Interrupted(reason, detail, duringStation, brownOut))
            if (!duringStation) return@update next
            val why = if (reason == InterruptReason.DISCONNECTED) StationRejection.DISCONNECTED else StationRejection.MAPPING_ENDED
            val result = StationResult.Rejected(why, detail = detail)
            // White on every LED is the heaviest load the supply ever sees; a unit that reset under it looks
            // exactly like this.
            val notice = if (brownOut) {
                CaptureNotice.PossibleBrownOut(s.level, s.estimatedCurrentA, (s.level / 2).coerceAtLeast(1))
            } else {
                CaptureNotice.StationFinished(result)
            }
            told(next, result, notice)
        }
    }

    /** An event that comes after a failed command has already ended the mode may say why more exactly. */
    private fun nameInterruption(event: LinkEvent) = _state.update { s ->
        val phase = s.phase as? CapturePhase.Interrupted ?: return@update s
        if (phase.reason != InterruptReason.OTHER || event !is LinkEvent.MappingEnded) return@update s
        s.copy(phase = phase.copy(reason = reasonOf(event.reason), detail = event.reason))
    }

    /** Leaves the mode for [pause] or [pauseByUser]; nothing to do when it is off and not being entered. */
    private suspend fun pauseNow() {
        val kind = activityKind
        if (!mapping && kind != Kind.CONNECT) return
        stopActivity()
        mapping = false
        endQuietly()
        val station = kind == Kind.STATION
        _state.update { s ->
            val paused = quiet(s).copy(phase = CapturePhase.Interrupted(InterruptReason.PAUSED, stationDropped = station))
            if (!station) return@update paused
            val result = StationResult.Rejected(StationRejection.CANCELLED)
            told(paused, result, CaptureNotice.StationFinished(result))
        }
    }

    private suspend fun endQuietly() {
        try {
            withTimeoutOrNull(config.endTimeoutMs) { link.end() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the unit leaves the mode by itself when it stops hearing from us
        }
    }

    private suspend fun shutdown() = withContext(NonCancellable) {
        val wasOn = mapping || activityKind == Kind.CONNECT
        activity?.cancelAndJoin()
        reconJob?.cancel()
        mapping = false
        // also on close(): the link is closed only after this (see close)
        if (wasOn) {
            try {
                withTimeoutOrNull(config.endTimeoutMs) { link.end() }
            } catch (e: Exception) {
                // as in endQuietly
            }
        }
        _state.update { quiet(it).copy(phase = CapturePhase.Idle, reconstructing = false) }
    }

    /** The state with everything that belongs to a running activity taken out. */
    private fun quiet(s: CaptureState) = s.copy(
        progress = null, shownPattern = null, preview = null, levelSettled = false, objectSettled = false,
        objectMoved = false, headingChangeDeg = null,
    )

    // ---- stations ----

    private suspend fun startStation() {
        val cam = camera
        val g = gate
        val params = _state.value.params
        if (!mapping || activityKind != Kind.AIMING || cam == null || g == null || params == null) return
        val expected = _state.value.sessionLedCount
        if (expected != 0 && expected != params.ledCount) {
            finishStation(
                StationResult.Rejected(StationRejection.LED_COUNT_CHANGED, detail = "$expected -> ${params.ledCount}")
            )
            return
        }
        stopActivity()
        // read after the aiming loop has stopped: this is the level it settled on, and it is now frozen
        val s = _state.value
        val level = s.level.coerceAtLeast(1)
        // fixed for the whole station, like the level: a change of the setting counts from the next one
        val method = s.method
        val turning = method == CaptureMethod.TURN_OBJECT
        // a turned object is shot by a phone on a tripod, whatever steadiness is set for walking around
        val motion = if (turning) MotionTolerance.TRIPOD else s.motion
        val options = config.decodeOptions.copy(motion = motion)
        // the heading of a phone that stood still tells nothing about the view
        val headingReference = if (turning) null else cam.headingReference
        val id = nextStationId
        val first = s.stations.firstOrNull()?.capture?.meta
        val intrinsics = s.intrinsics
        // Where the spots stand as the shutter is pressed, by the last pair of the present view: what objectMoved
        // compares with once this station is added. A pair of fewer spots tells nothing.
        shotSpots = s.preview?.blobs?.takeIf { previewView == views.current && it.size >= MIN_STILL_SPOTS }
        _state.update {
            it.copy(
                phase = CapturePhase.Capturing, progress = StationProgress(0, 0), lastStation = null,
                preview = null, objectSettled = false, objectMoved = false, headingChangeDeg = null,
            )
        }
        launchActivity(Kind.STATION) { gen ->
            val runner = StationRunner(
                link, clock, cam.frames, cam.gravity, decoders, g, worker, config, options, params, level, method, log,
            ) { p ->
                _state.update { if (it.phase == CapturePhase.Capturing) it.copy(progress = p) else it }
            }
            val outcome = runner.run(id, first, intrinsics)
            inbox.trySend(Msg.StationDone(gen, outcome, cam.frames.intrinsics, headingReference, motion, method))
        }
    }

    private fun stationDone(
        outcome: StationOutcome,
        intrinsics: CameraIntrinsics,
        headingReference: Int?,
        motion: MotionTolerance,
        method: CaptureMethod,
    ) {
        val capture = outcome.capture
        val s = _state.value
        if (capture != null) {
            nextStationId = capture.id + 1
            // What objectMoved compares the spots with from now on. A station that is not added leaves the reference
            // alone: the object may stand turned from the last one added all the same.
            turnReference = shotSpots
            setStations(
                s.captures + capture, s.stations.map { it.headingReference } + headingReference,
                s.stations.map { it.motion } + motion,
                s.intrinsics ?: intrinsics, s.params?.ledCount ?: s.sessionLedCount,
            )
            finishStation(StationResult.Added(_state.value.stations.last().summary, motion, method))
        } else {
            // the advice about a rejected station speaks of the steadiness and the method it was shot with
            val rejected = outcome.rejected ?: StationResult.Rejected(StationRejection.INTERNAL_ERROR)
            finishStation(rejected.copy(motion = motion, method = method))
        }
        shotSpots = null
        _state.update { it.copy(link = health(gate)) }
        enterMode()
    }

    /**
     * Tells how a station attempt ended. A running one is over by now, and the state leaves Capturing in the same
     * emission: a result never shows next to a progress bar. The phase is the one the session goes on in while
     * the mode is on; the caller starts what runs in it, or moves on to another phase. The level and the object
     * count as not settled until previews taken after the station say so: the phone may be on its way to the next
     * point, or the object being turned.
     */
    private fun finishStation(result: StationResult) = _state.update { s ->
        val after = if (s.phase == CapturePhase.Capturing) {
            val phase = if (camera != null) CapturePhase.Aiming else CapturePhase.Standby
            leveled(
                s.copy(phase = phase, progress = null, levelSettled = false, objectSettled = false, objectMoved = false)
            )
        } else {
            s
        }
        told(after, result, CaptureNotice.StationFinished(result))
    }

    private fun told(s: CaptureState, result: StationResult, notice: CaptureNotice) =
        s.copy(lastStation = result, notice = notice, noticeSeq = s.noticeSeq + 1)

    /**
     * The list of stations was restored, cleared or shortened: [CaptureState.objectMoved] has no station to compare
     * the spots with until one is added. The reference goes first, so that a preview published meanwhile does not
     * bring the comparison back.
     */
    private fun forgetTurnReference() {
        turnReference = null
        _state.update { if (it.objectMoved) it.copy(objectMoved = false) else it }
    }

    /** Stops a running station and says why; the caller decides what runs next. */
    private suspend fun dropStation(reason: StationRejection) {
        if (activityKind != Kind.STATION) return
        stopActivity()
        finishStation(StationResult.Rejected(reason))
    }

    private suspend fun replaceStations(captures: List<StationCapture>, intrinsics: CameraIntrinsics?, ledCount: Int) {
        val station = activityKind == Kind.STATION
        dropStation(StationRejection.CANCELLED)
        nextStationId = (captures.maxOfOrNull { it.id } ?: -1) + 1
        forgetTurnReference()
        _state.update { it.copy(lastStation = null) }
        // Restored headings were measured from a zero nobody knows any more. How still a walked station was held is
        // not saved; a turned object is always shot from a tripod, and the method is saved (StationMeta.method).
        setStations(
            captures, List(captures.size) { null },
            captures.map { if (it.meta.method == CaptureMethod.TURN_OBJECT) MotionTolerance.TRIPOD else null },
            intrinsics, ledCount,
        )
        val actual = _state.value.params?.ledCount
        if (captures.isNotEmpty() && mapping && actual != null && actual != ledCount) {
            notify(CaptureNotice.LedCountChanged(ledCount, actual))
        }
        if (station) enterMode()
    }

    /**
     * [headingReferences], [motions]: one per capture, see [StationRecord.headingReference] and
     * [StationRecord.motion].
     */
    private fun setStations(
        captures: List<StationCapture>,
        headingReferences: List<Int?>,
        motions: List<MotionTolerance?>,
        intrinsics: CameraIntrinsics?,
        ledCount: Int,
    ) {
        val summaries = summarizeStations(
            captures, config.maxGravitySpreadDeg, headingReferences, motions.map(config::gravitySpreadLimitDeg),
        )
        val records = captures.mapIndexed { i, c -> StationRecord(c, summaries[i], headingReferences[i], motions[i]) }
        val computable = captures.isNotEmpty() && intrinsics != null && ledCount > 0
        reconWanted++
        _state.update {
            it.copy(
                stations = records,
                intrinsics = if (captures.isEmpty()) null else intrinsics,
                sessionLedCount = if (captures.isEmpty()) 0 else ledCount,
                // the previous model stays visible while the next one is computed
                reconstruction = if (computable) it.reconstruction else null,
                reconstructing = computable,
                // it is counted from the last station, which may be another one now
                headingChangeDeg = null,
            )
        }
        // One at a time: a slow reconstruction is not joined by more of them, the latest request waits its turn.
        if (computable && reconJob == null) startReconstruction()
    }

    private fun startReconstruction() {
        val s = _state.value
        val intrinsics = s.intrinsics ?: return
        val wanted = reconWanted
        val input = ReconstructionInput(s.sessionLedCount, intrinsics, s.captures, config.reconOptions)
        reconJob = actorScope.launch {
            val result = try {
                Result.success(withContext(reconWorker) { reconstructor.reconstruct(input) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // It promises never to throw. A broken one costs the model, not the session.
                Result.failure(e)
            }
            inbox.trySend(Msg.ReconDone(wanted, result))
        }
    }

    private fun reconDone(msg: Msg.ReconDone) {
        reconJob = null
        if (msg.wanted != reconWanted) {
            // the stations changed meanwhile: this model is of a list that no longer exists
            if (_state.value.reconstructing) startReconstruction()
            return
        }
        val model = msg.result.getOrNull()
        _state.update { it.copy(reconstruction = model, reconstructing = false) }
        msg.result.exceptionOrNull()?.let { notify(CaptureNotice.ReconstructionFailed(it.toString())) }
    }

    // ---- level ----

    /**
     * The state with the cap, the level and the current estimate brought in line with the budget, the override
     * and the limits of the unit. Unchanged during a station: its level is frozen.
     */
    private fun leveled(s: CaptureState): CaptureState {
        val p = s.params
        if (p == null || s.phase == CapturePhase.Capturing) return s
        val cap = PowerBudget.levelCap(p.ledCount, s.currentBudgetA, p.maxLevel, config.ledCurrentA)
        val level = (s.levelOverride ?: autoLevel).coerceIn(1, cap)
        return s.copy(
            levelCap = cap,
            level = level,
            estimatedCurrentA = currentAt(p, level),
            levelSettled = s.levelSettled && level == s.level,
        )
    }

    private fun currentAt(params: MappingParams?, level: Int): Double =
        if (params == null) 0.0 else PowerBudget.currentA(params.ledCount, level, config.ledCurrentA)

    private fun health(g: FrameGate?) = LinkHealth(
        roundTripMs = link.roundTripMs,
        pipelineLagMs = if (g == null) Double.NaN else g.lagNs / 1e6,
        timingCalibrated = g?.calibrated ?: false,
    )

    private fun notify(notice: CaptureNotice) = _state.update { it.copy(notice = notice, noticeSeq = it.noticeSeq + 1) }

    private fun reasonOf(detail: String): InterruptReason = when (detail) {
        "timeout" -> InterruptReason.WATCHDOG
        "player" -> InterruptReason.PLAYER
        "preempted", "owner" -> InterruptReason.PREEMPTED
        "settings" -> InterruptReason.SETTINGS
        "disconnected" -> InterruptReason.DISCONNECTED
        else -> InterruptReason.OTHER
    }

    private companion object {
        const val MIN_BUDGET_A = 0.05
        const val MAX_BUDGET_A = 1000.0
        const val MIN_HOLD_INTERVAL_MS = 50L
    }
}

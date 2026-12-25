package io.github.vasilpahomov.lianamapper.app.core

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.Preview
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import io.github.vasilpahomov.lianamapper.app.AndroidClock
import io.github.vasilpahomov.lianamapper.app.camera.CameraException
import io.github.vasilpahomov.lianamapper.app.camera.CameraFrameSource
import io.github.vasilpahomov.lianamapper.app.data.SessionStore
import io.github.vasilpahomov.lianamapper.app.net.DiscoveredUnit
import io.github.vasilpahomov.lianamapper.app.net.OkHttpMapperLink
import io.github.vasilpahomov.lianamapper.app.net.UnitDiscovery
import io.github.vasilpahomov.lianamapper.app.net.WifiBinding
import io.github.vasilpahomov.lianamapper.app.net.WifiLowLatencyLock
import io.github.vasilpahomov.lianamapper.app.sensor.SensorGravitySource
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedMap
import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.ReconstructionInput
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import io.github.vasilpahomov.lianamapper.capture.CaptureLog
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.MappingController
import io.github.vasilpahomov.lianamapper.capture.SimulatedRig
import io.github.vasilpahomov.lianamapper.capture.StationRecord
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The one owner of the mapping session and of everything around it: discovery, the link to a unit or the demo,
 * the camera of the capture screen, the stored sessions, the map in the unit, exports, the autorun and the
 * navigation. It keeps no camera frame: those go from the camera straight to the capture.
 *
 * Everything is exposed as StateFlows; every function is plain, returns at once and may be called from the main
 * thread (work goes to coroutines). The screens call:
 * - [startDiscovery] / [stopDiscovery] while the connect screen is started;
 * - [attachCamera] when the capture screen starts and [detachCamera] when it stops. The demo needs no camera
 *   permission: in [SessionMode.Demo] attachCamera attaches the simulated camera and ignores its arguments;
 * - [pause] when the app goes to the background (ON_STOP) and [resume] when it comes back (ON_START): the unit
 *   must not be left blinking while nobody looks;
 * - [back] from the activity's back handler; it returns false at the root.
 *
 * The capture shows viewer patterns ([showLeds]) only while no camera is attached (the session stands by): the
 * viewer is a screen of its own, so the capture screen has detached the camera by the time it shows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MapperViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application
    private val codec = AppGraph.codec
    private val library = SessionLibrary(SessionStore(application.filesDir), codec)
    private val binding = WifiBinding(application)
    private val discovery = UnitDiscovery(application)
    private val wifiLock = WifiLowLatencyLock(application)

    // ---------------------------------------------------------------------------------------------- state

    /** Units announcing themselves on the network, while [searching]. */
    val units: StateFlow<List<DiscoveredUnit>> = discovery.units
    val searching: StateFlow<Boolean> = discovery.searching

    private val gatewayFlow = MutableStateFlow<String?>(null)

    /**
     * The gateway of the Wi-Fi the phone is on, null when unknown (known while discovery runs). On a unit's own
     * access point it is the unit: see [UnitAddress.isUnitAccessPoint].
     */
    val gatewayAddress: StateFlow<String?> = gatewayFlow.asStateFlow()

    private val addressErrorFlow = MutableStateFlow<MapperError?>(null)

    /** Set when [connect] or [loadMapFromUnit] got an address that is not one; cleared by the next valid one. */
    val addressError: StateFlow<MapperError?> = addressErrorFlow.asStateFlow()

    private val modeFlow = MutableStateFlow<SessionMode>(SessionMode.None)
    val mode: StateFlow<SessionMode> = modeFlow.asStateFlow()

    private val controllerFlow = MutableStateFlow<MappingController?>(null)

    private val sessionSeqFlow = MutableStateFlow(0L)

    /**
     * Counts the sessions started. A new session may come in the same [mode] as the one before (a second demo
     * launched over the first), and what the capture screen hands every new session (the settings the user
     * keeps: the current budget, the steadiness of the camera) has to tell the two apart.
     */
    val sessionSeq: StateFlow<Long> = sessionSeqFlow.asStateFlow()

    /** The session: phase, stations, model, guidance. An idle state when there is none. */
    val capture: StateFlow<CaptureState> = controllerFlow
        .flatMapLatest { it?.state ?: flowOf(CaptureState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, CaptureState())

    private val cameraFlow = MutableStateFlow<CameraStatus>(CameraStatus.Off)
    val camera: StateFlow<CameraStatus> = cameraFlow.asStateFlow()

    private val demoPreviewFlow = MutableStateFlow<DemoPreview?>(null)

    /** What the simulated camera sees, a few times a second, in [SessionMode.Demo]; null otherwise. */
    val demoPreview: StateFlow<DemoPreview?> = demoPreviewFlow.asStateFlow()

    private val resumeOfferFlow = MutableStateFlow<SavedSession?>(null)

    /**
     * A stored session of the connected unit with the same LED count, offered to be continued
     * ([continueSavedSession]) or not ([dismissResumeOffer]); null when there is nothing to offer. It goes away
     * by itself once a station is shot.
     */
    val resumeOffer: StateFlow<SavedSession?> = resumeOfferFlow.asStateFlow()

    private val problemFlow = MutableStateFlow<MapperProblem?>(null)

    /**
     * Saves, deletes and the listing of the stored sessions, one at a time and in order, on a scope of their own:
     * a save queued when the view model is cleared is still carried out (the queue is closed then, and drained).
     */
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = SessionQueue(library, persistScope) { problemFlow.value = it }

    /** The stored sessions of every unit, the most recently saved first; see [refreshSessions]. */
    val savedSessions: StateFlow<List<SavedSession>> = store.sessions

    private val mapTransferFlow = MutableStateFlow<MapTransfer>(MapTransfer.Idle)
    val mapTransfer: StateFlow<MapTransfer> = mapTransferFlow.asStateFlow()

    private val exportFlow = MutableStateFlow<ExportState>(ExportState.Idle)
    val export: StateFlow<ExportState> = exportFlow.asStateFlow()

    private val autorunFlow = MutableStateFlow<AutorunProgress?>(null)

    /** The autorun ([runDemoAutorun]) as it goes; null when none was started in the session there is. */
    val autorun: StateFlow<AutorunProgress?> = autorunFlow.asStateFlow()

    /** Something that went wrong in the background (a session that could not be saved, ...); [dismissProblem]. */
    val problem: StateFlow<MapperProblem?> = problemFlow.asStateFlow()

    private val backStack = MutableStateFlow(BackStack.ROOT)

    /** The screen to show. */
    val screen: StateFlow<Screen> = backStack.map { it.top }.stateIn(viewModelScope, SharingStarted.Eagerly, Screen.Connect)

    /** False at the root: the activity may then finish. */
    val canGoBack: StateFlow<Boolean> = backStack.map { it.canGoBack }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val loadedFlow = MutableStateFlow<LoadedContent?>(null)

    /** What the viewer on top shows; null when the top screen is not a viewer. */
    val viewer: StateFlow<ViewerContent?> = combine(backStack, capture, loadedFlow) { stack, s, loaded ->
        val top = stack.top as? Screen.Viewer ?: return@combine null
        when (val source = top.source) {
            ViewerSource.Live -> ViewerContent(
                source = source,
                unit = s.device?.name ?: current?.unit,
                sessionName = current?.name,
                ledCount = s.sessionLedCount.takeIf { it > 0 } ?: s.params?.ledCount ?: 0,
                reconstruction = s.reconstruction,
                map = null,
                busy = s.reconstructing,
            )
            else -> if (loaded != null && loaded.source == source) {
                ViewerContent(
                    source = source,
                    unit = loaded.unit,
                    sessionName = loaded.session?.name,
                    ledCount = loaded.session?.ledCount ?: loaded.map?.entries?.size ?: loaded.model?.ledCount ?: 0,
                    reconstruction = loaded.model,
                    map = loaded.map,
                    busy = loaded.busy,
                    problem = loaded.problem,
                    phoneCopy = loaded.phoneCopy != null,
                )
            } else {
                ViewerContent(source, null, null, 0, null, null, busy = true)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * [showLeds] lights LEDs now: a session in the mapping mode without a camera, and a viewer whose map has the
     * LED count of the garland.
     */
    val canShowLeds: StateFlow<Boolean> = combine(capture, viewer) { s, v ->
        val params = s.params
        params != null && s.mapping && !s.cameraAttached && (v == null || v.ledCount == 0 || v.ledCount == params.ledCount)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The exports possible for what the viewer (or, without one, the session) shows. */
    val exportable: StateFlow<Set<ExportKind>> = combine(backStack, capture, loadedFlow) { stack, s, loaded ->
        when (val source = exportSource(stack)) {
            null -> emptySet()
            ViewerSource.Live -> buildSet {
                if (s.stations.isNotEmpty()) {
                    add(ExportKind.SESSION_JSON)
                    add(ExportKind.DIAGNOSTICS_ZIP)
                }
                if (s.reconstruction != null) add(ExportKind.MAP_CSV)
            }
            is ViewerSource.Saved -> if (loaded?.source == source && loaded.session != null) buildSet {
                add(ExportKind.SESSION_JSON)
                add(ExportKind.DIAGNOSTICS_ZIP)
                if (loaded.model != null) add(ExportKind.MAP_CSV)
            } else emptySet()
            is ViewerSource.UnitMap -> emptySet()
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    // ------------------------------------------------------------------------------------------ the session

    /** A mapping session: the link (a unit or the demo) and its controller. Main thread only. */
    private inner class Session(
        val scope: CoroutineScope,
        val link: MapperLink,
        val controller: MappingController,
        /** the unit's IPv4 address; null for the demo */
        val address: String?,
        val demo: DemoRig?,
    ) {
        /** the unit the stations are stored under: DeviceInfo.name once known */
        var unit: String? = if (demo != null) DemoSetup.UNIT_NAME else null

        /** the name of the stored session; chosen when the first station is saved */
        var name: String? = null
        var createdAtMs: Long = System.currentTimeMillis()

        /** what was saved last, by identity: the controller makes a new list for every change of the stations */
        var savedStations: List<StationRecord> = emptyList()
        var savedModel: Reconstruction? = null

        /** [clearSession] was called: the stations going empty start a new session instead of deleting the file */
        var clearRequested = false

        /** whether the offer to continue a stored session has been looked for */
        var offerChecked = false

        /** for the log: the last notice and phase written */
        var loggedNoticeSeq = 0L
        var loggedPhase: CapturePhase? = null

        var camera: AttachedCamera? = null
        var cameraJob: Job? = null
        var demoCameraAttached = false

        /** read by the preview loop on another thread */
        @Volatile
        var previewPaused = false
    }

    private class AttachedCamera(val frames: CameraFrameSource, val gravity: SensorGravitySource)

    /** The simulated rig of the demo and what renders its preview. */
    private class DemoRig(val rig: SimulatedRig, val preview: DemoPreviewRenderer)

    private var current: Session? = null

    private var autorunJob: Job? = null

    /**
     * Where a session runs: the controller's actor with its aiming and station loops, and the simulated unit of the
     * demo. Not the main thread: there every frame the UI draws holds the session up (an emulator rendering in
     * software takes a hundred milliseconds and more per frame while a spinner turns), the demo's commands seem to
     * take that long to be acknowledged, and FrameGate refuses to calibrate the frame timing on acknowledgements
     * slower than 250 ms. One thread at a time, as on the main thread; IO, whose threads are not all kept busy by
     * the decoding and rendering on Default.
     */
    private val sessionDispatcher = Dispatchers.IO.limitedParallelism(1)

    /** who needs the Wi-Fi binding: "discovery", "session", "transfer" */
    private val bindingUsers = HashSet<String>()

    init {
        viewModelScope.launch {
            binding.network.collectLatest { network ->
                gatewayFlow.value = null
                if (network == null) return@collectLatest
                // the routes of a network that has just come may not be known yet
                repeat(GATEWAY_ATTEMPTS) {
                    val gateway = binding.gatewayAddress()
                    if (gateway != null) {
                        gatewayFlow.value = gateway
                        return@collectLatest
                    }
                    delay(GATEWAY_RETRY_MS)
                }
            }
        }
        refreshSessions()
    }

    // ------------------------------------------------------------------------------------------ discovery

    fun startDiscovery() {
        useBinding(BINDING_DISCOVERY)
        discovery.start()
    }

    fun stopDiscovery() {
        discovery.stop()
        releaseBinding(BINDING_DISCOVERY)
    }

    // ------------------------------------------------------------------------------------------ connecting

    /**
     * Connects to the unit at [address] (an IPv4 literal; spaces and leading zeros are forgiven) and opens the
     * capture screen; the session reports its progress in [capture]. Ends the session there was.
     *
     * @return false when [address] is not an address ([addressError] says so); nothing else happens then
     */
    fun connect(address: String): Boolean {
        val host = UnitAddress.parse(address)
        if (host == null) {
            addressErrorFlow.value = MapperError.INVALID_ADDRESS
            return false
        }
        addressErrorFlow.value = null
        endSession()
        useBinding(BINDING_SESSION)
        val link = OkHttpMapperLink(binding::client, host, AndroidClock)
        val session = newSession(link, AndroidClock, host, null)
        modeFlow.value = SessionMode.Device(host)
        session.controller.connect()
        navigateTo(Screen.Capture)
        return true
    }

    fun clearAddressError() {
        addressErrorFlow.value = null
    }

    /** Starts the demo: a simulated unit, garland and camera, in real time; opens the capture screen. */
    fun startDemo() {
        startDemoSession(offerResume = true)
        navigateTo(Screen.Capture)
    }

    private fun startDemoSession(offerResume: Boolean): Session {
        endSession()
        val scope = newSessionScope()
        val rig = SimulatedRig(DemoSetup.simulator(), SimulatedRig.realTimeClock(), scope, DemoSetup.rigConfig)
        // the preview gets a simulator of its own: the same garland, without holding up the camera's frames
        val demo = DemoRig(rig, DemoPreviewRenderer(rig, DemoSetup.simulator()))
        val session = newSession(rig.link, rig.clock, null, demo, scope)
        session.offerChecked = !offerResume
        modeFlow.value = SessionMode.Demo
        session.controller.connect()
        attachDemoCamera(session)
        session.scope.launch(Dispatchers.Default) {
            while (isActive) {
                if (!session.previewPaused) {
                    val preview = demo.preview.render()
                    // published on the main thread, where endSession runs: a frame rendered while the session
                    // ended does not come back after it
                    withContext(Dispatchers.Main) { if (current === session) demoPreviewFlow.value = preview }
                }
                delay(DemoSetup.PREVIEW_INTERVAL_MS)
            }
        }
        return session
    }

    /**
     * Walks the simulated camera around the garland: counter-clockwise seen from above when positive. The aim
     * counts as unsettled until a preview of the new view (MappingController.cameraMoved).
     */
    fun demoWalk(degrees: Double) {
        if (!degrees.isFinite()) return
        val session = current ?: return
        val rig = session.demo?.rig ?: return
        rig.walk(degrees)
        session.controller.cameraMoved()
    }

    /** Ends the session: the unit leaves the mapping mode, the link and the camera close. The stations are saved. */
    fun disconnect() {
        endSession()
        backStack.value = backStack.value.without { it == Screen.Capture || it == Screen.Viewer(ViewerSource.Live) }
        refreshSessions()
    }

    /** A child of [viewModelScope] on [sessionDispatcher]: what the view model itself launches in it says Main. */
    private fun newSessionScope(): CoroutineScope =
        CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext.job) + sessionDispatcher)

    private fun newSession(link: MapperLink, clock: MapperClock, address: String?, demo: DemoRig?, scope: CoroutineScope = newSessionScope()): Session {
        val controller = MappingController(
            link, clock, AppGraph.decoders, AppGraph.analyzer, AppGraph.reconstructor, scope,
            log = CaptureLog { Log.i(CAPTURE_LOG_TAG, it) },
        )
        val session = Session(scope, link, controller, address, demo)
        current = session
        controllerFlow.value = controller
        sessionSeqFlow.value++
        // the session object is the main thread's
        scope.launch(Dispatchers.Main.immediate) { controller.state.collect { onCaptureState(session, it) } }
        return session
    }

    private fun endSession() {
        val session = current ?: return
        current = null
        autorunJob?.let { if (it.isActive) it.cancel() }
        // the autorun belonged to this session: its banner must not stand over the next one
        autorunFlow.value = null
        resumeOfferFlow.value = null
        // the last change may not have been saved yet
        persist(session, session.controller.state.value)
        session.cameraJob?.cancel()
        session.controller.close()
        session.camera?.let { cam ->
            session.camera = null
            cam.gravity.stop()
            cam.frames.close()
            wifiLock.release()
        }
        session.scope.cancel()
        controllerFlow.value = null
        modeFlow.value = SessionMode.None
        cameraFlow.value = CameraStatus.Off
        demoPreviewFlow.value = null
        if (session.address != null) releaseBinding(BINDING_SESSION)
    }

    private fun onCaptureState(session: Session, s: CaptureState) {
        if (current !== session) return
        logCaptureState(session, s)
        s.device?.let { device ->
            if (session.demo == null) session.unit = device.name
            if (!session.offerChecked && s.params != null) {
                session.offerChecked = true
                lookForResumeOffer(session, device.name, s.params!!.ledCount)
            }
        }
        if (s.stations.isNotEmpty()) resumeOfferFlow.value = null
        persist(session, s)
    }

    /** The phase changes and the notices of a session in logcat, next to what the camera and the capture log. */
    private fun logCaptureState(session: Session, s: CaptureState) {
        if (s.phase != session.loggedPhase) {
            session.loggedPhase = s.phase
            Log.i(
                CAPTURE_LOG_TAG,
                "phase ${s.phase} level ${s.level}/${s.levelCap} budget ${s.currentBudgetA} A " +
                    "motion ${s.motion} method ${s.method}",
            )
        }
        if (s.noticeSeq != session.loggedNoticeSeq) {
            session.loggedNoticeSeq = s.noticeSeq
            s.notice?.let { Log.i(CAPTURE_LOG_TAG, "notice $it") }
        }
    }

    /** Queues a save when the stations or their model changed since the last one; handles a session emptied. */
    private fun persist(session: Session, s: CaptureState) {
        val stations = s.stations
        val model = if (s.reconstructing) null else s.reconstruction
        if (stations === session.savedStations && model === session.savedModel) return
        val unit = session.unit ?: s.device?.name ?: return
        if (stations.isEmpty()) {
            val name = session.name
            if (session.savedStations.isNotEmpty() && name != null) {
                // Every station removed one by one leaves nothing worth keeping; "start over" keeps what was shot.
                if (!session.clearRequested) store.delete(unit, name)
                session.name = null
                session.createdAtMs = System.currentTimeMillis()
            }
            session.clearRequested = false
            session.savedStations = stations
            session.savedModel = null
            return
        }
        val intrinsics = s.intrinsics ?: return
        val name = session.name ?: SessionNames.unique(
            SessionNames.of(session.createdAtMs),
            store.sessions.value.filter { it.unit == unit }.map { it.name },
        ).also { session.name = it }
        session.savedStations = stations
        session.savedModel = model
        val snapshot = MappingSession(name, session.createdAtMs, unit, s.sessionLedCount, intrinsics, s.captures, model)
        store.save(snapshot)
    }

    private fun lookForResumeOffer(session: Session, unit: String, ledCount: Int) {
        viewModelScope.launch {
            val offer = withContext(Dispatchers.IO) { library.latestToContinue(unit, ledCount) } ?: return@launch
            if (current === session && session.controller.state.value.stations.isEmpty()) resumeOfferFlow.value = offer
        }
    }

    /** Continues the session of [resumeOffer]: its stations replace the (empty) present ones. */
    fun continueSavedSession() {
        val offer = resumeOfferFlow.value ?: return
        val session = current ?: return
        resumeOfferFlow.value = null
        viewModelScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) { library.load(offer.unit, offer.name) }
            } catch (e: IOException) {
                problemFlow.value = MapperProblem(MapperError.STORAGE, e.toString())
                return@launch
            } catch (e: IllegalArgumentException) {
                problemFlow.value = MapperProblem(MapperError.BAD_SESSION_FILE, e.message.orEmpty())
                return@launch
            }
            if (loaded == null) {
                problemFlow.value = MapperProblem(MapperError.SESSION_NOT_FOUND)
                return@launch
            }
            // a station shot meanwhile wins: it is not thrown away for an old session
            if (current !== session || session.controller.state.value.stations.isNotEmpty()) return@launch
            session.name = loaded.name
            session.createdAtMs = loaded.createdAtMs
            session.controller.restore(loaded)
        }
    }

    fun dismissResumeOffer() {
        resumeOfferFlow.value = null
    }

    // ---------------------------------------------------------------------------------------------- camera

    /**
     * Opens the back camera for the capture screen, bound to [lifecycleOwner], with the preview on
     * [surfaceProvider], and hands it to the session with the motion sensors; holds the Wi-Fi in its low-latency
     * mode meanwhile. [camera] tells how it goes. The CAMERA permission must have been granted (else
     * [CameraStatus.Failed] NO_PERMISSION). In the demo the simulated camera is attached instead.
     */
    fun attachCamera(lifecycleOwner: LifecycleOwner, surfaceProvider: Preview.SurfaceProvider?) {
        val session = current ?: return
        if (session.demo != null) {
            attachDemoCamera(session)
            return
        }
        if (session.camera != null || session.cameraJob?.isActive == true) return
        val frames = CameraFrameSource(app, AndroidClock)
        cameraFlow.value = CameraStatus.Opening
        // the camera binds to the lifecycle on the main thread, and the session object is the main thread's
        session.cameraJob = session.scope.launch(Dispatchers.Main.immediate) {
            var attached = false
            try {
                frames.open(lifecycleOwner, surfaceProvider)
                // Its rotation vector may count from another zero than the last one's: the controller does not
                // compare its headings with those of earlier stations (MappingController.attachCamera).
                val gravity = SensorGravitySource(app) { frames.rotationDegrees }
                gravity.start()
                wifiLock.acquire()
                session.camera = AttachedCamera(frames, gravity)
                attached = true
                session.controller.attachCamera(frames, gravity)
                cameraFlow.value = CameraStatus.Open(frames.frameWidth, frames.frameHeight, frames.rotationDegrees, simulated = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CameraException) {
                // CLOSED: detached (or the session ended) while opening, which is what was asked for
                if (e.reason != CameraException.Reason.CLOSED && current === session) {
                    cameraFlow.value = CameraStatus.Failed(e.reason, e.message.orEmpty())
                }
            } catch (e: IllegalStateException) {
                if (current === session) cameraFlow.value = CameraStatus.Failed(CameraException.Reason.UNAVAILABLE, e.message.orEmpty())
            } finally {
                if (!attached) frames.close()
            }
        }
    }

    /**
     * Takes the camera from the session (it stands by; the unit stays in the mapping mode) and closes it once
     * the session has let go of it, with the sensors and the Wi-Fi lock.
     */
    fun detachCamera() {
        val session = current ?: return
        if (session.demo != null) {
            if (session.demoCameraAttached) {
                session.demoCameraAttached = false
                session.controller.detachCamera()
                cameraFlow.value = CameraStatus.Off
            }
            return
        }
        session.cameraJob?.cancel()
        session.cameraJob = null
        val cam = session.camera
        cameraFlow.value = CameraStatus.Off
        if (cam == null) return
        session.camera = null
        session.controller.detachCamera()
        viewModelScope.launch {
            try {
                // Closed only when the session no longer reads from it: a capture loop waiting for a frame of a
                // closed camera would report it as an error.
                withTimeoutOrNull(DETACH_WAIT_MS) { session.controller.state.first { !it.cameraAttached } }
            } finally {
                // also when the view model is cleared meanwhile (the activity finishing right after ON_STOP):
                // nothing else would stop the sensors, the analysis thread and the Wi-Fi lock then
                cam.gravity.stop()
                cam.frames.close()
                if (current?.camera == null) wifiLock.release()
            }
        }
    }

    private fun attachDemoCamera(session: Session) {
        val demo = session.demo ?: return
        if (current !== session || session.demoCameraAttached) return
        session.demoCameraAttached = true
        session.controller.attachCamera(demo.rig.camera, demo.rig.gravity)
        val options = DemoSetup.simOptions
        cameraFlow.value = CameraStatus.Open(options.width, options.height, 0, simulated = true)
    }

    // ------------------------------------------------------------------------------------ capture controls

    fun captureStation() {
        current?.controller?.captureStation()
    }

    fun removeStation(id: Int) {
        current?.controller?.removeStation(id)
    }

    /** Starts over: every station is dropped. What was stored stays stored; the next station starts a new session. */
    fun clearSession() {
        val session = current ?: return
        session.clearRequested = true
        session.controller.clear()
    }

    /** The app went to the background: the unit leaves the mapping mode, the demo preview stops. */
    fun pause() {
        val session = current ?: return
        session.previewPaused = true
        session.controller.pause()
    }

    /**
     * The app is back: the demo preview goes on, and the mapping mode is entered again when [pause] left it - not
     * after a pause of the user or an interruption by somebody else (MappingController.resume).
     */
    fun resume() {
        val session = current ?: return
        session.previewPaused = false
        session.controller.resume()
    }

    /**
     * The user pauses the shooting (the settings): it stays paused across the app going away and coming back. The
     * demo picture goes on: the user is still looking at the screen.
     */
    fun pauseByUser() {
        current?.controller?.pauseByUser()
    }

    /** The user takes up the shooting again after their pause or an interruption ("Resume"). */
    fun resumeByUser() {
        current?.controller?.resumeByUser()
    }

    /** The total LED current the patterns may draw, amperes. */
    fun setCurrentBudget(amperes: Double) {
        current?.controller?.setCurrentBudget(amperes)
    }

    /** Fixes the LED level; null gives it back to the automatic calibration. */
    fun setLevelOverride(level: Int?) {
        current?.controller?.setLevelOverride(level)
    }

    /** How still the camera is held: how much motion a station forgives. Takes effect at the next station. */
    fun setMotionTolerance(motion: MotionTolerance) {
        current?.controller?.setMotionTolerance(motion)
    }

    /**
     * How the views are reached: walking around the garland with the phone, or turning the object in front of a
     * phone on a tripod. Takes effect at the next station.
     */
    fun setCaptureMethod(method: CaptureMethod) {
        current?.controller?.setCaptureMethod(method)
    }

    /** Tries again after [CaptureState.phase] Failed, or re-enters the mapping mode after an interruption. */
    fun retryConnection() {
        current?.controller?.connect()
    }

    fun dismissProblem() {
        problemFlow.value = null
    }

    // ---------------------------------------------------------------------------------------------- viewer

    /**
     * Lights [leds] on the garland at [level] (null: [DEFAULT_VIEWER_LEVEL]; capped by the current budget for the
     * LEDs lit and by the unit's brightness), the others off; null [leds] puts the garland out. Works while
     * [canShowLeds]: the session shows patterns only while it stands by, without a camera.
     */
    fun showLeds(leds: IntArray?, level: Int? = null) {
        val controller = current?.controller ?: return
        if (leds == null) {
            controller.stopPattern()
            return
        }
        val s = controller.state.value
        val ledCount = s.params?.ledCount ?: s.sessionLedCount.takeIf { it > 0 } ?: return
        controller.showPattern(ledMask(ledCount, leds), (level ?: DEFAULT_VIEWER_LEVEL).coerceIn(1, 255))
    }

    /** Shows the model of the session in progress in the viewer. */
    fun openLiveViewer() {
        if (current != null) navigateTo(Screen.Viewer(ViewerSource.Live))
    }

    /** Opens the capture screen of the session there is (after the viewer was opened over the connect screen). */
    fun openCapture() {
        if (current != null) navigateTo(Screen.Capture)
    }

    /** Opens a stored session in the viewer, read only; without a model stored, one is computed. */
    fun openSession(unit: String, name: String) {
        val source = ViewerSource.Saved(unit, name)
        loadedFlow.value = LoadedContent(source, unit, busy = true)
        navigateTo(Screen.Viewer(source))
        viewModelScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) { library.load(unit, name) }
            } catch (e: IOException) {
                failLoad(source, MapperProblem(MapperError.STORAGE, e.toString()))
                return@launch
            } catch (e: IllegalArgumentException) {
                failLoad(source, MapperProblem(MapperError.BAD_SESSION_FILE, e.message.orEmpty()))
                return@launch
            }
            if (loaded == null) {
                failLoad(source, MapperProblem(MapperError.SESSION_NOT_FOUND))
                return@launch
            }
            if (loadedFlow.value?.source != source) return@launch
            loadedFlow.value = LoadedContent(source, unit, session = loaded, model = loaded.reconstruction, busy = loaded.reconstruction == null && loaded.stations.isNotEmpty())
            if (loaded.reconstruction == null && loaded.stations.isNotEmpty()) {
                // saved while its model was being computed: compute it now
                val model = withContext(Dispatchers.Default) {
                    AppGraph.reconstructor.reconstruct(ReconstructionInput(loaded.ledCount, loaded.intrinsics, loaded.stations))
                }
                if (loadedFlow.value?.source == source) loadedFlow.value = LoadedContent(source, unit, session = loaded, model = model)
            }
        }
    }

    private fun failLoad(source: ViewerSource, problem: MapperProblem) {
        if (loadedFlow.value?.source == source) loadedFlow.value = LoadedContent(source, (source as? ViewerSource.Saved)?.unit, problem = problem)
    }

    /**
     * Stores the model the viewer shows (or the session's) in the connected unit as ledmap.bin, and keeps the
     * same file on the phone as the unit's map ([SessionStore.saveMap]): a unit forgets it when its file system is
     * written anew. [mapTransfer] tells how it went.
     */
    fun saveMapToUnit() {
        if (mapTransferFlow.value is MapTransfer.Running) return
        val up = MapTransfer.Direction.UPLOAD
        val session = current
        val device = capture.value.device
        if (session == null || device == null) {
            mapTransferFlow.value = MapTransfer.Failed(up, MapperProblem(MapperError.NOT_CONNECTED))
            return
        }
        val model = viewerModel()
        if (model == null) {
            mapTransferFlow.value = MapTransfer.Failed(up, MapperProblem(MapperError.NO_MODEL))
            return
        }
        if (model.ledCount != device.ledCount) {
            mapTransferFlow.value = MapTransfer.Failed(up, MapperProblem(MapperError.MAP_LED_COUNT_MISMATCH, "${model.ledCount} / ${device.ledCount}"))
            return
        }
        mapTransferFlow.value = MapTransfer.Running(up)
        viewModelScope.launch {
            val result = try {
                val lmap = withContext(Dispatchers.Default) { codec.encodeLmap(codec.toLedMap(model)) }
                // the phone keeps the map whatever the unit says to it
                withContext(Dispatchers.IO) { library.saveMap(device.name, lmap) }
                val noRoom = mapRoomProblem(model.ledCount, device.mapMaxCount)
                if (noRoom != null) {
                    MapTransfer.Failed(up, noRoom)
                } else {
                    session.link.uploadMap(lmap)
                    MapTransfer.Done(up)
                }
            } catch (e: MapperLinkException) {
                MapTransfer.Failed(up, problemOf(e))
            } catch (e: IOException) {
                MapTransfer.Failed(up, MapperProblem(MapperError.STORAGE, e.toString()))
            } catch (e: IllegalArgumentException) {
                MapTransfer.Failed(up, MapperProblem(MapperError.INTERNAL, e.message.orEmpty()))
            }
            // The capture screen and the live viewer tell the outcome. Once the session has ended (the user left
            // both meanwhile) there is no screen it belongs to: kept, it would pop up over the next viewer opened,
            // a stored session's, as if it were about that one. The phone has kept the map either way.
            mapTransferFlow.value = if (current === session) result else MapTransfer.Idle
        }
    }

    /**
     * Fetches the map stored in a unit and opens it in the viewer, without a session: over the session's link
     * when [address] is null or the connected unit's (the demo included), else over a link of its own.
     */
    fun loadMapFromUnit(address: String? = null) {
        if (mapTransferFlow.value is MapTransfer.Running) return
        val down = MapTransfer.Direction.DOWNLOAD
        val session = current
        val host = address?.let { UnitAddress.parse(it) }
        if (address != null && host == null) {
            addressErrorFlow.value = MapperError.INVALID_ADDRESS
            return
        }
        addressErrorFlow.value = null
        val viaSession = session != null && (host == null || host == session.address)
        if (!viaSession && host == null) {
            mapTransferFlow.value = MapTransfer.Failed(down, MapperProblem(MapperError.NOT_CONNECTED))
            return
        }
        mapTransferFlow.value = MapTransfer.Running(down)
        viewModelScope.launch {
            var own: OkHttpMapperLink? = null
            try {
                val link: MapperLink
                val unit: String
                val label: String
                if (viaSession) {
                    link = session!!.link
                    unit = capture.value.device?.name ?: session.unit ?: link.info().name
                    label = session.address ?: DemoSetup.UNIT_NAME
                } else {
                    useBinding(BINDING_TRANSFER)
                    own = OkHttpMapperLink(binding::client, host!!, AndroidClock)
                    link = own
                    unit = own.info().name
                    label = host
                }
                val bytes = link.downloadMap()
                // A unit forgets its map when its file system is written anew (docs/mapping.md 2.2): the copy the
                // phone kept when the map was saved is shown instead, and can be put back (restoreMapToUnit).
                val copy = if (bytes == null) phoneCopyOf(unit) else null
                if (bytes == null && copy == null) {
                    mapTransferFlow.value = MapTransfer.Failed(down, MapperProblem(MapperError.NO_MAP_IN_UNIT))
                    return@launch
                }
                val map = if (copy != null) {
                    copy.second
                } else {
                    try {
                        withContext(Dispatchers.Default) { codec.decodeLmap(bytes!!) }
                    } catch (e: IllegalArgumentException) {
                        mapTransferFlow.value = MapTransfer.Failed(down, MapperProblem(MapperError.BAD_MAP_FILE, e.message.orEmpty()))
                        return@launch
                    }
                }
                val source = ViewerSource.UnitMap(unit, label)
                loadedFlow.value = LoadedContent(source, unit, map = map, phoneCopy = copy?.first)
                mapTransferFlow.value = MapTransfer.Done(down)
                navigateTo(Screen.Viewer(source))
            } catch (e: MapperLinkException) {
                mapTransferFlow.value = MapTransfer.Failed(down, problemOf(e))
            } finally {
                if (own != null) {
                    own.close()
                    releaseBinding(BINDING_TRANSFER)
                }
            }
        }
    }

    /** The map file the phone kept for [unit] and the map in it; null when there is none or it cannot be read. */
    private suspend fun phoneCopyOf(unit: String): Pair<ByteArray, LedMap>? = withContext(Dispatchers.IO) {
        try {
            library.loadMap(unit)?.let { it to codec.decodeLmap(it) }
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /**
     * Puts the copy of a unit's map that the phone kept back into the unit, from the viewer that shows it
     * ([ViewerContent.phoneCopy]), over a link of its own; [mapTransfer] tells how it went (an upload). The unit
     * must still have the LED count of the map and room for it.
     */
    fun restoreMapToUnit() {
        if (mapTransferFlow.value is MapTransfer.Running) return
        val up = MapTransfer.Direction.UPLOAD
        val source = (backStack.value.top as? Screen.Viewer)?.source as? ViewerSource.UnitMap ?: return
        val loaded = loadedFlow.value?.takeIf { it.source == source } ?: return
        val lmap = loaded.phoneCopy ?: return
        val map = loaded.map ?: return
        val host = UnitAddress.parse(source.address)
        if (host == null) {
            mapTransferFlow.value = MapTransfer.Failed(up, MapperProblem(MapperError.NOT_CONNECTED))
            return
        }
        mapTransferFlow.value = MapTransfer.Running(up)
        viewModelScope.launch {
            useBinding(BINDING_TRANSFER)
            val link = OkHttpMapperLink(binding::client, host, AndroidClock)
            val result = try {
                val info = link.info()
                val noRoom = mapRoomProblem(map.entries.size, info.mapMaxCount)
                when {
                    info.ledCount != map.entries.size ->
                        MapTransfer.Failed(up, MapperProblem(MapperError.MAP_LED_COUNT_MISMATCH, "${map.entries.size} / ${info.ledCount}"))
                    noRoom != null -> MapTransfer.Failed(up, noRoom)
                    else -> {
                        link.uploadMap(lmap)
                        MapTransfer.Done(up)
                    }
                }
            } catch (e: MapperLinkException) {
                MapTransfer.Failed(up, problemOf(e))
            } finally {
                link.close()
                releaseBinding(BINDING_TRANSFER)
            }
            // the unit has the map again: the viewer shows the unit's map now, not a copy to restore
            if (result is MapTransfer.Done && loadedFlow.value === loaded) loadedFlow.value = LoadedContent(source, loaded.unit, map = map)
            mapTransferFlow.value = result
        }
    }

    /** Forgets the outcome of the last map transfer (after the screen has shown it). */
    fun dismissMapTransfer() {
        if (mapTransferFlow.value !is MapTransfer.Running) mapTransferFlow.value = MapTransfer.Idle
    }

    /** The model of the viewer on top, else the session's. */
    private fun viewerModel(): Reconstruction? {
        val top = backStack.value.top as? Screen.Viewer
        val source = top?.source
        if (source is ViewerSource.Saved) {
            val loaded = loadedFlow.value
            return if (loaded?.source == source) loaded.model else null
        }
        return capture.value.reconstruction
    }

    // ---------------------------------------------------------------------------------------- sessions

    /** Reads the list of stored sessions again, after the saves and deletes queued before; [savedSessions] follows. */
    fun refreshSessions() {
        store.refresh()
    }

    /** Deletes a stored session (and its frame dumps) for good; it leaves [savedSessions] at once. */
    fun deleteSession(unit: String, name: String) {
        val session = current
        if (session != null && session.unit == unit && session.name == name) {
            // the session in progress keeps going, into a file of a new name
            session.name = null
            session.savedStations = emptyList()
            session.savedModel = null
        }
        store.delete(unit, name)
        refreshSessions()
    }

    // ---------------------------------------------------------------------------------------------- export

    /** A file name to propose for [kind] (CreateDocument takes it); null when there is nothing to export. */
    fun exportFileName(kind: ExportKind): String? {
        if (kind !in exportable.value) return null
        return when (val source = exportSource(backStack.value)) {
            ViewerSource.Live -> SessionNames.exportFileName(listOfNotNull(current?.unit, current?.name ?: SessionNames.of(System.currentTimeMillis())), kind.extension)
            is ViewerSource.Saved -> SessionNames.exportFileName(listOf(source.unit, source.name), kind.extension)
            else -> null
        }
    }

    /**
     * Writes [kind] of what the viewer shows (or of the session in progress) to [out], which the screen got from
     * ActivityResultContracts.CreateDocument, and closes [out] when done. [export] tells how it went.
     */
    fun export(kind: ExportKind, out: OutputStream) {
        val source = exportSource(backStack.value)
        val s = capture.value
        val session = current
        val loaded = loadedFlow.value
        exportFlow.value = ExportState.Running(kind)
        viewModelScope.launch {
            val failure: MapperProblem? = try {
                withContext(Dispatchers.IO) {
                    out.use { stream ->
                        when (source) {
                            ViewerSource.Live -> exportLive(kind, s, session, stream)
                            is ViewerSource.Saved -> if (loaded?.source == source) exportSaved(kind, source, loaded, stream) else MapperProblem(MapperError.NOTHING_TO_EXPORT)
                            else -> MapperProblem(MapperError.NOTHING_TO_EXPORT)
                        }
                    }
                }
            } catch (e: IOException) {
                MapperProblem(MapperError.STORAGE, e.toString())
            }
            exportFlow.value = if (failure == null) ExportState.Done(kind) else ExportState.Failed(kind, failure)
        }
    }

    fun exportSessionJson(out: OutputStream) = export(ExportKind.SESSION_JSON, out)

    fun exportCsv(out: OutputStream) = export(ExportKind.MAP_CSV, out)

    fun exportDiagnostics(out: OutputStream) = export(ExportKind.DIAGNOSTICS_ZIP, out)

    fun dismissExport() {
        if (exportFlow.value !is ExportState.Running) exportFlow.value = ExportState.Idle
    }

    /** Blocking; null when written. */
    private fun exportLive(kind: ExportKind, s: CaptureState, session: Session?, out: OutputStream): MapperProblem? {
        val intrinsics = s.intrinsics
        if (session == null || s.stations.isEmpty() || intrinsics == null) return MapperProblem(MapperError.NOTHING_TO_EXPORT)
        val unit = session.unit ?: s.device?.name ?: return MapperProblem(MapperError.NOTHING_TO_EXPORT)
        val model = if (s.reconstructing) null else s.reconstruction
        val name = session.name ?: SessionNames.of(session.createdAtMs)
        val snapshot = MappingSession(name, session.createdAtMs, unit, s.sessionLedCount, intrinsics, s.captures, model)
        when (kind) {
            ExportKind.SESSION_JSON -> out.write(codec.sessionToJson(snapshot).toByteArray(Charsets.UTF_8))
            ExportKind.MAP_CSV -> out.write(codec.toCsv(s.reconstruction ?: return MapperProblem(MapperError.NO_MODEL)).toByteArray(Charsets.UTF_8))
            ExportKind.DIAGNOSTICS_ZIP -> {
                // the zip is made of the stored files: store this state first (the queue may be behind)
                library.save(snapshot)
                library.exportZip(unit, name, out)
            }
        }
        return null
    }

    private fun exportSaved(kind: ExportKind, source: ViewerSource.Saved, loaded: LoadedContent, out: OutputStream): MapperProblem? {
        when (kind) {
            ExportKind.SESSION_JSON -> {
                val text = library.text(source.unit, source.name) ?: return MapperProblem(MapperError.SESSION_NOT_FOUND)
                out.write(text.toByteArray(Charsets.UTF_8))
            }
            ExportKind.MAP_CSV -> out.write(codec.toCsv(loaded.model ?: return MapperProblem(MapperError.NO_MODEL)).toByteArray(Charsets.UTF_8))
            ExportKind.DIAGNOSTICS_ZIP -> library.exportZip(source.unit, source.name, out)
        }
        return null
    }

    /** What an export is of: the viewer on top, else the session in progress; null for none. */
    private fun exportSource(stack: BackStack): ViewerSource? {
        val top = stack.top
        if (top is Screen.Viewer) return top.source
        return if (current != null) ViewerSource.Live else null
    }

    // ---------------------------------------------------------------------------------------------- autorun

    /**
     * The debug run for agents and CI: starts the demo (a new session, no offer to continue an old one), shoots
     * [stations] stations [stepDeg] degrees apart, waits for the model and logs one line with the tag [LOG_TAG]:
     * `autorun: stations=<n> registered=<r> placed=<p>/<N> verified=<v> medianErr=<x>% p90Err=<y>% complete=<bool>
     * elapsedMs=<t>`, or `autorun: FAILED <reason>`. The errors are measured against the simulated garland's
     * true LED positions (triangulated LEDs, after the best similarity, in percent of its height). [autorun]
     * follows it; the capture screen is shown meanwhile.
     */
    fun runDemoAutorun(stations: Int = 8, stepDeg: Double = 45.0) {
        if (autorunJob?.isActive == true) return
        val wanted = stations.coerceIn(1, MAX_AUTORUN_STATIONS)
        val step = if (stepDeg.isFinite()) stepDeg else 45.0
        val session = startDemoSession(offerResume = false)
        navigateTo(Screen.Capture)
        val demo = session.demo!!
        autorunFlow.value = AutorunProgress(wanted, 0, 0, AutorunStep.STARTING)
        autorunJob = viewModelScope.launch {
            val run = DemoAutorun(
                controller = session.controller,
                walk = demo.rig::walk,
                truth = demo.rig.simulator.truth,
                nowMs = SystemClock::elapsedRealtime,
                ensureCamera = { attachDemoCamera(session) },
                onProgress = { autorunFlow.value = it },
            )
            val line = try {
                val result = run.run(wanted, step)
                result.line().also { autorunFlow.value = AutorunProgress(wanted, result.stations, result.rejections.size, AutorunStep.DONE, it) }
            } catch (e: AutorunFailure) {
                failedAutorun(wanted, e.message.orEmpty())
            } catch (e: CancellationException) {
                // logged only: the session it ran in has ended, and with it the banner (see endSession)
                Log.i(LOG_TAG, AutorunResult.failedLine("cancelled"))
                throw e
            } catch (e: Exception) {
                failedAutorun(wanted, e.toString())
            }
            Log.i(LOG_TAG, line)
        }
    }

    private fun failedAutorun(wanted: Int, reason: String): String {
        val line = AutorunResult.failedLine(reason)
        val before = autorunFlow.value
        autorunFlow.value = AutorunProgress(wanted, before?.stationsDone ?: 0, before?.rejected ?: 0, AutorunStep.FAILED, line)
        return line
    }

    // ------------------------------------------------------------------------------------------- navigation

    private fun navigateTo(screen: Screen) {
        backStack.value = backStack.value.push(screen)
    }

    /**
     * One step back. Leaving the capture screen ends the session (it is saved); leaving the viewer puts out what
     * it lit on the garland. Returns false at the root, where the activity should finish.
     */
    fun back(): Boolean {
        val stack = backStack.value
        if (!stack.canGoBack) return false
        when (val top = stack.top) {
            Screen.Capture -> {
                endSession()
                refreshSessions()
            }
            is Screen.Viewer -> {
                current?.controller?.stopPattern()
                if (top.source != ViewerSource.Live) loadedFlow.value = null
            }
            Screen.Connect -> Unit
        }
        backStack.value = backStack.value.pop()
        return true
    }

    // -------------------------------------------------------------------------------------- Wi-Fi binding

    private fun useBinding(user: String) {
        if (bindingUsers.add(user) && bindingUsers.size == 1) binding.start()
    }

    private fun releaseBinding(user: String) {
        if (bindingUsers.remove(user) && bindingUsers.isEmpty()) binding.stop()
    }

    override fun onCleared() {
        autorunJob?.cancel()
        endSession()
        discovery.stop()
        binding.stop()
        // the queued saves are carried out, then the store's coroutine ends
        store.close()
        super.onCleared()
    }

    companion object {
        /** The logcat tag of the autorun line. */
        const val LOG_TAG = "LianaMapper"

        /** what the session does, for diagnosing a phone in the field: `adb logcat -s LianaMapper.capture LianaMapper.cam` */
        const val CAPTURE_LOG_TAG = "LianaMapper.capture"

        /** The level of a LED lit from the viewer when none is given: bright and well inside every budget. */
        const val DEFAULT_VIEWER_LEVEL = 48

        private const val MAX_AUTORUN_STATIONS = 72
        private const val DETACH_WAIT_MS = 2_000L
        private const val GATEWAY_ATTEMPTS = 6
        private const val GATEWAY_RETRY_MS = 500L
        private const val BINDING_DISCOVERY = "discovery"
        private const val BINDING_SESSION = "session"
        private const val BINDING_TRANSFER = "transfer"
    }
}

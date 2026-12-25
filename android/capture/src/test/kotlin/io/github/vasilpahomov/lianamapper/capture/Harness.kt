package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.test.fail

/** The simulated unit, except that a frame command can be made to fail the way a real link reports it. */
internal class FlakyLink(private val inner: MapperLink) : MapperLink by inner {
    @Volatile
    var failNextFrame: MapperLinkException? = null

    override suspend fun frame(mask: ByteArray, level: Int): Long {
        failNextFrame?.let {
            failNextFrame = null
            throw it
        }
        return inner.frame(mask, level)
    }
}

/**
 * Notes the level of every frame command as the session asked for it: the simulated unit reports the level it
 * used, which it has already clamped to its maxLevel, so a cap the session failed to apply would not show there.
 */
internal class RequestedLevels(private val inner: MapperLink) : MapperLink by inner {
    val levels = ArrayList<Int>()

    override suspend fun frame(mask: ByteArray, level: Int): Long {
        synchronized(levels) { levels += level }
        return inner.frame(mask, level)
    }
}

/** A frame command the simulated unit carried out, and what the session was doing when it arrived. */
internal class Command(val mask: ByteArray, val level: Int, val atNs: Long, val phase: CapturePhase) {
    fun isAll(ledCount: Int) = mask.contentEquals(LedPattern.all(ledCount))
}

/**
 * A [MappingController] on a [SimulatedRig] whose garland is a [FakeGarland], under the virtual time of [test].
 * Every state the controller emits is checked against the invariants a UI relies on; [violations] collects
 * what failed, so a test can assert that nothing did.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Harness(
    val test: TestScope,
    val sim: SimRigConfig = SimRigConfig(),
    val config: CaptureConfig = CaptureConfig(),
    ledCount: Int = 24,
    reconWorker: CoroutineDispatcher? = null,
    /** what the controller talks to instead of the simulated unit itself */
    wrap: (SimulatedLink) -> MapperLink = { it },
) {
    val garland = FakeGarland(ledCount)
    val ledCount = ledCount
    val clock = MapperClock { test.testScheduler.currentTime * MS }
    val worker = StandardTestDispatcher(test.testScheduler)
    private val job = SupervisorJob(test.backgroundScope.coroutineContext.job)

    /** runs the controller and the watchdog of the simulated unit; cancelled by [cancelScope] */
    val scope = CoroutineScope(test.backgroundScope.coroutineContext + job)

    /** the unit outlives the controller: a test can look at it after the session is gone */
    private val unitScope = CoroutineScope(test.backgroundScope.coroutineContext + SupervisorJob(test.backgroundScope.coroutineContext.job))
    val rig = SimulatedRig(garland, clock, unitScope, sim, worker)
    private val requests = RequestedLevels(wrap(rig.link))
    val link: MapperLink = requests

    /** the level of every frame command as the controller sent it, before the unit clamped it */
    val requestedLevels: List<Int> get() = synchronized(requests.levels) { requests.levels.toList() }
    val analyzer = FakeAnalyzer(garland)
    val reconstructor = FakeReconstructor()
    private lateinit var holder: MappingController
    val decoders = ScriptedDecoders(garland) { holder.state.value.level }
    val controller: MappingController
    val states = ArrayList<CaptureState>()
    val violations = ArrayList<String>()
    val commands = ArrayList<Command>()

    init {
        controller = MappingController(
            link = link,
            clock = clock,
            decoders = decoders,
            analyzer = analyzer,
            reconstructor = reconstructor,
            scope = scope,
            worker = worker,
            config = config,
            reconWorker = reconWorker ?: worker,
        )
        holder = controller
        rig.link.onFrame = { mask, level, atNs -> synchronized(commands) { commands += Command(mask.copyOf(), level, atNs, controller.state.value.phase) } }
        scope.launch(UnconfinedTestDispatcher(test.testScheduler)) {
            controller.state.collect { s ->
                states += s
                check(s)
            }
        }
    }

    val state: CaptureState get() = controller.state.value

    fun attach() = controller.attachCamera(rig.camera, rig.gravity)

    /** Waits, in virtual time, until the state satisfies [predicate]; fails with [what] after [timeoutMs]. */
    suspend fun await(what: String, timeoutMs: Long = 60_000L, predicate: (CaptureState) -> Boolean): CaptureState =
        withTimeoutOrNull(timeoutMs) { controller.state.first(predicate) }
            ?: fail("timed out waiting for $what; state: ${describe(state)}")

    /** Connects with the camera attached and waits until the level has settled and the timing is calibrated. */
    suspend fun aimed(timeoutMs: Long = 60_000L): CaptureState {
        controller.connect()
        attach()
        return await("a calibrated aim", timeoutMs) { it.phase == CapturePhase.Aiming && it.levelSettled && it.link.timingCalibrated }
    }

    /** Shoots a station and waits for its outcome. */
    suspend fun shoot(timeoutMs: Long = 60_000L): StationResult {
        val before = state.lastStation
        controller.captureStation()
        val s = await("a station to end", timeoutMs) {
            it.phase != CapturePhase.Capturing && it.lastStation != null && it.lastStation !== before
        }
        return s.lastStation!!
    }

    /** Waits, in virtual time, until [condition] holds; for things the state does not show. */
    suspend fun until(what: String, timeoutMs: Long = 60_000L, condition: () -> Boolean) {
        val start = test.testScheduler.currentTime
        while (!condition()) {
            if (test.testScheduler.currentTime - start > timeoutMs) fail("timed out waiting for $what; state: ${describe(state)}")
            delay(10)
        }
    }

    /** The commands the unit carried out from the [from]-th on. */
    fun commandsSince(from: Int): List<Command> = synchronized(commands) { commands.subList(from, commands.size).toList() }

    fun now(): Long = clock.nowNs()

    fun cancelScope() = job.cancel()

    fun describe(s: CaptureState) =
        "phase=${s.phase} level=${s.level}/${s.levelCap} settled=${s.levelSettled} link=${s.link} stations=${s.stations.size} " +
            "progress=${s.progress} last=${s.lastStation} notice=${s.notice}"

    private fun check(s: CaptureState) {
        fun violated(what: String) {
            violations += "$what in ${describe(s)}"
        }
        val ids = s.stations.map { it.capture.id }
        if (ids.toSet().size != ids.size) violated("duplicate station ids $ids")
        if (s.stations.any { it.summary.stationId != it.capture.id }) violated("a summary of another station")
        val references = s.stations.map { it.headingReference }
        val limits = s.stations.map { config.gravitySpreadLimitDeg(it.motion) }
        if (s.stations.map { it.summary } != summarizeStations(s.captures, config.maxGravitySpreadDeg, references, limits)) violated("stale summaries")
        // levelSettled is set by a preview only: ready without one is the readiness of a view that was before
        if (s.readyToCapture && s.preview == null) violated("ready to capture without a preview")
        if ((s.progress != null) != (s.phase == CapturePhase.Capturing)) violated("progress outside a station")
        if (s.phase == CapturePhase.Capturing && s.lastStation != null) violated("the result of a station while one is running")
        s.progress?.let { p ->
            if (p.framesDone < 0 || p.framesDone > p.framesTotal || p.framesTaken < p.framesDone) violated("progress $p")
        }
        s.params?.let { p ->
            if (s.levelCap < 1 || s.levelCap > p.maxLevel) violated("cap ${s.levelCap}")
            if (s.level < 1 || s.level > s.levelCap) violated("level ${s.level} above the cap ${s.levelCap}")
            val expected = p.ledCount * PowerBudget.LED_FULL_WHITE_A * s.level / 255.0
            if (abs(s.estimatedCurrentA - expected) > 1e-9) violated("current ${s.estimatedCurrentA}, expected $expected")
        }
        if (s.shownPattern != null && s.phase != CapturePhase.Standby) violated("a shown pattern outside standby")
        if (s.preview != null && s.phase != CapturePhase.Aiming) violated("a preview outside aiming")
        // what the previews say of the object belongs to one aim
        val judged = s.objectSettled || s.objectMoved
        if (judged && s.phase != CapturePhase.Aiming) violated("the object judged outside aiming")
        if (s.reconstructing && s.stations.isEmpty()) violated("reconstructing nothing")
        if (s.stations.isEmpty() && (s.reconstruction != null || s.sessionLedCount != 0 || s.intrinsics != null)) violated("leftovers of no stations")
        if (s.stations.isNotEmpty() && (s.sessionLedCount <= 0 || s.intrinsics == null)) violated("stations without their camera")
        val model = s.reconstruction
        if (model != null && !s.reconstructing && model.stations.map { it.stationId } != ids) violated("a model of other stations")
        if (s.canCapture && !s.cameraAttached) violated("capture without a camera")
    }

    companion object {
        const val MS = 1_000_000L
    }
}

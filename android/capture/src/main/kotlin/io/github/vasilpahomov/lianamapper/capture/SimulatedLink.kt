package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.LMAP_HEADER_SIZE
import io.github.vasilpahomov.lianamapper.base.model.LMAP_RECORD_SIZE
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.rig.DeviceInfo
import io.github.vasilpahomov.lianamapper.base.rig.LinkEvent
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A Liana unit that exists only in memory and behaves like the firmware (docs/mapping.md, section 2): the
 * mapping mode with its owner and its watchdog, the level clamp, "the LEDs have changed showMs after the
 * acknowledgement", the unasked "end" messages, a stored map. Commands take a round trip of simulated time.
 *
 * All waiting goes through delay() and all time through [clock], so it runs under the virtual time of
 * kotlinx-coroutines-test as well as in real time. The members beyond [MapperLink] are for tests and for the
 * demo mode: what the garland shows at a moment, counters, and the things that go wrong.
 *
 * @param scope runs the watchdog of the unit
 * @param config the unit and the network: [SimRigConfig.maxLevel], [SimRigConfig.showMs], the round trip, ...
 */
class SimulatedLink(
    val ledCount: Int,
    private val clock: MapperClock,
    private val scope: CoroutineScope,
    private val config: SimRigConfig = SimRigConfig(),
) : MapperLink {

    /** What the garland shows from [fromNs] on: the LEDs of [mask] white at [level], the others off. */
    class Shown(val fromNs: Long, val mask: ByteArray, val level: Int)

    private val lock = Any()
    private val mutex = Mutex()
    private val random = Random(config.seed)
    private val timeline = ArrayDeque<Shown>().apply { addLast(Shown(Long.MIN_VALUE, LedPattern.none(ledCount), 0)) }
    private val roundTrips = ArrayDeque<Double>()
    private val eventFlow = MutableSharedFlow<LinkEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var connected = false
    private var epoch = 0
    private var closed = false
    private var deadlineNs = 0L
    private var watchdog: Job? = null
    private var storedMap: ByteArray? = null

    override val events: Flow<LinkEvent> = eventFlow.asSharedFlow()

    @Volatile
    override var roundTripMs: Double = Double.NaN
        private set

    /** The unit is in the mapping mode. */
    @Volatile
    var isMapping: Boolean = false
        private set

    // ---- counters, for tests ----
    @Volatile var frameCommands = 0; private set
    @Volatile var holdCommands = 0; private set
    @Volatile var beginCommands = 0; private set
    @Volatile var endCommands = 0; private set

    /** times the watchdog of the unit ended the mapping mode */
    @Volatile var watchdogFired = 0; private set

    /** Called for every frame command the unit carried out, with the level it really used. */
    @Volatile var onFrame: ((mask: ByteArray, level: Int, atNs: Long) -> Unit)? = null

    /** Called for every command that reached the unit while it would listen: "begin", "frame", "hold", "end". */
    @Volatile var onCommand: ((op: String, atNs: Long) -> Unit)? = null

    // ---- things that go wrong ----

    /** false: nothing answers at the address */
    @Volatile var reachable = true

    /** false: something answers, but it is not a Liana unit */
    @Volatile var isUnit = true

    /** the reason the unit refuses to start mapping ("ota", "nostrip", "dark"); null: it agrees */
    @Volatile var refuseBegin: String? = null

    /** true: commands get no answer and fail with TIMEOUT after the retries */
    @Volatile var unresponsive = false

    /** Somebody chose an effect on the web page ("player"), another client took over ("preempted"), ... */
    fun endMappingFromOutside(reason: String = "player") {
        val was = synchronized(lock) { leaveMapping() }
        if (was) eventFlow.tryEmit(LinkEvent.MappingEnded(reason))
    }

    /** The connection breaks (the unit reset, the Wi-Fi went away); the unit leaves the mapping mode. */
    fun dropConnection() {
        val was = synchronized(lock) {
            val c = connected
            connected = false
            epoch++
            leaveMapping()
            c
        }
        if (was) eventFlow.tryEmit(LinkEvent.Disconnected)
    }

    /** What the garland shows at [timeNs] on the clock of the rig. */
    fun shownAt(timeNs: Long): Shown = synchronized(lock) {
        timeline.lastOrNull { it.fromNs <= timeNs } ?: timeline.first()
    }

    // ---- MapperLink ----

    override suspend fun info(): DeviceInfo = mutex.withLock {
        http()
        val map = synchronized(lock) { storedMap }
        DeviceInfo(
            name = "demo",
            ledCount = ledCount,
            api = 1,
            firmware = config.firmware,
            mapPresent = map != null,
            mapCount = if (map == null) 0 else (map.size - LMAP_HEADER_SIZE) / LMAP_RECORD_SIZE,
            mapMaxCount = config.mapMaxCount,
        )
    }

    override suspend fun begin(): MappingParams = mutex.withLock {
        ensureOpen()
        if (!reachable) {
            delay(config.connectTimeoutMs)
            throw MapperLinkException(LinkFailure.UNREACHABLE, "no answer")
        }
        if (!isUnit) throw MapperLinkException(LinkFailure.NOT_A_UNIT, "no WebSocket there")
        synchronized(lock) { connected = true }
        exchange {
            beginCommands++
            onCommand?.invoke("begin", clock.nowNs())
            refuseBegin?.let { throw MapperLinkException(LinkFailure.REFUSED, it) }
            synchronized(lock) {
                if (!isMapping) show(LedPattern.none(ledCount), 0, clock.nowNs())
                isMapping = true
            }
            touch()
        }
        MappingParams(ledCount, config.maxLevel, config.showMs, config.timeoutMs)
    }

    override suspend fun frame(mask: ByteArray, level: Int): Long = mutex.withLock {
        ensureOpen()
        val sentNs = clock.nowNs()
        val legs = nextRoundTrip()
        var answeredNs = 0L
        exchange(legs) {
            requireMapping()
            if (mask.size != LedPattern.maskSize(ledCount)) throw MapperLinkException(LinkFailure.PROTOCOL, "frame: mask")
            val used = level.coerceIn(0, config.maxLevel)
            val now = clock.nowNs()
            answeredNs = now
            // The acknowledgement leaves now; the last LED has changed showMs later. Frames are rendered from the
            // state at that worst moment, so a capture that does not wait for showMs gets a stale picture.
            synchronized(lock) { show(mask.copyOf(), used, now + config.showMs * NS_PER_MS) }
            frameCommands++
            touch()
            onCommand?.invoke("frame", now)
            onFrame?.invoke(mask, used, now)
        }
        // The acknowledgement arrives one way back after the unit sent it, however late this coroutine gets its
        // thread back: the real link stamps a reply on the thread that reads it. A busy caller (the demo on a
        // loaded emulator) must not make every round trip look slow, or FrameGate refuses the toggles (SLOW_ACK).
        val ackNs = answeredNs + legs.second * NS_PER_MS
        recordRoundTrip((ackNs - sentNs) / 1e6)
        ackNs
    }

    override suspend fun hold(): Unit = mutex.withLock {
        ensureOpen()
        exchange {
            requireMapping()
            holdCommands++
            touch()
            onCommand?.invoke("hold", clock.nowNs())
        }
    }

    override suspend fun end(): Unit = mutex.withLock {
        if (synchronized(lock) { closed || !connected }) return@withLock
        exchange {
            endCommands++
            onCommand?.invoke("end", clock.nowNs())
            synchronized(lock) { leaveMapping() }
        }
    }

    override suspend fun uploadMap(lmap: ByteArray): Unit = mutex.withLock {
        http()
        val count = (lmap.size - LMAP_HEADER_SIZE) / LMAP_RECORD_SIZE
        // what the firmware checks: the magic, version 1, the record size and the exact length
        val wellFormed = lmap.size >= LMAP_HEADER_SIZE + LMAP_RECORD_SIZE && lmap[0] == 'L'.code.toByte() &&
            lmap[1] == 'M'.code.toByte() && lmap[2] == 'A'.code.toByte() && lmap[3] == 'P'.code.toByte() &&
            lmap[4].toInt() == 1 && lmap[8].toInt() == LMAP_RECORD_SIZE && lmap[9].toInt() == 0 &&
            (lmap[6].toInt() and 0xFF) + ((lmap[7].toInt() and 0xFF) shl 8) == count &&
            lmap.size == LMAP_HEADER_SIZE + LMAP_RECORD_SIZE * count
        if (!wellFormed) throw MapperLinkException(LinkFailure.PROTOCOL, "HTTP 400 format")
        if (count > config.mapMaxCount) throw MapperLinkException(LinkFailure.NO_ROOM, "space")
        synchronized(lock) { storedMap = lmap.copyOf() }
    }

    override suspend fun downloadMap(): ByteArray? = mutex.withLock {
        http()
        synchronized(lock) { storedMap?.copyOf() }
    }

    override suspend fun deleteMap(): Unit = mutex.withLock {
        http()
        synchronized(lock) { storedMap = null }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            connected = false
            epoch++
            leaveMapping()
        }
    }

    // ---- inside ----

    /**
     * One command and its answer over the WebSocket: [atUnit] runs when the command arrives. [legs]: the way
     * there and the way back, milliseconds.
     */
    private suspend fun <T> exchange(legs: Pair<Long, Long> = nextRoundTrip(), atUnit: () -> T): T {
        val (up, down) = legs
        val started = synchronized(lock) {
            // what the real link says about a socket that is gone
            if (!connected) throw MapperLinkException(LinkFailure.MAPPING_ENDED, "disconnected")
            epoch
        }
        if (unresponsive) {
            delay(config.commandTimeoutMs)
            throw MapperLinkException(LinkFailure.TIMEOUT, "no answer")
        }
        delay(up)
        if (synchronized(lock) { epoch != started }) throw MapperLinkException(LinkFailure.UNREACHABLE, "connection lost")
        val result = atUnit()
        delay(down)
        if (synchronized(lock) { epoch != started }) throw MapperLinkException(LinkFailure.UNREACHABLE, "connection lost")
        return result
    }

    private suspend fun http() {
        ensureOpen()
        if (!reachable) {
            delay(config.connectTimeoutMs)
            throw MapperLinkException(LinkFailure.UNREACHABLE, "no answer")
        }
        val (up, down) = nextRoundTrip()
        delay(up + down)
        if (!isUnit) throw MapperLinkException(LinkFailure.NOT_A_UNIT, "HTTP 302")
    }

    /** The way there and the way back of one command, milliseconds. */
    private fun nextRoundTrip(): Pair<Long, Long> {
        val lo = config.roundTripMinMs.coerceAtLeast(0)
        val hi = config.roundTripMaxMs.coerceAtLeast(lo)
        return synchronized(lock) {
            val total = if (hi > lo) random.nextInt(lo, hi + 1) else lo
            // Split at random: an acknowledgement that comes back at once leaves the camera the least time.
            val up = if (total > 0) random.nextInt(0, total + 1) else 0
            up.toLong() to (total - up).toLong()
        }
    }

    private fun ensureOpen() {
        if (synchronized(lock) { closed }) throw MapperLinkException(LinkFailure.UNREACHABLE, "closed")
    }

    private fun requireMapping() {
        if (!isMapping) throw MapperLinkException(LinkFailure.MAPPING_ENDED, "inactive")
    }

    /** Must hold [lock]. */
    private fun show(mask: ByteArray, level: Int, fromNs: Long) {
        // a later command overrides whatever was still on its way
        while (timeline.size > 1 && timeline.last().fromNs >= fromNs) timeline.removeLast()
        timeline.addLast(Shown(fromNs, mask, level))
        while (timeline.size > TIMELINE_SIZE) timeline.removeFirst()
    }

    /** Must hold [lock]. Returns whether the mode was on. The garland goes back to its effect: dark, here. */
    private fun leaveMapping(): Boolean {
        val was = isMapping
        isMapping = false
        if (was) show(LedPattern.none(ledCount), 0, clock.nowNs())
        return was
    }

    /** Any valid command of the owner restarts the watchdog. */
    private fun touch() {
        synchronized(lock) {
            deadlineNs = clock.nowNs() + config.timeoutMs * NS_PER_MS
            if (watchdog == null) watchdog = scope.launch { watch() }
        }
    }

    /** Runs while the unit is in the mapping mode; whether it is over is decided under [lock], with [touch]. */
    private suspend fun watch() {
        while (true) {
            val waitNs = synchronized(lock) {
                if (!isMapping) {
                    watchdog = null
                    return
                }
                val left = deadlineNs - clock.nowNs()
                if (left <= 0) {
                    leaveMapping()
                    watchdog = null
                    watchdogFired++
                }
                left
            }
            if (waitNs <= 0) {
                eventFlow.tryEmit(LinkEvent.MappingEnded("timeout"))
                return
            }
            delay((waitNs + NS_PER_MS - 1) / NS_PER_MS)
        }
    }

    private fun recordRoundTrip(ms: Double) = synchronized(lock) {
        roundTrips.addLast(ms)
        if (roundTrips.size > ROUND_TRIP_WINDOW) roundTrips.removeFirst()
        val sorted = roundTrips.sorted()
        val mid = sorted.size / 2
        roundTripMs = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
        const val TIMELINE_SIZE = 64
        const val ROUND_TRIP_WINDOW = 15
    }
}

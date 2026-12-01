package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.LMAP_HEADER_SIZE
import io.github.vasilpahomov.lianamapper.base.model.LMAP_RECORD_SIZE
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.rig.LinkEvent
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SimulatedRigTest {

    private class Bench(test: TestScope, config: SimRigConfig = SimRigConfig()) {
        val garland = FakeGarland(24)
        val clock = MapperClock { test.testScheduler.currentTime * MS }
        val rig = SimulatedRig(garland, clock, test.backgroundScope, config, StandardTestDispatcher(test.testScheduler))
        val link = rig.link
        val camera = rig.camera
        val events = ArrayList<LinkEvent>()

        init {
            test.backgroundScope.launch(UnconfinedTestDispatcher(test.testScheduler)) { link.events.collect { events += it } }
        }
    }

    private suspend fun failure(block: suspend () -> Unit): MapperLinkException {
        try {
            block()
        } catch (e: MapperLinkException) {
            return e
        }
        throw AssertionError("no MapperLinkException")
    }

    @Test
    fun `the unit introduces itself and enters the mapping mode`() = runTest {
        val b = Bench(this)
        val info = b.link.info()
        assertEquals("demo", info.name)
        assertEquals(24, info.ledCount)
        assertEquals(1, info.api)
        assertFalse(info.mapPresent)
        assertEquals(1024, info.mapMaxCount)
        assertFalse(b.link.isMapping)
        assertEquals(MappingParams(24, 100, 1, 15_000), b.link.begin())
        assertTrue(b.link.isMapping)
        // again is harmless
        b.link.begin()
        assertTrue(b.link.isMapping)
        assertTrue(b.link.roundTripMs.isNaN())
    }

    @Test
    fun `a frame is on the garland showMs after its acknowledgement, clamped to maxLevel`() = runTest {
        val b = Bench(this, SimRigConfig(showMs = 31, roundTripMinMs = 10, roundTripMaxMs = 40))
        b.link.begin()
        repeat(20) { i ->
            val mask = LedPattern.single(24, i)
            val sent = b.clock.nowNs()
            val ack = b.link.frame(mask, 7)
            val trip = (ack - sent) / 1e6
            assertTrue(trip in 10.0..40.0, "round trip $trip ms")
            assertContentEquals(mask, b.link.shownAt(ack + 31 * MS).mask)
            assertEquals(7, b.link.shownAt(ack + 31 * MS).level)
            // not before the command reached the unit
            assertFalse(b.link.shownAt(sent).mask.contentEquals(mask))
            delay(100)
        }
        assertTrue(b.link.roundTripMs in 10.0..40.0)
        b.link.frame(LedPattern.all(24), 255)
        assertEquals(100, b.link.shownAt(b.clock.nowNs() + 31 * MS).level)
        assertEquals(LinkFailure.PROTOCOL, failure { b.link.frame(ByteArray(2), 5) }.failure)
        assertEquals(21, b.link.frameCommands)
    }

    @Test
    fun `the watchdog ends a silent mapping mode and hold keeps it alive`() = runTest {
        val b = Bench(this)
        b.link.begin()
        repeat(15) {
            delay(4_000)
            b.link.hold()
        }
        assertTrue(b.link.isMapping)
        assertEquals(0, b.link.watchdogFired)
        b.link.frame(LedPattern.all(24), 10)
        delay(14_900)
        assertTrue(b.link.isMapping)
        delay(200)
        assertFalse(b.link.isMapping)
        assertEquals(1, b.link.watchdogFired)
        assertEquals(listOf<LinkEvent>(LinkEvent.MappingEnded("timeout")), b.events)
        // the garland goes back to its effect: dark here
        assertContentEquals(LedPattern.none(24), b.link.shownAt(b.clock.nowNs()).mask)
        val e = failure { b.link.frame(LedPattern.all(24), 10) }
        assertEquals(LinkFailure.MAPPING_ENDED, e.failure)
        assertEquals("inactive", e.detail)
        assertEquals(LinkFailure.MAPPING_ENDED, failure { b.link.hold() }.failure)
    }

    @Test
    fun `end leaves the mode, and is harmless when not mapping`() = runTest {
        val b = Bench(this)
        b.link.end()
        b.link.begin()
        b.link.frame(LedPattern.all(24), 10)
        b.link.end()
        assertFalse(b.link.isMapping)
        assertContentEquals(LedPattern.none(24), b.link.shownAt(b.clock.nowNs()).mask)
        b.link.end()
        delay(30_000)
        assertEquals(0, b.link.watchdogFired)
        assertTrue(b.events.isEmpty())
    }

    @Test
    fun `things the unit and the network do on their own`() = runTest {
        val b = Bench(this)
        b.link.begin()
        b.link.endMappingFromOutside("player")
        assertFalse(b.link.isMapping)
        b.link.begin()
        b.link.dropConnection()
        assertFalse(b.link.isMapping)
        assertEquals(listOf(LinkEvent.MappingEnded("player"), LinkEvent.Disconnected), b.events)
        assertEquals(LinkFailure.MAPPING_ENDED, failure { b.link.frame(LedPattern.all(24), 3) }.failure)
        // begin connects again
        b.link.begin()
        assertTrue(b.link.isMapping)
        b.link.frame(LedPattern.all(24), 3)
        // a connection lost while a command is under way
        val job = launch { assertEquals(LinkFailure.UNREACHABLE, failure { b.link.frame(LedPattern.none(24), 3) }.failure) }
        delay(1)
        b.link.dropConnection()
        job.join()
        b.link.close()
        assertEquals(LinkFailure.UNREACHABLE, failure { b.link.begin() }.failure)
    }

    @Test
    fun `connection failures`() = runTest {
        val b = Bench(this)
        b.link.reachable = false
        val start = b.clock.nowNs()
        assertEquals(LinkFailure.UNREACHABLE, failure { b.link.info() }.failure)
        assertEquals(5_000.0, (b.clock.nowNs() - start) / 1e6, 1.0)
        assertEquals(LinkFailure.UNREACHABLE, failure { b.link.begin() }.failure)
        b.link.reachable = true
        b.link.isUnit = false
        assertEquals(LinkFailure.NOT_A_UNIT, failure { b.link.info() }.failure)
        assertEquals(LinkFailure.NOT_A_UNIT, failure { b.link.begin() }.failure)
        b.link.isUnit = true
        b.link.refuseBegin = "dark"
        val refused = failure { b.link.begin() }
        assertEquals(LinkFailure.REFUSED, refused.failure)
        assertEquals("dark", refused.detail)
        assertFalse(b.link.isMapping)
        b.link.refuseBegin = null
        b.link.begin()
        b.link.unresponsive = true
        val before = b.clock.nowNs()
        assertEquals(LinkFailure.TIMEOUT, failure { b.link.frame(LedPattern.all(24), 3) }.failure)
        assertEquals(9_000.0, (b.clock.nowNs() - before) / 1e6, 1.0)
    }

    @Test
    fun `the unit stores a map`() = runTest {
        val b = Bench(this, SimRigConfig(mapMaxCount = 30))
        assertNull(b.link.downloadMap())
        val map = lmap(24)
        b.link.uploadMap(map)
        assertContentEquals(map, b.link.downloadMap())
        val info = b.link.info()
        assertTrue(info.mapPresent)
        assertEquals(24, info.mapCount)
        assertEquals(LinkFailure.NO_ROOM, failure { b.link.uploadMap(lmap(31)) }.failure)
        assertEquals(LinkFailure.PROTOCOL, failure { b.link.uploadMap(map.copyOf(map.size - 1)) }.failure)
        assertEquals(LinkFailure.PROTOCOL, failure { b.link.uploadMap(map.copyOf().also { it[0] = 'X'.code.toByte() }) }.failure)
        assertContentEquals(map, b.link.downloadMap())
        b.link.deleteMap()
        assertNull(b.link.downloadMap())
        b.link.deleteMap()
    }

    private fun lmap(count: Int): ByteArray {
        val bytes = ByteArray(LMAP_HEADER_SIZE + LMAP_RECORD_SIZE * count)
        "LMAP".forEachIndexed { i, c -> bytes[i] = c.code.toByte() }
        bytes[4] = 1
        bytes[5] = 1
        bytes[6] = (count and 0xFF).toByte()
        bytes[7] = (count shr 8).toByte()
        bytes[8] = LMAP_RECORD_SIZE.toByte()
        return bytes
    }

    @Test
    fun `frames come at the frame period, stamped with the offset, after the pipeline latency`() = runTest {
        for (offset in listOf(0L, 500L, -500L)) for (latency in listOf(0L, 80L, 200L)) {
            val b = Bench(this, SimRigConfig(timestampOffsetNs = offset * MS, pipelineLatencyNs = latency * MS, framePeriodNs = 33_333_333L))
            delay(1_000)
            var previous = b.camera.frameAfter(Long.MIN_VALUE)
            repeat(30) {
                val frame = b.camera.frameAfter(previous.timestampNs)
                assertEquals(33_333_333L, frame.timestampNs - previous.timestampNs)
                val exposed = frame.timestampNs - offset * MS
                // delivered no earlier than the exposure, its end and the latency allow
                assertTrue(b.clock.nowNs() >= exposed + maxOf(latency * MS, 10 * MS), "offset $offset, latency $latency")
                assertTrue(b.clock.nowNs() < exposed + maxOf(latency * MS, 10 * MS) + MS)
                previous = frame
            }
            // a frame stamped later than asked
            val target = b.clock.nowNs() + offset * MS + 300 * MS
            val later = b.camera.frameAfter(target)
            assertTrue(later.timestampNs > target && later.timestampNs <= target + 33_333_333L)
            assertEquals(32, b.camera.framesDelivered)
        }
    }

    @Test
    fun `the camera shows what is really on the garland while a frame is exposed`() = runTest {
        val b = Bench(this, SimRigConfig(showMs = 20, pipelineLatencyNs = 120 * MS, roundTripMinMs = 30, roundTripMaxMs = 30))
        b.link.begin()
        var mixed = 0
        repeat(40) { i ->
            val old = b.link.shownAt(b.clock.nowNs())
            val mask = LedPattern.single(24, i % 24)
            val sent = b.clock.nowNs()
            val ack = b.link.frame(mask, 6)
            var frame = b.camera.frameAfter(sent - 200 * MS)
            while (frame.timestampNs <= ack + 20 * MS + 40 * MS) {
                val exposed = frame.timestampNs
                when {
                    // the unit had not got the command when this exposure ended
                    exposed + 10 * MS <= sent -> assertTrue(b.garland.shows(frame, old.mask, old.level), "frame of the old pattern")
                    b.garland.shows(frame, mask, 6) -> assertTrue(exposed >= sent, "the new pattern before it was sent")
                    !b.garland.shows(frame, old.mask, old.level) -> mixed++
                }
                frame = b.camera.frameAfter(frame.timestampNs)
            }
            // the first frame exposed after the LEDs latched shows the new pattern exactly
            assertTrue(b.garland.shows(frame, mask, 6))
            delay(50)
        }
        // with a 33 ms period and 10 ms of exposure, about a third of the changes fall into an exposure
        assertTrue(mixed in 4..30, "$mixed mixed frames")
    }

    @Test
    fun `a frame exposed across a change collects the light of both states`() = runTest {
        val b = Bench(this, SimRigConfig(roundTripMinMs = 3, roundTripMaxMs = 30, pipelineLatencyNs = 50 * MS))
        b.link.begin()
        var checked = 0
        repeat(30) { i ->
            val lit = i % 2 == 0
            b.link.frame(if (lit) LedPattern.all(24) else LedPattern.none(24), 20)
            var frame = b.camera.frameAfter(b.clock.nowNs() - 100 * MS)
            repeat(6) {
                val exposed = frame.timestampNs
                val before = b.link.shownAt(exposed)
                val after = b.link.shownAt(exposed + b.camera.exposureNs)
                if (before !== after) {
                    val share = (exposed + b.camera.exposureNs - after.fromNs).toDouble() / b.camera.exposureNs
                    fun linear(v: Int) = SimulatedCamera.srgbToLinear(v / 255.0)
                    val old = linear(if (PowerBudget.litCount(before.mask, 24) > 0) FakeGarland.litValue(before.level) else FakeGarland.BACKGROUND)
                    val new = linear(if (PowerBudget.litCount(after.mask, 24) > 0) FakeGarland.litValue(after.level) else FakeGarland.BACKGROUND)
                    val expected = SimulatedCamera.linearToSrgb(old + (new - old) * share) * 255.0
                    assertEquals(expected, b.garland.valueOf(frame, 0).toDouble(), 1.0, "a frame ${share * 100} % into the new state")
                    checked++
                }
                frame = b.camera.frameAfter(frame.timestampNs)
            }
            // another phase of the command against the frames each time
            delay(20L + 7L * i % 33L)
        }
        assertTrue(checked >= 3, "only $checked frames straddled a change")
    }

    @Test
    fun `stepping the exposure brightens and darkens the frames, within its limits`() = runTest {
        val b = Bench(this)
        b.link.begin()
        b.link.frame(LedPattern.all(24), 5)
        delay(100)
        val normal = b.garland.valueOf(b.camera.frameAfter(b.clock.nowNs()), 0)
        assertEquals(FakeGarland.litValue(5), normal)
        assertTrue(b.camera.stepExposure(+1))
        assertEquals(20_000_000L, b.camera.exposureNs)
        assertEquals(FakeGarland.litValue(10), b.garland.valueOf(b.camera.frameAfter(b.clock.nowNs()), 0))
        assertTrue(b.camera.stepExposure(+1))
        assertEquals(SimulatedCamera.MAX_EXPOSURE_NS, b.camera.exposureNs)
        assertTrue(b.camera.stepExposure(+1))
        assertEquals(200, b.camera.iso)
        assertEquals(b.camera.meta.exposureNs, b.camera.exposureNs)
        assertEquals(200, b.camera.meta.iso)
        while (b.camera.stepExposure(+1)) Unit
        assertEquals(SimulatedCamera.MAX_ISO, b.camera.iso)
        while (b.camera.stepExposure(-1)) Unit
        assertEquals(SimulatedCamera.MIN_ISO, b.camera.iso)
        assertEquals(SimulatedCamera.MIN_EXPOSURE_NS, b.camera.exposureNs)
        assertFalse(b.camera.stepExposure(-1))
        assertFalse(b.camera.stepExposure(0))
        // 5 ms at ISO 50: a quarter of the nominal light, at least one level
        assertEquals(FakeGarland.litValue(1), b.garland.valueOf(b.camera.frameAfter(b.clock.nowNs()), 0))
    }

    @Test
    fun `a camera may lower its frame rate for a consumer that keeps missing frames`() = runTest {
        val period = 50 * MS
        for (divider in listOf(1, 4)) {
            val b = Bench(this, SimRigConfig(framePeriodNs = period, maxFrameRateDivider = divider))
            delay(1_000)
            var previous = b.camera.frameAfter(b.clock.nowNs())
            // a consumer that comes back at once never slows the camera down
            repeat(20) {
                val frame = b.camera.frameAfter(previous.timestampNs)
                assertEquals(period, frame.timestampNs - previous.timestampNs)
                previous = frame
            }
            assertEquals(period, b.camera.framePeriodNs)
            // nor do requests for a frame later than the next one (a station waits for its threshold)
            repeat(10) {
                delay(300)
                previous = b.camera.frameAfter(b.clock.nowNs())
            }
            assertEquals(period, b.camera.framePeriodNs)
            val steps = ArrayList<Long>()
            repeat(16) {
                // the consumer is busy for 70 ms with every frame: longer than a frame period
                delay(70)
                val frame = b.camera.frameAfter(previous.timestampNs)
                steps += frame.timestampNs - previous.timestampNs
                previous = frame
            }
            if (divider == 1) {
                // every other frame is gone: FrameGate calls each such step a GAP
                assertTrue(steps.all { it == 2 * period }, "divider 1: $steps")
                assertEquals(period, b.camera.framePeriodNs)
            } else {
                // three misses, then 10 fps: every frame of it comes, at the period the camera now reports (the
                // first step may be one and a half of it, to a frame of the new rate)
                assertEquals(2 * period, b.camera.framePeriodNs, "$steps")
                assertTrue(steps.drop(3).all { it <= 1.5 * b.camera.framePeriodNs }, "no gap at the new rate: $steps")
                assertTrue(steps.drop(4).all { it == 2 * period }, "$steps")
            }
        }
    }

    @Test
    fun `an acknowledgement is stamped when it arrives, not when the caller gets its thread back`() = runTest {
        var stalledNs = 0L
        val clock = MapperClock { testScheduler.currentTime * MS + stalledNs }
        val rig = SimulatedRig(FakeGarland(24), clock, backgroundScope, SimRigConfig(roundTripMinMs = 3, roundTripMaxMs = 12), StandardTestDispatcher(testScheduler))
        rig.link.begin()
        // the caller is held up 300 ms after the unit has answered (a busy thread of a loaded emulator)
        rig.link.onCommand = { op, _ -> if (op == "frame") stalledNs += 300 * MS }
        repeat(5) {
            val sent = clock.nowNs()
            val ack = rig.link.frame(LedPattern.all(24), 5)
            val trip = (ack - sent) / 1e6
            assertTrue(trip in 3.0..12.0, "round trip $trip ms")
            assertTrue(clock.nowNs() - ack >= 300 * MS)
            // the LEDs changed before the acknowledgement was sent: the rule of the capture still holds
            assertContentEquals(LedPattern.all(24), rig.link.shownAt(ack + MS).mask)
            rig.link.frame(LedPattern.none(24), 0)
        }
        assertTrue(rig.link.roundTripMs <= 12.0, "${rig.link.roundTripMs} ms")
    }

    @Test
    fun `a stalled camera delivers nothing until it recovers`() = runTest {
        val b = Bench(this)
        b.camera.stalled = true
        assertNull(withTimeoutOrNull(5_000) { b.camera.frameAfter(b.clock.nowNs()) })
        b.camera.stalled = false
        assertNotNull(withTimeoutOrNull(1_000) { b.camera.frameAfter(b.clock.nowNs()) })
    }

    @Test
    fun `the sensors follow the viewpoint`() = runTest {
        val b = Bench(this)
        val gravity = b.rig.gravity
        assertNull(gravity.end(), "no reading without begin")
        assertEquals(-90.0, b.rig.azimuthDeg)
        assertEquals(-90.0, gravity.headingDeg())
        gravity.begin()
        delay(3_000)
        val still = assertNotNull(gravity.end())
        assertEquals(b.rig.station.upInCamera, still.upInCamera)
        assertEquals(0.3, still.spreadDeg)
        assertEquals(150, still.samples)
        b.rig.walk(40.0)
        assertEquals(-50.0, gravity.headingDeg())
        assertEquals(b.garland.station(-50.0), b.rig.station)
        gravity.begin()
        delay(1_000)
        b.rig.walk(0.0)
        delay(1_000)
        assertTrue(gravity.end()!!.spreadDeg > 10.0, "a phone that moved")
        b.rig.moveCamera(30.0, distance = 2.0, cameraHeight = 0.5)
        assertEquals(b.garland.station(30.0, 2.0, 0.5), b.rig.station)
        assertEquals(30.0, b.rig.azimuthDeg)
        val rig = b.rig.toMapperRig()
        assertTrue(rig.link === b.link && rig.frames === b.camera && rig.gravity === gravity && rig.clock === b.clock)

        val bare = Bench(this, SimRigConfig(hasAccelerometer = false, hasGyroscope = false))
        bare.rig.gravity.begin()
        delay(1_000)
        assertNull(bare.rig.gravity.end())
        assertTrue(bare.rig.gravity.headingDeg().isNaN())
    }

    @Test
    fun `the rig runs in real time`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val garland = FakeGarland(24)
            val rig = SimulatedRig(garland, SimulatedRig.realTimeClock(), scope, SimRigConfig(pipelineLatencyNs = 60 * MS))
            withTimeout(10_000) {
                rig.link.begin()
                val mask = LedPattern.single(24, 5)
                val ack = rig.link.frame(mask, 9)
                val frame = rig.camera.frameAfter(ack + MS)
                assertTrue(garland.shows(frame, mask, 9))
                assertTrue(rig.clock.nowNs() >= frame.timestampNs + 60 * MS)
                rig.link.end()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a whole session runs in real time`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val garland = FakeGarland(24)
            val clock = SimulatedRig.realTimeClock()
            val rig = SimulatedRig(garland, clock, scope, SimRigConfig(pipelineLatencyNs = 80 * MS, timestampOffsetNs = 200 * MS))
            lateinit var controller: MappingController
            val decoders = ScriptedDecoders(garland) { controller.state.value.level }
            controller = MappingController(rig.link, clock, decoders, FakeAnalyzer(garland), FakeReconstructor(), scope)
            controller.connect()
            controller.attachCamera(rig.camera, rig.gravity)
            withTimeout(30_000) {
                controller.state.first { it.phase == CapturePhase.Aiming && it.levelSettled && it.link.timingCalibrated }
                controller.captureStation()
                val done = controller.state.first { it.lastStation != null && it.phase == CapturePhase.Aiming }
                assertIs<StationResult.Added>(done.lastStation)
                controller.state.first { it.reconstruction != null }
            }
            assertTrue(decoders.created.single().submissions.all { it.fresh })
            controller.close()
            withTimeout(5_000) { controller.state.first { it.phase == CapturePhase.Idle } }
            assertFalse(rig.link.isMapping)
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val MS = 1_000_000L
    }
}

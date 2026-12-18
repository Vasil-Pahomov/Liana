package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.Blob
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The object turned in front of a phone on a tripod (CaptureMethod.TURN_OBJECT): the shutter waits for the object
 * to come to rest, the previews tell whether it was turned, stations are shot (and restored) as from a tripod and
 * without the gyroscope, and a station shot again without a turn is pointed out.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TurnObjectTest {

    private val config = CaptureConfig()

    /**
     * [n] spots on a grid, far apart as the LEDs of a garland are, [dx] pixels to the right; [jitter] moves each by
     * up to so many pixels in x and y, the way the positions of a preview vary from pair to pair.
     */
    private fun spots(n: Int, dx: Double = 0.0, jitter: Double = 0.0, seed: Int = 1): List<Blob> {
        val random = Random(seed)
        return List(n) {
            val x = 100.0 + 37.0 * (it % 8) + dx + jitter * (2 * random.nextDouble() - 1)
            val y = 80.0 + 41.0 * (it / 8) + jitter * (2 * random.nextDouble() - 1)
            Blob(x, y, 2.0, 0.3 + 0.01 * it)
        }
    }

    @Test
    fun `spots that keep their place with a little jitter stand still`() {
        val a = spots(20, jitter = 0.3, seed = 1)
        val b = spots(20, jitter = 0.3, seed = 2)
        assertTrue(spotsStill(a, b, config))
        val shift = spotShift(a, b, config.settledSpots, config.settledMatchPx)
        assertEquals(20, shift.compared)
        assertEquals(20, shift.matched)
        assertEquals(1.0, shift.matchedShare)
        assertTrue(shift.medianShiftPx < 0.85, "median ${shift.medianShiftPx} px")
        // of many, the brightest are compared, and found among all spots of the pair before
        val before = spots(50, jitter = 0.3, seed = 3)
        val now = spots(50, jitter = 0.3, seed = 4)
        val many = spotShift(before, now, config.settledSpots, config.settledMatchPx)
        assertEquals(config.settledSpots, many.compared)
        assertEquals(1.0, many.matchedShare)
        assertTrue(spotsStill(before, now, config))
    }

    @Test
    fun `spots that moved by 2 px do not stand still, nor do spots that jumped`() {
        val a = spots(20, jitter = 0.3, seed = 1)
        val swayed = spots(20, dx = 2.0, jitter = 0.3, seed = 2)
        val shift = spotShift(a, swayed, config.settledSpots, config.settledMatchPx)
        // matched, and measured
        assertEquals(20, shift.matched)
        assertTrue(shift.medianShiftPx > config.settledShiftPx, "median ${shift.medianShiftPx} px")
        assertFalse(spotsStill(a, swayed, config))
        // a turn: nothing is where it was
        val turned = spotShift(a, spots(20, dx = 10.0), config.settledSpots, config.settledMatchPx)
        assertEquals(0, turned.matched)
        assertTrue(turned.medianShiftPx.isNaN())
        assertFalse(spotsStill(a, spots(20, dx = 10.0), config))
    }

    @Test
    fun `a few spots tell nothing`() {
        assertFalse(spotsStill(spots(2), spots(2), config))
        assertTrue(spotsStill(spots(3), spots(3), config))
        assertFalse(spotsStill(emptyList(), emptyList(), config))
        assertFalse(spotsStill(spots(20), emptyList(), config))
        assertFalse(spotsStill(emptyList(), spots(20), config))
    }

    @Test
    fun `a hand in the picture is not a still object`() {
        val garland = spots(20, jitter = 0.3, seed = 1)
        val again = spots(20, jitter = 0.3, seed = 2)
        // the light of the garland on a hand that reaches in: bright spots where there were none
        val hand = List(12) { Blob(60.0 + 13.0 * it, 400.0 + 5.0 * it, 4.0, 0.9) }
        assertFalse(spotsStill(garland, again + hand, config))
        assertTrue(spotShift(garland, again + hand, config.settledSpots, config.settledMatchPx).matchedShare < 0.7)
        // the hand hides half of the garland
        assertFalse(spotsStill(garland, again.take(10), config))
        // the hand goes away: the pair after it is compared with a pair that had it
        assertFalse(spotsStill(again + hand, garland, config))
    }

    @Test
    fun `spots compared with those of a station forgive a nudge of the tripod, not a turn`() {
        val station = spots(20, jitter = 0.3, seed = 1)
        assertTrue(sameSpots(station, spots(20, jitter = 0.3, seed = 2), config))
        // the touch of the shutter moved the phone on its tripod by a pixel or two: more than a still pair allows
        val nudged = spots(20, dx = 2.0, jitter = 0.3, seed = 3)
        assertFalse(spotsStill(station, nudged, config))
        assertTrue(sameSpots(station, nudged, config))
        // a turn takes the spots out of reach; spots within reach that moved more than the limit moved too
        assertFalse(sameSpots(station, spots(20, dx = 10.0), config))
        val shifted = spotShift(station, spots(20, dx = 3.5), config.settledSpots, config.settledMatchPx)
        assertEquals(20, shifted.matched)
        assertFalse(sameSpots(shifted, config))
        // a hand in the picture, and a picture without spots
        val hand = List(12) { Blob(60.0 + 13.0 * it, 400.0 + 5.0 * it, 4.0, 0.9) }
        assertFalse(sameSpots(station, spots(20, jitter = 0.3, seed = 4) + hand, config))
        assertFalse(sameSpots(station, emptyList(), config))
    }

    /**
     * A station that found LED i at (50 + 9 i + [dx] + [turnPx] cos(i), 300 - 4 i). [dx] moves every LED alike, as
     * a phone aimed a little differently does; [turnPx] moves each by its own amount, some the other way, as a turn
     * of the object moves the LEDs by their depth.
     */
    private fun station(
        id: Int,
        leds: Iterable<Int>,
        dx: Double = 0.0,
        turnPx: Double = 0.0,
        method: CaptureMethod = CaptureMethod.TURN_OBJECT,
    ) =
        StationCapture(
            id = id,
            observations = leds.map {
                LedObservation(it, 50.0 + 9.0 * it + dx + turnPx * cos(it.toDouble()), 300.0 - 4.0 * it)
            },
            upInCamera = null,
            meta = StationMeta(method = method),
        )

    /**
     * A station of a garland of 48 LEDs wound 4 times around an upright cylinder, 0.3 m in radius and 1 m high,
     * whose axis stands 1.5 m in front of a camera of 1300 px focal length (frames of 1600 x 1200). The object is
     * turned by [turnDeg] about its axis, and the LEDs at its back are hidden. [image] then moves the pixels as the
     * phone would: aimed a little differently, rolled.
     */
    private fun helixStation(
        id: Int,
        turnDeg: Double,
        image: (x: Double, y: Double) -> Pair<Double, Double> = { x, y -> x to y },
    ): StationCapture {
        val observations = (0 until 48).mapNotNull { i ->
            val azimuth = 8.0 * PI * i / 48 + 0.3 + Math.toRadians(turnDeg)
            if (cos(azimuth) < -0.2) return@mapNotNull null
            val depth = 1.5 - 0.3 * cos(azimuth)
            val (x, y) = image(
                800.0 + 1300.0 * 0.3 * sin(azimuth) / depth,
                600.0 - 1300.0 * (i / 48.0 - 0.5) / depth,
            )
            LedObservation(i, x, y)
        }
        return StationCapture(id, observations, null, meta = StationMeta(method = CaptureMethod.TURN_OBJECT))
    }

    private fun duplicates(vararg stations: StationCapture): List<Int?> =
        summarizeStations(stations.toList(), 2.0).map { it.duplicateOf }

    @Test
    fun `a station that shows the view of an earlier one is a duplicate of it`() {
        val first = station(0, 0..39)
        // the object turned: most LEDs still in sight, all of them moved, each by its own amount
        val turned = station(1, 6..45, dx = 25.0, turnPx = 20.0)
        // the turn forgotten: the view of the station before, the phone nudged by a fraction of a pixel
        val again = station(2, 7..44, dx = 25.4, turnPx = 20.0)
        assertEquals(listOf(null, null, 1), duplicates(first, turned, again))
        // the first earlier one that it repeats
        assertEquals(listOf(null, 0, 0), duplicates(first, station(1, 0..39, dx = 0.5), station(2, 0..39, dx = -0.5)))
        // a few LEDs decoded at a reflection elsewhere are left out of the second fit: they do not hide a repeat
        val reflected = StationCapture(
            3, first.observations.mapIndexed { i, o -> if (i % 8 == 0) o.copy(x = o.x + 100.0) else o }, null,
        )
        assertEquals(listOf(null, 0), duplicates(first, reflected))
        // taken out of the list, the station it repeats no longer counts
        assertEquals(listOf(null, null), duplicates(first, again))
    }

    @Test
    fun `a duplicate shares most LEDs at nearly the same pixels, the motion of the whole picture taken out`() {
        val first = station(0, 0..39)
        // the phone aimed a little differently: every LED moved alike, the view is the same
        assertEquals(listOf(null, 0), duplicates(first, station(1, 0..39, dx = 11.0)))
        // what no motion of the whole picture explains is parallax: under 3 px of it in the median is the same view
        assertEquals(listOf(null, 0), duplicates(first, station(1, 0..39, turnPx = 3.0)))
        assertEquals(listOf(null, null), duplicates(first, station(1, 0..39, turnPx = 5.0)))
        // the same pixels, but half of the LEDs are new: 20 shared of 40, under 60 %
        assertEquals(listOf(null, null), duplicates(first, station(1, 20..59)))
        assertEquals(listOf(null, 0), duplicates(first, station(1, 16..55)))
        // small stations: 8 LEDs in common at least
        assertEquals(listOf(null, 0), duplicates(station(0, 0..9), station(1, 2..11)))
        assertEquals(listOf(null, null), duplicates(station(0, 0..9), station(1, 3..12)))
        // with either method
        val walked = station(0, 0..39, method = CaptureMethod.WALK_AROUND)
        val walkedAgain = station(1, 0..39, method = CaptureMethod.WALK_AROUND)
        assertEquals(listOf(null, 0), duplicates(walked, walkedAgain))
        assertEquals(listOf<Int?>(), duplicates())
    }

    @Test
    fun `a phone aimed again or rolled shows the same view, a turn of a few degrees another one`() {
        val first = helixStation(0, 0.0)
        assertEquals(24, first.observations.size)
        // the phone nudged by half a degree: every LED 11 px to the right, and the scatter of the decoder on top
        val random = Random(7)
        val nudged = helixStation(1, 0.0) { x, y ->
            x + 11.0 + 0.4 * (2 * random.nextDouble() - 1) to y + 0.4 * (2 * random.nextDouble() - 1)
        }
        assertEquals(listOf(null, 0), duplicates(first, nudged))
        // rolled by a degree about the middle of the frame
        val roll = Math.toRadians(1.0)
        val rolled = helixStation(1, 0.0) { x, y ->
            val dx = x - 800.0
            val dy = y - 600.0
            800.0 + cos(roll) * dx - sin(roll) * dy to 600.0 + sin(roll) * dx + cos(roll) * dy
        }
        assertEquals(listOf(null, 0), duplicates(first, rolled))
        // panned by a degree: the perspective bends the shift a little towards the edges of the frame
        val pan = Math.toRadians(1.0)
        val panned = helixStation(1, 0.0) { x, y ->
            val u = (x - 800.0) / 1300.0
            val z = cos(pan) - sin(pan) * u
            800.0 + 1300.0 * (u * cos(pan) + sin(pan)) / z to 600.0 + (y - 600.0) / z
        }
        assertEquals(listOf(null, 0), duplicates(first, panned))
        // half a degree of a turn adds no parallax worth a station; three degrees do, the phone nudged or not
        assertEquals(listOf(null, 0), duplicates(first, helixStation(1, 0.5)))
        assertEquals(listOf(null, null), duplicates(first, helixStation(1, 3.0)))
        assertEquals(listOf(null, null), duplicates(first, helixStation(1, 3.0) { x, y -> x + 11.0 to y - 4.0 }))
    }

    @Test
    fun `a few LEDs decoded at reflections do not decide whether a view is repeated`() {
        val first = helixStation(0, 0.0)
        // every eighth LED found 80 px off, at a reflection
        fun reflected(station: StationCapture) = station.copy(
            observations = station.observations.mapIndexed { i, o -> if (i % 8 == 0) o.copy(x = o.x + 80.0) else o },
        )
        // the view repeated, the phone nudged: still a repeat
        val again = reflected(helixStation(1, 0.0) { x, y -> x + 11.0 to y - 4.0 })
        assertEquals(listOf(null, 0), duplicates(first, again))
        // a turn of three degrees stays another view
        assertEquals(listOf(null, null), duplicates(first, reflected(helixStation(1, 3.0))))
    }

    /**
     * A station of a flat wreath of 32 LEDs, 0.2 m in radius, standing face-on 2 m in front of a camera of 1300 px
     * focal length (frames of 1600 x 1200), turned by [turnDeg] about its upright axis: its LEDs have hardly any
     * depth to show a turn by. Every LED is placed to [sigmaPx]; [image] moves the pixels as in [helixStation].
     */
    private fun ringStation(
        id: Int,
        turnDeg: Double,
        method: CaptureMethod = CaptureMethod.TURN_OBJECT,
        sigmaPx: Double = 0.5,
        image: (x: Double, y: Double) -> Pair<Double, Double> = { x, y -> x to y },
    ): StationCapture {
        val turn = Math.toRadians(turnDeg)
        val observations = (0 until 32).map { i ->
            val angle = 2.0 * PI * i / 32
            val across = 0.2 * cos(angle)
            val depth = 2.0 + across * sin(turn)
            val (x, y) = image(800.0 + 1300.0 * across * cos(turn) / depth, 600.0 - 1300.0 * 0.2 * sin(angle) / depth)
            LedObservation(i, x, y, sigmaPx = sigmaPx)
        }
        return StationCapture(id, observations, null, meta = StationMeta(method = method))
    }

    @Test
    fun `a flat object turned by ten degrees in front of a tripod is another view`() {
        val first = ringStation(0, 0.0)
        // about 1.6 px of parallax in the median: more than the scatter of the decoder ...
        assertEquals(listOf(null, null), duplicates(first, ringStation(1, 10.0)))
        assertEquals(listOf(null, null), duplicates(first, ringStation(1, -10.0)))
        // ... which is all that a forgotten turn leaves
        val random = Random(5)
        val again = ringStation(1, 0.0) { x, y ->
            x + 0.4 * (2 * random.nextDouble() - 1) to y + 0.4 * (2 * random.nextDouble() - 1)
        }
        assertEquals(listOf(null, 0), duplicates(first, again))
        // spots placed less exactly widen the limit, up to that of a walk around
        val diffuse = ringStation(0, 0.0, sigmaPx = 1.5)
        assertEquals(listOf(null, 0), duplicates(diffuse, ringStation(1, 10.0, sigmaPx = 1.5)))
        // a phone carried round the garland is aimed again by hand: 3 px are forgiven, and with them these 10 degrees
        val walked = ringStation(0, 0.0, CaptureMethod.WALK_AROUND)
        assertEquals(listOf(null, 0), duplicates(walked, ringStation(1, 10.0, CaptureMethod.WALK_AROUND)))
        // so they are when either station was shot walking around
        assertEquals(listOf(null, 0), duplicates(walked, ringStation(1, 10.0)))
        assertEquals(listOf(null, 0), duplicates(first, ringStation(1, 10.0, CaptureMethod.WALK_AROUND)))
    }

    @Test
    fun `a phone on a tripod keeps its heading while the object turns`() = runTest {
        val clock = MapperClock { testScheduler.currentTime * Harness.MS }
        val garland = FakeGarland(24)
        val rig = SimulatedRig(
            garland, clock, backgroundScope, SimRigConfig(fixedPhone = true), StandardTestDispatcher(testScheduler),
        )
        assertEquals(-90.0, rig.gravity.headingDeg())
        rig.walk(40.0)
        // the view of the camera 40 degrees around the garland ...
        assertEquals(-50.0, rig.azimuthDeg)
        assertEquals(garland.station(-50.0), rig.station)
        rig.gravity.begin()
        delay(1_000)
        assertEquals(rig.station.upInCamera, assertNotNull(rig.gravity.end()).upInCamera)
        // ... from a phone that did not turn
        assertEquals(-90.0, rig.gravity.headingDeg())
    }

    @Test
    fun `the gyroscope is not read while the object is turned`() = runTest {
        val h = Harness(this)
        val aimed = h.aimed()
        // walking around, the shutter does not wait for still spots (the fake analysis reports none)
        assertTrue(aimed.readyToCapture)
        assertFalse(aimed.objectSettled)
        assertIs<StationResult.Added>(h.shoot())
        h.await("ready, no turn yet") { it.readyToCapture && it.headingChangeDeg == 0.0 }

        h.controller.setCaptureMethod(CaptureMethod.TURN_OBJECT)
        val turning = h.await("turning the object") { it.method == CaptureMethod.TURN_OBJECT }
        assertNull(turning.headingChangeDeg)
        // the level is settled, the object is not known to be at rest
        assertTrue(turning.levelSettled)
        assertFalse(turning.readyToCapture)
        val from = h.states.size
        // the rig's gyroscope follows the walk; walking around it would say 25 degrees
        h.rig.walk(25.0)
        delay(5_000)
        assertTrue(h.states.drop(from).any { it.preview != null }, "previews while turning")
        assertTrue(h.states.drop(from).all { it.headingChangeDeg == null }, "an angle while the object is turned")
        val turned = assertIs<StationResult.Added>(h.shoot())
        assertEquals(CaptureMethod.TURN_OBJECT, turned.method)
        assertEquals(MotionTolerance.TRIPOD, turned.motion)
        val record = h.state.stations[1]
        assertNull(record.headingReference)
        assertEquals(CaptureMethod.TURN_OBJECT, record.capture.meta.method)
        assertEquals(MotionTolerance.TRIPOD, record.motion)
        assertNull(record.summary.headingChangeDeg)

        // walking again: the heading of the last station is unknown, so is the angle walked from it
        h.controller.setCaptureMethod(CaptureMethod.WALK_AROUND)
        h.await("walking around") { it.method == CaptureMethod.WALK_AROUND }
        delay(3_000)
        assertNull(h.state.headingChangeDeg)
        val walked = assertIs<StationResult.Added>(h.shoot())
        assertEquals(CaptureMethod.WALK_AROUND, walked.method)
        assertEquals(MotionTolerance.STEADY, walked.motion)
        val s = h.state
        assertEquals(listOf(1, null, 1), s.stations.map { it.headingReference })
        assertEquals(
            listOf(CaptureMethod.WALK_AROUND, CaptureMethod.TURN_OBJECT, CaptureMethod.WALK_AROUND),
            s.stations.map { it.capture.meta.method },
        )
        assertEquals(
            listOf(MotionTolerance.STEADY, MotionTolerance.TRIPOD, MotionTolerance.STEADY),
            h.decoders.optionsSeen.map { it.motion },
        )
        h.await("a turn from the new station") { it.headingChangeDeg == 0.0 }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the shutter waits for the turned object to come to rest`() = runTest {
        val h = Harness(this, SimRigConfig(fixedPhone = true))
        // The spots follow the object: a turn moves them, and while it sways they rock by 2 px from pair to pair.
        var swaying = true
        var rock = 0.0
        h.analyzer.blobs = {
            if (swaying) rock = 2.0 - rock
            spots(20, dx = rock + 3.0 * (h.rig.azimuthDeg - h.sim.startAzimuthDeg))
        }
        h.decoders.scripts += StationScript(leds = 0..15)
        h.decoders.scripts += StationScript(leds = 4..19, turnPx = 60.0)
        // the steadiness set for walking around does not matter: the phone is on a tripod
        h.controller.setMotionTolerance(MotionTolerance.HANDHELD)
        h.controller.setCaptureMethod(CaptureMethod.TURN_OBJECT)
        val aimed = h.aimed()
        assertEquals(CaptureMethod.TURN_OBJECT, aimed.method)
        // the level and the timing are ready, the swaying object is not
        delay(3_000)
        assertTrue(h.states.none { it.objectSettled || it.readyToCapture })
        swaying = false
        val stoppedAt = h.analyzer.calls.size
        val ready = h.await("the object at rest") { it.readyToCapture }
        assertTrue(ready.objectSettled)
        // it swayed, but there is no station yet to compare the spots with
        assertFalse(ready.objectMoved)
        val pairs = h.analyzer.calls.size - stoppedAt
        assertTrue(pairs >= h.config.settledPairs, "settled after $pairs pairs")

        val pressedNs = h.now()
        val before = h.commands.size
        val shot = assertIs<StationResult.Added>(h.shoot())
        assertEquals(CaptureMethod.TURN_OBJECT, shot.method)
        assertEquals(MotionTolerance.TRIPOD, shot.motion)
        // the touch rocks a phone on a tripod longer: the first pattern waits the longer pause
        val sent = h.commandsSince(before).filter { it.phase == CapturePhase.Capturing }
        val firstCommandMs = (sent.first().atNs - pressedNs) / Harness.MS
        assertTrue(firstCommandMs >= h.config.turnSettleMs, "first command $firstCommandMs ms after the shutter")
        // not settled after the station until fresh previews say so
        assertFalse(h.states.first { it.phase == CapturePhase.Aiming && it.lastStation === shot }.objectSettled)
        h.await("at rest after the station") { it.readyToCapture }

        // the object is turned: its spots jump, the level stays, the shutter waits
        h.rig.walk(30.0)
        val moving = h.await("the turn seen") { !it.objectSettled }
        assertTrue(moving.levelSettled)
        assertFalse(moving.readyToCapture)
        assertTrue(h.await("at rest after the turn") { it.readyToCapture }.objectMoved)
        val second = assertIs<StationResult.Added>(h.shoot())
        assertNull(second.summary.duplicateOf)

        val s = h.state
        assertEquals(MotionTolerance.HANDHELD, s.motion)
        assertTrue(s.stations.all { it.capture.meta.method == CaptureMethod.TURN_OBJECT })
        assertEquals(2, s.stations.size)
        assertEquals(listOf(MotionTolerance.TRIPOD, MotionTolerance.TRIPOD), s.stations.map { it.motion })
        assertEquals(listOf<Int?>(null, null), s.stations.map { it.headingReference })
        assertEquals(listOf(MotionTolerance.TRIPOD, MotionTolerance.TRIPOD), h.decoders.optionsSeen.map { it.motion })
        assertTrue(h.states.all { it.headingChangeDeg == null })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a station shot again without turning the object is pointed out`() = runTest {
        val h = Harness(this, SimRigConfig(fixedPhone = true))
        h.decoders.scripts += StationScript(leds = 0..15)
        h.decoders.scripts += StationScript(leds = 4..19, turnPx = 40.0)
        // the turn forgotten: the view of the station before, the phone on the tripod nudged by the touch
        h.decoders.scripts += StationScript(leds = 4..19, turnPx = 40.0, shiftPx = 11.0)
        h.controller.setCaptureMethod(CaptureMethod.TURN_OBJECT)
        h.aimed()
        assertNull(assertIs<StationResult.Added>(h.shoot()).summary.duplicateOf)
        h.rig.walk(30.0)
        assertNull(assertIs<StationResult.Added>(h.shoot()).summary.duplicateOf)
        val again = assertIs<StationResult.Added>(h.shoot())
        assertEquals(1, again.summary.duplicateOf)
        assertEquals(CaptureMethod.TURN_OBJECT, again.method)
        assertEquals(listOf(null, null, 1), h.state.stations.map { it.summary.duplicateOf })
        // without the station it repeats it is another view: against the first one its LEDs moved by the turn
        h.controller.removeStation(1)
        val removed = h.await("two stations") { it.stations.size == 2 }
        assertEquals(listOf<Int?>(null, null), removed.stations.map { it.summary.duplicateOf })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    /** A [Harness] of a phone on a tripod: the spots of the previews follow the turned object, with their scatter. */
    private fun turning(test: TestScope, wrap: (SimulatedLink) -> MapperLink = { it }): Harness {
        val h = Harness(test, SimRigConfig(fixedPhone = true), wrap = wrap)
        var pairs = 0
        h.analyzer.blobs = {
            spots(20, dx = 3.0 * (h.rig.azimuthDeg - h.sim.startAzimuthDeg), jitter = 0.3, seed = ++pairs)
        }
        h.controller.setCaptureMethod(CaptureMethod.TURN_OBJECT)
        return h
    }

    @Test
    fun `a turn is told against the spots of the last station added, whatever became of the aim since`() = runTest {
        var flaky: FlakyLink? = null
        val h = turning(this) { FlakyLink(it).also { f -> flaky = f } }
        h.aimed()
        // no station yet: nothing to compare the spots with, a turn included
        assertFalse(h.await("the object at rest") { it.readyToCapture }.objectMoved)
        h.rig.walk(30.0)
        h.await("the turn seen") { !it.objectSettled }
        h.await("at rest after the turn") { it.readyToCapture }
        assertTrue(h.states.none { it.objectMoved }, "moved before the first station")

        // right after a station the spots stand where they stood when it was shot
        val shot = assertIs<StationResult.Added>(h.shoot())
        assertFalse(h.states.first { it.phase == CapturePhase.Aiming && it.lastStation === shot }.objectMoved)
        val afterStation = h.states.size
        assertFalse(h.await("at rest after the station") { it.readyToCapture }.objectMoved)
        delay(2_000)
        assertTrue(h.states.drop(afterStation).none { it.objectMoved }, "moved after the station")

        // turned: moved from the first pair after the turn on, and still so once the object has come to rest
        h.rig.walk(30.0)
        assertFalse(h.await("the turn seen") { it.objectMoved }.objectSettled)
        assertTrue(h.await("at rest after the turn") { it.readyToCapture }.objectMoved)

        // a station that is not added changes nothing: the object stands turned from the last one added
        h.decoders.scripts += StationScript(problems = listOf(StationProblem.TOO_FEW_LEDS))
        assertIs<StationResult.Rejected>(h.shoot())
        val afterRejected = h.states.size
        assertTrue(h.await("at rest after the rejected station") { it.readyToCapture }.objectMoved)
        assertTrue(h.states.drop(afterRejected).filter { it.preview != null }.all { it.objectMoved })

        // nor does an aim begun anew after a link timeout ...
        flaky!!.failNextFrame = MapperLinkException(LinkFailure.TIMEOUT, "frame")
        val restarted = h.await("the aim begun anew") { it.notice == CaptureNotice.LinkTimeout && !it.objectSettled }
        assertTrue(restarted.objectMoved)
        assertTrue(h.await("at rest after the timeout") { it.readyToCapture }.objectMoved)

        // ... or after a pause, which says nothing of the object while it lasts ...
        h.controller.pauseByUser()
        assertFalse(h.await("paused") { it.phase is CapturePhase.Interrupted }.objectMoved)
        h.controller.resumeByUser()
        assertTrue(h.await("at rest after the pause") { it.readyToCapture }.objectMoved)

        // ... or a jump of the view
        h.controller.cameraMoved()
        assertTrue(h.state.objectMoved)
        assertFalse(h.state.objectSettled)
        assertTrue(h.await("at rest after the jump") { it.readyToCapture }.objectMoved)

        // the next station added is what the spots are compared with from now on
        val next = assertIs<StationResult.Added>(h.shoot())
        assertFalse(h.states.first { it.lastStation === next }.objectMoved)
        val afterNext = h.states.size
        assertFalse(h.await("at rest after the next station") { it.readyToCapture }.objectMoved)
        assertTrue(h.states.drop(afterNext).none { it.objectMoved }, "moved after the next station")

        // the demo turns the garland at once and says that the view jumped: a turn all the same
        h.rig.walk(30.0)
        h.controller.cameraMoved()
        assertFalse(h.state.objectSettled)
        assertTrue(h.await("at rest after the demo's turn") { it.readyToCapture }.objectMoved)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a station taken out, restored or cleared leaves nothing to compare the spots with`() = runTest {
        val h = turning(this)
        h.aimed()
        h.await("the object at rest") { it.readyToCapture }

        // shoots a station, turns the object and waits until the turn is told
        suspend fun shootAndTurn(): StationResult.Added {
            val added = assertIs<StationResult.Added>(h.shoot())
            assertFalse(h.await("at rest after the station") { it.readyToCapture }.objectMoved)
            h.rig.walk(30.0)
            h.await("the turn seen") { it.objectMoved }
            assertTrue(h.await("at rest after the turn") { it.readyToCapture }.objectMoved)
            return added
        }

        // The latest station taken out: the one before it is no reference, although the object stands turned from
        // it as well.
        shootAndTurn()
        val second = shootAndTurn()
        h.controller.removeStation(second.summary.stationId)
        assertFalse(h.await("the station taken out") { it.stations.size == 1 }.objectMoved)
        val afterRemoval = h.states.size
        delay(3_000)
        assertTrue(h.state.readyToCapture)
        assertTrue(h.states.drop(afterRemoval).none { it.objectMoved }, "moved after the removal")

        // restored: the stations shot before are no reference either
        shootAndTurn()
        h.controller.restore(h.state.captures, assertNotNull(h.state.intrinsics), h.ledCount)
        assertFalse(h.await("the stations restored") { it.lastStation == null }.objectMoved)
        val afterRestore = h.states.size
        delay(3_000)
        assertTrue(h.state.readyToCapture)
        assertTrue(h.states.drop(afterRestore).none { it.objectMoved }, "moved after the restore")

        // cleared
        shootAndTurn()
        h.controller.clear()
        assertFalse(h.await("the stations cleared") { it.stations.isEmpty() }.objectMoved)
        val afterClear = h.states.size
        delay(3_000)
        assertTrue(h.state.readyToCapture)
        assertTrue(h.states.drop(afterClear).none { it.objectMoved }, "moved after the clear")
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a restored turned station is judged as shot from a tripod`() = runTest {
        val h = Harness(this)
        // the same sway at both: too much for a tripod, nothing for steady hands
        fun restored(id: Int, method: CaptureMethod) = StationCapture(
            id = id,
            observations = (0..9).map { LedObservation(it, 30.0 * it, 2.0 + 10.0 * id * it) },
            upInCamera = null,
            meta = StationMeta(gravitySpreadDeg = 1.5, method = method),
        )
        val stations = listOf(restored(0, CaptureMethod.TURN_OBJECT), restored(1, CaptureMethod.WALK_AROUND))
        h.controller.restore(stations, h.garland.intrinsics, 24)
        val s = h.await("the restored stations") { it.stations.size == 2 }
        // the method is saved with a station, the steadiness of a walked one is not
        assertEquals(listOf(MotionTolerance.TRIPOD, null), s.stations.map { it.motion })
        assertEquals(listOf(true, false), s.stations.map { it.summary.phoneMoved })
        assertEquals(listOf<Int?>(null, null), s.stations.map { it.headingReference })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }
}

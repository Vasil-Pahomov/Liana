package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.GUIDANCE_SECTORS
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuidanceTest {

    /** Stations at the given azimuths of the scene (counter-clockwise seen from above), shot in that order. */
    private fun stations(seed: Long, n: Int, azimuths: DoubleArray, visDeg: Double = 85.0): Pair<Garland, List<StationCapture>> {
        val rng = Random(seed)
        val garland = Scene.garland(n, Shape.CONE, rng)
        val cams = Scene.cameras(azimuths, rng)
        return garland to Scene.observe(garland, cams, rng, visDeg = visDeg).stations
    }

    private fun reconstruct(n: Int, stations: List<StationCapture>): Reconstruction = DefaultReconstructor().compute(Scene.input(n, stations))

    @Test
    fun beforeThereIsAModel() {
        val (_, st) = stations(1, 150, doubleArrayOf(0.0, 30.0))
        val none = reconstruct(150, emptyList())
        assertEquals(listOf(AdviceKind.SHOOT_FIRST_STATION), none.guidance.advice.map { it.kind })
        assertTrue(!none.guidance.complete)
        assertNull(none.guidance.recommendedAzimuthDeg)
        assertEquals(GUIDANCE_SECTORS, none.guidance.sectorCoverage.size)
        assertTrue(none.guidance.sectorCoverage.all { it.isNaN() }, "no model, no coverage")

        val one = reconstruct(150, st.take(1))
        assertEquals(listOf(AdviceKind.SHOOT_SECOND_STATION), one.guidance.advice.map { it.kind })
        assertEquals(30.0, one.guidance.advice[0].degrees, "the advised step for a long garland")
        assertEquals(40.0, one.guidance.maxStepDeg)
        assertTrue(one.guidance.sectorCoverage.all { it.isNaN() })
        assertEquals(st[0].observations.size, one.stations[0].observations)
        assertEquals(st[0].observations.size, one.stats.seen)

        // a short garland shares fewer LEDs per step: shorter steps
        val (_, small) = stations(1, 60, doubleArrayOf(0.0))
        val oneSmall = reconstruct(60, small)
        assertEquals(25.0, oneSmall.guidance.advice[0].degrees)
        assertEquals(30.0, oneSmall.guidance.maxStepDeg)
        assertEquals(30.0, reconstruct(100, emptyList()).guidance.maxStepDeg)
        assertEquals(40.0, reconstruct(101, emptyList()).guidance.maxStepDeg)
    }

    @Test
    fun moveAroundIsSignedByTheDirectionOfTravel() {
        // Three stations 30 degrees apart, walking right (the azimuth of the scene grows: counter-clockwise seen
        // from above) or left. The next station extends the arc: past the latest station, which is the way the
        // user is going, or past the first one when that side has clearly more to gain (2 of 80 walks on seeds
        // 1..40). Either way the angle is signed from the latest station, positive to the right.
        var onward = 0
        val seeds = 1L..10L
        for (seed in seeds) for (sign in doubleArrayOf(1.0, -1.0)) {
            val (_, st) = stations(seed, 150, doubleArrayOf(0.0, 30.0 * sign, 60.0 * sign))
            val rec = reconstruct(150, st)
            assertEquals(3, rec.stats.stationsRegistered, "seed $seed")
            val az = rec.stations.map { it.azimuthDeg!! }
            assertEquals(-90.0, az[0], 1e-6)
            assertEquals(-90.0 + 30.0 * sign, az[1], 4.0, "seed $seed: a step to the right raises the canonical azimuth too")
            assertEquals(-90.0 + 60.0 * sign, az[2], 4.0, "seed $seed")
            val move = assertNotNull(rec.guidance.advice.firstOrNull { it.kind == AdviceKind.MOVE_AROUND }, "seed $seed: ${rec.guidance.advice}")
            assertEquals(st[2].id, move.stationId, "the angle is measured from the latest station")
            val recommended = assertNotNull(rec.guidance.recommendedAzimuthDeg)
            assertEquals(Frames.wrapDeg(recommended - az[2]), move.degrees, 1e-9, "seed $seed: the angle is measured from the latest station")
            val pastLatest = sign * Frames.wrapDeg(recommended - az[2])
            val pastFirst = sign * Frames.wrapDeg(recommended - az[0])
            assertTrue(pastLatest in 15.0..45.0 || pastFirst in -45.0..-15.0, "seed $seed, walking ${if (sign > 0) "right" else "left"}: recommended $recommended, stations $az")
            if (pastLatest in 15.0..45.0) {
                onward++
                assertTrue(sign * move.degrees > 0.0, "seed $seed: going on is a positive angle to the right, a negative one to the left")
            }
        }
        assertTrue(onward >= 18, "the recommendation continues the walk in $onward of 20 cases")
    }

    @Test
    fun frontViewHasXToTheRight() {
        // The first station looks along +Y of the canonical frame. A LED that it sees on the right of its image
        // must have a larger x than one on the left: nothing in the pipeline mirrors the garland.
        val (_, st) = stations(4, 150, Scene.ring(8))
        val rec = reconstruct(150, st)
        val first = rec.stations[0]
        val forward = first.pose!!.forward
        assertTrue(forward.y > 0.9, "the first station looks along +Y: $forward")
        val seen = st[0].observations.filter { rec.leds[it.led].status == LedStatus.MULTI_VIEW }
        val leftmost = seen.minBy { it.x }
        val rightmost = seen.maxBy { it.x }
        assertTrue(rec.leds[rightmost.led].position!!.x > rec.leds[leftmost.led].position!!.x + 0.3)
        // and the image is upright: what is higher in the image has a larger z
        val top = seen.minBy { it.y }
        val bottom = seen.maxBy { it.y }
        assertTrue(rec.leds[top.led].position!!.z > rec.leds[bottom.led].position!!.z + 0.5)
    }

    @Test
    fun walkingRoundTheTreeEndsInComplete() {
        val (garland, st) = stations(5, 150, DoubleArray(12) { it * 30.0 })
        var completeAt = -1
        var previousVerified = -1
        for (k in 2..12) {
            val rec = reconstruct(150, st.take(k))
            assertEquals(k, rec.stats.stationsRegistered, "$k stations")
            assertTrue(rec.stats.multiView >= previousVerified - 3, "more stations verify more LEDs")
            previousVerified = rec.stats.multiView
            val kinds = rec.guidance.advice.map { it.kind }
            if (rec.guidance.complete) {
                if (completeAt < 0) completeAt = k
                assertEquals(AdviceKind.COMPLETE, kinds.first())
                assertTrue(rec.stats.multiView >= 0.9 * rec.stats.seen)
            } else {
                assertEquals(listOf(AdviceKind.MOVE_AROUND), kinds, "$k stations")
                // until the ring closes the way on is forward, one step at a time
                if (k <= 8) assertTrue(rec.guidance.advice[0].degrees in 20.0..45.0, "$k stations: ${rec.guidance.advice[0].degrees}")
            }
            assertNotNull(Alignment.of(rec, garland.points))
        }
        assertTrue(completeAt in 9..12, "complete after $completeAt stations")
    }

    @Test
    fun sectorCoverageShowsWhichSideIsVerified() {
        // four stations on one side, at canonical azimuths -90..0
        val (_, st) = stations(5, 150, doubleArrayOf(0.0, 30.0, 60.0, 90.0))
        val rec = reconstruct(150, st)
        val coverage = rec.guidance.sectorCoverage
        assertEquals(GUIDANCE_SECTORS, coverage.size)
        // what the stations face is verified, the back is placed by interpolation and verified nowhere
        fun sector(azimuth: Double) = ((azimuth + 180.0) / 10.0).toInt()
        val front = (sector(-70.0)..sector(-25.0)).map { coverage[it] }
        val back = (sector(100.0)..sector(160.0)).map { coverage[it] }
        // a sector holds four or five LEDs, so a single value is coarse: the front as a whole is what counts
        assertTrue(front.all { it > 0.0 } && front.average() >= 0.6, "front sectors $front")
        assertTrue(back.all { it == 0.0 }, "back sectors $back")
        for ((k, value) in coverage.withIndex()) {
            val leds = rec.leds.filter { led ->
                led.position?.let { ((Frames.azimuthDeg(it.x, it.y) + 180.0) / 10.0).toInt() % GUIDANCE_SECTORS == k } ?: false
            }
            if (leds.isEmpty()) {
                assertTrue(value.isNaN(), "sector $k faces no LED")
            } else {
                assertEquals(leds.count { it.status == LedStatus.MULTI_VIEW }.toDouble() / leds.size, value, 1e-12, "sector $k")
            }
        }
        // the recommendation does not jump over the gap: it is within one step of a station
        val recommended = assertNotNull(rec.guidance.recommendedAzimuthDeg)
        val nearest = rec.stations.minOf { abs(Frames.wrapDeg(recommended - it.azimuthDeg!!)) }
        assertTrue(nearest <= rec.guidance.maxStepDeg + 1e-9, "recommended $recommended is $nearest degrees from the nearest station")
        assertEquals(0.0, recommended % 10.0, 1e-9, "candidates are every 10 degrees")
    }

    @Test
    fun azimuthsStayInTheHalfOpenRange() {
        // atan2 says -180 for y = -0.0; the contract says (-180, 180]
        assertEquals(-180.0, Math.toDegrees(atan2(-0.0, -1.0)))
        assertEquals(180.0, Frames.azimuthDeg(-1.0, -0.0))
        assertEquals(180.0, Frames.azimuthDeg(-1.0, 0.0))
        assertEquals(-90.0, Frames.azimuthDeg(0.0, -1.0))
        assertEquals(0.0, Frames.azimuthDeg(1.0, 0.0))
        for (a in doubleArrayOf(-180.0, 180.0, 540.0, -540.0)) assertEquals(180.0, Frames.wrapDeg(a), "wrap $a")
        assertEquals(-170.0, Frames.wrapDeg(190.0))

        // Two stations at +-150 degrees have seen a patch of LEDs round 180 from both sides; the best next station
        // is between them, on the first candidate of the grid (-180 + 0 x 10 degrees). LEDs 40 and 41 sit exactly
        // at 180 degrees (y = +0.0 and y = -0.0) and are the only verified ones.
        val n = 150
        val leds = List(n) { i ->
            when {
                i < 40 -> {
                    val az = Math.toRadians(165.0 + 30.0 * i / 39)
                    LedPoint(i, Vec3(0.5 * cos(az), 0.5 * sin(az), -0.5 + i / 40.0), LedStatus.TWO_VIEWS, seenBy = 2, usedViews = 2)
                }
                i == 40 -> LedPoint(i, Vec3(-0.5, 0.0, 0.0), LedStatus.MULTI_VIEW, seenBy = 2, usedViews = 3)
                i == 41 -> LedPoint(i, Vec3(-0.5, -0.0, 0.1), LedStatus.MULTI_VIEW, seenBy = 2, usedViews = 3)
                else -> LedPoint(i, null, LedStatus.UNKNOWN)
            }
        }
        val g = GuidanceBuilder.withModel(
            ledCount = n,
            leds = leds,
            stationIds = intArrayOf(0, 1),
            registered = booleanArrayOf(true, true),
            azimuthDeg = doubleArrayOf(150.0, -150.0),
            contributes = Array(2) { BooleanArray(n) { it < 42 } },
            warnings = emptyList(),
            medianParallaxDeg = 30.0,
            seen = 42,
        )
        assertEquals(180.0, g.recommendedAzimuthDeg, "the candidate behind the first station is 180, not -180")
        val move = g.advice.single { it.kind == AdviceKind.MOVE_AROUND }
        // from the latest station at -150 to 180: 30 degrees to the left (clockwise seen from above)
        assertEquals(-30.0, move.degrees, 1e-9)
        // azimuth 180 is -180, the start of sector 0: both LEDs at 180 count there, none in sector 35
        assertEquals(2.0 / 15.0, g.sectorCoverage[0], 1e-12)
        assertEquals(0.0, g.sectorCoverage[GUIDANCE_SECTORS - 1])
    }

    @Test
    fun stationsThatShareNothingAreNamed() {
        // opposite sides of a dense tree: no LED in common
        val (_, st) = stations(2, 150, doubleArrayOf(0.0, 180.0), visDeg = 60.0)
        val rec = reconstruct(150, st.mapIndexed { i, s -> s.copy(id = 7 + i) })
        assertEquals(0, rec.stats.stationsRegistered)
        assertEquals(listOf(AdviceKind.STATION_NOT_REGISTERED), rec.guidance.advice.map { it.kind })
        assertEquals(8, rec.guidance.advice[0].stationId)
        assertTrue(rec.stations.all { !it.registered && it.sharedLeds < 8 })
        assertEquals(150, rec.stats.unknown)
    }

    @Test
    fun tooLittleParallaxIsSaid() {
        val rng = Random(3)
        val garland = Scene.garland(150, Shape.CONE, rng)
        val cams = Scene.cameras(doubleArrayOf(0.0, 3.0, 17.0), rng, distance = 2.0..2.0, height = 1.2..1.2)
        val st = Scene.observe(garland, cams, rng).stations
        // 3 degrees apart: nothing can be triangulated
        val close = reconstruct(150, st.take(2))
        assertEquals(0, close.stats.stationsRegistered)
        assertEquals(AdviceKind.MORE_PARALLAX, close.guidance.advice.first().kind)
        assertEquals(30.0, close.guidance.advice.first().degrees)
        assertTrue(close.stations.all { it.sharedLeds >= 40 }, "the stations share plenty of LEDs: ${close.stations.map { it.sharedLeds }}")
        // 17 degrees: a model, and a warning that depth is poor
        val wider = reconstruct(150, listOf(st[0], st[2]))
        assertEquals(2, wider.stats.stationsRegistered)
        val kinds = wider.guidance.advice.map { it.kind }
        assertEquals(listOf(AdviceKind.MORE_PARALLAX, AdviceKind.MOVE_AROUND), kinds)
    }
}

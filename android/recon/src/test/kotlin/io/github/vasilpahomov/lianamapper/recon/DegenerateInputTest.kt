package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.GUIDANCE_SECTORS
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconOptions
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.ReconstructionInput
import io.github.vasilpahomov.lianamapper.base.model.Reconstructor
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Inputs from which nothing can be computed: no exception, and a result that says so. */
class DegenerateInputTest {
    private val intrinsics = Scene.intrinsics()

    /**
     * Runs the input through the internal entry point (so that an exception is a test failure and not a silent
     * fallback) and through the public one, and checks that the result is a sane "nothing yet".
     */
    private fun empty(ledCount: Int, stations: List<StationCapture>, vararg expected: AdviceKind, camera: CameraIntrinsics = intrinsics): Reconstruction {
        val input = ReconstructionInput(ledCount, camera, stations)
        val rec = DefaultReconstructor().compute(input)
        val public: Reconstructor = DefaultReconstructor()
        val again = public.reconstruct(input)
        assertEquals(rec.leds, again.leds)
        assertEquals(rec.stations, again.stations)
        assertEquals(rec.stats, again.stats)
        assertEquals(rec.guidance.advice, again.guidance.advice)

        val n = maxOf(0, ledCount)
        assertEquals(n, rec.ledCount)
        assertEquals(n, rec.leds.size)
        assertTrue(rec.leds.all { it.status == LedStatus.UNKNOWN && it.position == null && it.usedViews == 0 })
        assertEquals(stations.size, rec.stations.size)
        assertEquals(stations.map { it.id }, rec.stations.map { it.stationId })
        assertTrue(rec.stations.all { !it.registered && it.pose == null && it.azimuthDeg == null })
        assertNull(rec.axis)
        assertEquals(n, rec.stats.unknown)
        assertEquals(n, rec.stats.ledCount)
        assertEquals(0, rec.stats.stationsRegistered)
        assertEquals(stations.size, rec.stats.stationsTotal)
        assertEquals(0, rec.stats.triangulated)
        assertTrue(rec.stats.rmsReprojPx.isNaN() && rec.stats.modelHeight.isNaN() && rec.stats.gravitySpreadDeg.isNaN())
        assertTrue(!rec.stats.reliable)
        assertTrue(!rec.guidance.complete)
        assertNull(rec.guidance.recommendedAzimuthDeg)
        assertEquals(GUIDANCE_SECTORS, rec.guidance.sectorCoverage.size)
        assertTrue(rec.guidance.sectorCoverage.all { it.isNaN() })
        assertEquals(expected.toList(), rec.guidance.advice.map { it.kind })
        return rec
    }

    private fun realStations(azimuths: DoubleArray, n: Int = 100): List<StationCapture> {
        val rng = Random(1)
        val garland = Scene.garland(n, Shape.CONE, rng)
        return Scene.observe(garland, Scene.cameras(azimuths, rng), rng).stations
    }

    @Test
    fun noStations() {
        empty(100, emptyList(), AdviceKind.SHOOT_FIRST_STATION)
        empty(0, emptyList(), AdviceKind.SHOOT_FIRST_STATION)
        empty(-5, emptyList(), AdviceKind.SHOOT_FIRST_STATION)
    }

    @Test
    fun oneStation() {
        val st = realStations(doubleArrayOf(0.0))
        val rec = empty(100, st, AdviceKind.SHOOT_SECOND_STATION)
        assertEquals(st[0].observations.size, rec.stats.seen)
        assertEquals(st[0].observations.size, rec.stats.observationsTotal)
        assertTrue(rec.leds.all { it.seenBy == if (st[0].observations.any { o -> o.led == it.index }) 1 else 0 })
        empty(100, listOf(StationCapture(1, emptyList(), null)), AdviceKind.SHOOT_SECOND_STATION)
    }

    @Test
    fun emptyStations() {
        val blank = List(3) { StationCapture(it, emptyList(), Vec3(0.0, -1.0, 0.0)) }
        val rec = empty(100, blank, AdviceKind.STATION_NOT_REGISTERED, AdviceKind.STATION_NOT_REGISTERED)
        assertEquals(listOf(1, 2), rec.guidance.advice.map { it.stationId })
        assertEquals(0, rec.stats.seen)
        // one real station among empty ones
        empty(100, realStations(doubleArrayOf(0.0)) + StationCapture(5, emptyList(), null), AdviceKind.STATION_NOT_REGISTERED)
    }

    @Test
    fun everyObservationIsOfOneLed() {
        val st = List(4) { s -> StationCapture(s, List(30) { LedObservation(5, 400.0 + 10 * it + s, 700.0 - 3 * it) }, Vec3(0.0, -1.0, 0.0)) }
        val rec = empty(100, st, AdviceKind.STATION_NOT_REGISTERED, AdviceKind.STATION_NOT_REGISTERED, AdviceKind.STATION_NOT_REGISTERED)
        assertEquals(1, rec.stats.seen)
        assertEquals(4, rec.leds[5].seenBy)
        // duplicates collapse to one observation per station
        assertEquals(4, rec.stats.observationsTotal)
        assertTrue(rec.stations.all { it.observations == 1 && it.sharedLeds == 1 })
    }

    @Test
    fun nonFiniteCoordinatesAndIndicesOutOfRange() {
        val nan = List(3) { s ->
            StationCapture(s, List(60) { LedObservation(it, if (it % 2 == 0) Double.NaN else 100.0, Double.NEGATIVE_INFINITY) }, Vec3(Double.NaN, 0.0, 0.0))
        }
        val a = empty(100, nan, AdviceKind.STATION_NOT_REGISTERED, AdviceKind.STATION_NOT_REGISTERED)
        assertEquals(0, a.stats.observationsTotal)
        val outside = List(3) { s -> StationCapture(s, List(60) { LedObservation(100 + it, 300.0 + it, 500.0) } + LedObservation(-1, 1.0, 1.0), null) }
        val b = empty(100, outside, AdviceKind.STATION_NOT_REGISTERED, AdviceKind.STATION_NOT_REGISTERED)
        assertEquals(0, b.stats.seen)
        // real stations whose every sigma, peak and "up" is nonsense still reconstruct
        val broken = realStations(Scene.ring(8), 150).map { s ->
            s.copy(observations = s.observations.map { it.copy(sigmaPx = if (it.led % 3 == 0) Double.NaN else -1.0, peak = Double.NaN) }, upInCamera = Vec3.ZERO)
        }
        val rec = DefaultReconstructor().compute(ReconstructionInput(150, intrinsics, broken))
        assertEquals(8, rec.stats.stationsRegistered)
    }

    @Test
    fun upOfAnyLengthIsADirection() {
        // the contract asks for a unit vector; a reading in m/s^2, or one scaled far beyond, means the same (the
        // squares of the last one overflow, and it once came out as the zero vector, counted as measured)
        val rng = Random(3)
        val garland = Scene.garland(150, Shape.CONE, rng)
        val st = Scene.observe(garland, Scene.cameras(Scene.jittered(Scene.ring(8), rng, 5.0), rng), rng).stations
        for (k in doubleArrayOf(1.0, 9.81, 1e200)) {
            val scaled = st.map { it.copy(upInCamera = it.upInCamera!! * k) }
            val rec = DefaultReconstructor().compute(ReconstructionInput(150, intrinsics, scaled))
            assertEquals(8, rec.stats.stationsRegistered, "x$k")
            assertTrue(rec.stats.warnings.isEmpty(), "x$k: ${rec.stats.warnings}")
            assertTrue(rec.stats.gravitySpreadDeg < 5.0, "x$k: spread ${rec.stats.gravitySpreadDeg}")
            val al = Alignment.of(rec, garland.points)!!
            assertTrue(al.percentile(rec.leds, 95.0) < 1.0, "x$k: p95 ${al.percentile(rec.leds, 95.0)}")
            assertTrue((al.rotation * Vec3.Z).z > kotlin.math.cos(Math.toRadians(2.5)), "x$k: +Z is up")
        }
    }

    @Test
    fun oneLedGarland() {
        val st = List(3) { s -> StationCapture(s, listOf(LedObservation(0, 600.0 + 50 * s, 800.0)), Vec3(0.0, -1.0, 0.0)) }
        val rec = empty(1, st, AdviceKind.STATION_NOT_REGISTERED, AdviceKind.STATION_NOT_REGISTERED)
        assertEquals(1, rec.stats.seen)
        // a garland too short to ever share 8 LEDs
        val seven = List(3) { s -> StationCapture(s, List(7) { LedObservation(it, 300.0 + 40 * it + 25 * s, 500.0 + 30 * it) }, Vec3(0.0, -1.0, 0.0)) }
        empty(7, seven, AdviceKind.STATION_NOT_REGISTERED, AdviceKind.STATION_NOT_REGISTERED)
    }

    @Test
    fun twoIdenticalStationsHaveNoParallax() {
        val st = realStations(doubleArrayOf(0.0), 150)
        val twice = listOf(st[0], st[0].copy(id = 1))
        val rec = empty(150, twice, AdviceKind.MORE_PARALLAX)
        assertTrue(rec.stations.all { it.sharedLeds == st[0].observations.size })
        // three copies, and a copy with a little pixel noise
        empty(150, listOf(st[0], st[0].copy(id = 1), st[0].copy(id = 2)), AdviceKind.MORE_PARALLAX)
        val rng = Random(9)
        val shaken = st[0].copy(id = 1, observations = st[0].observations.map { it.copy(x = it.x + rng.nextGaussian(), y = it.y + rng.nextGaussian()) })
        empty(150, listOf(st[0], shaken), AdviceKind.MORE_PARALLAX)
    }

    @Test
    fun nonsenseObservationsGiveNoModel() {
        // random spots: the stations "share" every LED and agree on nothing
        val rng = Random(4)
        val st = List(4) { s -> StationCapture(s, List(120) { LedObservation(it, 1200 * rng.nextDouble(), 1600 * rng.nextDouble()) }, Vec3(0.0, -1.0, 0.0)) }
        val rec = DefaultReconstructor().compute(ReconstructionInput(120, intrinsics, st))
        assertEquals(120, rec.leds.size)
        assertTrue(rec.guidance.advice.isNotEmpty())
        assertTrue(!rec.guidance.complete)
        // whatever came out is not presented as a trustworthy model
        assertTrue(rec.stats.stationsRegistered < 4 || rec.stats.warnings.isNotEmpty(), "registered ${rec.stats.stationsRegistered}, warnings ${rec.stats.warnings}")
    }

    @Test
    fun nonsenseIntrinsicsDoNotThrow() {
        val st = realStations(Scene.ring(8), 150)
        for (camera in listOf(
            CameraIntrinsics(0, 0, Double.NaN, Double.NaN, Double.NaN, Double.NaN),
            CameraIntrinsics(1200, 1600, 0.0, -3.0, 599.5, 799.5),
            CameraIntrinsics(1200, 1600, Double.POSITIVE_INFINITY, 1500.0, Double.NaN, 799.5),
        )) {
            val rec = DefaultReconstructor().compute(ReconstructionInput(150, camera, st))
            assertEquals(150, rec.leds.size)
            assertEquals(8, rec.stations.size)
            assertTrue(rec.guidance.advice.isNotEmpty())
            assertTrue(rec.leds.all { led -> led.position?.isFinite ?: true })
        }
        // the middle one has usable numbers once fy is replaced by fx... which is 0: a guess is used instead
        val guessed = DefaultReconstructor().compute(ReconstructionInput(150, CameraIntrinsics(1200, 1600, 0.0, -3.0, 599.5, 799.5), st))
        assertEquals(1600.0, guessed.stats.focalInitialPx)
    }

    @Test
    fun nonSquarePixelsAreHandled() {
        // the same scene through a camera whose vertical focal length is 10 % longer
        val rng = Random(2)
        val garland = Scene.garland(150, Shape.CONE, rng)
        val cams = Scene.cameras(Scene.jittered(Scene.ring(8), rng, 5.0), rng)
        val square = Scene.observe(garland, cams, rng).stations
        val cy = intrinsics.cy
        val stretched = square.map { s -> s.copy(observations = s.observations.map { it.copy(y = cy + (it.y - cy) * 1.1) }) }
        val camera = intrinsics.copy(fy = intrinsics.fy * 1.1)
        val rec = DefaultReconstructor().compute(ReconstructionInput(150, camera, stretched, ReconOptions()))
        assertEquals(8, rec.stats.stationsRegistered)
        val al = Alignment.of(rec, garland.points)!!
        assertTrue(al.percentile(rec.leds, 95.0) < 1.0, "p95 ${al.percentile(rec.leds, 95.0)}")
    }
}

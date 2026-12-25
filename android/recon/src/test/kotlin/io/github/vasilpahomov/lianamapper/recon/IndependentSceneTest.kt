package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconOptions
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.ReconstructionInput
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.util.Random
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The reconstruction against [IndependentScene], a scene written apart from the one the other tests use: the
 * canonical frame, the azimuths and the sign of the advice by their definitions, with no rotation fitted; the
 * rate of success on a small garland; the order of the input; hostile input.
 */
class IndependentSceneTest {

    private fun reconstruct(scene: IndependentScene, options: ReconOptions = ReconOptions()): Reconstruction =
        DefaultReconstructor().compute(scene.input(options))

    @Test
    fun canonicalFrameIsTheDocumentedOne() {
        for (ccw in listOf(true, false)) for (seed in 1L..5L) {
            val scene = IndependentScene.build(seed, 150, Scene.ring(8), ccw = ccw)
            val rec = reconstruct(scene)
            val what = "seed $seed, ${if (ccw) "counter-clockwise" else "clockwise"}"
            assertEquals(8, rec.stats.stationsRegistered, what)
            val truth = CanonicalTruth(rec, scene)
            // nothing but a scale and a shift was fitted: a mirrored model, one upside down or turned about Z is
            // tens of percent off here
            val p95 = truth.percentile(95.0) { rec.leds[it].status.triangulated }
            assertTrue(p95 < 1.5, "$what: p95 $p95 % of the height")
            assertTrue(truth.scale > 0.0, what)
            val placed = rec.leds.mapNotNull { it.position }
            assertEquals(1.0, placed.maxOf { maxOf(abs(it.x), abs(it.y), abs(it.z)) }, 1e-9, what)
            assertEquals(0.0, placed.minOf { it.z } + placed.maxOf { it.z }, 1e-9, what)
            for ((i, st) in rec.stations.withIndex()) {
                // the first station at -90 degrees, the others where the scene has them relative to it
                val want = CanonicalTruth.wrapDeg(-90.0 + scene.azimuthDeg[i] - scene.azimuthDeg[0])
                assertEquals(0.0, CanonicalTruth.wrapDeg(st.azimuthDeg!! - want), 2.0, "$what: station $i azimuth ${st.azimuthDeg}")
                val pose = st.pose!!
                assertTrue(CanonicalTruth.angleDeg(pose.forward, truth.forward(i)) < 2.0, "$what: station $i looks the wrong way")
                // 2.4 % is the worst measured: the cameras stand farther from the axis than the garland is high
                assertTrue(pose.center.distanceTo(truth.centre(i)) < 0.05 * rec.stats.modelHeight, "$what: station $i stands at ${pose.center}, the scene says ${truth.centre(i)}")
            }
            assertEquals(if (ccw) 1 else -1, assertNotNull(rec.axis, what).winding, what)
        }
    }

    @Test
    fun aStepToTheRightIsAPositiveAngle() {
        var onward = 0
        for (seed in 1L..10L) for (sense in doubleArrayOf(1.0, -1.0)) {
            // three stations, walking counter-clockwise seen from above (sense +1) or the other way
            val scene = IndependentScene.build(seed, 150, doubleArrayOf(10.0, 10.0 + 30.0 * sense, 10.0 + 60.0 * sense), jitterDeg = 2.0)
            // the scene's own idea of "right": the x axis of the first camera's image
            val step = scene.poses[1].center - scene.poses[0].center
            assertTrue(sense * (step dot scene.poses[0].r.row(0)) > 0.0, "the scene walks to the ${if (sense > 0) "right" else "left"}")
            val rec = reconstruct(scene)
            val what = "seed $seed, sense $sense"
            assertEquals(3, rec.stats.stationsRegistered, what)
            assertEquals(-90.0 + 30.0 * sense, rec.stations[1].azimuthDeg!!, 5.0, what)
            assertEquals(-90.0 + 60.0 * sense, rec.stations[2].azimuthDeg!!, 5.0, what)
            val move = assertNotNull(rec.guidance.advice.firstOrNull { it.kind == AdviceKind.MOVE_AROUND }, "$what: ${rec.guidance.advice}")
            assertEquals(100 + 2, move.stationId, what)
            if (sense * move.degrees in 15.0..45.0) onward++
        }
        assertTrue(onward >= 18, "the next step continues the walk in $onward of 20 cases")
    }

    @Test
    fun theFirstStationOfTheInputCanBeTheOneLeftOut() {
        for (seed in 1L..8L) {
            // the first station is on the far side of a dense tree: it shares nothing with the others
            val scene = IndependentScene.build(seed, 150, doubleArrayOf(180.0, 0.0, 30.0, 60.0), visDeg = 65.0)
            val rec = reconstruct(scene)
            val what = "seed $seed"
            assertEquals(listOf(false, true, true, true), rec.stations.map { it.registered }, what)
            assertEquals(Advice(AdviceKind.STATION_NOT_REGISTERED, stationId = 100), rec.guidance.advice.first(), what)
            // the first REGISTERED station defines the frame
            assertEquals(-90.0, rec.stations[1].azimuthDeg!!, 1e-6, what)
            val p95 = CanonicalTruth(rec, scene).percentile(95.0) { rec.leds[it].status.triangulated }
            assertTrue(p95 < 1.5, "$what: p95 $p95")
        }
    }

    @Test
    fun smallGarlandOnARingOfSix() {
        // 50 LEDs on a wide cone, six stations 60 degrees apart (+-10), 3 % gross outliers, 10 % lost sightings
        var registered = 0
        var good = 0
        var silentlyWrong = 0
        val runs = 20
        for (seed in 1L..runs) {
            val scene = IndependentScene.build(
                seed, 50, Scene.ring(6), turns = 4.5, scatter = 0.08, outliers = 0.03, miss = 0.1, visDeg = 85.0,
                jitterDeg = 10.0, gravityErrorDeg = 1.5,
            )
            val rec = reconstruct(scene)
            if (rec.stats.stationsRegistered != 6) continue
            registered++
            val p95 = CanonicalTruth(rec, scene).percentile(95.0) { rec.leds[it].status.triangulated }
            if (p95 < 2.0) good++ else if (rec.stats.warnings.isEmpty()) silentlyWrong++
        }
        // measured on seeds 1..60: all six registered in 60, right in 58, the other two carry warnings (the
        // prototype on the same observations of seeds 1..30: 28 registered, 27 right)
        assertTrue(registered >= 18, "all six registered in $registered of $runs")
        assertTrue(good >= 16, "right in $good of $runs")
        assertEquals(0, silentlyWrong, "wrong models without a warning")
    }

    @Test
    fun theUnseenSideGoesAroundTheTrunk() {
        val errors = ArrayList<Double>()
        for (seed in 1L..6L) {
            val scene = IndependentScene.build(seed, 150, doubleArrayOf(-60.0, -20.0, 20.0, 60.0), outliers = 0.0)
            val rec = reconstruct(scene)
            assertEquals(4, rec.stats.stationsRegistered, "seed $seed")
            assertEquals(1, rec.axis?.winding, "seed $seed")
            assertTrue(rec.stats.interpolated >= 20, "seed $seed: ${rec.stats.interpolated} interpolated")
            val truth = CanonicalTruth(rec, scene)
            for (j in 0 until 150) if (rec.leds[j].status == LedStatus.INTERPOLATED) errors += truth.errorPct[j]
        }
        val e = errors.toDoubleArray()
        assertTrue(e.median() < 3.0, "interpolated LEDs: median ${e.median()} % of the height")
        assertTrue(LinAlg.percentile(e, e.size, 90.0) < 8.0, "interpolated LEDs: p90 ${LinAlg.percentile(e, e.size, 90.0)} %")
    }

    @Test
    fun theOrderOfTheObservationsDoesNotMatter() {
        // the scene hands the observations over shuffled
        val scene = IndependentScene.build(4, 150, Scene.ring(7))
        val shuffled = reconstruct(scene)
        val sorted = DefaultReconstructor().compute(scene.input(stations = scene.stations.map { s -> s.copy(observations = s.observations.sortedBy { it.led }) }))
        assertEquals(shuffled.leds, sorted.leds)
        assertEquals(shuffled.stations, sorted.stations)
        assertEquals(shuffled.stats, sorted.stats)
        assertEquals(shuffled.guidance.advice, sorted.guidance.advice)
    }

    @Test
    fun hostileInputNeverThrows() {
        val rng = Random(42)
        val coordinates = doubleArrayOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e300, -1e300, Double.MAX_VALUE, Double.MIN_VALUE, 0.0, -0.0, 5e7)
        val sigmas = doubleArrayOf(Double.NaN, -1.0, 0.0, 1e-300, 1e300, Double.POSITIVE_INFINITY, 1.0, 3.0, Double.MIN_VALUE)
        val ups = listOf(
            null, Vec3.ZERO, Vec3(Double.NaN, 0.0, 0.0), Vec3(1e300, 1e300, 0.0), Vec3(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE),
            Vec3(0.0, -1.0, 0.0), Vec3(1e-300, 0.0, 0.0), Vec3(0.0, 1.0, 0.0),
        )
        val cameras = listOf(
            IndependentScene.CAMERA,
            CameraIntrinsics(0, 0, 0.0, 0.0, 0.0, 0.0),
            CameraIntrinsics(-5, -5, -1.0, -1.0, Double.NaN, Double.NaN),
            CameraIntrinsics(1500, 2000, 1e300, 1e300, 1e300, -1e300),
            CameraIntrinsics(1500, 2000, Double.MIN_VALUE, 1700.0, 700.0, 900.0),
            CameraIntrinsics(1500, 2000, 1700.0, Double.MAX_VALUE, 700.0, 900.0),
            CameraIntrinsics(Int.MAX_VALUE, Int.MAX_VALUE, 1700.0, 1700.0, 700.0, 900.0),
        )
        val real = IndependentScene.build(3, 120, Scene.ring(6))
        for (round in 0 until 300) {
            val ledCount = intArrayOf(-3, 0, 1, 2, 7, 8, 9, 50, 120, 300)[rng.nextInt(10)]
            val stations = List(rng.nextInt(7)) { k ->
                val observations = ArrayList<LedObservation>()
                if (rng.nextInt(4) == 0 && k < real.stations.size) {
                    // a real station with rubbish mixed in
                    for (o in real.stations[k].observations) {
                        observations += if (rng.nextInt(10) == 0) o.copy(x = coordinates[rng.nextInt(coordinates.size)], sigmaPx = sigmas[rng.nextInt(sigmas.size)]) else o
                    }
                } else {
                    repeat(rng.nextInt(90)) {
                        val x = if (rng.nextInt(3) == 0) coordinates[rng.nextInt(coordinates.size)] else 1500 * rng.nextDouble()
                        val y = if (rng.nextInt(3) == 0) coordinates[rng.nextInt(coordinates.size)] else 2000 * rng.nextDouble()
                        observations += LedObservation(-5 + rng.nextInt(maxOf(1, ledCount) + 10), x, y, sigmaPx = sigmas[rng.nextInt(sigmas.size)], ambiguous = rng.nextBoolean())
                    }
                }
                StationCapture(if (rng.nextInt(5) == 0) 7 else k, observations, ups[rng.nextInt(ups.size)])
            }
            val input = ReconstructionInput(ledCount, cameras[rng.nextInt(cameras.size)], stations, ReconOptions(rng.nextBoolean(), rng.nextBoolean()))
            val rec = try {
                DefaultReconstructor().compute(input)
            } catch (e: Exception) {
                fail("round $round: $e (ledCount $ledCount, ${stations.size} stations, ${input.intrinsics})")
            }
            val what = "round $round"
            assertEquals(maxOf(0, ledCount), rec.leds.size, what)
            assertEquals(stations.size, rec.stations.size, what)
            assertTrue(rec.guidance.advice.isNotEmpty(), what)
            val s = rec.stats
            assertEquals(maxOf(0, ledCount), s.multiView + s.twoViews + s.singleView + s.interpolated + s.unknown, what)
            for (led in rec.leds) {
                assertEquals(led.status == LedStatus.UNKNOWN, led.position == null, what)
                val p = led.position ?: continue
                assertTrue(p.isFinite && maxOf(abs(p.x), abs(p.y), abs(p.z)) <= 1.0 + 1e-9, "$what: LED ${led.index} at $p")
            }
            for (st in rec.stations) assertEquals(st.registered, st.pose != null, what)
        }
    }
}

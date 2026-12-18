package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconOptions
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reconstruction on synthetic garlands. Where the prototype reports a success rate the tests run several
 * seeds and assert the rate; the seeds are simply 1, 2, 3...
 */
class ReconstructionTest {

    private class Case(val garland: Garland, val observed: Observed, val rec: Reconstruction, val alignment: Alignment?) {
        val p95: Double get() = alignment?.percentile(rec.leds, 95.0) ?: Double.NaN
        val allRegistered: Boolean get() = rec.stats.stationsRegistered == rec.stats.stationsTotal
    }

    /** A scene, its observations and the reconstruction. The defaults are the prototype's scene. */
    private fun run(
        seed: Long,
        n: Int,
        azimuths: DoubleArray,
        shape: Shape = Shape.CONE,
        jitter: Double = 0.0,
        scatter: Double = 0.10,
        clockwise: Boolean = false,
        gravityErrorDeg: Double = 1.5,
        noisePx: Double = 1.0,
        outliers: Double = 0.03,
        visDeg: Double = 85.0,
        miss: Double = 0.1,
        declaredSigmaPx: Double = 1.0,
        withUp: Boolean = true,
        assumedFocal: Double = Scene.FOCAL,
        options: ReconOptions = ReconOptions(),
        tuning: Tuning = Tuning(),
        edit: (List<StationCapture>) -> List<StationCapture> = { it },
    ): Case {
        val rng = Random(seed)
        val garland = Scene.garland(n, shape, rng, scatter = scatter, clockwise = clockwise)
        val cams = Scene.cameras(Scene.jittered(azimuths, rng, jitter), rng, gravityErrorDeg = gravityErrorDeg)
        val observed = Scene.observe(garland, cams, rng, noisePx = noisePx, outliers = outliers, visDeg = visDeg, miss = miss, declaredSigmaPx = declaredSigmaPx, withUp = withUp)
        val rec = DefaultReconstructor(tuning).compute(Scene.input(n, edit(observed.stations), assumedFocal, options))
        return Case(garland, observed, rec, Alignment.of(rec, garland.points))
    }

    /** What every result must satisfy, model or not. */
    private fun assertConsistent(rec: Reconstruction, stations: Int) {
        val s = rec.stats
        assertEquals(rec.ledCount, rec.leds.size)
        assertEquals(stations, rec.stations.size)
        assertEquals(rec.ledCount, s.multiView + s.twoViews + s.singleView + s.interpolated + s.unknown)
        assertEquals(s.multiView, rec.count(LedStatus.MULTI_VIEW))
        assertEquals(s.twoViews, rec.count(LedStatus.TWO_VIEWS))
        assertEquals(s.singleView, rec.count(LedStatus.SINGLE_VIEW))
        assertEquals(s.interpolated, rec.count(LedStatus.INTERPOLATED))
        assertEquals(s.stationsRegistered, rec.stations.count { it.registered })
        assertTrue(rec.guidance.advice.isNotEmpty(), "advice is never empty")
        for ((i, led) in rec.leds.withIndex()) {
            assertEquals(i, led.index)
            assertEquals(led.status == LedStatus.UNKNOWN, led.position == null, "position is null iff UNKNOWN (LED $i)")
            led.position?.let { assertTrue(it.isFinite, "LED $i has a finite position") }
            when (led.status) {
                LedStatus.MULTI_VIEW -> assertTrue(led.usedViews >= 3)
                LedStatus.TWO_VIEWS -> assertTrue(led.usedViews >= 2)
                LedStatus.SINGLE_VIEW -> assertEquals(1, led.usedViews)
                else -> assertEquals(0, led.usedViews)
            }
            assertEquals(led.status.triangulated, led.reprojErrorPx.isFinite(), "reprojection error iff triangulated (LED $i)")
            assertEquals(led.status.triangulated, led.sigma.isFinite(), "sigma iff triangulated (LED $i)")
        }
        for (st in rec.stations) {
            assertEquals(st.registered, st.pose != null)
            assertEquals(st.registered, st.azimuthDeg != null)
            st.azimuthDeg?.let { assertTrue(it > -180.0 && it <= 180.0, "station ${st.stationId}: azimuth $it is outside (-180, 180]") }
        }
        rec.guidance.recommendedAzimuthDeg?.let { assertTrue(it > -180.0 && it <= 180.0, "recommended azimuth $it is outside (-180, 180]") }
        // the stations here are walked to; a turned object may be sent back past the start (TurnedObjectTest)
        for (a in rec.guidance.advice) {
            if (a.kind == AdviceKind.MOVE_AROUND || a.kind == AdviceKind.IMPROVE_ACCURACY) {
                assertTrue(a.degrees.isNaN() || (a.degrees > -180.0 && a.degrees <= 180.0), "turn ${a.degrees} is outside (-180, 180]")
            }
        }
    }

    /** The frame documented on [Reconstruction]. */
    private fun assertCanonical(c: Case) {
        val rec = c.rec
        val placed = rec.leds.mapNotNull { it.position }
        assertEquals(1.0, placed.maxOf { maxOf(abs(it.x), abs(it.y), abs(it.z)) }, 1e-9, "the largest |coordinate| is 1")
        val zMin = placed.minOf { it.z }
        val zMax = placed.maxOf { it.z }
        assertEquals(0.0, zMin + zMax, 1e-9, "z = 0 is the middle of the height")
        assertEquals(zMax - zMin, rec.stats.modelHeight, 1e-9)
        val first = rec.stations.first { it.registered }
        assertEquals(-90.0, first.azimuthDeg!!, 1e-6, "the first registered station is at azimuth -90")
        for (st in rec.stations.filter { it.registered }) {
            val centre = st.pose!!.center
            assertEquals(Frames.wrapDeg(Math.toDegrees(atan2(centre.y, centre.x))), st.azimuthDeg!!, 1e-9)
            assertEquals(1.0, st.pose!!.r.determinant(), 1e-9, "a pose is a rotation, not a reflection")
        }
        // the poses belong to the canonical positions: they reproject onto the observations
        val k = rec.stats.focalPx / rec.stats.focalInitialPx
        val intr = Scene.intrinsics().scaledFocal(k * rec.stats.focalInitialPx / Scene.FOCAL)
        for ((i, st) in rec.stations.withIndex()) {
            val pose = st.pose ?: continue
            val errors = c.observed.stations[i].observations
                .filter { rec.leds[it.led].status == LedStatus.MULTI_VIEW && it.led !in c.observed.outlier[i] }
                .mapNotNull { o -> intr.project(pose.apply(rec.leds[o.led].position!!))?.let { hypot(it.x - o.x, it.y - o.y) } }
            assertTrue(errors.size >= 6, "station $i sees verified LEDs")
            assertTrue(errors.toDoubleArray().median() < 3.0, "station $i reprojects its LEDs (median ${errors.toDoubleArray().median()} px)")
        }
        // "up" of the scene is +Z of the result
        val up = c.alignment!!.rotation * Vec3.Z
        assertTrue(up.z > Math.cos(Math.toRadians(2.5)), "truth up maps to +Z, got $up")
    }

    // --- the well-behaved case ---

    @Test
    fun ringOfEightGivesACompleteCanonicalMap() {
        var complete = 0
        val runs = 20
        for (seed in 1L..runs) {
            // a clean capture: few lost sightings, stations close to an even ring
            val c = run(seed, 150, Scene.ring(8), jitter = 4.0, outliers = 0.01, miss = 0.02)
            val rec = c.rec
            assertConsistent(rec, 8)
            assertTrue(c.allRegistered, "seed $seed: all stations registered")
            assertTrue(c.p95 < 1.0, "seed $seed: p95 error ${c.p95} % of the height")
            assertTrue(rec.stats.multiView >= 0.85 * 150, "seed $seed: ${rec.stats.multiView} LEDs with three views")
            assertTrue(rec.stats.warnings.isEmpty(), "seed $seed: ${rec.stats.warnings}")
            assertTrue(rec.stats.reliable)
            assertEquals(150, rec.stats.seen)
            assertTrue(rec.stats.rmsReprojPx in 0.5..2.0, "seed $seed: rms ${rec.stats.rmsReprojPx}")
            assertTrue(rec.stats.medianRelError in 0.0005..0.01, "seed $seed: 2 sigma / height ${rec.stats.medianRelError}")
            assertTrue(rec.stats.p90RelError >= rec.stats.medianRelError)
            assertEquals(Scene.FOCAL, rec.stats.focalInitialPx, 1e-9)
            assertTrue(abs(rec.stats.focalPx / Scene.FOCAL - 1.0) < 0.03, "seed $seed: focal ${rec.stats.focalPx}")
            assertTrue(rec.stats.gravitySpreadDeg in 0.0..5.0, "seed $seed: gravity spread ${rec.stats.gravitySpreadDeg}")
            assertCanonical(c)
            val axis = assertNotNull(rec.axis, "seed $seed: a tree has an axis")
            assertEquals(1, axis.winding, "the helix of the scene goes counter-clockwise seen from above")
            assertTrue(axis.relativeResidual < 0.2, "seed $seed: axis residual ${axis.relativeResidual}")
            // radius(z) describes the distance of the LEDs from the Z axis
            val off = rec.leds.filter { it.status.triangulated }.map { abs(hypot(it.position!!.x, it.position!!.y) - axis.radius(it.position!!.z)) }
            assertTrue(off.toDoubleArray().median() < 0.15 * axis.c0, "seed $seed: the LEDs follow radius(z)")
            // Complete means three views for nine LEDs in ten. Eight stations 45 degrees apart give that in most
            // captures, not in all: with hand-held distances and heights some LEDs are in the view of two only
            // (85 % of 40 other seeds; the misses had 12..14 LEDs that two stations decoded, none lost on the way).
            assertEquals(rec.stats.multiView >= 0.9 * rec.stats.seen, rec.guidance.complete, "seed $seed: complete iff 90 % of the seen LEDs are verified")
            if (rec.guidance.complete) {
                complete++
                assertEquals(AdviceKind.COMPLETE, rec.guidance.advice.first().kind)
            } else {
                assertEquals(AdviceKind.MOVE_AROUND, rec.guidance.advice.first().kind, "seed $seed: ${rec.guidance.advice}")
            }
        }
        assertTrue(complete >= 14, "complete in $complete of $runs seeds")
    }

    @Test
    fun ringOfSixWithFiftyLedsRegistersEveryStation() {
        // the case the draft's attachment (resection against triangulated LEDs) never solved; the prototype
        // with attachment by rays: 39 of 40
        var registered = 0
        var good = 0
        val runs = 40
        for (seed in 1L..runs) {
            val c = run(seed, 50, Scene.ring(6), jitter = 10.0)
            assertConsistent(c.rec, 6)
            if (c.allRegistered) registered++
            if (c.allRegistered && c.p95 < 2.0) good++
        }
        assertTrue(registered >= 36, "all six stations registered in $registered of $runs runs")
        assertTrue(good >= 34, "and the model is right in $good of $runs runs")
    }

    @Test
    fun twoViewsAtTheAdvisedStepAndAt45DegreesGiveAnUnverifiedModel() {
        // The step advised before the first model, and the step of the demo autorun: both must give a model at
        // once. (The pipeline of the demo, decoder included, gives one at 20..45 degrees for seeds 1..10.)
        for (step in doubleArrayOf(GuidanceBuilder.advisedStepDeg(150), 45.0)) {
            var good = 0
            for (seed in 1L..10L) {
                val c = run(seed, 150, doubleArrayOf(-step / 2, step / 2))
                val rec = c.rec
                assertConsistent(rec, 2)
                assertEquals(2, rec.stats.stationsRegistered, "step $step, seed $seed")
                assertEquals(0, rec.stats.multiView)
                assertTrue(rec.stats.twoViews >= 25, "step $step, seed $seed: ${rec.stats.twoViews} LEDs triangulated")
                assertTrue(rec.leds.none { it.status == LedStatus.MULTI_VIEW })
                assertTrue(!rec.guidance.complete, "two views never complete a map")
                val move = rec.guidance.advice.firstOrNull { it.kind == AdviceKind.MOVE_AROUND }
                assertNotNull(move, "step $step, seed $seed: the guidance asks for another station, got ${rec.guidance.advice}")
                assertTrue(abs(move.degrees) in 10.0..45.0, "step $step, seed $seed: a step of ${move.degrees} degrees")
                assertNotNull(rec.guidance.recommendedAzimuthDeg)
                assertCanonicalBasics(rec)
                if (c.p95 < 2.0) good++
            }
            // prototype, 30 degrees: 38 of 40 below 2 % of the height
            assertTrue(good >= 9, "step $step: p95 below 2 % of the height in $good of 10 seeds")
        }
    }

    private fun assertCanonicalBasics(rec: Reconstruction) {
        val placed = rec.leds.mapNotNull { it.position }
        assertEquals(1.0, placed.maxOf { maxOf(abs(it.x), abs(it.y), abs(it.z)) }, 1e-9)
        assertEquals(0.0, placed.minOf { it.z } + placed.maxOf { it.z }, 1e-9)
        assertEquals(-90.0, rec.stations.first { it.registered }.azimuthDeg!!, 1e-6)
    }

    // --- placement of what was not triangulated ---

    @Test
    fun arcOfStationsLeavesTheFarSideToTheWire() {
        for (clockwise in listOf(false, true)) {
            val interpolated = ArrayList<Double>()
            val straight = ArrayList<Double>()
            val single = ArrayList<Double>()
            val radiusRatio = ArrayList<Double>()
            for (seed in 1L..10L) {
                val c = run(seed, 150, doubleArrayOf(-60.0, -20.0, 20.0, 60.0), jitter = 8.0, outliers = 0.0, clockwise = clockwise)
                val rec = c.rec
                assertConsistent(rec, 4)
                assertTrue(c.allRegistered, "seed $seed")
                val al = c.alignment!!
                assertTrue(c.p95 < 1.0, "seed $seed: p95 ${c.p95}")
                val axis = assertNotNull(rec.axis, "seed $seed: the visible half of a tree is enough for an axis")
                assertEquals(if (clockwise) -1 else 1, axis.winding, "seed $seed: winding")
                assertTrue(rec.stats.interpolated >= 20, "seed $seed: half of the tree was never seen")
                // the interpolated LEDs lie between triangulated ones in height: the measured LEDs alone set z = 0
                val measured = rec.leds.filter { it.position != null && it.status != LedStatus.INTERPOLATED }.map { it.position!!.z }
                assertEquals(0.0, measured.min() + measured.max(), 1e-9, "seed $seed: z = 0 is the middle of the measured LEDs")
                assertEquals(rec.stats.modelHeight, measured.max() - measured.min(), 1e-9, "seed $seed")
                val known = rec.leds.filter { it.status.triangulated }.map { it.index }
                for (led in rec.leds) {
                    val truth = c.garland.points[led.index]
                    when (led.status) {
                        LedStatus.SINGLE_VIEW -> single += al.errorPct[led.index]
                        LedStatus.INTERPOLATED -> {
                            interpolated += al.errorPct[led.index]
                            val a = known.last { it < led.index }
                            val b = known.first { it > led.index }
                            val w = (led.index - a).toDouble() / (b - a)
                            val line = rec.leds[a].position!! * (1 - w) + rec.leds[b].position!! * w
                            straight += al.toTruth(line).distanceTo(truth) / Scene.H * 100.0
                            // around the trunk, not through it: about as far from the true axis as the LED is
                            if (horizontal(truth) > 0.1) radiusRatio += horizontal(al.toTruth(led.position!!)) / horizontal(truth)
                        }
                        else -> {}
                    }
                }
            }
            val mi = interpolated.toDoubleArray().median()
            val ms = straight.toDoubleArray().median()
            // prototype: 1.9..3.5 % of the height with the turns chosen by wire length, 19..29 % on a straight line
            assertTrue(mi < 5.0, "interpolated LEDs: median error $mi % of the height")
            assertTrue(ms > 10.0, "the same LEDs on a straight line would be $ms % off")
            assertTrue(single.toDoubleArray().median() < 2.5, "single-view LEDs: median error ${single.toDoubleArray().median()} %")
            val ratios = radiusRatio.toDoubleArray()
            assertTrue(LinAlg.percentile(ratios, ratios.size, 10.0) > 0.6, "interpolated LEDs keep their distance from the axis")
        }
    }

    @Test
    fun planeZigzagHasNoAxisAndIsAccurate() {
        val interpolated = ArrayList<Double>()
        val single = ArrayList<Double>()
        // Every tenth LED and a run of ten are never decoded. Left to chance, the scene has a handful of unseen
        // LEDs, and they sit where single views fail: at the corners of the zigzag, where a straight line misses
        // by a pitch (5 % of the height) whatever the reconstruction does.
        val hidden = { led: Int -> led % 10 == 5 || led in 60..69 }
        for (seed in 1L..10L) {
            val c = run(seed, 150, doubleArrayOf(-115.0, -90.0, -65.0), shape = Shape.PLANE) { stations ->
                stations.map { s -> s.copy(observations = s.observations.filter { !hidden(it.led) }) }
            }
            val rec = c.rec
            assertConsistent(rec, 3)
            assertTrue(c.allRegistered, "seed $seed")
            assertTrue(c.p95 < 1.5, "seed $seed: p95 ${c.p95}")
            assertTrue(rec.axis == null || rec.axis!!.winding == 0, "seed $seed: a wall of lights does not wind around an axis: ${rec.axis}")
            assertCanonicalBasics(rec)
            // without an axis the Z axis passes through the centroid of the triangulated LEDs
            if (rec.axis == null) {
                val tri = rec.leds.filter { it.status.triangulated }.map { it.position!! }
                assertEquals(0.0, tri.sumOf { it.x } / tri.size, 1e-9)
                assertEquals(0.0, tri.sumOf { it.y } / tri.size, 1e-9)
            }
            // without a winding to follow, a gap longer than a few LEDs is not bridged
            for (i in 60..69) assertEquals(LedStatus.UNKNOWN, rec.leds[i].status, "seed $seed: LED $i")
            val al = c.alignment!!
            val known = rec.leds.filter { it.status.triangulated }.map { it.index }
            for (led in rec.leds) {
                if (led.status == LedStatus.SINGLE_VIEW) single += al.errorPct[led.index]
                if (led.status != LedStatus.INTERPOLATED) continue
                interpolated += al.errorPct[led.index]
                // a straight line between the true positions of the same neighbours: what the zigzag itself costs
                val a = known.last { it < led.index }
                val b = known.first { it > led.index }
                assertTrue(b - a <= Finish.MAX_LINEAR_GAP, "seed $seed: LED ${led.index} bridged across $a..$b")
                val w = (led.index - a).toDouble() / (b - a)
                val line = (c.garland.points[a] * (1 - w) + c.garland.points[b] * w).distanceTo(c.garland.points[led.index]) / Scene.H * 100.0
                assertTrue(al.errorPct[led.index] < line + 1.5, "seed $seed: LED ${led.index} is ${al.errorPct[led.index]} % off, a straight line $line %")
            }
        }
        assertTrue(interpolated.size >= 100 && single.size >= 30, "${interpolated.size} interpolated, ${single.size} single-view LEDs")
        assertTrue(interpolated.toDoubleArray().median() < 1.0, "interpolated LEDs: median ${interpolated.toDoubleArray().median()} % off")
        assertTrue(interpolated.max() < 12.0, "interpolated LEDs: worst ${interpolated.max()} % off")
        assertTrue(single.toDoubleArray().median() < 1.5, "single-view LEDs: median ${single.toDoubleArray().median()} % off")
    }

    @Test
    fun cylinderHelix() {
        for (seed in 1L..5L) {
            val c = run(seed, 120, Scene.ring(8), shape = Shape.CYLINDER, jitter = 5.0, scatter = 0.05)
            assertConsistent(c.rec, 8)
            assertTrue(c.allRegistered, "seed $seed")
            assertTrue(c.p95 < 1.0, "seed $seed: p95 ${c.p95}")
            val axis = assertNotNull(c.rec.axis)
            assertEquals(1, axis.winding)
            // a cylinder: the radius hardly changes with height
            assertTrue(abs(axis.radius(0.9) - axis.radius(-0.9)) < 0.15 * axis.c0, "seed $seed: $axis")
        }
    }

    // --- robustness ---

    @Test
    fun fivePercentGrossOutliers() {
        for (seed in 1L..10L) {
            val c = run(seed, 150, Scene.ring(8), jitter = 5.0, outliers = 0.05)
            assertConsistent(c.rec, 8)
            assertTrue(c.allRegistered, "seed $seed")
            assertTrue(c.p95 < 1.0, "seed $seed: p95 ${c.p95}")
            // the gross observations are what gets rejected
            val share = c.rec.stats.rejectedObservations.toDouble() / c.rec.stats.observationsTotal
            assertTrue(share in 0.03..0.08, "seed $seed: rejected share $share")
        }
    }

    @Test
    fun threePixelNoise() {
        for (seed in 1L..10L) {
            // the decoder knows its spots are blurred and says so
            val honest = run(seed, 150, Scene.ring(8), jitter = 5.0, noisePx = 3.0, declaredSigmaPx = 3.0)
            assertTrue(honest.allRegistered, "seed $seed")
            assertTrue(honest.p95 < 2.0, "seed $seed: p95 ${honest.p95}")
            assertTrue(ReconWarning.HIGH_RESIDUAL !in honest.rec.stats.warnings, "seed $seed: ${honest.rec.stats.warnings}")
            assertTrue(honest.rec.stats.rmsReprojPx > 2.0, "seed $seed: rms ${honest.rec.stats.rmsReprojPx}")
            // the predicted error follows the noise: about three times that of the 1 px scene
            assertTrue(honest.rec.stats.medianRelError in 0.003..0.02, "seed $seed: ${honest.rec.stats.medianRelError}")
        }
        // the same residuals against a claimed sigma of 1 px are a warning in most runs
        var warned = 0
        for (seed in 1L..10L) {
            val c = run(seed, 150, Scene.ring(8), jitter = 5.0, noisePx = 3.5)
            assertTrue(c.allRegistered && c.p95 < 2.5, "seed $seed: p95 ${c.p95}")
            if (ReconWarning.HIGH_RESIDUAL in c.rec.stats.warnings) warned++
        }
        assertTrue(warned >= 8, "HIGH_RESIDUAL in $warned of 10 runs")
    }

    @Test
    fun threeDegreesOfGravityError() {
        for (seed in 1L..10L) {
            val c = run(seed, 150, Scene.ring(8), jitter = 5.0, gravityErrorDeg = 3.0)
            assertConsistent(c.rec, 8)
            assertTrue(c.allRegistered, "seed $seed")
            assertTrue(c.p95 < 1.0, "seed $seed: p95 ${c.p95}")
            // the shape does not depend on gravity; "up" is the average of the stations
            val up = c.alignment!!.rotation * Vec3.Z
            assertTrue(up.z > Math.cos(Math.toRadians(3.0)), "seed $seed: up $up")
            assertTrue(c.rec.stats.gravitySpreadDeg in 2.0..6.5, "seed $seed: spread ${c.rec.stats.gravitySpreadDeg}")
            assertTrue(c.rec.stats.warnings.all { it == ReconWarning.GRAVITY_INCONSISTENT }, "seed $seed: ${c.rec.stats.warnings}")
        }
        // gravity that is plainly wrong at one station is reported
        val c = run(1, 150, Scene.ring(8), jitter = 5.0) { stations ->
            stations.mapIndexed { i, s -> if (i == 3) s.copy(upInCamera = Vec3(1.0, -1.0, 0.0).normalized()) else s }
        }
        assertTrue(c.allRegistered && c.p95 < 1.0, "p95 ${c.p95}")
        assertTrue(ReconWarning.GRAVITY_INCONSISTENT in c.rec.stats.warnings)
        assertTrue(c.rec.stats.gravitySpreadDeg > 20.0)
        assertEquals(AdviceKind.MODEL_UNRELIABLE, c.rec.guidance.advice.first().kind)
        assertTrue(!c.rec.guidance.complete)
    }

    /**
     * A ring of [stations] around the scene's tree whose "up" readings are the true ones turned by [error]: the
     * rotation vector of station i in its camera frame, degrees. Sub-pixel spots, as the decoder gives them: with
     * 1 px of noise the adjusted cameras alone disagree by 0.2..0.7 degrees and blur what is measured here.
     */
    private fun ringWithGravity(seed: Long, stations: Int, error: (Int, Vec3, Random) -> Vec3): Reconstruction {
        val rng = Random(seed)
        val garland = Scene.garland(150, Shape.CONE, rng)
        val cams = Scene.cameras(Scene.jittered(Scene.ring(stations), rng, 5.0), rng, gravityErrorDeg = 0.0)
        val obs = Scene.observe(garland, cams, rng, noisePx = 0.3, outliers = 0.01, miss = 0.02).stations
        val tilted = obs.mapIndexed { i, s ->
            val up = cams[i].up
            s.copy(upInCamera = Mat3.rodrigues(error(i, up, rng) * Math.toRadians(1.0)) * up)
        }
        return DefaultReconstructor().compute(Scene.input(150, tilted))
    }

    /** A rotation of [deg] degrees about a random axis perpendicular to [up]: a tilt of that size. */
    private fun tilt(up: Vec3, rng: Random, deg: Double): Vec3 =
        (up cross Vec3(rng.nextGaussian(), rng.nextGaussian(), rng.nextGaussian())).normalized() * deg

    @Test
    fun gravityWarningSparesAHandHeldPhoneAndFlagsSixDegrees() {
        for (seed in 1L..5L) {
            // a tilt of 2 degrees fixed in the phone (accelerometer offset, camera mounted askew) turns with the
            // phone round the garland: about 4 degrees between stations on opposite sides
            val fixed = ringWithGravity(seed, 12) { _, _, _ -> Vec3(1.0, 0.0, 1.0).normalized() * 2.0 }
            assertEquals(12, fixed.stats.stationsRegistered, "seed $seed")
            assertTrue(fixed.stats.gravitySpreadDeg in 3.0..Finish.MAX_GRAVITY_SPREAD_DEG, "seed $seed: fixed tilt, spread ${fixed.stats.gravitySpreadDeg}")
            assertTrue(ReconWarning.GRAVITY_INCONSISTENT !in fixed.stats.warnings, "seed $seed: ${fixed.stats.warnings}")
            // every station off on its own, 1 degree RMS (Rayleigh-distributed size, random direction)
            val random = ringWithGravity(seed, 12) { _, up, rng -> tilt(up, rng, sqrt(-ln(1.0 - rng.nextDouble()))) }
            assertEquals(12, random.stats.stationsRegistered, "seed $seed")
            assertTrue(random.stats.gravitySpreadDeg < Finish.MAX_GRAVITY_SPREAD_DEG, "seed $seed: 1 degree RMS, spread ${random.stats.gravitySpreadDeg}")
            assertTrue(ReconWarning.GRAVITY_INCONSISTENT !in random.stats.warnings, "seed $seed: ${random.stats.warnings}")
            // one station off, the others exact: 4 degrees pass, 6 degrees are a problem
            for ((deg, flagged) in listOf(4.0 to false, 6.0 to true)) {
                val one = ringWithGravity(seed, 8) { i, up, rng -> if (i == 3) tilt(up, rng, deg) else Vec3.ZERO }
                assertEquals(8, one.stats.stationsRegistered, "seed $seed, $deg degrees")
                assertEquals(deg, one.stats.gravitySpreadDeg, 0.3, "seed $seed: one station $deg degrees off")
                assertEquals(flagged, ReconWarning.GRAVITY_INCONSISTENT in one.stats.warnings, "seed $seed, $deg degrees: ${one.stats.warnings}")
                if (flagged) assertTrue(!one.guidance.complete)
            }
        }
    }

    @Test
    fun noAccelerometerAtAll() {
        var good = 0
        for (seed in 1L..10L) {
            val c = run(seed, 150, Scene.ring(8), jitter = 5.0, withUp = false)
            assertConsistent(c.rec, 8)
            assertTrue(c.allRegistered, "seed $seed")
            if (c.p95 < 1.0) good++
            assertTrue(c.rec.stats.gravitySpreadDeg.isNaN(), "no measured gravity, no spread")
            assertTrue(ReconWarning.GRAVITY_INCONSISTENT !in c.rec.stats.warnings)
            // the tops of the images, averaged round the ring, still point up
            val up = c.alignment!!.rotation * Vec3.Z
            assertTrue(up.z > Math.cos(Math.toRadians(10.0)), "seed $seed: up $up")
        }
        assertEquals(10, good)
        // two views only (prototype: 38 of 40)
        var twoViewGood = 0
        for (seed in 1L..10L) {
            val c = run(seed, 150, doubleArrayOf(-15.0, 15.0), withUp = false)
            if (c.allRegistered && c.p95 < 2.0) twoViewGood++
        }
        assertTrue(twoViewGood >= 8, "two views without gravity: $twoViewGood of 10")
    }

    @Test
    fun focalLengthWrongByTenPercentIsRecovered() {
        for (factor in doubleArrayOf(0.9, 1.1)) for (seed in 1L..10L) {
            val c = run(seed, 150, Scene.ring(8), jitter = 5.0, assumedFocal = Scene.FOCAL * factor)
            assertTrue(c.allRegistered, "seed $seed")
            assertEquals(Scene.FOCAL * factor, c.rec.stats.focalInitialPx, 1e-9)
            assertTrue(abs(c.rec.stats.focalPx / Scene.FOCAL - 1.0) < 0.03, "seed $seed x$factor: focal ${c.rec.stats.focalPx}")
            assertTrue(c.p95 < 1.0, "seed $seed: p95 ${c.p95}")
        }
        // not refined when the caller says so, nor with two stations
        val fixed = run(1, 150, Scene.ring(8), jitter = 5.0, assumedFocal = Scene.FOCAL * 1.1, options = ReconOptions(refineFocal = false))
        assertEquals(Scene.FOCAL * 1.1, fixed.rec.stats.focalPx, 1e-9)
        assertTrue(fixed.allRegistered && fixed.p95 < 1.5, "a focal length 10 % off costs little: p95 ${fixed.p95}")
        val two = run(1, 150, doubleArrayOf(-15.0, 15.0), assumedFocal = Scene.FOCAL * 1.1)
        assertEquals(Scene.FOCAL * 1.1, two.rec.stats.focalPx, 1e-9)
    }

    // --- stations that cannot be attached ---

    @Test
    fun stationFarFromTheOthersIsLeftOutUntilBridged() {
        // a dense tree: a LED is visible within 70 degrees of its normal, so 120 degrees is too far to share LEDs
        var bridged = 0
        for (seed in 1L..10L) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val cams = Scene.cameras(doubleArrayOf(0.0, 30.0, 60.0, 180.0, 120.0), rng)
            val obs = Scene.observe(garland, cams, rng, visDeg = 70.0).stations.mapIndexed { i, s -> s.copy(id = 10 + i) }

            val rec = DefaultReconstructor().compute(Scene.input(150, obs.take(4)))
            assertConsistent(rec, 4)
            assertEquals(listOf(true, true, true, false), rec.stations.map { it.registered }, "seed $seed")
            assertTrue(rec.stations[3].sharedLeds < 8, "seed $seed: the far station shares ${rec.stations[3].sharedLeds} LEDs")
            assertNull(rec.stations[3].pose)
            val advice = rec.guidance.advice.first()
            assertEquals(AdviceKind.STATION_NOT_REGISTERED, advice.kind)
            assertEquals(13, advice.stationId)
            assertTrue(!rec.guidance.complete)
            // the model of the other three is as good as without the far station
            val al = assertNotNull(Alignment.of(rec, garland.points))
            assertTrue(al.percentile(rec.leds, 95.0) < 1.5, "seed $seed: p95 ${al.percentile(rec.leds, 95.0)}")
            val three = DefaultReconstructor().compute(Scene.input(150, obs.take(3)))
            assertEquals(three.stats.triangulated, rec.stats.triangulated)

            // a station in between ties the far one in
            val all = DefaultReconstructor().compute(Scene.input(150, obs))
            assertConsistent(all, 5)
            assertTrue(all.stations.take(3).all { it.registered } && all.stations[4].registered, "seed $seed")
            val alAll = assertNotNull(Alignment.of(all, garland.points))
            assertTrue(alAll.percentile(all.leds, 95.0) < 1.5, "seed $seed: p95 ${alAll.percentile(all.leds, 95.0)}")
            if (all.stats.stationsRegistered == 5) bridged++
        }
        assertTrue(bridged >= 8, "the far station joined through the one in between in $bridged of 10 seeds")
    }

    // --- outlier rules ---

    @Test
    fun mirrorImagesInAWindowAreRejected() {
        // a window 0.9 m behind the tree, seven stations on the room side (the prototype's mirror.py)
        // LEDs triangulated on their mirror image / triangulated within 5 cm of the truth / runs with a model
        val bare = IntArray(3)
        val radial = IntArray(3)
        val full = IntArray(3)
        var lostToTheFilter = 0
        for (seed in 1L..20L) {
            val rng = Random(6000 + seed)
            val garland = Scene.garland(150, Shape.CONE, rng, scatter = 0.03)
            val az = DoubleArray(7) { -170.0 + it * 160.0 / 6 }
            val cams = Scene.cameras(Scene.jittered(az, rng, 8.0), rng, distance = 1.8..2.6)
            val obs = Scene.observeWithWindow(garland, cams, rng)
            fun run(tuning: Tuning, counts: IntArray): BooleanArray? {
                val rec = DefaultReconstructor(tuning).compute(Scene.input(150, obs.stations))
                val al = Alignment.of(rec, garland.points) ?: return null
                if (rec.stats.stationsRegistered < 6) return null
                counts[2]++
                val right = BooleanArray(150)
                for (led in rec.leds) {
                    if (!led.status.triangulated) continue
                    val p = al.toTruth(led.position!!)
                    val truth = garland.points[led.index]
                    if (p.distanceTo(Scene.mirrored(truth)) < 0.05 && p.distanceTo(truth) > 0.15) counts[0]++
                    right[led.index] = p.distanceTo(truth) < 0.05
                    if (right[led.index]) counts[1]++
                }
                return right
            }
            val rightBare = run(Tuning(wireRule = false, radialFilter = false), bare)
            val rightRadial = run(Tuning(wireRule = false, radialFilter = true), radial)
            run(Tuning(), full)
            if (rightBare != null && rightRadial != null) lostToTheFilter += (0 until 150).count { rightBare[it] && !rightRadial[it] }
        }
        assertTrue(bare[2] >= 15 && radial[2] >= 15 && full[2] >= 15, "enough runs with a model: ${bare[2]}, ${radial[2]}, ${full[2]}")
        assertTrue(bare[0] >= 8, "without the filters LEDs sit on their mirror images: ${bare[0]}")
        assertTrue(radial[0] <= 1, "the radial filter alone leaves ${radial[0]} of them")
        assertEquals(0, full[0], "with the wire rule as well none is left")
        // and it costs next to nothing: the filter does not eat the garland
        assertTrue(lostToTheFilter <= 0.005 * bare[1], "the radial filter took $lostToTheFilter LEDs that were right, of ${bare[1]}")
    }

    @Test
    fun wireRuleCatchesADepthErrorOfATwoViewLed() {
        // An observation moved along the epipolar line shifts a two-view LED in depth with no reprojection error.
        var caught = 0
        var cases = 0
        for (seed in 1L..10L) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng, scatter = 0.03)
            val cams = Scene.cameras(doubleArrayOf(-15.0, 15.0), rng, distance = 2.2..2.2, height = 1.2..1.2, rollDeg = 0.0)
            val obs = Scene.observe(garland, cams, rng, outliers = 0.0, miss = 0.0).stations
            val shared = obs[0].observations.map { it.led }.filter { led -> obs[1].observations.any { it.led == led } }
            val victim = shared[shared.size / 2]
            // the cameras stand side by side: the epipolar lines are about horizontal
            val moved = obs.mapIndexed { i, s ->
                if (i == 1) s.copy(observations = s.observations.map { if (it.led == victim) it.copy(x = it.x + 60.0) else it }) else s
            }
            val off = DefaultReconstructor(Tuning(wireRule = false)).compute(Scene.input(150, moved))
            val on = DefaultReconstructor().compute(Scene.input(150, moved))
            val alOff = Alignment.of(off, garland.points) ?: continue
            val alOn = Alignment.of(on, garland.points) ?: continue
            if (off.leds[victim].status != LedStatus.TWO_VIEWS || alOff.errorPct[victim] < 5.0) continue
            cases++
            val led = on.leds[victim]
            if (led.status != LedStatus.TWO_VIEWS && (led.position == null || alOn.errorPct[victim] < 5.0)) caught++
            // a caught LED keeps one of its rays
            if (led.status == LedStatus.SINGLE_VIEW) assertEquals(1, led.usedViews)
        }
        assertTrue(cases >= 6, "the shift made a gross two-view LED in $cases of 10 scenes")
        assertTrue(caught >= cases - 1, "the wire rule caught $caught of $cases")
    }

    @Test
    fun ambiguousObservationsJoinOnlyWhenTheyAgree() {
        for (seed in 1L..5L) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val cams = Scene.cameras(Scene.jittered(Scene.ring(8), rng, 5.0), rng)
            val obs = Scene.observe(garland, cams, rng, outliers = 0.0).stations
            // every fifth sighting has a second spot; in half of those the decoder picked the reflection
            val flagged = obs.map { s ->
                s.copy(observations = s.observations.mapIndexed { k, o ->
                    when {
                        k % 10 == 0 -> o.copy(ambiguous = true)
                        k % 10 == 5 -> o.copy(ambiguous = true, x = o.x + 40.0, y = o.y - 25.0)
                        else -> o
                    }
                })
            }
            val rec = DefaultReconstructor().compute(Scene.input(150, flagged))
            assertConsistent(rec, 8)
            assertEquals(8, rec.stats.stationsRegistered, "seed $seed")
            val al = assertNotNull(Alignment.of(rec, garland.points))
            assertTrue(al.percentile(rec.leds, 95.0) < 1.0, "seed $seed: p95 ${al.percentile(rec.leds, 95.0)}")
            // No wrong sighting is used: a LED rests on no more views than it has right sightings.
            val right = IntArray(150)
            var wrong = 0
            var wrongOfTriangulated = 0
            for (s in flagged) for ((k, o) in s.observations.withIndex()) {
                if (k % 10 != 5) {
                    right[o.led]++
                } else {
                    wrong++
                    if (rec.leds[o.led].status.triangulated) wrongOfTriangulated++
                }
            }
            for (led in rec.leds) assertTrue(led.usedViews <= right[led.index], "seed $seed: LED ${led.index} uses ${led.usedViews} views, has ${right[led.index]} right ones")
            // A wrong sighting of a triangulated LED is counted as rejected; one of a LED that has no position
            // from the other sightings was never tried.
            assertTrue(rec.stats.rejectedObservations >= wrongOfTriangulated, "seed $seed: rejected ${rec.stats.rejectedObservations}, wrong ones of triangulated LEDs $wrongOfTriangulated")
            assertTrue(rec.stats.rejectedObservations <= wrong + 10, "seed $seed: rejected ${rec.stats.rejectedObservations}, wrong $wrong")
            val clean = DefaultReconstructor().compute(Scene.input(150, flagged.map { s -> s.copy(observations = s.observations.filter { !it.ambiguous }) }))
            assertTrue(rec.leds.sumOf { it.usedViews } > clean.leds.sumOf { it.usedViews }, "seed $seed: agreeing ambiguous sightings add views")
        }
    }

    @Test
    fun observationsAreCleanedBeforeUse() {
        val rng = Random(7)
        val garland = Scene.garland(150, Shape.CONE, rng)
        val cams = Scene.cameras(Scene.jittered(Scene.ring(8), rng, 5.0), rng)
        val obs = Scene.observe(garland, cams, rng).stations
        val reference = DefaultReconstructor().compute(Scene.input(150, obs))
        // rubbish that must be ignored: indices out of range, non-finite coordinates, and a worse duplicate of
        // every observation placed before and after the good one
        val dirty = obs.map { s ->
            val extra = ArrayList<LedObservation>()
            extra += LedObservation(-1, 10.0, 10.0)
            extra += LedObservation(150, 10.0, 10.0)
            extra += LedObservation(Int.MAX_VALUE, 10.0, 10.0)
            extra += LedObservation(3, Double.NaN, 5.0)
            extra += LedObservation(4, 5.0, Double.POSITIVE_INFINITY)
            for ((k, o) in s.observations.withIndex()) {
                if (k % 2 == 0) extra += o.copy(x = o.x + 80.0, sigmaPx = 5.0)
                extra += o
                if (k % 2 == 1) extra += o.copy(y = o.y - 80.0, sigmaPx = 5.0)
            }
            s.copy(observations = extra)
        }
        val rec = DefaultReconstructor().compute(Scene.input(150, dirty))
        // LEDs 3 and 4 may have lost nothing: the rubbish came on top of their good observations
        assertEquals(reference.leds, rec.leds)
        assertEquals(reference.stats, rec.stats)
    }

    @Test
    fun optionsAreHonoured() {
        val on = run(3, 150, doubleArrayOf(-60.0, -20.0, 20.0, 60.0), outliers = 0.0)
        val off = run(3, 150, doubleArrayOf(-60.0, -20.0, 20.0, 60.0), outliers = 0.0, options = ReconOptions(interpolateUnseen = false))
        assertTrue(on.rec.stats.interpolated > 20)
        assertEquals(0, off.rec.stats.interpolated)
        assertEquals(on.rec.stats.interpolated + on.rec.stats.unknown, off.rec.stats.unknown)
        assertEquals(on.rec.stats.triangulated, off.rec.stats.triangulated)
        assertEquals(on.rec.stats.singleView, off.rec.stats.singleView)
        assertConsistent(off.rec, 4)
        // The interpolated LEDs do not move the frame: with or without them every measured LED is in the same
        // place, up to the scale (the largest |coordinate| of a placed LED is 1, and the far side is wider).
        assertCanonicalBasics(off.rec)
        val k = on.rec.stats.modelHeight / off.rec.stats.modelHeight
        assertTrue(k in 0.5..1.0, "scale ratio $k")
        for (led in off.rec.leds) {
            val p = led.position ?: continue
            val q = assertNotNull(on.rec.leds[led.index].position)
            assertEquals(led.status, on.rec.leds[led.index].status)
            assertTrue(q.distanceTo(p * k) < 1e-9, "LED ${led.index}: $q against ${p * k}")
        }
        for ((a, b) in on.rec.stations.zip(off.rec.stations)) assertEquals(b.azimuthDeg!!, a.azimuthDeg!!, 1e-9)
    }

    @Test
    fun unseenEndsOfTheWireStayUnknown() {
        // the first and the last LEDs are never decoded: there is nothing to interpolate between
        val c = run(2, 150, Scene.ring(8), jitter = 5.0) { stations ->
            stations.map { s -> s.copy(observations = s.observations.filter { it.led in 10..139 }) }
        }
        assertTrue(c.allRegistered)
        for (i in 0 until 10) assertEquals(LedStatus.UNKNOWN, c.rec.leds[i].status, "LED $i")
        for (i in 140 until 150) assertEquals(LedStatus.UNKNOWN, c.rec.leds[i].status, "LED $i")
        assertEquals(130, c.rec.stats.seen)
        assertEquals(20, c.rec.stats.unknown)
    }

    // --- determinism ---

    @Test
    fun sameInputSameOutputAlsoAcrossThreads() {
        val rng = Random(11)
        val garland = Scene.garland(150, Shape.CONE, rng)
        val cams = Scene.cameras(Scene.jittered(Scene.ring(7), rng, 8.0), rng)
        val input = Scene.input(150, Scene.observe(garland, cams, rng).stations)
        val reconstructor = DefaultReconstructor()
        val first = reconstructor.reconstruct(input)
        assertSame(first, reconstructor.reconstruct(input))
        assertSame(first, DefaultReconstructor().reconstruct(input))
        val results = java.util.Collections.synchronizedList(ArrayList<Reconstruction>())
        val threads = List(4) { Thread { repeat(3) { results += reconstructor.reconstruct(input) } } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(12, results.size)
        for (r in results) assertSame(first, r)
    }

    private fun assertSame(a: Reconstruction, b: Reconstruction) {
        assertEquals(a.leds, b.leds)
        assertEquals(a.stations, b.stations)
        assertEquals(a.axis, b.axis)
        assertEquals(a.stats, b.stats)
        assertEquals(a.guidance.advice, b.guidance.advice)
        assertEquals(a.guidance.complete, b.guidance.complete)
        assertEquals(a.guidance.recommendedAzimuthDeg, b.guidance.recommendedAzimuthDeg)
        assertEquals(a.guidance.maxStepDeg, b.guidance.maxStepDeg)
        assertTrue(a.guidance.sectorCoverage.contentEquals(b.guidance.sectorCoverage))
    }
}

package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.ReconOptions
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.util.Random
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Stations shot with [CaptureMethod.TURN_OBJECT]: the phone on a tripod, the garland turned on a turntable
 * between stations ([Scene.turntable]). To the reconstruction this is a camera going round the garland; what
 * differs is the "up" of the stations and the geometry of the views (one height, one distance, no roll).
 */
class TurnedObjectTest {

    private fun List<StationCapture>.turned(): List<StationCapture> =
        map { it.copy(meta = it.meta.copy(method = CaptureMethod.TURN_OBJECT)) }

    /** The angle between +Z of the model and the axis of the garland (the axis of the turntable), degrees. */
    private fun upOffDeg(alignment: Alignment): Double =
        Math.toDegrees(acos((alignment.rotation * Vec3.Z).z.coerceIn(-1.0, 1.0)))

    /**
     * A turntable 3 degrees off the vertical puts the "up" of the stations on a cone of 3 degrees about its axis:
     * 6 degrees between stations on opposite sides, more than a phone carried round the garland may show, and
     * nothing wrong with the model. Measured, ten seeds: spread 5.9..6.4 degrees, p95 of the error 0.17..0.23 %
     * of the height and the same to 0.001 % as on a level turntable, +Z 0.02..0.11 degrees off the axis.
     */
    @Test
    fun tiltedTurntableIsNoReasonToDistrustTheModel() {
        for (seed in 1L..10L) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val azimuths = Scene.jittered(Scene.ring(8), rng, 5.0)
            val cams = Scene.turntable(azimuths, rng, tiltDeg = 3.0, aimSigma = 0.05, rollDeg = 1.0)
            val obs = Scene.observe(garland, cams, rng, outliers = 0.01, miss = 0.02).stations
            // the same views on a level turntable: "up" is the axis
            val level = obs.mapIndexed { i, s -> s.copy(upInCamera = cams[i].pose.r * Vec3.Z) }.turned()

            val tilted = DefaultReconstructor().compute(Scene.input(150, obs.turned()))
            val flat = DefaultReconstructor().compute(Scene.input(150, level))
            assertEquals(8, tilted.stats.stationsRegistered, "seed $seed")
            assertEquals(8, flat.stats.stationsRegistered, "seed $seed")
            val al = Alignment.of(tilted, garland.points)!!
            val p95 = al.percentile(tilted.leds, 95.0)
            val p95Flat = Alignment.of(flat, garland.points)!!.percentile(flat.leds, 95.0)
            // the bundle adjustment has no gravity term: the tilt costs nothing
            assertTrue(p95 < 1.0, "seed $seed: p95 $p95 % of the height")
            assertTrue(abs(p95 - p95Flat) < 0.05, "seed $seed: p95 $p95 %, on a level turntable $p95Flat %")
            assertEquals(flat.stats.focalPx, tilted.stats.focalPx, 0.005 * Scene.FOCAL, "seed $seed")
            // +Z is the axis of the turntable, which the garland stands on, not the true vertical 3 degrees off it
            assertTrue(upOffDeg(al) < 0.5, "seed $seed: +Z is ${upOffDeg(al)} degrees off the axis")
            assertTrue(tilted.stats.gravitySpreadDeg in 5.5..7.0, "seed $seed: spread ${tilted.stats.gravitySpreadDeg}")
            assertTrue(flat.stats.gravitySpreadDeg < 1.0, "seed $seed: level, spread ${flat.stats.gravitySpreadDeg}")
            assertEquals(emptyList(), tilted.stats.warnings, "seed $seed")
            assertTrue(tilted.stats.reliable)
            assertEquals(emptyList(), flat.stats.warnings, "seed $seed")

            // the same spread from a phone carried round the garland is a problem
            val walked = DefaultReconstructor().compute(Scene.input(150, obs))
            assertEquals(listOf(ReconWarning.GRAVITY_INCONSISTENT), walked.stats.warnings, "seed $seed")
            // one turned station among them is enough for the looser limit
            val mixed = DefaultReconstructor().compute(Scene.input(150, obs.take(1).turned() + obs.drop(1)))
            assertEquals(emptyList(), mixed.stats.warnings, "seed $seed")
        }
        // the looser limit is still a limit: 6 degrees of tilt give 12 degrees of spread
        for (seed in 1L..3L) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val cams = Scene.turntable(Scene.jittered(Scene.ring(8), rng, 5.0), rng, tiltDeg = 6.0)
            val obs = Scene.observe(garland, cams, rng, outliers = 0.01, miss = 0.02).stations.turned()
            val rec = DefaultReconstructor().compute(Scene.input(150, obs))
            assertEquals(8, rec.stats.stationsRegistered, "seed $seed")
            val spread = rec.stats.gravitySpreadDeg
            assertTrue(spread > Finish.MAX_GRAVITY_SPREAD_TURNED_DEG, "seed $seed: spread $spread")
            assertTrue(ReconWarning.GRAVITY_INCONSISTENT in rec.stats.warnings, "seed $seed: ${rec.stats.warnings}")
        }
    }

    /**
     * A tripod and a level turntable put every view at one height and one distance, without roll: does the
     * shared focal length still come out, and the shape as well as from a hand-held ring? It does. Measured here
     * (ten seeds, the focal length 10 % off at the start either way, the default scene of 1 px noise and 3 %
     * outliers), |f / f_true - 1| at most: ring of 8, hand-held 0.009, orbit 0.007, orbit at mid height 0.006;
     * arc of 4 over 120 degrees, hand-held 0.015, orbit 0.022. Median p95 of the error, % of the height: ring
     * 0.23, 0.21, 0.21; arc 0.32, 0.28. At mid height all optical axes lie in one plane through the middle of
     * the garland, the most symmetric orbit there is. Twenty seeds of rings of 6 and 12 and arcs of 3 and 5
     * stations showed the same: the focal length of an orbit as close as that of a hand-held capture (the worst,
     * an arc of 3 over 80 degrees: at most 0.039 off against 0.034), the shape as good or better.
     */
    @Test
    fun planarOrbitRefinesTheFocalLengthAsWellAsAHandHeldRing() {
        val ring = Scene.ring(8)
        val arc = doubleArrayOf(-60.0, -20.0, 20.0, 60.0)
        val handHeld = { rng: Random, az: DoubleArray -> Scene.cameras(az, rng) }
        val orbit = { rng: Random, az: DoubleArray -> Scene.turntable(az, rng) }
        val orbitMid = { rng: Random, az: DoubleArray -> Scene.turntable(az, rng, height = Scene.H / 2) }
        val cases = listOf(
            Triple("hand-held ring", ring, handHeld),
            Triple("orbit ring", ring, orbit),
            Triple("orbit ring at mid height", ring, orbitMid),
            Triple("hand-held arc", arc, handHeld),
            Triple("orbit arc", arc, orbit),
        )
        val p95 = HashMap<String, ArrayList<Double>>()
        for (factor in doubleArrayOf(0.9, 1.1)) for (seed in 1L..10L) for ((name, azimuths, cameras) in cases) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val cams = cameras(rng, Scene.jittered(azimuths, rng, 5.0))
            val obs = Scene.observe(garland, cams, rng).stations
            val stations = if (cameras === handHeld) obs else obs.turned()
            val rec = DefaultReconstructor().compute(
                Scene.input(150, stations, Scene.FOCAL * factor, ReconOptions(refineFocal = true)),
            )
            val what = "$name, seed $seed, focal x$factor"
            assertEquals(azimuths.size, rec.stats.stationsRegistered, what)
            val focal = rec.stats.focalPx / Scene.FOCAL - 1.0
            assertTrue(abs(focal) < if (azimuths === ring) 0.02 else 0.04, "$what: focal off by $focal")
            val error = Alignment.of(rec, garland.points)!!.percentile(rec.leds, 95.0)
            assertTrue(error < 1.0, "$what: p95 $error % of the height")
            assertEquals(emptyList(), rec.stats.warnings, what)
            p95.getOrPut(name) { ArrayList() } += error
        }
        val median = p95.mapValues { it.value.toDoubleArray().median() }
        for (name in listOf("orbit ring", "orbit ring at mid height")) {
            assertTrue(median.getValue(name) < 1.25 * median.getValue("hand-held ring"), "$name: $median")
        }
        assertTrue(median.getValue("orbit arc") < 1.25 * median.getValue("hand-held arc"), "$median")
    }

    /**
     * The user follows the advice from the first station on: turns the object by the angle the app shows (rounded
     * to 5 degrees) give or take 5 degrees by eye, shoots, and reads the next advice. The cable from the
     * controller turns with the object, so the net turn from the start must stay within half a turn. The advice
     * sends the object no farther than [GuidanceBuilder.MAX_NET_TURN_DEG] = 160 degrees either way and counts from
     * where the model puts the latest station, so the errors do not add up: the user adds up to 7.5 degrees, the
     * model is a few degrees off, and 180 leaves room for both. Measured, seeds 1..6: out to 142..163 degrees,
     * back past the start in one turn of 175..195 degrees, on to -116..-134, complete after 10 stations. Walking
     * round the garland, the advice leads on round the circle (the old guidance did the same to a turned object):
     * 254..282 degrees at the end, complete after 9 or 10 stations.
     */
    @Test
    fun followingTheAdviceKeepsTheObjectWithinHalfATurn() {
        for (seed in 1L..6L) {
            val (path, rec) = follow(seed, CaptureMethod.TURN_OBJECT)
            val what = "seed $seed, path ${path.map { it.roundToInt() }}"
            assertTrue(path.all { abs(it) <= 180.0 }, "$what: the object went more than half a turn round")
            // both sides of the start were seen: the advice turned the object back past it
            assertTrue(path.min() < -90.0 && path.max() > 90.0, what)
            assertTrue(rec.guidance.complete, "$what: not complete")
            assertEquals(path.size, rec.stats.stationsRegistered, what)
            assertEquals(emptyList(), rec.stats.warnings, what)

            // the short way round, which a walk takes: on round the circle
            val (walked, _) = follow(seed, CaptureMethod.WALK_AROUND)
            assertTrue(walked.max() > 240.0, "seed $seed, walked ${walked.map { it.roundToInt() }}")
        }
    }

    /**
     * Stations shot by [method] one after the other where the advice says, from the first one on, by one phone on
     * a tripod (the scene is the same either way). The angle is the one the app shows, rounded to 5 degrees, give
     * or take 5 degrees by eye. Returns the net turn of every station from the first one (positive = the camera
     * to the right round the garland, the object clockwise seen from above) and the last model: complete, or of
     * 16 stations.
     */
    private fun follow(seed: Long, method: CaptureMethod): Pair<List<Double>, Reconstruction> {
        val rng = Random(seed)
        val garland = Scene.garland(150, Shape.CONE, rng)
        val front = 360.0 * rng.nextDouble()
        val stations = ArrayList<StationCapture>()
        var turn = 0.0
        val path = ArrayList<Double>()
        while (true) {
            path += turn
            // the same draws give the same phone for every station
            val cam = Scene.turntable(doubleArrayOf(front + turn), Random(seed + 100)).single()
            val shot = Scene.observe(garland, listOf(cam), rng, outliers = 0.01, miss = 0.02).stations.single()
            stations += shot.copy(id = stations.size, meta = shot.meta.copy(method = method))
            val rec = DefaultReconstructor().compute(Scene.input(150, stations))
            if (rec.guidance.complete || stations.size == 16) return path to rec
            val next = rec.guidance.advice.firstOrNull {
                it.kind == AdviceKind.SHOOT_SECOND_STATION || it.kind == AdviceKind.MOVE_AROUND
            }
            val degrees = assertNotNull(next, "seed $seed, $method, path $path: ${rec.guidance.advice}").degrees
            turn += sign(degrees) * 5.0 * floor(abs(degrees) / 5.0 + 0.5) + 5.0 * (2.0 * rng.nextDouble() - 1.0)
        }
    }

    /**
     * Stations a step apart from the start to half a turn clockwise (the camera to the right round the garland):
     * the gap is the other half. Walking, the way on is the short step past the latest station. Turning the
     * object on that way would twist the cable by more than half a turn: the advice turns it back past the start
     * instead, more than half a turn the other way, to the gap next to the first station.
     */
    @Test
    fun pastHalfATurnTheObjectIsTurnedBackPastTheStart() {
        for (seed in 1L..5L) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val front = 360.0 * rng.nextDouble()
            val cams = Scene.turntable(DoubleArray(7) { front + 30.0 * it }, rng)
            val obs = Scene.observe(garland, cams, rng, outliers = 0.01, miss = 0.02).stations
            val what = "seed $seed"

            val turned = DefaultReconstructor().compute(Scene.input(150, obs.turned()))
            assertEquals(7, turned.stats.stationsRegistered, what)
            val back = assertNotNull(turned.guidance.advice.firstOrNull { it.kind == AdviceKind.MOVE_AROUND }, what)
            assertEquals(obs.last().id, back.stationId, "$what: the angle is counted from the latest station")
            assertTrue(back.degrees < -180.0, "$what: ${back.degrees} degrees")
            // the target is on the other side of the start, within the limit, and the angle leads there from 180
            val target = Frames.wrapDeg(assertNotNull(turned.guidance.recommendedAzimuthDeg) + 90.0)
            assertTrue(target < 0.0 && target >= -GuidanceBuilder.MAX_NET_TURN_DEG, "$what: target $target")
            assertEquals(target, 180.0 + back.degrees, 5.0, what)

            // the same views walked to: the short step on, as before
            val walked = DefaultReconstructor().compute(Scene.input(150, obs))
            assertEquals(7, walked.stats.stationsRegistered, what)
            val on = assertNotNull(walked.guidance.advice.firstOrNull { it.kind == AdviceKind.MOVE_AROUND }, what)
            assertTrue(on.degrees in 15.0..45.0, "$what, walking: ${on.degrees} degrees")
        }
    }

    /**
     * The model knows where a station is round the garland, not how often the object went round to get there. A
     * station more than 170 degrees (GuidanceBuilder.SEAM_DEG) from the start, where the user went on their own, is
     * on the side the station before it was on: 185 degrees after 150, not -175. The advice then turns the object
     * back, never on.
     */
    @Test
    fun aStationPastTheLimitIsOnTheSideItWasReachedFrom() {
        for (seed in 1L..5L) for (sense in doubleArrayOf(1.0, -1.0)) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val front = 360.0 * rng.nextDouble()
            val nets = doubleArrayOf(0.0, 30.0, 60.0, 90.0, 120.0, 150.0, 185.0)
            val cams = Scene.turntable(DoubleArray(nets.size) { front + sense * nets[it] }, rng)
            val obs = Scene.observe(garland, cams, rng, outliers = 0.01, miss = 0.02).stations.turned()
            val rec = DefaultReconstructor().compute(Scene.input(150, obs))
            val what = "seed $seed, ${if (sense > 0) "clockwise" else "anticlockwise"}"
            assertEquals(nets.size, rec.stats.stationsRegistered, what)
            val latest = Frames.wrapDeg(rec.stations.last().azimuthDeg!! + 90.0)
            assertTrue(sense * latest in -180.0..-170.0, "$what: the latest station is at $latest")
            val move = assertNotNull(rec.guidance.advice.firstOrNull { it.kind == AdviceKind.MOVE_AROUND }, what)
            assertTrue(sense * move.degrees < 0.0, "$what: ${move.degrees} degrees")
            assertTrue(abs(185.0 * sense + move.degrees) <= 180.0, "$what: ${move.degrees} degrees")
        }
    }

    /**
     * The advice stops at [GuidanceBuilder.MAX_NET_TURN_DEG] = 160 degrees, and the long way back past the start
     * may overshoot it by the user's few degrees and the model's few. 165 degrees, reached from -150 or -120 by
     * turning the object the long way clockwise, is on its own side, not 195 degrees on past -180: only a station
     * beyond 170 is taken as gone on past 180. The next advice turns the object back, within half a turn of the
     * start. Measured, seeds 1..5 both ways: the latest station at 164.6..165.4 degrees; with every station shot
     * the map is complete and seldom gains from one more (3 of 10), with 120 or -150 left out it is advised in 19
     * of 20: back by 25..35 degrees, or the long way by 265..315 to a gap on the other side of the start.
     */
    @Test
    fun anOvershootOnTheLongWayBackKeepsItsSide() {
        val sessions = listOf(
            doubleArrayOf(0.0, 30.0, 60.0, 90.0, 120.0, -30.0, -60.0, -90.0, -120.0, -150.0, 165.0),
            doubleArrayOf(0.0, 30.0, 60.0, 90.0, -30.0, -60.0, -90.0, -120.0, -150.0, 165.0),
            doubleArrayOf(0.0, 30.0, 60.0, 90.0, 120.0, -30.0, -60.0, -90.0, -120.0, 165.0),
        )
        var advised = 0
        for (nets in sessions) for (seed in 1L..5L) for (sense in doubleArrayOf(1.0, -1.0)) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val front = 360.0 * rng.nextDouble()
            val cams = Scene.turntable(DoubleArray(nets.size) { front + sense * nets[it] }, rng)
            val obs = Scene.observe(garland, cams, rng, outliers = 0.01, miss = 0.02).stations.turned()
            val rec = DefaultReconstructor().compute(Scene.input(150, obs))
            val session = nets.map { it.roundToInt() }
            val what = "$session, seed $seed, ${if (sense > 0) "clockwise" else "anticlockwise"}"
            assertEquals(nets.size, rec.stats.stationsRegistered, what)
            val latest = Frames.wrapDeg(rec.stations.last().azimuthDeg!! + 90.0)
            assertTrue(sense * latest in 160.0..170.0, "$what: the latest station is at $latest")
            // a complete map gains nothing from one more station as often as not: then there is no angle
            val next = rec.guidance.advice.firstOrNull {
                (it.kind == AdviceKind.MOVE_AROUND || it.kind == AdviceKind.IMPROVE_ACCURACY) && !it.degrees.isNaN()
            } ?: continue
            advised++
            assertTrue(sense * next.degrees < 0.0, "$what: ${next.degrees} degrees")
            assertTrue(abs(165.0 * sense + next.degrees) <= 180.0, "$what: ${next.degrees} degrees")
        }
        assertTrue(advised >= 20, "an angle advised $advised times of 30")
    }

    /**
     * Stations walked to between turned ones carry the phone round the garland and leave the object, and the
     * cable, as they were. The object turned to +90 degrees, the phone carried 120 degrees the other way round for
     * two walked stations, the tripod set up where the last of them stood, a station shot from there and then
     * turned where the advice says (as [follow] does): the object, the sum of its turns, stays within half a turn
     * of where it stood at the start. Measured, seeds 1..6 both ways: from 90 degrees the long way back to
     * -108..-124 and on towards the start, complete after 11 or 12 stations. Counted from the first turned station
     * as if the phone had not moved, the first advice took the object on to 242 degrees.
     */
    @Test
    fun walkedStationsMoveThePhoneAndNotTheObject() {
        for (seed in 1L..6L) for (sense in doubleArrayOf(1.0, -1.0)) {
            val rng = Random(seed)
            val garland = Scene.garland(150, Shape.CONE, rng)
            val front = 360.0 * rng.nextDouble()
            val stations = ArrayList<StationCapture>()
            // the sum of the turns of the object, and how far the phone was carried; positive = the camera to the right
            var objectTurn = 0.0
            var phone = 0.0
            fun shoot(method: CaptureMethod): Reconstruction {
                val azimuth = doubleArrayOf(front + phone + objectTurn)
                val cam = if (method == CaptureMethod.TURN_OBJECT) {
                    // the same draws give the same phone on the tripod every time
                    Scene.turntable(azimuth, Random(seed + 100)).single()
                } else {
                    Scene.cameras(azimuth, rng).single()
                }
                val shot = Scene.observe(garland, listOf(cam), rng, outliers = 0.01, miss = 0.02).stations.single()
                stations += shot.copy(id = stations.size, meta = shot.meta.copy(method = method))
                return DefaultReconstructor().compute(Scene.input(150, stations))
            }
            for (t in 0..3) {
                objectTurn = sense * 30.0 * t
                shoot(CaptureMethod.TURN_OBJECT)
            }
            for (w in 1..2) {
                phone = -sense * 60.0 * w
                shoot(CaptureMethod.WALK_AROUND)
            }
            // the tripod where the last walked station stood, the object as it was
            var rec = shoot(CaptureMethod.TURN_OBJECT)
            val path = arrayListOf(objectTurn)
            val way = if (sense > 0) "clockwise" else "anticlockwise"
            val what = { "seed $seed, $way, object ${path.map { it.roundToInt() }}" }
            while (!rec.guidance.complete && stations.size < 16) {
                val next = assertNotNull(rec.guidance.advice.firstOrNull { it.kind == AdviceKind.MOVE_AROUND }, what())
                val degrees = next.degrees
                objectTurn += sign(degrees) * 5.0 * floor(abs(degrees) / 5.0 + 0.5) +
                    5.0 * (2.0 * rng.nextDouble() - 1.0)
                path += objectTurn
                assertTrue(abs(objectTurn) <= 180.0, "${what()}: the object went more than half a turn round")
                rec = shoot(CaptureMethod.TURN_OBJECT)
            }
            assertTrue(rec.guidance.complete, "${what()}: not complete")
            assertEquals(stations.size, rec.stats.stationsRegistered, what())
            assertEquals(emptyList(), rec.stats.warnings, what())
        }
    }
}

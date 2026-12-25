package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.math.Vec2
import io.github.vasilpahomov.lianamapper.base.model.DecodeOptions
import io.github.vasilpahomov.lianamapper.base.model.FrameFeedback
import io.github.vasilpahomov.lianamapper.base.model.FrameRole
import io.github.vasilpahomov.lianamapper.base.model.FrameVerdict
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.SimOptions
import io.github.vasilpahomov.lianamapper.base.model.SimShape
import io.github.vasilpahomov.lianamapper.base.model.StationDecodeResult
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The decoder on the simulated garland. The truth is the simulator's own projection of every LED into the
 * reference frame of the station (the hand shake of that frame included).
 */
class StationDecoderTest {

    private fun report(tag: String, run: StationRun): Score {
        val score = run.score()
        val d = run.result.diagnostics
        println(
            "decode $tag: $score frames=${run.framesTaken} retries=${run.retries} spots=${d.peaksInReference} " +
                "drift=${"%.1f".format(d.driftPx)} maxShift=${"%.1f".format(d.maxShiftPx)} residual=${"%.2f".format(d.registrationResidualPx)} " +
                "invalid=${"%.2f".format(d.invalidShare)} both=${"%.2f".format(d.worstBothLitShare)} neither=${"%.2f".format(d.worstNeitherLitShare)} " +
                "clipped=${"%.2f".format(d.clippedPeakShare)} medianPeak=${"%.2f".format(d.medianPeak)} core=${"%.2f".format(d.medianCoreRadiusPx)} " +
                "ambiguous=${d.ambiguousLeds} ${d.problems}",
        )
        return score
    }

    /** The three garlands of the accuracy tests; the last one is dense: neighbouring spots a few pixels apart. */
    private fun options(leds: Int): SimOptions = when (leds) {
        600 -> SimOptions(ledCount = 600, width = 640, height = 480, focalPx = 500.0)
        else -> SimOptions(ledCount = leds)
    }

    @Test
    fun `decodes 50, 200 and 600 LEDs with a hand shake of 0, 2 and 5 px per frame`() {
        for (leds in listOf(50, 200, 600)) {
            for (shake in listOf(0.0, 2.0, 5.0)) {
                for (seed in 1L..3L) {
                    val sim = garland(options(leds).copy(handShakePx = shake, seed = seed))
                    val station = sim.station(-90.0 + 70.0 * seed)
                    val level = settledLevel(sim, station)
                    val run = StationRun(sim, station, level).run()
                    val tag = "N=$leds shake=$shake seed=$seed level=$level spacing=${"%.1f".format(medianNeighbourDistance(sim, station))}px"
                    val score = report(tag, run)
                    assertFalse(run.aborted, tag)
                    assertEquals(0, score.wrong, "$tag: wrong identifications")
                    assertTrue(score.decodedVisible >= 0.9 * score.visible, "$tag: ${score.decodedVisible} of ${score.visible} visible LEDs")
                    assertTrue(score.medianErrorPx < 0.3, "$tag: median error ${score.medianErrorPx}")
                    val d = run.result.diagnostics
                    assertTrue(d.usable, "$tag: ${d.problems}")
                    assertEquals(emptyList(), d.problems, tag)
                    assertEquals(run.result.observations.size, d.ledsDecoded)
                    assertEquals(0.0, d.clippedPeakShare, 0.1)
                    assertTrue(d.medianPeak in 0.25..0.70, "$tag: median peak ${d.medianPeak}")
                    assertEquals(12.0, d.backgroundLevel, 1.0)
                    assertTrue(d.medianCoreRadiusPx in 1.0..2.5, "$tag: core ${d.medianCoreRadiusPx}")
                    assertTrue(d.registrationResidualPx < 0.5, "$tag: residual ${d.registrationResidualPx}")
                    if (shake == 0.0) {
                        assertTrue(d.driftPx < 0.2 && d.maxShiftPx < 0.2, "$tag: drift ${d.driftPx}, shift ${d.maxShiftPx}")
                    } else {
                        // the decoder followed the hand: what it reports is what the simulator did
                        val moved = medianMotion(sim, station, run.referenceFrame, run.framesTaken - 1)
                        assertEquals(moved, d.driftPx, 0.5, "$tag: drift")
                        val farthest = (run.referenceFrame until run.framesTaken)
                            .filter { run.feedback[it].verdict == FrameVerdict.ACCEPTED }
                            .maxOf { centroidMotion(sim, station, run.referenceFrame, it) }
                        assertEquals(farthest, d.maxShiftPx, 0.5, "$tag: largest shift")
                    }
                    var offSpot = 0
                    val others = (0 until sim.ledCount).filter { sim.visible(it, station) }
                        .associateWith { sim.imagePosition(it, station, run.referenceFrame)!! }
                    for (o in run.result.observations) {
                        // a compact unsaturated spot; a LED on the shoulder of a neighbour claims less
                        assertTrue(o.sigmaPx in 0.3..3.0, "$tag: sigma ${o.sigmaPx} of an unsaturated spot")
                        if (o.sigmaPx > 0.6) {
                            offSpot++
                            // only where neighbouring spots run into each other: the LED has no spot of its own
                            // because another one is a few pixels away (two LEDs at different depths can come
                            // that close in the picture of any garland). The spots are 1.3 px wide, smoothed
                            // with 1 px: beyond some 5 sigmas they no longer touch.
                            val at = sim.imagePosition(o.led, station, run.referenceFrame)!!
                            val neighbour = others.filterKeys { it != o.led }.values.minOf { it.distanceTo(at) }
                            assertTrue(neighbour < 8.0, "$tag: LED ${o.led} claims ${o.sigmaPx} px, its nearest neighbour is $neighbour px away")
                        }
                        assertTrue(o.peak > 0.02 && o.peak < 1.0, "$tag: peak ${o.peak}")
                        assertTrue(o.areaPx >= 1)
                        assertFalse(o.ambiguous)
                    }
                    assertTrue(score.medianSigmaPx in 0.3..0.5, "$tag: median sigma ${score.medianSigmaPx}")
                    // on the dense garland a dimmer LED a few pixels from a brighter one is a shoulder of it, not a
                    // maximum of its own: 23 to 26 % of the decoded LEDs were measured so
                    println("decode $tag: $offSpot of ${score.decoded} decoded LEDs have no spot of their own")
                    assertTrue(offSpot <= (if (leds == 600) 0.3 else 0.05) * score.decoded, "$tag: $offSpot LEDs off their spots")
                    assertTrue(score.beyondThreeSigma <= 0.01 * score.decoded, "$tag: ${score.beyondThreeSigma} errors beyond 3 sigma")
                    assertEquals(run.result.observations.map { it.led }.distinct().size, run.result.observations.size)
                }
            }
        }
    }

    @Test
    fun `the dense garland really is dense`() {
        val sim = garland(options(600))
        val spacing = medianNeighbourDistance(sim, sim.station(-20.0))
        println("decode: neighbouring spots of the dense garland are ${"%.1f".format(spacing)} px apart (median)")
        assertTrue(spacing in 3.0..8.0, "spacing $spacing")
    }

    @Test
    fun `decodes the other shapes and the longest garland`() {
        for ((tag, options, azimuth) in listOf(
            Triple("column", SimOptions(ledCount = 200, shape = SimShape.CYLINDER_HELIX, handShakePx = 2.0), 130.0),
            Triple("curtain", SimOptions(ledCount = 200, shape = SimShape.PLANE_ZIGZAG, handShakePx = 5.0), -75.0),
            Triple("curtain 600", SimOptions(ledCount = 600, shape = SimShape.PLANE_ZIGZAG, handShakePx = 8.0), -100.0),
            Triple("tree 1024", SimOptions(ledCount = 1024, handShakePx = 3.0), 10.0),
        )) {
            val sim = garland(options)
            val station = sim.station(azimuth)
            val run = StationRun(sim, station, settledLevel(sim, station)).run()
            val score = report(tag, run)
            assertFalse(run.aborted, tag)
            assertEquals(0, score.wrong, tag)
            assertTrue(score.decodedVisible >= 0.9 * score.visible, "$tag: ${score.decodedVisible} of ${score.visible}")
            assertTrue(score.medianErrorPx < 0.3, tag)
            assertEquals(CodingPlan(options.ledCount).frameCount, run.framesTaken - run.retries)
        }
    }

    @Test
    fun `decodes the image model of the review, uneven LEDs with a glow beside them`() {
        for (leds in listOf(200, 600)) {
            for (shake in listOf(0.0, 2.0, 5.0)) {
                for (seed in 1L..3L) {
                    val sim = roughGarland(options(leds).copy(handShakePx = shake, seed = seed))
                    val station = sim.station(-90.0 + 70.0 * seed)
                    val level = settledLevel(sim, station)
                    val tag = "uneven LEDs with glow, N=$leds shake=$shake seed=$seed level=$level"
                    val run = StationRun(sim, station, level).run()
                    val score = report(tag, run)
                    assertFalse(run.aborted, tag)
                    assertEquals(0, score.wrong, "$tag: wrong identifications")
                    // on the dense garland the faint LEDs between two bright neighbours are lost
                    assertTrue(score.decodedVisible >= (if (leds == 600) 0.85 else 0.95) * score.visible, "$tag: ${score.decodedVisible} of ${score.visible}")
                    assertTrue(score.medianErrorPx < 0.3, "$tag: median error ${score.medianErrorPx}")
                    assertTrue(score.beyondThreeSigma <= 0.02 * score.decoded + 1, "$tag: ${score.beyondThreeSigma} errors beyond 3 sigma")
                    assertTrue(run.result.diagnostics.usable, "$tag: ${run.result.diagnostics.problems}")
                    assertFalse(StationProblem.OVEREXPOSED in run.result.diagnostics.problems, tag)

                    // the same five times too bright: the bright half of the LEDs clips, the glow is at a tenth
                    // of the full scale
                    val bright = StationRun(sim, station, 5 * level).run()
                    val brightScore = report("$tag, at 5x the level", bright)
                    assertFalse(bright.aborted, tag)
                    assertTrue(brightScore.wrong <= 1, "$tag at 5x: ${brightScore.wrong} wrong identifications")
                    assertTrue(brightScore.decodedVisible >= 0.8 * brightScore.visible, "$tag at 5x: ${brightScore.decodedVisible} of ${brightScore.visible}")
                    assertTrue(brightScore.medianErrorPx < 0.3, "$tag at 5x: median error ${brightScore.medianErrorPx}")
                    assertTrue(StationProblem.OVEREXPOSED in bright.result.diagnostics.problems, "$tag at 5x: ${bright.result.diagnostics.problems}")
                }
            }
        }
    }

    @Test
    fun `a short garland decodes with a spot or two in a frame`() {
        for (leds in listOf(8, 12, 20)) {
            for (shape in listOf(SimShape.CONE_HELIX, SimShape.PLANE_ZIGZAG)) {
                for (seed in 1L..3L) {
                    val sim = garland(SimOptions(ledCount = leds, shape = shape, handShakePx = 4.0, seed = seed))
                    val station = sim.station(if (shape == SimShape.PLANE_ZIGZAG) -80.0 else 100.0 * seed)
                    val run = StationRun(sim, station, settledLevel(sim, station), DecodeOptions(minLeds = 3)).run()
                    val tag = "N=$leds $shape seed=$seed"
                    val score = report(tag, run)
                    assertFalse(run.aborted, tag)
                    assertEquals(0, run.retries, tag)
                    assertEquals(0, score.wrong, tag)
                    assertEquals(score.visible, score.decoded, tag)
                    assertTrue(score.medianErrorPx < 0.3, tag)
                    assertEquals(emptyList(), run.result.diagnostics.problems, tag)
                }
            }
        }
        // what the default options make of five LEDs: decoded, and too few to use
        val sim = garland(SimOptions(ledCount = 12, handShakePx = 4.0))
        val few = StationRun(sim, sim.station(100.0), 8).run()
        assertEquals(listOf(StationProblem.TOO_FEW_LEDS), few.result.diagnostics.problems)
        assertTrue(few.result.observations.size in 3..7)
    }

    @Test
    fun `five times too bright still decodes, is reported and gets a larger sigma`() {
        for (leds in listOf(200, 600)) {
            val sim = garland(options(leds).copy(handShakePx = 2.0))
            val station = sim.station(-50.0)
            val level = settledLevel(sim, station)
            val normal = StationRun(sim, station, level).run()
            val bright = StationRun(sim, station, 5 * level).run()
            val score = report("N=$leds at 5x the level (${5 * level})", bright)
            assertFalse(bright.aborted)
            assertTrue(score.wrong <= 1, "wrong identifications: ${score.wrong}")
            assertTrue(score.decodedVisible >= 0.9 * score.visible, "${score.decodedVisible} of ${score.visible}")
            val d = bright.result.diagnostics
            assertTrue(StationProblem.OVEREXPOSED in d.problems, "${d.problems}")
            assertTrue(d.usable)
            assertTrue(d.clippedPeakShare > 0.9, "clipped ${d.clippedPeakShare}")
            assertEquals(1.0, d.medianPeak, 1e-9)
            assertTrue(score.medianSigmaPx >= 2 * normal.score().medianSigmaPx, "sigma ${score.medianSigmaPx} against ${normal.score().medianSigmaPx}")
            assertTrue(bright.result.observations.all { it.sigmaPx >= 1.0 || it.peak < 1.0 })
            assertTrue(d.medianCoreRadiusPx > normal.result.diagnostics.medianCoreRadiusPx)
            assertFalse(StationProblem.OVEREXPOSED in normal.result.diagnostics.problems)
        }
    }

    @Test
    fun `a stale frame is answered with RETRY and the station still decodes`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 2.0))
        val station = sim.station(-50.0)
        val clean = StationRun(sim, station, 8).run().score()
        // the first ALL, the first pattern, complements, patterns and the closing ALL
        for (stale in listOf(setOf(1), setOf(2), setOf(3), setOf(6), setOf(7), setOf(17), setOf(18), setOf(2, 3, 8, 13, 18))) {
            val run = StationRun(sim, station, 8, staleAt = stale).run()
            val score = report("stale at $stale", run)
            assertFalse(run.aborted, "stale at $stale")
            assertEquals(stale.size, run.retries, "stale at $stale")
            assertEquals(stale.size, run.result.diagnostics.retriedFrames)
            assertEquals(19 + stale.size, run.framesTaken)
            assertEquals(0, score.wrong)
            assertEquals(clean.decoded, score.decoded, "stale at $stale")
            assertTrue(score.medianErrorPx < 0.3)
            assertEquals(emptyList(), run.result.diagnostics.problems)
            // the rejected pairs leave no trace in the diagnostics of the station
            assertTrue(run.result.diagnostics.worstBothLitShare < 0.05 && run.result.diagnostics.worstNeitherLitShare < 0.05)
        }
    }

    @Test
    fun `a camera that is always one frame late costs a frame per pattern, nothing else`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 2.0))
        val station = sim.station(-50.0)
        val run = StationRun(sim, station, 8, staleAt = (1..18).toSet()).run()
        val score = report("every first frame stale", run)
        assertFalse(run.aborted)
        assertEquals(18, run.retries)
        assertEquals(0, score.wrong)
        assertTrue(score.decodedVisible >= 0.9 * score.visible)
    }

    @Test
    fun `frames that stay stale end the station with FRAME_TIMING`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 2.0))
        val station = sim.station(-50.0)
        // the first pattern, a complement, a later pattern, the closing ALL: stale for longer than the retries last
        // (with a complement, together with those of its pattern, which is taken again after two failures)
        for (position in listOf(2, 3, 6, 18)) {
            val run = StationRun(sim, station, 8, staleAt = setOf(position), staleFrames = 8).run()
            report("stale for 8 frames at $position", run)
            assertTrue(run.aborted, "position $position")
            assertEquals(listOf(StationProblem.FRAME_TIMING), run.result.diagnostics.problems, "position $position")
            assertTrue(run.result.observations.isEmpty())
            assertFalse(run.result.diagnostics.usable)
        }
    }

    @Test
    fun `a dark frame that still shows the garland lit ends the station with FRAME_TIMING`() {
        for (background in listOf(12, 100)) for (shake in listOf(0.0, 2.0)) for (flicker in listOf(0.0, 0.08)) for (window in listOf(false, true)) {
            val sim = garland(SimOptions(ledCount = 200, handShakePx = shake, flicker = flicker, background = background))
            val station = sim.station(-50.0)
            val decoder = DefaultStationDecoderFactory().create(200)
            // a window in sight leaves more spots along its edges than there are LEDs: they have no say
            val room = sceneLights(sim, if (window) listOf(SceneLight.window(980.0, 120.0, 1240.0, 400.0, 0.5)) else emptyList())
            val all = CodingPlan(200).patterns[1]
            // the camera delivers the frame of the aiming blink before the garland went dark
            assertEquals(FrameVerdict.ACCEPTED, decoder.submit(room(sim.render(all.mask, 8, station, 0), all)).verdict)
            // every lit frame then differs from the dark one by the hand and the flicker at most, and nothing
            // better comes: the dark frame is not taken again
            val verdicts = (1..4).map { decoder.submit(room(sim.render(all.mask, 8, station, it), all)).verdict }
            val tag = "background $background, shake $shake, flicker $flicker, window $window"
            assertEquals(listOf(FrameVerdict.RETRY, FrameVerdict.RETRY, FrameVerdict.RETRY, FrameVerdict.ABORTED), verdicts, tag)
            assertNull(decoder.currentPattern())
            val result = decoder.result()
            assertTrue(result.observations.isEmpty())
            assertEquals(3, result.diagnostics.retriedFrames)
            assertFalse(result.diagnostics.usable)
            // Where the two frames differ at all, the dark one shows a spot at every spot of the difference.
            // Where they do not, only a dark room tells a lit dark frame from a room without a garland in sight.
            val expected = if (shake == 0.0 && flicker == 0.0 && background >= 64) StationProblem.NO_LEDS_FOUND else StationProblem.FRAME_TIMING
            assertEquals(listOf(expected), result.diagnostics.problems, tag)
        }
    }

    @Test
    fun `too much shake aborts with CAMERA_MOVED`() {
        for (leds in listOf(200, 600)) {
            val sim = garland(options(leds).copy(handShakePx = 80.0))
            val station = sim.station(-50.0)
            val run = StationRun(sim, station, 8).run()
            report("N=$leds shake 80 px", run)
            assertTrue(run.aborted)
            // the most important problem first; what the reference frame showed besides (the shaken garland may
            // touch the border) follows
            assertEquals(StationProblem.CAMERA_MOVED, run.result.diagnostics.problems.first())
            assertFalse(StationProblem.FRAME_TIMING in run.result.diagnostics.problems)
            assertTrue(run.result.observations.isEmpty())
            assertFalse(run.result.diagnostics.usable)
            assertEquals(DecodeOptions().maxRetries, run.retries)
            assertEquals(DecodeOptions().maxRetries, run.result.diagnostics.retriedFrames)
            assertTrue(run.result.diagnostics.peaksInReference > 50)
        }
    }

    @Test
    fun `a mirror image of the spots is flagged ambiguous and reported as REFLECTIONS`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 2.0))
        // far away: the garland takes a part of the frame and its copy lands beside it
        val station = sim.station(-50.0, distance = sim.defaultDistance * 2.2)
        val level = settledLevel(sim, station)

        val strong = StationRun(sim, station, level, alter = { frame, _ -> reflect(frame, 420, 0.5f, 12) }).run()
        val score = report("reflection at 50 %", strong)
        assertFalse(strong.aborted)
        assertEquals(0, score.wrong, "the direct image must win over the reflection")
        assertTrue(score.decodedVisible >= 0.9 * score.visible)
        val d = strong.result.diagnostics
        assertTrue(StationProblem.REFLECTIONS in d.problems, "${d.problems}")
        assertTrue(d.usable)
        assertTrue(d.ambiguousLeds >= 0.9 * score.decoded, "ambiguous ${d.ambiguousLeds} of ${score.decoded}")
        assertEquals(d.ambiguousLeds, strong.result.observations.count { it.ambiguous })
        assertTrue(d.peaksInReference >= 1.8 * score.visible, "both images count as spots: ${d.peaksInReference}")

        // a faint reflection (15 % of the direct image) is not worth a warning
        val faint = StationRun(sim, station, level, alter = { frame, _ -> reflect(frame, 420, 0.15f, 12) }).run()
        report("reflection at 15 %", faint)
        assertEquals(0, faint.score().wrong)
        assertEquals(0, faint.result.diagnostics.ambiguousLeds)
        assertFalse(StationProblem.REFLECTIONS in faint.result.diagnostics.problems)
    }

    @Test
    fun `lights that are not the garland do not stop a hand-held station`() {
        // a second chain of lights on the tree: a point of light a few pixels from some of the LEDs, in every
        // frame, moved by the hand like the garland. Against the dark frame each of them leaves a pair of lobes
        // that is lit in both frames of every pair, and next to a LED it rises in the dark frame as well.
        for (shake in listOf(0.0, 1.0, 3.0)) {
            val sim = garland(SimOptions(ledCount = 200, handShakePx = shake))
            val station = sim.station(-50.0)
            val visible = (0 until 200).filter { sim.visible(it, station) }
            for ((share, offset, amplitude) in listOf(
                Triple(0.3, 5.0, 0.3), Triple(0.3, 5.0, 1.0), Triple(0.3, 9.0, 1.0), Triple(0.6, 9.0, 0.3), Triple(0.6, 9.0, 1.0),
            )) {
                val random = SplitMix(42)
                val points = visible.filterIndexed { k, _ -> (k * 7 % 10) < share * 10 }.map {
                    val angle = 2 * Math.PI * random.nextDouble()
                    val distance = offset * (0.6 + 0.4 * random.nextDouble())
                    val p = sim.imagePosition(it, station, 0)!!
                    Vec2(p.x + distance * cos(angle), p.y + distance * sin(angle))
                }
                val run = StationRun(sim, station, 8, alter = otherLights(sim, points, amplitude)).run()
                val tag = "shake $shake, ${points.size} lights up to $offset px from a LED at $amplitude"
                val score = report(tag, run)
                assertFalse(run.aborted, "$tag: ${run.result.diagnostics.problems}")
                assertEquals(0, score.wrong, tag)
                assertTrue(score.decodedVisible >= 0.95 * score.visible, "$tag: ${score.decodedVisible} of ${score.visible}")
                assertTrue(score.medianErrorPx < 0.3, tag)
                assertTrue(run.result.diagnostics.usable, "$tag: ${run.result.diagnostics.problems}")
            }
        }
    }

    @Test
    fun `steady lights of the room do not stop a slightly shaken station`() {
        // A lamp, a window, the standby light of a TV: in every frame, moved by the hand like the garland. Against
        // the dark frame each leaves thin lobes along its edges, with a maximum every few pixels along a straight
        // edge, and where they are depends on how far a frame is from the dark frame, not on the garland. Before
        // the decoder set them aside, a window made such stations end with CAMERA_MOVED (frames that could not be
        // registered), and with a short garland FRAME_TIMING (a dark frame that seemed to show the garland).
        val standby = SceneLight.point(1000.0, 820.0, 3.0)
        val lamp = SceneLight.disc(160.0, 500.0, 25.0, 3.0)
        val window = SceneLight.window(980.0, 120.0, 1240.0, 400.0, 0.5)
        val scenes = listOf(
            "a standby light beside" to listOf(standby),
            "a standby light among the LEDs" to listOf(SceneLight.point(640.0, 600.0, 3.0)),
            "a lamp beside" to listOf(lamp),
            "a lamp among the LEDs" to listOf(SceneLight.disc(640.0, 450.0, 25.0, 3.0)),
            "a window beside" to listOf(window),
            "a clipped window beside" to listOf(SceneLight.window(980.0, 120.0, 1240.0, 400.0, 3.0)),
            "a window behind" to listOf(SceneLight.window(500.0, 200.0, 780.0, 500.0, 0.3)),
            "all of them" to listOf(standby, lamp, window, SceneLight.window(40.0, 60.0, 300.0, 330.0, 0.6)),
        )
        // the tree, and short garlands that leave the room lights more spots than the LEDs
        val cases = listOf(200, 20).flatMap { leds -> listOf(0.3, 1.0).map { shake -> leds to shake } } + listOf(12 to 2.0, 50 to 0.5)
        for ((leds, shake) in cases) {
            for (background in listOf(12, 100)) {
                val sim = garland(SimOptions(ledCount = leds, handShakePx = shake, background = background, seed = leds.toLong()))
                val station = sim.station(-50.0)
                val level = settledLevel(sim, station)
                // the same station in a room without lights (three LEDs in sight and a hand of 2 px: two retries)
                val plain = StationRun(sim, station, level, DecodeOptions(minLeds = 3)).run()
                for ((name, lights) in scenes) {
                    if (leds < 200 && lights.size == 1 && lights[0] !== window) continue
                    val run = StationRun(sim, station, level, DecodeOptions(minLeds = 3), alter = sceneLights(sim, lights)).run()
                    val tag = "N=$leds, $name, shake $shake, background $background"
                    val score = report(tag, run)
                    val d = run.result.diagnostics
                    assertFalse(run.aborted, "$tag: ${d.problems}")
                    assertTrue(run.retries <= plain.retries + 1, "$tag: ${run.retries} retries, ${plain.retries} without the lights")
                    assertEquals(0, score.wrong, tag)
                    assertTrue(score.decodedVisible >= 0.95 * score.visible, "$tag: ${score.decodedVisible} of ${score.visible}")
                    assertTrue(score.medianErrorPx < 0.3, "$tag: median error ${score.medianErrorPx}")
                    // a clipped lamp is no overexposed LED, the edge of a window no LED at the border of the frame
                    assertEquals(if (background >= 64) listOf(StationProblem.BRIGHT_BACKGROUND) else emptyList(), d.problems, tag)
                    // The room lights are no spots of the garland, and their pixels are out of the mask: on the tree
                    // they were 40 to 70 % of it, lit in both frames of every pair. What is left are lobes too faint
                    // to leave a spot (a window behind the tree in a bright room: 25 %). The mask of a few LEDs is
                    // too small for the share to say much.
                    assertTrue(d.peaksInReference <= score.visible + 2, "$tag: ${d.peaksInReference} spots, ${score.visible} LEDs")
                    if (leds == 200) assertTrue(d.worstBothLitShare < 0.3, "$tag: lit in both frames of a pair ${d.worstBothLitShare}")
                }
            }
        }
    }

    @Test
    fun `a bright room is reported`() {
        for (background in listOf(70, 120)) {
            val sim = garland(SimOptions(ledCount = 200, handShakePx = 2.0, background = background))
            val station = sim.station(-50.0)
            val run = StationRun(sim, station, settledLevel(sim, station)).run()
            val score = report("background $background", run)
            assertFalse(run.aborted)
            assertEquals(listOf(StationProblem.BRIGHT_BACKGROUND), run.result.diagnostics.problems)
            assertEquals(background.toDouble(), run.result.diagnostics.backgroundLevel, 1.0)
            assertTrue(run.result.diagnostics.usable)
            assertEquals(0, score.wrong)
            assertTrue(score.decodedVisible >= 0.9 * score.visible)
        }
    }

    @Test
    fun `a garland cut by the border of the frame is reported`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 2.0))
        val station = sim.station(-50.0, distance = sim.defaultDistance * 0.6)
        val run = StationRun(sim, station, settledLevel(sim, station)).run()
        val score = report("at 0.6 of the default distance", run)
        assertFalse(run.aborted)
        assertTrue(StationProblem.OUT_OF_FRAME in run.result.diagnostics.problems, "${run.result.diagnostics.problems}")
        assertTrue(run.result.diagnostics.usable)
        assertEquals(0, score.wrong)
        // the whole garland in the frame is not
        val whole = StationRun(sim, sim.station(-50.0), 8).run()
        assertFalse(StationProblem.OUT_OF_FRAME in whole.result.diagnostics.problems)
    }

    @Test
    fun `faint LEDs are reported`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 2.0))
        val station = sim.station(-50.0, distance = sim.defaultDistance * 3)
        val run = StationRun(sim, station, 8).run()
        val score = report("level 8 at three times the distance", run)
        assertFalse(run.aborted)
        assertTrue(StationProblem.UNDEREXPOSED in run.result.diagnostics.problems, "${run.result.diagnostics.problems}")
        assertTrue(run.result.diagnostics.medianPeak < 0.10)
        assertEquals(0, score.wrong)
    }

    @Test
    fun `no garland in sight ends with NO_LEDS_FOUND`() {
        val sim = garland(SimOptions(ledCount = 200))
        val run = StationRun(sim, sim.station(-50.0), level = 0).run()
        assertEquals(
            listOf(FrameVerdict.ACCEPTED, FrameVerdict.RETRY, FrameVerdict.RETRY, FrameVerdict.RETRY, FrameVerdict.ABORTED),
            run.feedback.map { it.verdict },
        )
        assertEquals(listOf(StationProblem.NO_LEDS_FOUND), run.result.diagnostics.problems)
        assertTrue(run.result.observations.isEmpty())
        assertEquals(0, run.result.diagnostics.peaksInReference)
        assertFalse(run.result.diagnostics.usable)

        // the back of a wall
        val wall = garland(SimOptions(ledCount = 100, shape = SimShape.PLANE_ZIGZAG))
        val behind = StationRun(wall, wall.station(90.0), 8).run()
        assertTrue(behind.aborted)
        assertEquals(listOf(StationProblem.NO_LEDS_FOUND), behind.result.diagnostics.problems)
    }

    @Test
    fun `too few decoded LEDs is a problem of its own`() {
        val sim = garland(SimOptions(ledCount = 200))
        val station = sim.station(-50.0)
        val run = StationRun(sim, station, 8, DecodeOptions(minLeds = 150)).run()
        assertFalse(run.aborted)
        assertEquals(listOf(StationProblem.TOO_FEW_LEDS), run.result.diagnostics.problems)
        assertFalse(run.result.diagnostics.usable)
        assertTrue(run.result.observations.isNotEmpty())
        assertEquals(150, run.result.diagnostics.ledsNeeded)
        val share = StationRun(sim, station, 8, DecodeOptions(minDecodedShare = 1.01)).run()
        assertEquals(listOf(StationProblem.TOO_FEW_LEDS), share.result.diagnostics.problems)
    }

    @Test
    fun `the light of the LEDs on the needles of a live tree does not ask for more LEDs than the garland has`() {
        // every LED lights a few needles beside it, and each is a spot of its own in the reference frame
        val leds = 50
        val options = SimOptions(ledCount = leds, handShakePx = 2.0)
        val sim = SyntheticGarland(options, SimImperfections(glintsPerLed = 8))
        val station = sim.station(100.0)
        // the level the LEDs alone settle at: the needles add spots, not light to judge the LEDs by
        val run = StationRun(sim, station, settledLevel(garland(options), station)).run()
        val score = report("needles", run)
        val d = run.result.diagnostics
        assertFalse(run.aborted)
        assertEquals(0, score.wrong)
        assertTrue(score.decoded >= 0.9 * score.visible, "$score")
        // so many spots that 30 % of all of them, the rule before, was more than the LEDs the frame showed
        assertTrue(0.3 * d.peaksInReference > score.visible, "${d.peaksInReference} spots, ${score.visible} LEDs in view")
        // 20 % of the 50 LEDs: the spots beyond the number of LEDs do not count
        assertEquals(10, d.ledsNeeded)
        assertFalse(StationProblem.TOO_FEW_LEDS in d.problems, "${d.problems}")
        assertTrue(d.usable, "${d.problems}")
    }

    @Test
    fun `assumeStatic decodes a still camera and notices one that was not`() {
        val still = garland(SimOptions(ledCount = 200))
        val run = StationRun(still, still.station(-50.0), 8, DecodeOptions(assumeStatic = true)).run()
        val score = report("assumeStatic, still", run)
        assertFalse(run.aborted)
        assertEquals(0, score.wrong)
        assertEquals(score.visible, score.decoded)
        assertEquals(emptyList(), run.result.diagnostics.problems)
        assertTrue(run.result.diagnostics.driftPx < 0.2)

        // Half a pixel per frame adds up to a pixel or two over the station, which a pair read without
        // registration does not survive: dark in both frames (never lit in both), so the camera moved
        val creeping = garland(SimOptions(ledCount = 200, handShakePx = 0.5, seed = 5))
        val crept = StationRun(creeping, creeping.station(-50.0), 8, DecodeOptions(assumeStatic = true)).run()
        report("assumeStatic, creeping", crept)
        val shaken = garland(SimOptions(ledCount = 200, handShakePx = 3.0))
        val moved = StationRun(shaken, shaken.station(-50.0), 8, DecodeOptions(assumeStatic = true)).run()
        report("assumeStatic, shaken", moved)
        for (r in listOf(crept, moved)) {
            assertTrue(r.aborted)
            assertEquals(listOf(StationProblem.CAMERA_MOVED), r.result.diagnostics.problems)
            assertFalse(r.result.diagnostics.usable)
            assertEquals(0, r.score().wrong)
        }

        // a creep that every pair survived shows in the closing frame, which is read where the garland is
        // then: the station is decoded, and the drift it measured is reported
        val slow = garland(SimOptions(ledCount = 200, handShakePx = 0.6, seed = 1))
        val slowStation = slow.station(-50.0)
        val drifted = StationRun(slow, slowStation, 8, DecodeOptions(assumeStatic = true)).run()
        report("assumeStatic, a creep the pairs survived", drifted)
        assertFalse(drifted.aborted)
        assertEquals(0, drifted.score().wrong)
        assertTrue(drifted.result.observations.size >= 0.9 * drifted.score().visible)
        val d = drifted.result.diagnostics
        assertEquals(medianMotion(slow, slowStation, drifted.referenceFrame, drifted.framesTaken - 1), d.driftPx, 0.1)
        assertTrue(d.driftPx > 1.5, "drift ${d.driftPx}")
        assertEquals(listOf(StationProblem.CAMERA_MOVED), d.problems)
        assertFalse(d.usable)
    }

    @Test
    fun `a complement that fails twice against its pattern takes the pattern again`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 1.0))
        val station = sim.station(-50.0)
        val plan = CodingPlan(200)
        val pattern = plan.patterns[4]
        val dark = sim.render(LedPattern.none(200), 8, station, 0)
        var spoiled = 0
        // the first frame of that pattern comes out dark (it passes the stale test: what was lit went dark), so
        // its complement cannot fit it however often it is taken
        val run = StationRun(sim, station, 8, alter = { frame, shown ->
            if (shown.role == pattern.role && shown.bit == pattern.bit && spoiled++ == 0) LumaFrame(frame.width, frame.height, dark.data.copyOf(), frame.timestampNs) else frame
        }).run()
        val score = report("a dark pattern frame", run)
        assertFalse(run.aborted)
        assertEquals(2, spoiled)
        // the pattern, the complement twice against it, the pattern again, the complement
        assertEquals(19 + 3, run.framesTaken)
        assertEquals(
            listOf(StationProblem.CAMERA_MOVED, StationProblem.CAMERA_MOVED),
            run.feedback.filter { it.verdict == FrameVerdict.RETRY }.map { it.problem },
        )
        assertEquals(0, score.wrong)
        assertTrue(score.decodedVisible >= 0.9 * score.visible)
        assertEquals(emptyList(), run.result.diagnostics.problems)

        // declared still, the decoder does not go back: the complement is taken until the retries are used up,
        // although the pattern would come out right a second time
        var stillShown = 0
        val still = StationRun(sim, station, 8, DecodeOptions(assumeStatic = true), alter = { frame, shown ->
            if (shown.role == pattern.role && shown.bit == pattern.bit && stillShown++ == 0) {
                LumaFrame(frame.width, frame.height, dark.data.copyOf(), frame.timestampNs)
            } else {
                frame
            }
        }).run()
        assertTrue(still.aborted)
        assertEquals(1, stillShown)
    }

    @Test
    fun `a camera late after every pattern sent gets every bit right, also when the decoder goes back`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 1.0))
        val station = sim.station(-50.0)
        // two frames late: the old handling, stale patterns and complements taken again, must stay as it was
        val late = StationRun(sim, station, 8, lateFrames = 2).run()
        val lateScore = report("two frames late after every pattern", late)
        assertFalse(late.aborted)
        assertEquals(0, lateScore.wrong)
        assertTrue(lateScore.decodedVisible >= 0.9 * lateScore.visible)

        // one frame late, and the first frame of a pattern comes out dark: its complement cannot fit it, the
        // decoder goes back and the pattern is sent again - after which the first frame shows the complement that
        // failed. Taken for the pattern, that frame and the late complement after it would turn the bit over.
        val plan = CodingPlan(200)
        val pattern = plan.patterns[4]
        val dark = sim.render(LedPattern.none(200), 8, station, 0)
        var shown = 0
        val run = StationRun(sim, station, 8, lateFrames = 1, alter = { frame, picture ->
            if (picture.role == pattern.role && picture.bit == pattern.bit && shown++ == 0) {
                LumaFrame(frame.width, frame.height, dark.data.copyOf(), frame.timestampNs)
            } else {
                frame
            }
        }).run()
        val score = report("one frame late, a dark pattern frame", run)
        // the pattern, in the late first frame of its complement, sent again, in the late first frame of the
        // complement sent after it
        assertTrue(shown >= 4, "the pattern was shown $shown times: the decoder did not go back")
        assertFalse(run.aborted)
        assertEquals(0, score.wrong)
        assertTrue(score.decodedVisible >= 0.9 * score.visible)
    }

    @Test
    fun `a pattern taken again after two complements that read dark is not mistaken for them`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 1.0))
        val station = sim.station(-50.0)
        val plan = CodingPlan(200)
        // a pattern that lights fewer of the LEDs in view than its complement: a complement read dark everywhere
        // then differs from the pattern in well under half of the mask, as from a stale frame of itself
        val inView = (0 until 200).filter { sim.visible(it, station) }
        val pattern = plan.patterns.filter { it.role == FrameRole.BIT_ON }
            .filter { p -> inView.count { p.isLit(it) } >= 0.15 * inView.size }
            .minBy { p -> inView.count { p.isLit(it) } }
        val litShare = inView.count { pattern.isLit(it) }.toDouble() / inView.size
        assertTrue(litShare < 0.4, "the pattern lights $litShare of the LEDs in view")
        val complement = plan.patterns.first { it.role == FrameRole.BIT_OFF && it.bit == pattern.bit }
        // The first two frames of the complement come out far too dark (as a frame smeared by the hand reads): they
        // do not fit the pattern, which was fine, and the decoder goes back to it. What those frames read lit tells
        // nothing then; the pattern taken again is held against the pattern frame it dropped.
        var spoiled = 0
        val alter = { frame: LumaFrame, shown: LedPattern ->
            if (shown.role == complement.role && shown.bit == complement.bit && spoiled < 2) {
                spoiled++
                dimmed(frame, 0.2)
            } else {
                frame
            }
        }
        val run = StationRun(sim, station, 8, alter = alter).run()
        val score = report("two dark complement frames", run)
        assertFalse(run.aborted)
        // the pattern, the complement three times (twice dark), the pattern again
        assertEquals(19 + 3, run.framesTaken)
        assertEquals(
            listOf(StationProblem.CAMERA_MOVED, StationProblem.CAMERA_MOVED),
            run.feedback.filter { it.verdict == FrameVerdict.RETRY }.map { it.problem },
        )
        assertEquals(0, score.wrong)
        assertTrue(score.decodedVisible >= 0.9 * score.visible)

        // one frame late after every pattern sent: the first frame of the pattern sent again shows the complement,
        // and is taken again; a late complement is no reason to go back
        spoiled = 0
        val late = StationRun(sim, station, 8, lateFrames = 1, alter = alter).run()
        val lateScore = report("one frame late, two dark complement frames", late)
        assertFalse(late.aborted)
        assertEquals(2, spoiled)
        assertEquals(0, lateScore.wrong)
        assertTrue(lateScore.decodedVisible >= 0.9 * lateScore.visible)
    }

    @Test
    fun `large spots and many spots that are no LEDs are registered in the default mode`() {
        val sim = garland(SimOptions(ledCount = 50, spotSigmaPx = 3.5, handShakePx = 1.0))
        val station = sim.station(-50.0)
        val points = (0 until 50).filter { sim.visible(it, station) }.mapNotNull { sim.imagePosition(it, station, 0) }
        val x0 = points.minOf { it.x }
        val x1 = points.maxOf { it.x }
        val y0 = points.minOf { it.y }
        val y1 = points.maxOf { it.y }
        // the glow of the garland broken up into small bumps around it, a new set in every coded frame
        var frames = 0
        val stray = { frame: LumaFrame, picture: LedPattern ->
            if (picture.role != FrameRole.BIT_ON && picture.role != FrameRole.BIT_OFF) {
                frame
            } else {
                val n = frames++
                val data = frame.data.copyOf()
                for (b in 0 until 40) {
                    val t = (b * 0.618034 + n * 0.381966) % 1.0
                    val away = 15.0 + 20.0 * ((b * 0.754877 + n * 0.569840) % 1.0)
                    // around the box of the garland, by the perimeter
                    val w = x1 - x0
                    val h = y1 - y0
                    val along = t * 2 * (w + h)
                    val (bx, by) = when {
                        along < w -> Pair(x0 + along, y0 - away)
                        along < w + h -> Pair(x1 + away, y0 + along - w)
                        along < 2 * w + h -> Pair(x1 - (along - w - h), y1 + away)
                        else -> Pair(x0 - away, y1 - (along - 2 * w - h))
                    }
                    bump(data, frame.width, frame.height, bx.roundToInt(), by.roundToInt(), 150)
                }
                LumaFrame(frame.width, frame.height, data, frame.timestampNs)
            }
        }
        val run = StationRun(sim, station, 8, alter = stray).run()
        val score = report("large spots and stray bumps", run)
        assertFalse(run.aborted)
        assertEquals(0, score.wrong)
        assertTrue(score.decodedVisible >= 0.8 * score.visible)
        // fewer than half of the spots of a frame on the garland: registered by the LEDs its pattern lights
        assertTrue(run.feedback.any { it.verdict == FrameVerdict.ACCEPTED && it.matchedShare < 0.5 })
    }

    @Test
    fun `a coded frame whose picture brightened is no moved camera`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 1.0))
        val station = sim.station(-50.0)
        var brightened = 0
        val run = StationRun(sim, station, 8, alter = { frame, picture ->
            if (picture.role == FrameRole.BIT_ON && brightened++ == 0) {
                LumaFrame(frame.width, frame.height, ByteArray(frame.data.size) { min(255, (frame.data[it].toInt() and 0xFF) + 80).toByte() }, frame.timestampNs)
            } else {
                frame
            }
        }).run()
        val score = report("a brightened frame", run)
        assertFalse(run.aborted)
        assertEquals(listOf(StationProblem.BRIGHT_BACKGROUND), run.feedback.filter { it.verdict == FrameVerdict.RETRY }.map { it.problem })
        assertEquals(0, score.wrong)
    }

    @Test
    fun `a hand-held camera forgives a picture that bends, the others do not`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 1.0))
        val station = sim.station(-50.0)
        fun run(bend: Double, motion: MotionTolerance): StationRun {
            val run = StationRun(sim, station, 8, DecodeOptions(motion = motion), alter = bending(bend)).run()
            report("bend $bend px, $motion", run)
            return run
        }
        // spots of about 1.4 px sigma: a residual of 1 px with a tripod and steady hands, 1.5 px hand-held
        for (motion in MotionTolerance.entries) {
            val slight = run(1.0, motion)
            assertFalse(slight.aborted, "$motion")
            assertEquals(0, slight.score().wrong, "$motion")
        }
        for (motion in listOf(MotionTolerance.TRIPOD, MotionTolerance.STEADY)) {
            val bent = run(1.5, motion)
            assertTrue(bent.aborted, "$motion")
            assertEquals(listOf(StationProblem.CAMERA_MOVED), bent.result.diagnostics.problems, "$motion")
        }
        val handHeld = run(1.5, MotionTolerance.HANDHELD)
        val score = handHeld.score()
        assertFalse(handHeld.aborted)
        assertEquals(0, score.wrong)
        assertTrue(score.decodedVisible >= 0.9 * score.visible)
        assertEquals(0, score.beyondThreeSigma)
        // and beyond its tolerance the cause is still named right
        for (bend in listOf(2.0, 3.0)) {
            val far = run(bend, MotionTolerance.HANDHELD)
            assertTrue(far.aborted, "bend $bend")
            assertEquals(listOf(StationProblem.CAMERA_MOVED), far.result.diagnostics.problems, "bend $bend")
            assertEquals(0, far.score().wrong)
        }
    }

    /**
     * Frames bent a little more each: parts of the picture [WAVE_PX] apart shift against each other, by up to
     * [amplitudePx] each way by the last frame of a station - the way the near and the far LEDs of a tree move
     * apart as the hand moves the phone (parallax), which no affine transform takes out.
     */
    private fun bending(amplitudePx: Double): (LumaFrame, LedPattern) -> LumaFrame {
        var n = 0
        return { frame, _ -> bend(frame, amplitudePx * n++ / 19.0) }
    }

    private fun bend(frame: LumaFrame, amplitudePx: Double): LumaFrame {
        if (amplitudePx == 0.0) return frame
        val w = frame.width
        val h = frame.height
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // shown at (x, y): what was a wave of the other coordinate away
                val sx = (x + amplitudePx * sin(2 * Math.PI * y / WAVE_PX)).coerceIn(0.0, w - 1.0)
                val sy = (y + amplitudePx * sin(2 * Math.PI * x / WAVE_PX)).coerceIn(0.0, h - 1.0)
                val x0 = sx.toInt()
                val y0 = sy.toInt()
                val x1 = minOf(x0 + 1, w - 1)
                val y1 = minOf(y0 + 1, h - 1)
                val fx = sx - x0
                val fy = sy - y0
                val top = frame.at(x0, y0) * (1 - fx) + frame.at(x1, y0) * fx
                val bottom = frame.at(x0, y1) * (1 - fx) + frame.at(x1, y1) * fx
                out[y * w + x] = (top * (1 - fy) + bottom * fy).roundToInt().toByte()
            }
        }
        return LumaFrame(w, h, out, frame.timestampNs)
    }

    @Test
    fun `a still camera knocked before the closing frame is reported as moved, not as late`() {
        val sim = garland(SimOptions(ledCount = 200))
        val station = sim.station(-50.0)
        val last = CodingPlan(200).frameCount - 1
        for (jump in listOf(20, 70)) {
            val decoder = DefaultStationDecoderFactory().create(200, DecodeOptions(assumeStatic = true))
            val verdicts = ArrayList<FrameVerdict>()
            var cameraFrame = 0
            while (true) {
                val pattern = decoder.currentPattern() ?: break
                do {
                    var frame = sim.render(pattern.mask, 8, station, cameraFrame++)
                    // from the closing frame on, the picture is moved: within the reach of the registration, or
                    // beyond it
                    if (decoder.framesDone == last) frame = shifted(frame, jump, sim.options.background)
                    val feedback = decoder.submit(frame)
                    verdicts += feedback.verdict
                } while (feedback.verdict == FrameVerdict.RETRY)
            }
            val result = decoder.result()
            assertEquals(listOf(StationProblem.CAMERA_MOVED), result.diagnostics.problems, "jump $jump: $verdicts")
            assertFalse(result.diagnostics.usable)
            if (jump == 20) {
                // measured where the garland went, and decoded
                assertEquals(FrameVerdict.ACCEPTED, verdicts.last())
                assertEquals(20.0, result.diagnostics.driftPx, 0.5)
                assertTrue(result.observations.size >= 80)
            } else {
                assertEquals(FrameVerdict.ABORTED, verdicts.last())
            }
        }
    }

    @Test
    fun `maxRetries is the number of RETRY answers in a row`() {
        val sim = garland(SimOptions(ledCount = 50))
        val station = sim.station(0.0)
        for (retries in listOf(0, 1, 5)) {
            val run = StationRun(sim, station, level = 0, options = DecodeOptions(maxRetries = retries)).run()
            assertEquals(retries, run.retries)
            assertTrue(run.aborted)
            assertEquals(retries + 2, run.framesTaken)
        }
        // retries that are not in a row do not add up
        val spread = StationRun(sim, station, 8, DecodeOptions(maxRetries = 1), staleAt = setOf(1, 3, 5, 7, 9)).run()
        assertFalse(spread.aborted)
        assertEquals(5, spread.retries)
    }

    @Test
    fun `the usage loop of the KDoc works literally`() {
        val sim = garland(SimOptions(ledCount = 100, handShakePx = 2.0))
        val station = sim.station(30.0)
        val decoder = DefaultStationDecoderFactory().create(sim.ledCount)
        assertEquals(100, decoder.ledCount)
        assertEquals(17, decoder.framesTotal)
        assertEquals(0, decoder.framesDone)
        assertFailsWith<IllegalStateException> { decoder.result() }

        val roles = ArrayList<FrameRole>()
        var cameraFrame = 0
        var staleOnce = true
        while (true) {
            val pattern = decoder.currentPattern() ?: break
            roles += pattern.role
            assertEquals(LedPattern.maskSize(100), pattern.mask.size)
            var feedback: FrameFeedback
            do {
                // the same object until a frame is accepted (this run never makes the decoder go back)
                assertSame(pattern, decoder.currentPattern())
                val done = decoder.framesDone
                // one frame of the fifth pattern is taken too early
                val shown = if (done == 5 && staleOnce) decoder.currentPattern().also { staleOnce = false }.let { CodingPlan(100).patterns[4] } else pattern
                val frame = sim.render(shown.mask, 8, station, cameraFrame++)
                feedback = decoder.submit(frame)
                assertEquals(if (feedback.verdict == FrameVerdict.ACCEPTED) done + 1 else done, decoder.framesDone)
            } while (feedback.verdict == FrameVerdict.RETRY)
            assertEquals(FrameVerdict.ACCEPTED, feedback.verdict)
        }
        val result: StationDecodeResult = decoder.result()

        assertEquals(17, decoder.framesDone)
        assertEquals(18, cameraFrame)
        assertNull(decoder.currentPattern())
        assertEquals(
            listOf(FrameRole.NONE, FrameRole.ALL) + List(7) { listOf(FrameRole.BIT_ON, FrameRole.BIT_OFF) }.flatten() + FrameRole.ALL,
            roles,
        )
        assertTrue(result.observations.size >= 35, "decoded ${result.observations.size}")
        assertEquals(1, result.diagnostics.retriedFrames)
        assertTrue(result.diagnostics.usable)
        assertSame(result, decoder.result())
        assertFailsWith<IllegalStateException> { decoder.submit(sim.render(LedPattern.all(100), 8, station, 99)) }
        // LED indices are those of the garland, positions are inside the picture
        for (o in result.observations) {
            assertTrue(o.led in 0 until 100)
            assertTrue(o.x >= 0 && o.x <= sim.options.width - 1 && o.y >= 0 && o.y <= sim.options.height - 1)
        }
    }

    @Test
    fun `feedback tells spots and shift of every frame`() {
        val sim = garland(SimOptions(ledCount = 200, handShakePx = 3.0))
        val station = sim.station(-50.0)
        val run = StationRun(sim, station, 8).run()
        val visible = (0 until 200).count { sim.visible(it, station) }
        assertEquals(0, run.feedback[0].peaks)
        assertEquals(visible.toDouble(), run.feedback[1].peaks.toDouble(), 3.0)
        assertEquals(0.0, run.feedback[1].shiftPx)
        for (i in 2 until run.framesTaken) {
            val f = run.feedback[i]
            assertEquals(FrameVerdict.ACCEPTED, f.verdict)
            // every pattern lights about half of what is visible, the closing frame all of it
            if (i < run.framesTaken - 1) assertTrue(f.peaks in visible / 4..3 * visible / 4, "frame $i: ${f.peaks} spots")
            else assertEquals(visible.toDouble(), f.peaks.toDouble(), 3.0)
            assertEquals(centroidMotion(sim, station, run.referenceFrame, i), f.shiftPx, 0.5, "frame $i")
        }
    }

    @Test
    fun `frames of another size are refused and the buffer of a frame may be reused`() {
        val sim = garland(SimOptions(ledCount = 50, width = 320, height = 240, focalPx = 250.0))
        val station = sim.station(0.0)
        val plan = CodingPlan(50)

        val decoder = DefaultStationDecoderFactory().create(50)
        decoder.submit(sim.render(plan.patterns[0].mask, 8, station, 0))
        assertFailsWith<IllegalArgumentException> { decoder.submit(LumaFrame(160, 120, ByteArray(160 * 120))) }

        // the camera hands out the same buffer again and again
        val reusing = DefaultStationDecoderFactory().create(50)
        val buffer = ByteArray(320 * 240)
        var frame = 0
        while (true) {
            val pattern = reusing.currentPattern() ?: break
            sim.render(pattern.mask, 8, station, frame++).data.copyInto(buffer)
            assertEquals(FrameVerdict.ACCEPTED, reusing.submit(LumaFrame(320, 240, buffer)).verdict)
            buffer.fill(0x55)
        }
        val fresh = StationRun(sim, station, 8).run()
        assertEquals(fresh.result.observations, reusing.result().observations)
        assertTrue(fresh.result.observations.size >= 20)
    }

    @Test
    fun `a partial view in which a pattern changes nothing is not mistaken for a stale camera`() {
        // 129 LEDs: the first pattern after the top pair differs from the complement before it in one LED only
        val sim = garland(SimOptions(ledCount = 129, handShakePx = 2.0))
        val station = sim.station(-50.0)
        val run = StationRun(sim, station, 8).run()
        val score = report("N=129", run)
        assertFalse(run.aborted)
        assertEquals(0, run.retries)
        assertEquals(0, score.wrong)
        assertTrue(score.decodedVisible >= 0.9 * score.visible)

        // only the bottom of the tree in the frame: the top bit plane lights nothing that the camera sees
        val tree = garland(SimOptions(ledCount = 200, handShakePx = 2.0))
        val low = tree.station(-50.0, distance = tree.defaultDistance * 0.45, cameraHeight = 0.45)
        val partial = StationRun(tree, low, settledLevel(tree, low)).run()
        val partialScore = report("the bottom of the tree only", partial)
        assertFalse(partial.aborted, "${partial.result.diagnostics.problems}")
        assertEquals(0, partialScore.wrong)
        assertTrue(partialScore.decodedVisible >= 0.85 * partialScore.visible, "${partialScore.decodedVisible} of ${partialScore.visible}")
        assertTrue(partial.retries <= 4, "retries ${partial.retries}")
    }

    @Test
    fun `decoding is fast`() {
        // 1600 x 1200: the analysis stream of the app. Every figure is the best of several stations: the least a
        // frame takes is what the code costs, while a single measurement also holds whatever else the machine
        // was doing (the tests of the other modules run alongside; one such run measured 78 ms for a reference
        // that takes 16). In a run of all the tests of this module the best reference took 6 to 15 ms and the
        // best median of the pattern frames 2 to 9 ms: the limits catch code that became several times slower.
        val sparse = timeStations(200, stations = 6)
        val dense = timeStations(1024, stations = 5)
        assertTrue(max(sparse.patternMs, dense.patternMs) < 30.0, "a pattern frame takes too long")
        assertTrue(max(sparse.referenceMs, dense.referenceMs) < 60.0, "the reference frame takes too long")
    }

    /** The best over the stations of what a frame took, milliseconds. */
    private class StationTiming(val referenceMs: Double, val patternMs: Double)

    private fun timeStations(leds: Int, stations: Int): StationTiming {
        val sim = garland(SimOptions(ledCount = leds, width = 1600, height = 1200, focalPx = 1250.0, handShakePx = 2.0))
        val station = sim.station(-50.0)
        // the first stations run while the JIT compiles the decoder
        repeat(2) { StationRun(sim, station, 8).run() }
        val runs = List(stations) { StationRun(sim, station, 8).run() }
        val none = runs.map { it.submitNanos[0] / 1e6 }
        val reference = runs.map { it.submitNanos[it.referenceFrame] / 1e6 }
        // per station: the median and the worst of the frames after the reference
        val coded = runs.map { run -> run.submitNanos.drop(run.referenceFrame + 1).map { it / 1e6 }.sorted() }
        val median = coded.map { it[it.size / 2] }
        val worst = coded.map { it.last() }
        val whole = runs.map { run -> run.submitNanos.sum() / 1e6 }
        fun ms(values: List<Double>) = values.joinToString(" ") { "%.1f".format(it) }
        println(
            "timing: decode 1600x1200, $leds LEDs (${runs.last().result.observations.size} decoded), best of ${runs.size} stations: " +
                "NONE ${"%.1f".format(none.min())} ms, reference ALL ${"%.1f".format(reference.min())} ms, " +
                "pattern frames median ${"%.2f".format(median.min())} ms, worst ${"%.2f".format(worst.min())} ms, " +
                "whole station ${"%.0f".format(whole.min())} ms; every station: reference ${ms(reference)}, median ${ms(median)}",
        )
        return StationTiming(reference.min(), median.min())
    }

    companion object {
        /**
         * Lights that are not the garland: points of the scene, given as pixels of the station without the hand
         * shake (the camera frame 0 of a [StationRun]), that shine in every frame at [amplitude] (linear light,
         * sigma 1.5 px) and move with the hand like the garland. The frames must come in the order they are taken.
         */
        internal fun otherLights(sim: SyntheticGarland, points: List<Vec2>, amplitude: Double): (LumaFrame, LedPattern) -> LumaFrame {
            var cameraFrame = 0
            val lut = Srgb.toLinear
            return { frame, _ ->
                val shake = sim.shake(cameraFrame++)
                val added = HashMap<Int, Double>()
                for (p in points) {
                    val u = shake.x(p.x, p.y)
                    val v = shake.y(p.x, p.y)
                    for (y in v.roundToInt() - 6..v.roundToInt() + 6) for (x in u.roundToInt() - 6..u.roundToInt() + 6) {
                        if (x !in 0 until frame.width || y !in 0 until frame.height) continue
                        val d2 = (x - u) * (x - u) + (y - v) * (y - v)
                        added.merge(y * frame.width + x, amplitude * exp(-d2 / (2 * 1.5 * 1.5)), Double::plus)
                    }
                }
                val out = frame.data.copyOf()
                for ((i, light) in added) {
                    val v = lut[frame.data[i].toInt() and 0xFF] + light
                    out[i] = (255.0 * Srgb.encode(v.coerceIn(0.0, 1.0))).roundToInt().toByte()
                }
                LumaFrame(frame.width, frame.height, out)
            }
        }

        /**
         * A light of the room that does not blink, in pixels of the station without the hand shake: [light] gives
         * the linear light it adds at a point, within the box [x0, x1] x [y0, y1].
         */
        internal class SceneLight(val x0: Double, val y0: Double, val x1: Double, val y1: Double, val light: (Double, Double) -> Double) {
            companion object {
                /** Width of a soft edge (logistic scale; about a Gaussian blur of 1.5 px), pixels. */
                private const val EDGE = 0.83

                private fun edge(t: Double): Double = 1.0 / (1.0 + exp(-t / EDGE))

                /** A small bright point, sigma 1.5 px: the standby LED of a TV. Above 1 its core clips. */
                fun point(x: Double, y: Double, amplitude: Double) = SceneLight(x - 7, y - 7, x + 7, y + 7) { u, v ->
                    amplitude * exp(-((u - x) * (u - x) + (v - y) * (v - y)) / (2 * 1.5 * 1.5))
                }

                /** A disc of [radius] with a soft edge: a lamp shade. */
                fun disc(x: Double, y: Double, radius: Double, amplitude: Double) =
                    SceneLight(x - radius - 6, y - radius - 6, x + radius + 6, y + radius + 6) { u, v ->
                        amplitude * edge(radius - sqrt((u - x) * (u - x) + (v - y) * (v - y)))
                    }

                /** A window: a rectangle with soft edges, crossed by two dark bars 6 px wide. */
                fun window(x0: Double, y0: Double, x1: Double, y1: Double, amplitude: Double) =
                    SceneLight(x0 - 6, y0 - 6, x1 + 6, y1 + 6) { u, v ->
                        val pane = edge(u - x0) * edge(x1 - u) * edge(v - y0) * edge(y1 - v)
                        val bar = max(edge(3 - abs(u - (x0 + x1) / 2)), edge(3 - abs(v - (y0 + y1) / 2)))
                        amplitude * pane * (1 - 0.9 * bar)
                    }
            }
        }

        /** The [lights] in every frame, moved by the hand like the garland. The frames must come in the order they are taken. */
        internal fun sceneLights(sim: SyntheticGarland, lights: List<SceneLight>): (LumaFrame, LedPattern) -> LumaFrame {
            // each light tabulated once at the pixels of its box and sampled bilinearly where a frame shows it
            val x0 = IntArray(lights.size) { floor(lights[it].x0).toInt() }
            val y0 = IntArray(lights.size) { floor(lights[it].y0).toInt() }
            val w = IntArray(lights.size) { ceil(lights[it].x1).toInt() - x0[it] + 1 }
            val h = IntArray(lights.size) { ceil(lights[it].y1).toInt() - y0[it] + 1 }
            val table = List(lights.size) { k ->
                DoubleArray(w[k] * h[k]) { lights[k].light((x0[k] + it % w[k]).toDouble(), (y0[k] + it / w[k]).toDouble()) }
            }
            fun sample(k: Int, u: Double, v: Double): Double {
                val fx = u - x0[k]
                val fy = v - y0[k]
                if (!(fx >= 0.0 && fy >= 0.0 && fx < w[k] - 1 && fy < h[k] - 1)) return 0.0
                val ix = fx.toInt()
                val iy = fy.toInt()
                val ax = fx - ix
                val ay = fy - iy
                val i = iy * w[k] + ix
                val t = table[k]
                return (t[i] * (1 - ax) + t[i + 1] * ax) * (1 - ay) + (t[i + w[k]] * (1 - ax) + t[i + w[k] + 1] * ax) * ay
            }
            var cameraFrame = 0
            val lut = Srgb.toLinear
            var added = DoubleArray(0)
            val box = IntArray(4 * lights.size)
            return { frame, _ ->
                val t = sim.shake(cameraFrame++)
                if (added.size != frame.width * frame.height) added = DoubleArray(frame.width * frame.height)
                for (k in lights.indices) {
                    // the box of the light in this frame, a pixel more for the motion within it
                    val l = lights[k]
                    val xs = doubleArrayOf(t.x(l.x0, l.y0), t.x(l.x0, l.y1), t.x(l.x1, l.y0), t.x(l.x1, l.y1))
                    val ys = doubleArrayOf(t.y(l.x0, l.y0), t.y(l.x0, l.y1), t.y(l.x1, l.y0), t.y(l.x1, l.y1))
                    box[4 * k] = max(0, floor(xs.min()).toInt() - 1)
                    box[4 * k + 1] = max(0, floor(ys.min()).toInt() - 1)
                    box[4 * k + 2] = minOf(frame.width - 1, ceil(xs.max()).toInt() + 1)
                    box[4 * k + 3] = minOf(frame.height - 1, ceil(ys.max()).toInt() + 1)
                    for (y in box[4 * k + 1]..box[4 * k + 3]) for (x in box[4 * k]..box[4 * k + 2]) {
                        // the point of the scene this pixel shows
                        added[y * frame.width + x] += sample(k, t.inverseX(x.toDouble(), y.toDouble()), t.inverseY(x.toDouble(), y.toDouble()))
                    }
                }
                val out = frame.data.copyOf()
                for (k in lights.indices) {
                    // boxes may overlap: the first one to come by a pixel finishes it
                    for (y in box[4 * k + 1]..box[4 * k + 3]) for (x in box[4 * k]..box[4 * k + 2]) {
                        val i = y * frame.width + x
                        if (added[i] == 0.0) continue
                        val v = lut[frame.data[i].toInt() and 0xFF] + added[i]
                        out[i] = (255.0 * Srgb.encode(v.coerceIn(0.0, 1.0))).roundToInt().toByte()
                        added[i] = 0.0
                    }
                }
                LumaFrame(frame.width, frame.height, out)
            }
        }

        /** The picture moved [dx] pixels to the right; what comes in at the left edge is the room. */
        fun shifted(frame: LumaFrame, dx: Int, background: Int): LumaFrame = LumaFrame(
            frame.width, frame.height,
            ByteArray(frame.data.size) {
                val x = it % frame.width - dx
                if (x in 0 until frame.width) frame.data[it - dx] else background.toByte()
            },
        )

        /**
         * What a window pane does: adds a copy of the lit part of the frame, shifted by [dx] pixels and dimmed to
         * [gain], in linear light.
         */
        fun reflect(frame: LumaFrame, dx: Int, gain: Float, background: Int): LumaFrame {
            val lut = Srgb.toLinear
            val out = ByteArray(frame.data.size)
            val dark = lut[background]
            for (y in 0 until frame.height) {
                for (x in 0 until frame.width) {
                    val i = y * frame.width + x
                    var v = lut[frame.data[i].toInt() and 0xFF]
                    val from = x - dx
                    if (from in 0 until frame.width) v += gain * max(0f, lut[frame.data[y * frame.width + from].toInt() and 0xFF] - dark)
                    out[i] = (255.0 * Srgb.encode(v.toDouble().coerceIn(0.0, 1.0))).roundToInt().toByte()
                }
            }
            return LumaFrame(frame.width, frame.height, out)
        }
    }
}

/** the wavelength of [StationDecoderTest]'s bending of frames, pixels */
private const val WAVE_PX = 160.0

/** A small bump (sigma 1.2 px) of [amplitude] luma at ([x], [y]): a spot of its own, no LED. */
private fun bump(data: ByteArray, width: Int, height: Int, x: Int, y: Int, amplitude: Int) {
    for (dy in -3..3) {
        for (dx in -3..3) {
            val px = x + dx
            val py = y + dy
            if (px !in 0 until width || py !in 0 until height) continue
            val add = (amplitude * exp(-(dx * dx + dy * dy) / (2 * 1.2 * 1.2))).roundToInt()
            val i = py * width + px
            data[i] = min(255, (data[i].toInt() and 0xFF) + add).toByte()
        }
    }
}

/** [frame] with its light above the ambient level of the simulator scaled by [share], in linear light. */
private fun dimmed(frame: LumaFrame, share: Double): LumaFrame {
    val lut = Srgb.toLinear
    val ambient = lut[SimOptions().background]
    val out = ByteArray(frame.data.size)
    for (i in out.indices) {
        val v = ambient + share * (lut[frame.data[i].toInt() and 0xFF] - ambient)
        out[i] = (255.0 * Srgb.encode(v.coerceIn(0.0, 1.0))).roundToInt().toByte()
    }
    return LumaFrame(frame.width, frame.height, out, frame.timestampNs)
}

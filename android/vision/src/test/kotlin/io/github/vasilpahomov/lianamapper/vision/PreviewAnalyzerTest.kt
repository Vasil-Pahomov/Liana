package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.model.AimHint
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import io.github.vasilpahomov.lianamapper.base.model.SimOptions
import io.github.vasilpahomov.lianamapper.base.model.SimShape
import io.github.vasilpahomov.lianamapper.base.model.SimStation
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PreviewAnalyzerTest {
    private val analyzer = DefaultPreviewAnalyzer()

    /** One blink of the aiming phase: a dark frame and a lit one, as the camera would deliver them. */
    private fun look(
        sim: SyntheticGarland,
        station: SimStation,
        level: Int,
        maxLevel: Int = 255,
        blink: Int = 0,
        lit: ByteArray = LedPattern.all(sim.ledCount),
    ): PreviewStats {
        val none = sim.render(LedPattern.none(sim.ledCount), level, station, 2 * blink)
        val all = sim.render(lit, level, station, 2 * blink + 1)
        return analyzer.analyze(all, none, sim.ledCount, level, maxLevel)
    }

    /** The loop of the app: show, look, set the suggested level. Returns the levels it went through. */
    private fun settle(sim: SyntheticGarland, station: SimStation, start: Int, maxLevel: Int = 255, looks: Int = 30): List<Int> {
        val levels = arrayListOf(start)
        for (blink in 0 until looks) {
            val stats = look(sim, station, levels.last(), maxLevel, blink)
            val level = levels.last()
            assertTrue(stats.suggestedLevel in 1..maxLevel, "suggested ${stats.suggestedLevel}")
            // never more than a factor of two per step (rounding of an odd level included)
            assertTrue(stats.suggestedLevel <= 2 * level && 2 * stats.suggestedLevel + 1 >= level, "$level -> ${stats.suggestedLevel}")
            assertEquals(stats.suggestedLevel == level, stats.levelSettled(level))
            levels += stats.suggestedLevel
        }
        return levels
    }

    /** Looks until the suggested level was the level shown for the first time. */
    private fun stepsToSettle(levels: List<Int>): Int {
        for (i in 0 until levels.size - 1) if (levels[i + 1] == levels[i]) return i
        return levels.size
    }

    /**
     * The analysis has no memory, so a level whose median sits right at an end of the band can be found fine
     * for a few looks and then be left. That may happen; a return to a level that was left may not.
     */
    private fun assertNoSwing(levels: List<Int>, tag: String) {
        val visited = ArrayList<Int>()
        for (level in levels) if (visited.lastOrNull() != level) visited += level
        assertEquals(visited.distinct(), visited, "$tag: the level came back to one it had left: $levels")
        val settled = stepsToSettle(levels)
        val later = levels.drop(settled).distinct().size - 1
        assertTrue(later <= 2, "$tag: $later more steps after it had settled: $levels")
        assertTrue(levels.takeLast(8).distinct().size == 1, "$tag: still moving: $levels")
    }

    @Test
    fun `the level loop settles within 6 steps from level 1 and from level 100, near and far`() {
        for (shape in SimShape.entries) for (leds in listOf(50, 200)) for (distance in listOf(0.7, 1.0, 2.0, 3.0)) for (start in listOf(1, 100)) {
            val sim = garland(SimOptions(ledCount = leds, shape = shape, handShakePx = 1.0, seed = 3))
            val station = sim.station(-70.0, distance = sim.defaultDistance * distance)
            val levels = settle(sim, station, start)
            val steps = stepsToSettle(levels)
            val settled = look(sim, station, levels[steps], blink = steps)
            val tag = "$shape N=$leds distance x$distance from $start"
            println(
                "preview $tag: ${levels.take(steps + 1)} in $steps steps, median peak ${"%.2f".format(settled.medianPeak)}, " +
                    "clipped ${"%.2f".format(settled.clippedShare)}, ${settled.blobCount} spots, ${settled.hints}" +
                    (if (levels.last() != levels[steps]) "; later ${levels.drop(steps).distinct()}" else ""),
            )
            assertTrue(steps <= 6, "$tag: $steps steps: $levels")
            assertTrue(settled.levelSettled(levels[steps]), tag)
            assertTrue(settled.medianPeak in 0.25..0.70, "$tag: median peak ${settled.medianPeak}")
            assertTrue(settled.clippedShare <= 0.10, "$tag: clipped ${settled.clippedShare}")
            assertNoSwing(levels, tag)
            // where it ends up is as good
            val last = look(sim, station, levels.last(), blink = 100)
            assertTrue(last.medianPeak in 0.24..0.72 && last.clippedShare <= 0.12, "$tag: at the end ${last.medianPeak}, ${last.clippedShare}")
        }
    }

    @Test
    fun `the level it settles on is about the same from below and from above`() {
        val sim = garland(SimOptions(ledCount = 200))
        for (distance in listOf(0.8, 1.0, 1.5, 2.5)) {
            val station = sim.station(20.0, distance = sim.defaultDistance * distance)
            val up = settle(sim, station, 1).last()
            val down = settle(sim, station, 255).last()
            // both ends are inside the band of good levels, which is 2.8 wide
            assertTrue(maxOf(up, down) <= 2.8 * minOf(up, down) + 1, "distance x$distance: $up from below, $down from above")
            // a LED four times as far away needs sixteen times the level
            val expected = 0.42 / (sim.options.ledGain / (distance * distance))
            assertTrue(up > 0.5 * expected && up < 2.0 * expected, "distance x$distance: level $up, about $expected expected")
        }
    }

    @Test
    fun `LEDs of very different brightness do not make the loop swing`() {
        for (seed in 1L..4L) for (leds in listOf(50, 200)) for (start in listOf(1, 100)) {
            val sim = roughGarland(SimOptions(ledCount = leds, seed = seed, handShakePx = 1.0))
            val station = sim.station(60.0 * seed)
            val levels = settle(sim, station, start, looks = 40)
            val steps = stepsToSettle(levels)
            val stats = look(sim, station, levels.last(), blink = 100)
            val tag = "uneven LEDs N=$leds seed=$seed from $start"
            println(
                "preview $tag: ${levels.take(steps + 1)} in $steps steps" +
                    (if (levels.last() != levels[steps]) ", later ${levels.drop(steps).distinct()}" else "") +
                    "; at the end median peak ${"%.2f".format(stats.medianPeak)}, clipped ${"%.2f".format(stats.clippedShare)}",
            )
            assertTrue(steps <= 7, "$tag: $levels")
            assertNoSwing(levels, tag)
            assertTrue(stats.medianPeak in 0.24..0.72, "$tag: median peak ${stats.medianPeak}")
        }
    }

    @Test
    fun `it reports the spots, their bounds, the background and the exposure`() {
        val sim = garland(SimOptions(ledCount = 200, shape = SimShape.PLANE_ZIGZAG))
        val station = sim.station(-90.0)
        val stats = look(sim, station, 8)
        assertEquals(200, stats.blobCount)
        assertEquals(stats.blobs.size, stats.blobCount)
        // every spot is a LED, within a fraction of a pixel (the dark frame is frame 0, the lit one frame 1)
        val truth = (0 until 200).map { sim.imagePosition(it, station, 1)!! }
        for (blob in stats.blobs) {
            val nearest = truth.minOf { kotlin.math.hypot(it.x - blob.x, it.y - blob.y) }
            assertTrue(nearest < 0.3, "a spot at ${blob.x}, ${blob.y} is $nearest px from the nearest LED")
            assertTrue(blob.radiusPx in 1.0..2.5, "radius ${blob.radiusPx}")
            assertTrue(blob.peak in 0.2..0.8, "peak ${blob.peak}")
        }
        val bounds = assertNotNull(stats.bounds)
        assertEquals(4, bounds.size)
        val w = sim.options.width
        val h = sim.options.height
        assertEquals((truth.minOf { it.x } + 0.5) / w, bounds[0], 0.002)
        assertEquals((truth.minOf { it.y } + 0.5) / h, bounds[1], 0.002)
        assertEquals((truth.maxOf { it.x } + 0.5) / w, bounds[2], 0.002)
        assertEquals((truth.maxOf { it.y } + 0.5) / h, bounds[3], 0.002)
        assertEquals(12.0, stats.backgroundLevel, 1.0)
        assertEquals(0.0, stats.clippedShare)
        // level 8 on this garland: about half of the full scale, less the sampling of the peak
        assertTrue(stats.medianPeak in 0.35..0.55, "median peak ${stats.medianPeak}")
        assertEquals(8, stats.suggestedLevel)
        assertTrue(stats.levelSettled(8))
        assertEquals(listOf(AimHint.LOOKS_GOOD), stats.hints)

        // the same garland far too bright: every spot clips, the level is to be halved
        val bright = look(sim, station, 60)
        assertEquals(200, bright.blobCount)
        assertEquals(1.0, bright.clippedShare)
        assertEquals(1.0, bright.medianPeak)
        assertEquals(30, bright.suggestedLevel)
        assertFalse(bright.levelSettled(60))
        assertFalse(AimHint.LOOKS_GOOD in bright.hints)
        assertFalse(AimHint.TOO_BRIGHT in bright.hints, "the level can still go down")
        assertTrue(bright.blobs.all { it.peak == 1.0 && it.radiusPx > 1.5 })

        // and too faint: twice the level at most
        val faint = look(sim, station, 1)
        assertEquals(200, faint.blobCount)
        assertTrue(faint.medianPeak in 0.03..0.08, "median peak ${faint.medianPeak}")
        assertEquals(2, faint.suggestedLevel)
        assertFalse(AimHint.TOO_DIM in faint.hints, "the level can still go up")
    }

    @Test
    fun `a suggestion aims at the middle of the band`() {
        val sim = garland(SimOptions(ledCount = 200, shape = SimShape.PLANE_ZIGZAG))
        val station = sim.station(-90.0)
        // level 3 gives a median of about 0.16: 0.42 is 2.6 times that, the step is limited to 2
        assertEquals(6, look(sim, station, 3).suggestedLevel)
        // level 5 gives about 0.27: fine already
        assertEquals(5, look(sim, station, 5).suggestedLevel)
        // level 14 gives about 0.77, above the band but not clipped: back to about 0.42
        assertTrue(look(sim, station, 14).suggestedLevel in 7..8)
        // a level outside 1..maxLevel is taken into the range first: these frames are fine at the limit
        val none = sim.render(LedPattern.none(200), 10, station, 0)
        val all = sim.render(LedPattern.all(200), 10, station, 1)
        assertEquals(10, analyzer.analyze(all, none, 200, 99, 10).suggestedLevel)
        assertFalse(analyzer.analyze(all, none, 200, 99, 10).levelSettled(99))
    }

    @Test
    fun `no garland in sight`() {
        val sim = garland(SimOptions(ledCount = 200))
        val station = sim.station(0.0)
        // the "lit" frame shows nothing: the garland is off, or the camera looks elsewhere
        val stats = look(sim, station, 8, lit = LedPattern.none(200))
        assertEquals(0, stats.blobCount)
        assertNull(stats.bounds)
        assertEquals(0.0, stats.medianPeak)
        assertEquals(0.0, stats.clippedShare)
        assertEquals(12.0, stats.backgroundLevel, 1.0)
        assertEquals(listOf(AimHint.NO_LEDS_VISIBLE), stats.hints)
        // perhaps the LEDs are only too faint to be found: try brighter, up to the limit
        assertEquals(16, stats.suggestedLevel)
        assertEquals(20, look(sim, station, 12, maxLevel = 20, lit = LedPattern.none(200)).suggestedLevel)
        assertEquals(20, look(sim, station, 20, maxLevel = 20, lit = LedPattern.none(200)).suggestedLevel)

        // one stray light is not a garland either
        val single = look(sim, station, 8, lit = LedPattern.single(200, (0 until 200).first { sim.visible(it, station) }))
        assertEquals(1, single.blobCount)
        assertTrue(AimHint.NO_LEDS_VISIBLE in single.hints)
        assertNotNull(single.bounds)
    }

    /**
     * [frame] with the light of the garland on a textured wall added over a disc: smooth across the disc, with a
     * maximum in many of the cells of [cellPx] of the texture. What the camera sees pointed past the garland.
     */
    private fun withStrayLight(frame: LumaFrame, cx: Double, cy: Double, radiusPx: Double, addLuma: Double, cellPx: Int = 6): LumaFrame {
        val random = java.util.Random(7)
        val gw = frame.width / cellPx + 2
        val gh = frame.height / cellPx + 2
        val grid = FloatArray(gw * gh) { 0.4f + 0.6f * random.nextFloat() }
        val data = frame.data.copyOf()
        for (y in 0 until frame.height) {
            for (x in 0 until frame.width) {
                val d2 = ((x - cx) * (x - cx) + (y - cy) * (y - cy)) / (radiusPx * radiusPx)
                if (d2 >= 1.0) continue
                val gx = x.toDouble() / cellPx
                val gy = y.toDouble() / cellPx
                val ix = gx.toInt()
                val iy = gy.toInt()
                val fx = gx - ix
                val fy = gy - iy
                val top = grid[iy * gw + ix] * (1 - fx) + grid[iy * gw + ix + 1] * fx
                val bottom = grid[(iy + 1) * gw + ix] * (1 - fx) + grid[(iy + 1) * gw + ix + 1] * fx
                val texture = top * (1 - fy) + bottom * fy
                val i = y * frame.width + x
                val value = (data[i].toInt() and 0xFF) + addLuma * (1.0 - d2) * texture
                data[i] = value.roundToInt().coerceIn(0, 255).toByte()
            }
        }
        return LumaFrame(frame.width, frame.height, data, frame.timestampNs)
    }

    @Test
    fun `stray light is no reason to raise the level or the exposure`() {
        val sim = garland(SimOptions(ledCount = 30, shape = SimShape.PLANE_ZIGZAG))
        val station = sim.station(-90.0)
        val none = sim.render(LedPattern.none(30), 8, station, 0)

        // pointed past the garland at a wall it lights: hundreds of faint maxima and not one LED
        val wall = withStrayLight(none, 640.0, 480.0, 300.0, addLuma = 70.0)
        for ((level, cap) in listOf(4 to 255, 20 to 20)) {
            val stats = analyzer.analyze(wall, none, 30, level, cap)
            assertTrue(stats.blobCount > 3 * 30, "${stats.blobCount} spots")
            assertTrue(stats.suggestedLevel <= level, "level $level/$cap -> ${stats.suggestedLevel}")
            assertTrue(AimHint.STRAY_LIGHT in stats.hints, "${stats.hints}")
            assertFalse(AimHint.TOO_DIM in stats.hints, "${stats.hints}")
            assertFalse(AimHint.LOOKS_GOOD in stats.hints)
        }

        // the garland at a good level, and its light on the wall beside it: judged by the LEDs alone
        val all = sim.render(LedPattern.all(30), 8, station, 1)
        val clean = analyzer.analyze(all, none, 30, 8, 255)
        assertEquals(8, clean.suggestedLevel)
        val bounds = assertNotNull(clean.bounds)
        // a disc in the corner farthest from every LED
        val corners = listOf(150.0 to 150.0, 1130.0 to 150.0, 150.0 to 810.0, 1130.0 to 810.0)
        fun clearance(c: Pair<Double, Double>) = clean.blobs.minOf { kotlin.math.hypot(it.x - c.first, it.y - c.second) }
        val (cx, cy) = corners.maxBy(::clearance)
        assertTrue(clearance(cx to cy) > 150.0, "no corner is free of LEDs")
        val mixed = analyzer.analyze(withStrayLight(all, cx, cy, 140.0, addLuma = 70.0), none, 30, 8, 255)
        assertTrue(mixed.blobCount > 3 * 30, "${mixed.blobCount} spots")
        assertEquals(clean.medianPeak, mixed.medianPeak, 0.02)
        assertEquals(clean.clippedShare, mixed.clippedShare)
        assertEquals(8, mixed.suggestedLevel)
        assertTrue(AimHint.STRAY_LIGHT in mixed.hints, "${mixed.hints}")
        for (k in 0 until 4) assertEquals(bounds[k], assertNotNull(mixed.bounds)[k], 0.01)
    }

    @Test
    fun `faint LEDs beside stray light get a higher level, never a higher exposure`() {
        val sim = garland(SimOptions(ledCount = 30, shape = SimShape.PLANE_ZIGZAG))
        val station = sim.station(-90.0)
        val none = sim.render(LedPattern.none(30), 2, station, 0)
        val all = sim.render(LedPattern.all(30), 2, station, 1)
        // level 2 is far too faint for this garland: without stray light the level goes up
        val clean = analyzer.analyze(all, none, 30, 2, 255)
        assertTrue(clean.medianPeak < 0.25, "median peak ${clean.medianPeak}")
        assertTrue(clean.suggestedLevel > 2, "level 2 -> ${clean.suggestedLevel}")
        // and at the limit of the level it asks the camera for more light
        assertTrue(AimHint.TOO_DIM in analyzer.analyze(all, none, 30, 2, 2).hints)

        // the light of the garland on a wall beside it, fainter than the LEDs: a hundred maxima and more
        val corners = listOf(150.0 to 150.0, 1130.0 to 150.0, 150.0 to 810.0, 1130.0 to 810.0)
        fun clearance(c: Pair<Double, Double>) = clean.blobs.minOf { kotlin.math.hypot(it.x - c.first, it.y - c.second) }
        val (cx, cy) = corners.maxBy(::clearance)
        assertTrue(clearance(cx to cy) > 150.0, "no corner is free of LEDs")
        val lit = withStrayLight(all, cx, cy, 140.0, addLuma = 40.0)
        val mixed = analyzer.analyze(lit, none, 30, 2, 255)
        assertTrue(mixed.blobCount > 3 * 30, "${mixed.blobCount} spots")
        assertEquals(clean.medianPeak, mixed.medianPeak, 0.02)
        // the brightest 30 spots are the LEDs: the level goes up, as far as without the stray light at most
        assertTrue(
            mixed.suggestedLevel in 3..clean.suggestedLevel,
            "level 2 -> ${mixed.suggestedLevel}, ${clean.suggestedLevel} without the stray light",
        )
        assertTrue(AimHint.STRAY_LIGHT in mixed.hints, "${mixed.hints}")
        assertFalse(AimHint.TOO_DIM in mixed.hints, "${mixed.hints}")
        // at the limit of the level the camera is not asked for more light: that would light up the wall
        val atLimit = analyzer.analyze(lit, none, 30, 2, 2)
        assertEquals(2, atLimit.suggestedLevel)
        assertTrue(AimHint.STRAY_LIGHT in atLimit.hints, "${atLimit.hints}")
        assertFalse(AimHint.TOO_DIM in atLimit.hints, "${atLimit.hints}")
    }

    @Test
    fun `LEDs blown up into one or two blobs are far too bright, not missing`() {
        val sim = garland(SimOptions(ledCount = 30))
        val station = sim.station(0.0)
        val none = sim.render(LedPattern.none(30), 8, station, 0)
        val data = none.data.copyOf()
        for ((cx, cy) in listOf(500 to 400, 700 to 520)) {
            for (y in cy - 45..cy + 45) for (x in cx - 45..cx + 45) {
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= 45 * 45) data[y * none.width + x] = 255.toByte()
            }
        }
        val blobs = LumaFrame(none.width, none.height, data, 1L)
        val high = analyzer.analyze(blobs, none, 30, 40, 100)
        assertTrue(high.blobCount in 1..2, "${high.blobCount} spots")
        assertEquals(20, high.suggestedLevel)
        assertFalse(AimHint.NO_LEDS_VISIBLE in high.hints, "${high.hints}")
        assertFalse(AimHint.LOOKS_GOOD in high.hints)
        // at level 1 only the camera can help
        val low = analyzer.analyze(blobs, none, 30, 1, 100)
        assertEquals(1, low.suggestedLevel)
        assertTrue(AimHint.TOO_BRIGHT in low.hints, "${low.hints}")
        // where one or two blobs are tells nothing about the size of the garland or the distance to it
        for (stats in listOf(high, low)) {
            assertFalse(AimHint.COME_CLOSER in stats.hints, "${stats.hints}")
            assertFalse(AimHint.STEP_BACK in stats.hints, "${stats.hints}")
        }
    }

    @Test
    fun `one small clipped spot is no blown garland`() {
        val sim = garland(SimOptions(ledCount = 30))
        val station = sim.station(0.0)
        val none = sim.render(LedPattern.none(30), 8, station, 0)
        // about 80 pixels clipped: a single LED at the size of its core on a phone, or a lamp
        val data = none.data.copyOf()
        val cx = 600
        val cy = 450
        for (y in cy - 5..cy + 5) for (x in cx - 5..cx + 5) {
            if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= 5 * 5) data[y * none.width + x] = 255.toByte()
        }
        val spot = LumaFrame(none.width, none.height, data, 1L)
        val stats = analyzer.analyze(spot, none, 30, 40, 100)
        assertTrue(stats.blobCount in 1..2, "${stats.blobCount} spots")
        assertEquals(1.0, stats.clippedShare)
        // no garland in sight: perhaps its LEDs are too faint to be found, so brighter rather than darker
        assertTrue(AimHint.NO_LEDS_VISIBLE in stats.hints, "${stats.hints}")
        assertEquals(80, stats.suggestedLevel)
        // nor is it "too bright" at level 1
        val low = analyzer.analyze(spot, none, 30, 1, 100)
        assertEquals(2, low.suggestedLevel)
        assertTrue(AimHint.NO_LEDS_VISIBLE in low.hints, "${low.hints}")
        assertFalse(AimHint.TOO_BRIGHT in low.hints, "${low.hints}")
    }

    @Test
    fun `a blurred LED near the camera does not make the level swing`() {
        val sim = garland(SimOptions(ledCount = 30))
        val none = sim.render(LedPattern.none(30), 8, sim.station(0.0), 0)
        // One LED close to the camera and out of focus, and nothing else: what clips of it is a solid disc that
        // grows by 180 px with every doubling of the level, as that of a Gaussian spot of a sigma of 6.4 px does.
        // Nothing up to level 5, then 97 pixels at level 8, 285 at 16, 465 at 32 and 641 at 64.
        fun blurredLed(level: Int): LumaFrame {
            val data = none.data.copyOf()
            val r2 = (100.0 + 180.0 * log2(level / 8.0)) / PI
            val r = ceil(sqrt(r2.coerceAtLeast(0.0))).toInt()
            val cx = 600
            val cy = 450
            for (y in cy - r..cy + r) for (x in cx - r..cx + r) {
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r2) data[y * none.width + x] = 255.toByte()
            }
            return LumaFrame(none.width, none.height, data, 1L)
        }

        for (start in listOf(1, 64)) {
            val levels = arrayListOf(start)
            repeat(12) {
                val level = levels.last()
                val stats = analyzer.analyze(blurredLed(level), none, 30, level, 255)
                assertTrue(stats.blobCount <= 2, "level $level: ${stats.blobCount} spots")
                levels += stats.suggestedLevel
            }
            // From below the level doubles while the disc is under 200 px, from above it is halved while the disc
            // is a blown blob of 400 px or more. Both stop at 16: doubling that would make the disc a blown blob,
            // and the look after that would halve the level back to 16.
            assertEquals(16, levels.last(), "from $start: $levels")
            assertNoSwing(levels, "a blurred LED from $start")
        }
        // where it stops there is still no garland in sight
        val held = analyzer.analyze(blurredLed(16), none, 30, 16, 255)
        assertEquals(16, held.suggestedLevel)
        assertTrue(AimHint.NO_LEDS_VISIBLE in held.hints, "${held.hints}")
        assertFalse(AimHint.LOOKS_GOOD in held.hints)
    }

    @Test
    fun `few LEDs in sight`() {
        val sim = garland(SimOptions(ledCount = 200))
        val station = sim.station(0.0)
        val some = ByteArray(LedPattern.maskSize(200))
        for (led in 0 until 200 step 8) some[led shr 3] = (some[led shr 3].toInt() or (1 shl (led and 7))).toByte()
        val stats = look(sim, station, 8, lit = some)
        assertTrue(stats.blobCount in 5..20, "${stats.blobCount} spots")
        assertTrue(AimHint.FEW_LEDS_VISIBLE in stats.hints, "${stats.hints}")
        assertFalse(AimHint.NO_LEDS_VISIBLE in stats.hints)
        assertFalse(AimHint.LOOKS_GOOD in stats.hints)
        // half of a tree is what one gets to see of it: that is not "few"
        assertFalse(AimHint.FEW_LEDS_VISIBLE in look(sim, station, 8).hints)
    }

    @Test
    fun `a bright room`() {
        for (background in listOf(70, 130)) {
            val sim = garland(SimOptions(ledCount = 200, background = background))
            val station = sim.station(0.0)
            val level = settle(sim, station, 8).last()
            val stats = look(sim, station, level)
            assertEquals(background.toDouble(), stats.backgroundLevel, 1.0)
            assertTrue(AimHint.DIM_THE_ROOM in stats.hints, "${stats.hints}")
            assertFalse(AimHint.LOOKS_GOOD in stats.hints)
            // the garland is still found
            assertTrue(stats.blobCount in 70..110, "${stats.blobCount} spots")
        }
        val dim = garland(SimOptions(ledCount = 200, background = 40))
        assertFalse(AimHint.DIM_THE_ROOM in look(dim, dim.station(0.0), 8).hints)
    }

    @Test
    fun `too bright at the lowest level, too dim at the highest`() {
        // LEDs that clip at level 1: only the camera can help
        val glaring = garland(SimOptions(ledCount = 200, ledGain = 1.5))
        val station = glaring.station(0.0)
        val bright = look(glaring, station, 1)
        assertTrue(bright.clippedShare > 0.9)
        assertEquals(1, bright.suggestedLevel)
        assertTrue(AimHint.TOO_BRIGHT in bright.hints, "${bright.hints}")
        assertFalse(AimHint.LOOKS_GOOD in bright.hints)
        // at a higher level the answer is "lower it", not yet "too bright"
        assertFalse(AimHint.TOO_BRIGHT in look(glaring, station, 2).hints)
        assertEquals(1, look(glaring, station, 2).suggestedLevel)

        // hardly a spot clips at level 1, but the median is above the band: at level 2 the loop would go down
        // to 1, and at 1 it cannot go any lower - that is not a garland that looks good
        val curtain = garland(SimOptions(ledCount = 200, shape = SimShape.PLANE_ZIGZAG, ledGain = 0.85))
        val front = curtain.station(-90.0)
        val high = look(curtain, front, 1)
        assertTrue(high.medianPeak > 0.70 && high.clippedShare <= 0.10, "median ${high.medianPeak}, clipped ${high.clippedShare}")
        assertEquals(1, high.suggestedLevel)
        assertEquals(listOf(AimHint.TOO_BRIGHT), high.hints)
        assertEquals(1, look(curtain, front, 2).suggestedLevel)

        // the unit allows level 6 at most and the camera is far away
        val sim = garland(SimOptions(ledCount = 200))
        val far = sim.station(0.0, distance = sim.defaultDistance * 2.5)
        val dim = look(sim, far, 6, maxLevel = 6)
        assertTrue(dim.medianPeak < 0.25)
        assertEquals(6, dim.suggestedLevel)
        assertTrue(AimHint.TOO_DIM in dim.hints, "${dim.hints}")
        assertFalse(AimHint.LOOKS_GOOD in dim.hints)
        // below the limit the level simply goes up
        val rising = look(sim, far, 4, maxLevel = 6)
        assertEquals(6, rising.suggestedLevel)
        assertFalse(AimHint.TOO_DIM in rising.hints)
        // and with a higher limit there is nothing to complain about
        assertFalse(AimHint.TOO_DIM in look(sim, far, 6, maxLevel = 100).hints)
    }

    @Test
    fun `too close and too far`() {
        val sim = garland(SimOptions(ledCount = 200))
        fun at(distance: Double): PreviewStats {
            val station = sim.station(0.0, distance = sim.defaultDistance * distance)
            return look(sim, station, settle(sim, station, 8).last())
        }

        val close = at(0.6)
        assertTrue(AimHint.STEP_BACK in close.hints, "${close.hints}")
        assertFalse(AimHint.COME_CLOSER in close.hints)
        assertFalse(AimHint.LOOKS_GOOD in close.hints)
        val bounds = close.bounds!!
        assertTrue(bounds[1] < 0.03 || bounds[3] > 0.97, "the garland reaches the border: ${bounds.toList()}")

        val far = at(3.5)
        assertTrue(AimHint.COME_CLOSER in far.hints, "${far.hints}")
        assertFalse(AimHint.STEP_BACK in far.hints)
        val small = far.bounds!!
        assertTrue(small[2] - small[0] < 0.33 && small[3] - small[1] < 0.33)

        val right = at(1.0)
        assertEquals(listOf(AimHint.LOOKS_GOOD), right.hints)
        val whole = right.bounds!!
        assertTrue(whole[3] - whole[1] > 0.6 && whole[1] > 0.03 && whole[3] < 0.97, "${whole.toList()}")
        // a little farther is still fine
        assertEquals(listOf(AimHint.LOOKS_GOOD), at(1.6).hints)
    }

    @Test
    fun `hints come most important first`() {
        // far away in a bright room with a low limit: everything at once
        val sim = garland(SimOptions(ledCount = 200, background = 100))
        val station = sim.station(0.0, distance = sim.defaultDistance * 3.5)
        val stats = look(sim, station, 20, maxLevel = 20)
        assertTrue(stats.hints.size >= 2, "${stats.hints}")
        assertEquals(stats.hints.sortedBy { it.ordinal }, stats.hints)
        assertEquals(stats.hints.distinct(), stats.hints)
    }

    @Test
    fun `the analysis keeps nothing from one call to the next`() {
        val sim = garland(SimOptions(ledCount = 200))
        val small = garland(SimOptions(ledCount = 50, width = 320, height = 240, focalPx = 250.0))
        val station = sim.station(0.0)
        val first = look(sim, station, 8)
        // another picture, another size, another instance in between
        look(small, small.station(0.0), 60)
        look(sim, sim.station(120.0), 3)
        val again = look(sim, station, 8)
        val other = DefaultPreviewAnalyzer().analyze(
            sim.render(LedPattern.all(200), 8, station, 1), sim.render(LedPattern.none(200), 8, station, 0), 200, 8, 255,
        )
        for (stats in listOf(again, other)) {
            assertEquals(first.blobs, stats.blobs)
            assertEquals(first.suggestedLevel, stats.suggestedLevel)
            assertEquals(first.hints, stats.hints)
            assertEquals(first.medianPeak, stats.medianPeak)
            assertEquals(first.bounds!!.toList(), stats.bounds!!.toList())
        }
    }

    @Test
    fun `frames of different sizes are refused`() {
        assertFailsWith<IllegalArgumentException> {
            analyzer.analyze(LumaFrame(64, 48, ByteArray(64 * 48)), LumaFrame(48, 64, ByteArray(64 * 48)), 10, 8, 100)
        }
        // an absurd limit or level does not break it
        val blank = LumaFrame(64, 48, ByteArray(64 * 48))
        assertEquals(1, analyzer.analyze(blank, blank, 10, 8, 0).suggestedLevel)
        assertEquals(2, analyzer.analyze(blank, blank, 10, -3, 5).suggestedLevel)
        assertEquals(listOf(AimHint.NO_LEDS_VISIBLE), analyzer.analyze(blank, blank, 10, 8, 100).hints)
    }

    @Test
    fun `the analysis is fast`() {
        // the analysis stream of the app; a long garland, so that there is a lot to find
        for (leds in listOf(200, 1024)) {
            val sim = garland(SimOptions(ledCount = leds, width = 1600, height = 1200, focalPx = 1250.0))
            val station = sim.station(-50.0)
            val none = sim.render(LedPattern.none(leds), 8, station, 0)
            val all = sim.render(LedPattern.all(leds), 8, station, 1)
            repeat(30) { analyzer.analyze(all, none, leds, 8, 255) }
            val times = DoubleArray(30)
            var spots = 0
            for (i in times.indices) {
                val start = System.nanoTime()
                spots = analyzer.analyze(all, none, leds, 8, 255).blobCount
                times[i] = (System.nanoTime() - start) / 1e6
            }
            times.sort()
            println("timing: preview analysis 1600x1200, $leds LEDs ($spots spots): median ${"%.1f".format(times[times.size / 2])} ms, worst ${"%.1f".format(times.last())} ms")
            assertTrue(times[times.size / 2] < 40.0, "an analysis takes ${times[times.size / 2]} ms")
            assertTrue(abs(spots - (0 until leds).count { sim.visible(it, station) }) < 0.15 * leds)
        }
    }
}

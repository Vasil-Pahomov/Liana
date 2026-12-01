package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.SimOptions
import io.github.vasilpahomov.lianamapper.base.model.SimShape
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GarlandSimulatorTest {

    /** No noise, no flicker, no halo, a black room: what is left is the LEDs alone. */
    private val clean = SimOptions(noise = 0.0, flicker = 0.0, haloShare = 0.0, background = 0)

    private fun linear(frame: LumaFrame, i: Int): Double = Srgb.toLinear[frame.data[i].toInt() and 0xFF].toDouble()

    /** Sum of the linear light of a frame above [floor], with its centroid. */
    private class Light(val sum: Double, val x: Double, val y: Double, val peakLuma: Int)

    private fun light(frame: LumaFrame, floor: Double = 0.0): Light {
        var sum = 0.0
        var sx = 0.0
        var sy = 0.0
        var peak = 0
        for (y in 0 until frame.height) for (x in 0 until frame.width) {
            val luma = frame.at(x, y)
            if (luma > peak) peak = luma
            val v = Srgb.toLinear[luma] - floor
            if (v <= 0.0) continue
            sum += v
            sx += v * x
            sy += v * y
        }
        return Light(sum, if (sum > 0) sx / sum else Double.NaN, if (sum > 0) sy / sum else Double.NaN, peak)
    }

    private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]

    // ------------------------------------------------------------------------------------------ the garland

    @Test
    fun `the simulator is what its options say`() {
        val options = SimOptions(ledCount = 77, width = 800, height = 600, focalPx = 640.0, seed = 9)
        val sim = DefaultGarlandSimulatorFactory().create(options)
        assertEquals(options, sim.options)
        assertEquals(77, sim.ledCount)
        assertEquals(77, sim.truth.size)
        assertEquals(CameraIntrinsics.centered(800, 600, 640.0), sim.intrinsics)
        val frame = sim.render(LedPattern.all(77), 8, sim.station(0.0), 0)
        assertEquals(800, frame.width)
        assertEquals(600, frame.height)
        // the defaults of the factory are the defaults of the options
        assertEquals(SimOptions(), DefaultGarlandSimulatorFactory().create().options)
        assertFailsWith<IllegalArgumentException> { DefaultGarlandSimulatorFactory().create(SimOptions(ledCount = 0)) }
    }

    @Test
    fun `a helix on a cone climbs and narrows, with irregularities`() {
        for (n in listOf(50, 200, 600)) {
            val truth = garland(SimOptions(ledCount = n)).truth
            val radius = truth.map { hypot(it.x, it.y) }
            assertTrue(truth.all { it.z in 0.0..2.0 }, "a tree stands on the ground and is not taller than a room")
            assertTrue(truth.maxOf { it.z } - truth.minOf { it.z } > 1.2)
            // the first LED is at the bottom, the last at the top
            assertTrue(truth.take(n / 5).map { it.z }.average() < truth.takeLast(n / 5).map { it.z }.average() - 0.8)
            assertTrue(radius.take(n / 5).average() > 2.5 * radius.takeLast(n / 5).average(), "wide at the bottom")
            // it goes around the axis several times, always the same way
            var turned = 0.0
            for (i in 1 until n) {
                var step = atan2(truth[i].y, truth[i].x) - atan2(truth[i - 1].y, truth[i - 1].x)
                while (step > Math.PI) step -= 2 * Math.PI
                while (step < -Math.PI) step += 2 * Math.PI
                turned += step
            }
            assertTrue(abs(turned) > 2 * Math.PI * 2, "N=$n: ${turned / (2 * Math.PI)} turns")
            // LEDs sit at about equal distances along the wire, but not at exactly equal ones
            val pitch = (1 until n).map { truth[it].distanceTo(truth[it - 1]) }
            val typical = median(pitch)
            assertTrue(pitch.all { it > 0.3 * typical && it < 2.0 * typical }, "N=$n: pitch ${pitch.min()}..${pitch.max()}, typically $typical")
            val spread = sqrt(pitch.map { (it - typical) * (it - typical) }.average()) / typical
            assertTrue(spread in 0.05..0.4, "N=$n: the pitch varies by ${"%.2f".format(spread)}")
        }
    }

    @Test
    fun `a helix on a column keeps its radius, a zigzag stays on its wall`() {
        val column = garland(SimOptions(ledCount = 200, shape = SimShape.CYLINDER_HELIX)).truth
        val radius = column.map { hypot(it.x, it.y) }
        val typical = median(radius)
        assertTrue(typical in 0.15..0.35)
        assertTrue(radius.all { abs(it - typical) < 0.2 * typical }, "radius ${radius.min()}..${radius.max()}")
        assertTrue(radius.max() - radius.min() > 0.005, "the wire does not lie on a perfect cylinder")
        assertTrue(column.last().z - column.first().z > 1.2)

        val wall = garland(SimOptions(ledCount = 200, shape = SimShape.PLANE_ZIGZAG)).truth
        assertTrue(wall.all { abs(it.y) < 0.05 }, "a curtain is flat")
        assertTrue(wall.any { abs(it.y) > 0.0005 }, "but not perfectly")
        assertTrue(wall.maxOf { it.x } - wall.minOf { it.x } > 1.5)
        assertTrue(wall.maxOf { it.z } - wall.minOf { it.z } > 1.0)
        assertTrue(wall.all { it.z > 0.0 })
        // the rows alternate: the wire runs to the right, then to the left, ...
        var turns = 0
        var direction = 0
        for (i in 5 until wall.size step 5) {
            val d = if (wall[i].x > wall[i - 5].x) 1 else -1
            if (direction != 0 && d != direction) turns++
            direction = d
        }
        assertTrue(turns in 4..40, "$turns changes of direction")
    }

    @Test
    fun `the garland depends on the seed and on nothing else`() {
        for (shape in SimShape.entries) {
            val a = garland(SimOptions(shape = shape, seed = 3)).truth
            val b = garland(SimOptions(shape = shape, seed = 3, noise = 9.0, handShakePx = 4.0, background = 90)).truth
            val c = garland(SimOptions(shape = shape, seed = 4)).truth
            assertEquals(a, b)
            assertTrue(a.zip(c).count { (p, q) -> p.distanceTo(q) > 0.002 } > a.size / 2, "$shape: another seed, another garland")
            // but the same kind of garland
            assertTrue(abs(a.maxOf { it.z } - c.maxOf { it.z }) < 0.1)
        }
    }

    // ------------------------------------------------------------------------------------------- the camera

    @Test
    fun `stations stand on a ring around the garland and see all of it`() {
        for (shape in SimShape.entries) for (n in listOf(20, 200, 1024)) {
            val sim = garland(SimOptions(ledCount = n, shape = shape, opaque = false))
            val middle = (sim.truth.maxOf { it.z } + sim.truth.minOf { it.z }) / 2
            var widest = 0.0
            var tallest = 0.0
            for (azimuth in -180..150 step 30) {
                val station = sim.station(azimuth.toDouble())
                val camera = station.pose.center
                val tag = "$shape N=$n azimuth=$azimuth"
                assertEquals(azimuth.toDouble(), Math.toDegrees(atan2(camera.y, camera.x)), 1e-9, tag)
                assertEquals(sim.defaultDistance, hypot(camera.x, camera.y), 1e-9, tag)
                assertEquals(middle, camera.z, 1e-9, tag)
                // it looks at the axis, horizontally, the top of the picture up
                val forward = station.pose.forward
                assertEquals(0.0, forward.z, 1e-9, tag)
                assertEquals(-1.0, (forward dot Vec3(camera.x, camera.y, 0.0).normalized()), 1e-9, tag)
                assertTrue(station.upInCamera.distanceTo(Vec3(0.0, -1.0, 0.0)) < 1e-9, "$tag: up ${station.upInCamera}")
                assertEquals(1.0, station.pose.r.determinant(), 1e-9)
                // every LED is in the picture, away from its border
                var x0 = Double.MAX_VALUE
                var x1 = -Double.MAX_VALUE
                var y0 = Double.MAX_VALUE
                var y1 = -Double.MAX_VALUE
                for (led in 0 until n) {
                    val p = assertNotNull(sim.intrinsics.project(station.pose.apply(sim.truth[led])))
                    assertTrue(sim.intrinsics.contains(p, margin = 0.03 * sim.options.height), "$tag: LED $led at $p")
                    assertTrue(sim.visible(led, station))
                    x0 = minOf(x0, p.x); x1 = maxOf(x1, p.x)
                    y0 = minOf(y0, p.y); y1 = maxOf(y1, p.y)
                }
                widest = maxOf(widest, (x1 - x0) / sim.options.width)
                tallest = maxOf(tallest, (y1 - y0) / sim.options.height)
            }
            // ... and it is not a speck in the middle either
            assertTrue(tallest > 0.45 || widest > 0.45, "$shape N=$n: the garland takes $widest x $tallest of the frame")
        }
    }

    @Test
    fun `distance and height of a station can be chosen`() {
        val sim = garland(SimOptions())
        val station = sim.station(135.0, distance = 5.0, cameraHeight = 2.5)
        val camera = station.pose.center
        assertEquals(5.0, hypot(camera.x, camera.y), 1e-9)
        assertEquals(135.0, Math.toDegrees(atan2(camera.y, camera.x)), 1e-9)
        assertEquals(2.5, camera.z, 1e-9)
        // from above it looks down at the middle of the garland: "up" leans back
        assertTrue(station.pose.forward.z < -0.1)
        assertTrue((station.pose.r * Vec3.Z).distanceTo(station.upInCamera) < 1e-12)
        assertTrue(station.upInCamera.y < -0.9 && station.upInCamera.z < -0.1, "up ${station.upInCamera}")
        assertEquals(1.0, station.upInCamera.norm, 1e-12)
        // the middle of the garland is in the middle of the picture
        val p = assertNotNull(sim.intrinsics.project(station.pose.apply(sim.center)))
        assertEquals(sim.intrinsics.cx, p.x, 1e-6)
        assertEquals(sim.intrinsics.cy, p.y, 1e-6)
    }

    @Test
    fun `the measured gravity is off by gravityErrorDeg`() {
        val sim = garland(SimOptions(gravityErrorDeg = 2.0))
        val exact = garland(SimOptions())
        val errors = (0 until 360 step 3).map { azimuth ->
            val measured = sim.station(azimuth.toDouble()).upInCamera
            val real = exact.station(azimuth.toDouble()).upInCamera
            assertEquals(1.0, measured.norm, 1e-12)
            Math.toDegrees(kotlin.math.acos((measured dot real).coerceIn(-1.0, 1.0)))
        }
        val rms = sqrt(errors.map { it * it }.average())
        assertTrue(rms in 1.4..2.6, "RMS error $rms degrees")
        assertTrue(errors.max() < 8.0)
        // the same station, the same error
        assertEquals(sim.station(77.0).upInCamera, garland(SimOptions(gravityErrorDeg = 2.0)).station(77.0).upInCamera)
        assertFalse(sim.station(77.0).upInCamera == sim.station(78.0).upInCamera)
    }

    @Test
    fun `visible is what render shows`() {
        for ((shape, azimuth, distance) in listOf(
            Triple(SimShape.CONE_HELIX, 40.0, 1.0),
            Triple(SimShape.CYLINDER_HELIX, -110.0, 1.0),
            Triple(SimShape.PLANE_ZIGZAG, -90.0, 1.0),
            // too close: a part of the garland is outside the picture
            Triple(SimShape.CONE_HELIX, 170.0, 0.5),
        )) {
            val sim = garland(SimOptions(ledCount = 120, shape = shape))
            val station = sim.station(azimuth, distance = sim.defaultDistance * distance)
            var seen = 0
            for (led in 0 until 120) {
                val frame = sim.render(LedPattern.single(120, led), 8, station, 0)
                var best = 0
                var bestAt = 0
                for (i in frame.data.indices) {
                    val v = frame.data[i].toInt() and 0xFF
                    if (v > best) {
                        best = v
                        bestAt = i
                    }
                }
                val shows = best > sim.options.background + 60
                val p = sim.intrinsics.project(station.pose.apply(sim.truth[led]))
                val tag = "$shape LED $led at $p"
                if (sim.visible(led, station)) {
                    assertTrue(shows, "$tag: visible, but the frame is dark (brightest $best)")
                    assertTrue(hypot(bestAt % frame.width - p!!.x, bestAt / frame.width - p.y) < 2.0, "$tag: the spot is elsewhere")
                    seen++
                } else if (shows) {
                    // only a LED just outside the picture may throw a part of its spot into it
                    assertTrue(p != null && !sim.intrinsics.contains(p) && sim.intrinsics.contains(p, margin = -6.0), "$tag: hidden, but a spot is there")
                }
            }
            when (shape) {
                // every LED of a curtain faces the room, about half of a tree or a column faces the camera
                SimShape.PLANE_ZIGZAG -> assertEquals(120, seen)
                else -> if (distance == 1.0) assertTrue(seen in 40..70, "$shape: $seen of 120 visible") else assertTrue(seen in 10..50, "$shape: $seen")
            }
        }
    }

    @Test
    fun `the far side shows through a garland that is not opaque, and a wall has a back`() {
        val opaque = garland(SimOptions(ledCount = 200))
        val open = garland(SimOptions(ledCount = 200, opaque = false))
        val station = opaque.station(10.0)
        val all = LedPattern.all(200)
        assertEquals(200, (0 until 200).count { open.visible(it, station) })
        val some = (0 until 200).count { opaque.visible(it, station) }
        assertTrue(some in 70..110, "$some of 200")
        val ratio = light(open.render(all, 8, station, 0), 0.02).sum / light(opaque.render(all, 8, station, 0), 0.02).sum
        assertTrue(ratio in 1.7..2.6, "light of the open garland against the opaque one: $ratio")

        val wall = garland(SimOptions(ledCount = 100, shape = SimShape.PLANE_ZIGZAG))
        assertEquals(100, (0 until 100).count { wall.visible(it, wall.station(-90.0)) })
        assertEquals(0, (0 until 100).count { wall.visible(it, wall.station(90.0)) })
        assertTrue(light(wall.render(LedPattern.all(100), 8, wall.station(90.0), 0)).peakLuma < 30, "the back of the wall is dark")
        assertFalse(wall.visible(-1, wall.station(-90.0)))
        assertFalse(wall.visible(100, wall.station(-90.0)))
    }

    // ------------------------------------------------------------------------------------------ the picture

    @Test
    fun `rendering is deterministic and does not depend on what was rendered before`() {
        val options = SimOptions(ledCount = 100, handShakePx = 3.0, seed = 5)
        val plan = CodingPlan(100)
        val a = garland(options)
        val station = a.station(25.0)
        val first = a.render(plan.patterns[1].mask, 8, station, 7)
        val other = a.render(plan.patterns[4].mask, 8, station, 3)
        val again = a.render(plan.patterns[1].mask, 8, station, 7)
        assertContentEquals(first.data, again.data)

        // another instance, asked in another order
        val b = garland(options)
        assertContentEquals(other.data, b.render(plan.patterns[4].mask, 8, b.station(25.0), 3).data)
        assertContentEquals(first.data, b.render(plan.patterns[1].mask, 8, b.station(25.0), 7).data)

        // every argument matters
        fun differs(frame: LumaFrame) = frame.data.indices.count { frame.data[it] != first.data[it] }
        assertTrue(differs(a.render(plan.patterns[1].mask, 8, station, 8)) > 1000, "another frame index: other noise, another place")
        assertTrue(differs(a.render(plan.patterns[1].mask, 9, station, 7)) > 1000, "another level")
        assertTrue(differs(a.render(plan.patterns[2].mask, 8, station, 7)) > 1000, "another mask")
        assertTrue(differs(a.render(plan.patterns[1].mask, 8, a.station(26.0), 7)) > 1000, "another station")
        assertTrue(differs(garland(options.copy(seed = 6)).let { it.render(plan.patterns[1].mask, 8, it.station(25.0), 7) }) > 1000, "another seed")
    }

    @Test
    fun `a dark frame is the ambient level with the sensor noise`() {
        for ((background, noise) in listOf(12 to 1.5, 0 to 0.0, 80 to 3.0, 200 to 0.0)) {
            val sim = garland(SimOptions(background = background, noise = noise))
            val station = sim.station(0.0)
            val dark = sim.render(LedPattern.none(200), 8, station, 4)
            val off = sim.render(LedPattern.all(200), 0, station, 4)
            for (frame in listOf(dark, off)) {
                var sum = 0.0
                var sum2 = 0.0
                for (b in frame.data) {
                    val v = (b.toInt() and 0xFF).toDouble()
                    sum += v
                    sum2 += v * v
                }
                val mean = sum / frame.data.size
                val deviation = sqrt(maxOf(0.0, sum2 / frame.data.size - mean * mean))
                assertEquals(background.toDouble(), mean, if (background == 0 && noise > 0) noise else 0.05, "background $background")
                // rounding to whole luma codes adds 1/12 to the variance
                if (background > 4 * noise) assertEquals(sqrt(noise * noise + (if (noise > 0) 1.0 / 12 else 0.0)), deviation, 0.05, "noise $noise")
            }
            // two frames do not share their noise
            if (noise > 0) {
                val next = sim.render(LedPattern.none(200), 8, station, 5)
                var product = 0.0
                for (i in dark.data.indices) product += ((dark.data[i].toInt() and 0xFF) - background) * ((next.data[i].toInt() and 0xFF) - background)
                val correlation = product / dark.data.size / (noise * noise)
                assertTrue(abs(correlation) < 0.02, "noise of two frames correlates: $correlation")
                // nor do neighbouring rows of one frame
                var rows = 0.0
                val w = dark.width
                for (i in w until dark.data.size) rows += ((dark.data[i].toInt() and 0xFF) - background) * ((dark.data[i - w].toInt() and 0xFF) - background)
                assertTrue(abs(rows / dark.data.size / (noise * noise)) < 0.02, "noise of neighbouring rows correlates")
            }
        }
    }

    @Test
    fun `a LED is as bright as ledGain, the level and the distance say`() {
        val sim = garland(clean.copy(ledCount = 60))
        val sigma = sim.options.spotSigmaPx
        for (distance in listOf(1.0, 2.0, 0.8)) {
            val station = sim.station(-30.0, distance = sim.defaultDistance * distance)
            for (led in (0 until 60).filter { sim.visible(it, station) }.take(6)) {
                val range2 = station.pose.apply(sim.truth[led]).norm2
                for (level in listOf(1, 4, 8)) {
                    val got = light(sim.render(LedPattern.single(60, led), level, station, 0))
                    // a Gaussian of that peak holds 2 pi sigma^2 times its peak
                    val peak = sim.options.ledGain * level * sim.defaultDistance * sim.defaultDistance / range2
                    assertEquals(2 * Math.PI * sigma * sigma * peak, got.sum, 0.03 * 2 * Math.PI * sigma * sigma * peak + 0.01, "LED $led level $level distance x$distance")
                    val p = sim.intrinsics.project(station.pose.apply(sim.truth[led]))!!
                    assertEquals(p.x, got.x, 0.05)
                    assertEquals(p.y, got.y, 0.05)
                }
            }
        }
        // level 8 is about half of the full scale at the default distance, and from level 17 a LED clips
        val station = sim.station(-30.0)
        val led = (0 until 60).filter { sim.visible(it, station) }
            .minBy { abs(station.pose.apply(sim.truth[it]).norm - sim.defaultDistance) }
        val relative = sim.defaultDistance * sim.defaultDistance / station.pose.apply(sim.truth[led]).norm2
        fun peakAt(level: Int) = light(sim.render(LedPattern.single(60, led), level, station, 0)).peakLuma
        val half = Srgb.toLinear[peakAt(8)].toDouble()
        // the brightest pixel is not exactly on the middle of the spot
        assertTrue(half in 0.75 * 0.48 * relative..0.48 * relative + 0.01, "level 8 peaks at $half (the LED is at ${1 / sqrt(relative)} of the default distance)")
        assertTrue(peakAt(12) < 250)
        assertEquals(255, peakAt(30))
        assertEquals(255, peakAt(255))
        assertEquals(peakAt(255), peakAt(1000), "the level is limited to 255")
    }

    @Test
    fun `the halo adds its share of light around the core`() {
        val plain = garland(clean.copy(ledCount = 60))
        val haloed = garland(clean.copy(ledCount = 60, haloShare = 0.01))
        val station = plain.station(-30.0)
        val led = (0 until 60).first { plain.visible(it, station) }
        val mask = LedPattern.single(60, led)
        val core = light(plain.render(mask, 8, station, 0)).sum
        val both = light(haloed.render(mask, 8, station, 0)).sum
        // 1 % of the peak over a sigma of 7 px against the core's 1.3 px; the faintest part is lost in the
        // rounding to luma codes
        val expected = 0.01 * (7.0 * 7.0) / (plain.options.spotSigmaPx * plain.options.spotSigmaPx)
        assertEquals(expected, both / core - 1, 0.25 * expected)
        // far from the LED nothing is lit
        val frame = haloed.render(mask, 8, station, 0)
        val p = plain.intrinsics.project(station.pose.apply(plain.truth[led]))!!
        for (y in 0 until frame.height) for (x in 0 until frame.width) {
            if (hypot(x - p.x, y - p.y) > 32) assertEquals(0, frame.at(x, y))
        }
    }

    @Test
    fun `the light of a LED flickers from frame to frame`() {
        val sim = garland(clean.copy(ledCount = 60, flicker = 0.08))
        val station = sim.station(-30.0)
        val led = (0 until 60).first { sim.visible(it, station) }
        val mask = LedPattern.single(60, led)
        val sums = (0 until 300).map { light(sim.render(mask, 6, station, it)).sum }
        val mean = sums.average()
        val spread = sqrt(sums.map { (it - mean) * (it - mean) }.average()) / mean
        assertTrue(spread in 0.06..0.10, "relative spread $spread")
        val steady = light(garland(clean.copy(ledCount = 60)).render(mask, 6, station, 0)).sum
        assertEquals(steady, mean, 0.02 * steady)
        // and two LEDs do not flicker together
        val other = (0 until 60).last { sim.visible(it, station) }
        val others = (0 until 300).map { light(sim.render(LedPattern.single(60, other), 6, station, it)).sum }
        val otherMean = others.average()
        val covariance = sums.indices.sumOf { (sums[it] - mean) * (others[it] - otherMean) } / sums.size
        val otherSpread = sqrt(others.map { (it - otherMean) * (it - otherMean) }.average())
        assertTrue(abs(covariance / (spread * mean * otherSpread)) < 0.25, "the flicker of two LEDs correlates")
    }

    @Test
    fun `the hand shake is a random walk of the frame index`() {
        val options = clean.copy(ledCount = 60, handShakePx = 2.0, seed = 11)
        val sim = garland(options)
        val station = sim.station(-30.0)
        // frame 0 is where the tripod would be
        assertEquals(0.0, centroidMotion(sim, station, 0, 0))
        val identity = sim.shake(0)
        assertEquals(1.0, identity.a)
        assertEquals(1.0, identity.e)
        assertTrue(identity.b == 0.0 && identity.c == 0.0 && identity.d == 0.0 && identity.f == 0.0)

        // steps of about handShakePx per frame and axis, at the middle of the picture
        val cx = sim.intrinsics.cx
        val cy = sim.intrinsics.cy
        val stepsX = ArrayList<Double>()
        val stepsY = ArrayList<Double>()
        var farthest = 0.0
        for (frame in 1..2000) {
            val now = sim.shake(frame)
            val before = sim.shake(frame - 1)
            stepsX += now.x(cx, cy) - before.x(cx, cy)
            stepsY += now.y(cx, cy) - before.y(cx, cy)
            farthest = maxOf(farthest, hypot(now.x(cx, cy) - cx, now.y(cx, cy) - cy))
            // a hand does not turn the picture upside down
            assertTrue(abs(now.b) < 0.05 && abs(now.a - 1) < 0.01)
        }
        for (steps in listOf(stepsX, stepsY)) {
            val rms = sqrt(steps.map { it * it }.average())
            assertTrue(rms in 1.7..2.4, "step $rms px per frame")
            assertTrue(abs(steps.average()) < 0.2)
        }
        assertTrue(farthest > 6.0, "it wanders: $farthest px")
        assertTrue(farthest < 60.0, "but not out of the picture: $farthest px")

        // a function of seed and frame index: another instance asked in another order agrees
        val again = garland(options)
        val late = again.shake(500)
        again.shake(3)
        assertEquals(sim.shake(500).c, late.c)
        assertEquals(sim.shake(500).f, late.f)
        assertEquals(sim.shake(3).c, again.shake(3).c)
        assertFalse(garland(options.copy(seed = 12)).shake(500).c == late.c)

        // the picture moves as shake() says
        val led = (0 until 60).first { sim.visible(it, station) }
        for (frame in listOf(1, 9, 40)) {
            val got = light(sim.render(LedPattern.single(60, led), 8, station, frame))
            val p = sim.imagePosition(led, station, frame)!!
            assertEquals(p.x, got.x, 0.05, "frame $frame")
            assertEquals(p.y, got.y, 0.05, "frame $frame")
        }
        assertTrue(sim.imagePosition(led, station, 40)!!.distanceTo(sim.imagePosition(led, station, 0)!!) > 1.0)

        // without a shake the frame index only changes the noise
        val still = garland(clean.copy(ledCount = 60))
        assertContentEquals(
            still.render(LedPattern.all(60), 8, station, 1).data,
            still.render(LedPattern.all(60), 8, station, 50).data,
        )
    }

    @Test
    fun `masks and levels out of range do no harm`() {
        val sim = garland(clean.copy(ledCount = 20))
        val station = sim.station(0.0)
        val all = sim.render(LedPattern.all(20), 8, station, 0)
        // a mask that is too long shows the same, one that is too short shows the LEDs it has
        assertContentEquals(all.data, sim.render(LedPattern.all(20) + byteArrayOf(-1, -1), 8, station, 0).data)
        val short = sim.render(byteArrayOf(-1), 8, station, 0)
        val firstEight = sim.render(ByteArray(3).also { it[0] = -1 }, 8, station, 0)
        assertContentEquals(firstEight.data, short.data)
        assertTrue(light(sim.render(ByteArray(0), 8, station, 0)).sum == 0.0)
        assertTrue(light(sim.render(LedPattern.all(20), -5, station, 0)).sum == 0.0)
        assertTrue(light(sim.render(LedPattern.all(20), 8, station, -3)).sum > 0.0)
    }

    @Test
    fun `rendering is fast`() {
        // the demo mode renders this live
        for (shape in SimShape.entries) {
            val sim = garland(SimOptions(ledCount = 200, shape = shape, handShakePx = 1.0))
            val station = sim.station(-80.0)
            val plan = CodingPlan(200)
            val visible = (0 until 200).count { sim.visible(it, station) }
            repeat(300) { sim.render(plan.patterns[it % plan.frameCount].mask, 8, station, it) }
            val times = DoubleArray(300)
            val allLit = DoubleArray(50)
            for (i in times.indices) {
                val start = System.nanoTime()
                sim.render(plan.patterns[i % plan.frameCount].mask, 8, station, i)
                times[i] = (System.nanoTime() - start) / 1e6
            }
            for (i in allLit.indices) {
                val start = System.nanoTime()
                sim.render(plan.patterns[1].mask, 8, station, i)
                allLit[i] = (System.nanoTime() - start) / 1e6
            }
            times.sort()
            allLit.sort()
            println(
                "timing: render 1280x960, 200 LEDs ($visible visible), $shape: station patterns median ${"%.2f".format(times[times.size / 2])} ms, " +
                    "every LED lit median ${"%.2f".format(allLit[allLit.size / 2])} ms, best ${"%.2f".format(allLit.first())} ms, " +
                    "worst ${"%.2f".format(allLit.last())} ms",
            )
            // generous: other builds run on this machine at the same time
            assertTrue(allLit[allLit.size / 2] < 12.0, "$shape: a frame takes ${allLit[allLit.size / 2]} ms")
        }
    }
}

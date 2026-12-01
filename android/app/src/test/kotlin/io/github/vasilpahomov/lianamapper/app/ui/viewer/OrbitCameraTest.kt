package io.github.vasilpahomov.lianamapper.app.ui.viewer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OrbitCameraTest {
    private val width = 400f
    private val height = 600f
    private val cx = 200f
    private val cy = 300f
    private val eps = 1e-3f

    private class Projected(val x: Float, val y: Float, val depth: Float)

    private fun camera(yawDeg: Double, pitchDeg: Double, zoom: Double = 1.0, radius: Float = 1f) =
        OrbitCamera().apply { set(yawDeg, pitchDeg, zoom, radius, width, height) }

    private fun OrbitCamera.at(x: Float, y: Float, z: Float): Projected {
        val out = FloatArray(2)
        val d = project(x, y, z, out, 0)
        return Projected(out[0], out[1], d)
    }

    private fun degreesToRadians(deg: Double) = deg * PI / 180.0

    @Test
    fun `front view at yaw 0 looks along +Y with X to the right and Z up`() {
        val c = camera(0.0, 0.0)
        val origin = c.at(0f, 0f, 0f)
        assertEquals(cx, origin.x, eps)
        assertEquals(cy, origin.y, eps)
        assertEquals(c.eyeDistance, origin.depth, eps)

        val right = c.at(1f, 0f, 0f)
        val left = c.at(-1f, 0f, 0f)
        assertTrue(right.x > cx, "+X is to the right")
        assertEquals(cy, right.y, eps)
        assertEquals(cx - (right.x - cx), left.x, eps)
        // the point lies in the target plane: offset = focal * 1 / distance = (half the shorter side * share) * cos(half fov)
        val expected = cx + (width / 2f * OrbitCamera.FIT_SHARE.toFloat()) * cos(degreesToRadians(18.0)).toFloat()
        assertEquals(expected, right.x, 1e-2f)

        val top = c.at(0f, 0f, 1f)
        assertEquals(cx, top.x, eps)
        assertTrue(top.y < cy, "+Z is up on the screen")

        val near = c.at(0f, -1f, 0f)
        val far = c.at(0f, 1f, 0f)
        assertTrue(near.depth < far.depth, "the -Y side, where the first station stands, is nearer")
        assertEquals(c.eyeDistance - 1f, near.depth, eps)
        assertEquals(cx, near.x, eps)
        assertEquals(cx, far.x, eps)
    }

    @Test
    fun `at zoom 1 the framed sphere fits the shorter side of the view from any direction`() {
        val limit = width / 2f * OrbitCamera.FIT_SHARE.toFloat() + 0.01f
        for (yaw in listOf(0.0, 37.0, -120.0, 180.0)) for (pitch in listOf(-85.0, -30.0, 0.0, 15.0, 85.0)) {
            val c = camera(yaw, pitch, radius = 0.8f)
            for (i in 0 until 12) for (j in 0..6) {
                val a = 2.0 * PI * i / 12
                val e = PI * j / 6 - PI / 2
                val p = c.at(
                    (0.8 * cos(e) * cos(a)).toFloat(),
                    (0.8 * cos(e) * sin(a)).toFloat(),
                    (0.8 * sin(e)).toFloat(),
                )
                assertTrue(hypot(p.x - cx, p.y - cy) <= limit, "yaw $yaw pitch $pitch: (${p.x}, ${p.y})")
            }
        }
    }

    @Test
    fun `seen from above the top is nearer and +Y is up on the screen`() {
        val c = camera(0.0, 85.0)
        assertTrue(c.at(0f, 0f, 1f).depth < c.at(0f, 0f, -1f).depth)
        assertTrue(c.at(0f, 1f, 0f).y < cy, "the far side (+Y) is at the top of the screen")
        assertTrue(c.at(0f, -1f, 0f).y > cy)
        assertTrue(c.at(1f, 0f, 0f).x > cx, "X stays to the right")
        assertEquals(cy, c.at(1f, 0f, 0f).y, eps)

        val below = camera(0.0, -85.0)
        assertTrue(below.at(0f, 0f, -1f).depth < below.at(0f, 0f, 1f).depth)
    }

    @Test
    fun `lookFrom puts the eye at the canonical azimuth, counter-clockwise is to the right`() {
        for (azimuth in listOf(-180.0, -135.0, -90.0, -30.0, 0.0, 45.0, 90.0, 170.0, 180.0)) {
            val orbit = OrbitState(pitchDeg = 0.0)
            orbit.lookFrom(azimuth)
            assertEquals(normalizeDeg(azimuth), orbit.eyeAzimuthDeg, 1e-9)
            val c = camera(orbit.yawDeg, orbit.pitchDeg)
            val a = degreesToRadians(azimuth)
            val facing = c.at(cos(a).toFloat(), sin(a).toFloat(), 0f)
            assertEquals(cx, facing.x, eps, "azimuth $azimuth: the point facing the eye is in the middle")
            assertEquals(c.eyeDistance - 1f, facing.depth, eps, "azimuth $azimuth: and nearest")
            val r = a + PI / 2
            assertTrue(c.at(cos(r).toFloat(), sin(r).toFloat(), 0f).x > cx, "azimuth $azimuth: +90 degrees is to the right")
        }
    }

    @Test
    fun `the first station's view is yaw 0, a station on +X sees +Y to the right`() {
        val orbit = OrbitState()
        orbit.lookFrom(-90.0)
        assertEquals(0.0, orbit.yawDeg, 1e-9)

        orbit.lookFrom(0.0)
        val c = camera(orbit.yawDeg, 0.0)
        assertTrue(c.at(1f, 0f, 0f).depth < c.at(-1f, 0f, 0f).depth)
        assertTrue(c.at(0f, 1f, 0f).x > cx)

        orbit.lookFrom(90.0)
        val back = camera(orbit.yawDeg, 0.0)
        assertTrue(back.at(0f, 1f, 0f).depth < back.at(0f, -1f, 0f).depth)
        assertTrue(back.at(-1f, 0f, 0f).x > cx, "from behind, -X is to the right")
    }

    @Test
    fun `zooming in narrows the view, zooming out moves the eye back`() {
        val base = camera(0.0, 0.0)
        val offset = base.at(1f, 0f, 0f).x - cx
        val inside = camera(0.0, 0.0, zoom = 2.0)
        assertEquals(base.eyeDistance, inside.eyeDistance, eps)
        assertEquals(2f * offset, inside.at(1f, 0f, 0f).x - cx, 1e-2f)
        val outside = camera(0.0, 0.0, zoom = 0.5)
        assertEquals(2f * base.eyeDistance, outside.eyeDistance, eps)
        assertEquals(0.5f * offset, outside.at(1f, 0f, 0f).x - cx, 1e-2f)
        // the eye stays outside the framed sphere whatever the zoom
        assertTrue(camera(0.0, 0.0, zoom = OrbitState.MAX_ZOOM).eyeDistance > 3f)
    }

    @Test
    fun `points at or behind the eye are not projected`() {
        val c = camera(0.0, 0.0)
        val atEye = c.at(0f, -c.eyeDistance, 0f)
        assertTrue(atEye.x.isNaN() && atEye.y.isNaN())
        val behind = c.at(0f, -c.eyeDistance - 1f, 0f)
        assertTrue(behind.x.isNaN() && behind.depth < 0f)
    }

    @Test
    fun `projectAll agrees with project and leaves unplaced LEDs NaN`() {
        val c = camera(33.0, 21.0, zoom = 1.7)
        val positions = floatArrayOf(0.3f, -0.2f, 0.9f, Float.NaN, Float.NaN, Float.NaN, -0.7f, 0.1f, -0.4f)
        val sx = FloatArray(3)
        val sy = FloatArray(3)
        val depth = FloatArray(3)
        c.projectAll(positions, 3, sx, sy, depth)
        for (i in listOf(0, 2)) {
            val p = c.at(positions[3 * i], positions[3 * i + 1], positions[3 * i + 2])
            assertEquals(p.x, sx[i], eps)
            assertEquals(p.y, sy[i], eps)
            assertEquals(p.depth, depth[i], eps)
        }
        assertTrue(sx[1].isNaN() && sy[1].isNaN() && depth[1].isNaN())
    }

    @Test
    fun `depth layers run from the far side to the near side`() {
        val c = camera(0.0, 0.0)
        assertEquals(0, c.layerOf(c.eyeDistance + 1f, 4))
        assertEquals(0, c.layerOf(c.eyeDistance + 5f, 4))
        assertEquals(3, c.layerOf(c.eyeDistance - 1f, 4))
        assertEquals(2, c.layerOf(c.eyeDistance - 0.01f, 4))
        assertEquals(1, c.layerOf(c.eyeDistance + 0.01f, 4))
    }

    // framing the stations

    @Test
    fun `the frame takes the stations in, up to a limit`() {
        assertEquals(1f, OrbitCamera.frameRadiusFor(1f, Float.NaN), "no station")
        assertEquals(1f, OrbitCamera.frameRadiusFor(1f, 0.7f), "stations within the LEDs")
        assertEquals(1.5f, OrbitCamera.frameRadiusFor(1f, 1.5f))
        assertEquals(OrbitCamera.MAX_FRAME_GROWTH, OrbitCamera.frameRadiusFor(1f, 4f), "the garland keeps its size")
        assertEquals(2f * OrbitCamera.MAX_FRAME_GROWTH, OrbitCamera.frameRadiusFor(2f, 50f))
        assertTrue(OrbitCamera.MAX_FRAME_GROWTH < 2f, "more than half of the garland's size")
    }

    @Test
    fun `a larger frame shows the garland smaller by its ratio, with the same depth layers`() {
        val leds = camera(0.0, 0.0)
        val framed = OrbitCamera().apply { set(0.0, 0.0, 1.0, 1f, width, height, frameRadius = 1.8f) }
        assertEquals(1.8f * leds.eyeDistance, framed.eyeDistance, 1e-3f)
        val offset = leds.at(1f, 0f, 0f).x - cx
        assertEquals(offset / 1.8f, framed.at(1f, 0f, 0f).x - cx, 1e-2f)
        // the layers still span the sphere of the LEDs, not the frame
        assertEquals(0, framed.layerOf(framed.eyeDistance + 1f, 4))
        assertEquals(3, framed.layerOf(framed.eyeDistance - 1f, 4))
        assertEquals(1, framed.layerOf(framed.eyeDistance + 0.01f, 4))
        // a station 1.8 out fits in the view
        val station = framed.at(0f, 0f, 1.8f)
        assertTrue(station.y > 0f && station.y < height)
        // a frame smaller than the LEDs is never taken
        val small = OrbitCamera().apply { set(0.0, 0.0, 1.0, 1f, width, height, frameRadius = 0.2f) }
        assertEquals(leds.eyeDistance, small.eyeDistance, 1e-4f)
        val nan = OrbitCamera().apply { set(0.0, 0.0, 1.0, 1f, width, height, frameRadius = Float.NaN) }
        assertEquals(leds.eyeDistance, nan.eyeDistance, 1e-4f)
    }

    @Test
    fun `the direction to a point agrees with its projection, and exists behind the eye too`() {
        val c = camera(25.0, 20.0)
        val dir = FloatArray(2)
        for ((x, y, z) in listOf(Triple(0.9f, 0.1f, 0.3f), Triple(-0.5f, 0.4f, -0.8f), Triple(0.2f, -0.9f, 0.6f))) {
            val p = c.at(x, y, z)
            assertTrue(c.directionTo(x, y, z, dir, 0))
            // parallel, same sense
            val cross = (p.x - cx) * dir[1] - (p.y - cy) * dir[0]
            val dot = (p.x - cx) * dir[0] + (p.y - cy) * dir[1]
            assertEquals(0f, cross / (hypot(p.x - cx, p.y - cy) * hypot(dir[0], dir[1])), 1e-4f)
            assertTrue(dot > 0f)
        }
        // behind the eye of the front view: not projected, but to the right and below
        val front = camera(0.0, 0.0)
        val behind = -front.eyeDistance - 2f
        assertTrue(front.at(1f, behind, 0f).x.isNaN())
        assertTrue(front.directionTo(1f, behind, 0f, dir, 0))
        assertTrue(dir[0] > 0f && abs(dir[1]) < 1e-4f)
        assertTrue(front.directionTo(0f, behind, -1f, dir, 0))
        assertTrue(dir[1] > 0f && abs(dir[0]) < 1e-4f, "below is down the screen")
        // straight ahead or straight behind: no direction
        assertFalse(front.directionTo(0f, behind, 0f, dir, 0))
        assertFalse(front.directionTo(0f, 0f, 0f, dir, 0))
        assertFalse(front.directionTo(Float.NaN, 0f, 0f, dir, 0))
    }

    @Test
    fun `the arrow goes where the ray from the middle leaves the rectangle`() {
        val out = FloatArray(4)
        fun edge(dx: Float, dy: Float): Pair<Float, Float> {
            edgePoint(200f, 300f, dx, dy, 10f, 10f, 390f, 590f, out, 2)
            return out[2] to out[3]
        }
        assertEquals(390f to 300f, edge(1f, 0f))
        assertEquals(10f to 300f, edge(-3f, 0f))
        assertEquals(200f to 10f, edge(0f, -1f))
        assertEquals(200f to 590f, edge(0f, 2f))
        // down and right at 45 degrees: the right side comes first in a tall rectangle
        assertEquals(390f to 490f, edge(1f, 1f))
        // the corner itself
        val corner = edge(190f, 290f)
        assertEquals(390f, corner.first, 1e-3f)
        assertEquals(590f, corner.second, 1e-3f)
        // no direction: the middle of the bottom edge, behind the viewer
        assertEquals(200f to 590f, edge(0f, 0f))
        assertEquals(200f to 590f, edge(Float.NaN, 1f))
    }

    // hit testing

    private val nan = Float.NaN

    @Test
    fun `of the dots under the finger the front-most wins`() {
        val sx = floatArrayOf(100f, 105f, 150f, nan)
        val sy = floatArrayOf(100f, 100f, 100f, nan)
        val depth = floatArrayOf(5f, 3f, 1f, 0f)
        assertEquals(1, hitTest(sx, sy, depth, 4, 100f, 100f, radiusPx = 24f, overlapPx = 6f))
        // a smaller dot: only LED 0 is under the finger
        assertEquals(0, hitTest(sx, sy, depth, 4, 100f, 100f, radiusPx = 24f, overlapPx = 2f))
    }

    @Test
    fun `otherwise the nearest on the screen within the radius, not the front-most`() {
        val sx = floatArrayOf(100f, 105f, 150f, nan)
        val sy = floatArrayOf(100f, 100f, 100f, nan)
        val depth = floatArrayOf(5f, 3f, 1f, 0f)
        // LED 1 is 23 px away, LED 2 (in front of it) 22 px
        assertEquals(2, hitTest(sx, sy, depth, 4, 128f, 100f, radiusPx = 24f, overlapPx = 6f))
        // LED 0 is 12 px away and LED 1 7 px: LED 1 although LED 2, 38 px away, is in front
        assertEquals(1, hitTest(sx, sy, depth, 4, 112f, 100f, radiusPx = 40f, overlapPx = 6f))
        // a far dot right under the finger beats a front one 18 px away
        assertEquals(
            0,
            hitTest(floatArrayOf(0f, 20f), floatArrayOf(0f, 0f), floatArrayOf(9f, 1f), 2, 2f, 0f, 24f, 6f),
        )
    }

    @Test
    fun `the radius is inclusive and nothing beyond it is hit`() {
        val sx = floatArrayOf(100f, 105f, 150f, nan)
        val sy = floatArrayOf(100f, 100f, 100f, nan)
        val depth = floatArrayOf(5f, 3f, 1f, 0f)
        assertEquals(2, hitTest(sx, sy, depth, 4, 174f, 100f, radiusPx = 24f, overlapPx = 6f))
        assertEquals(-1, hitTest(sx, sy, depth, 4, 174.5f, 100f, radiusPx = 24f, overlapPx = 6f))
        assertEquals(-1, hitTest(sx, sy, depth, 4, 300f, 300f, radiusPx = 24f, overlapPx = 6f))
        assertEquals(-1, hitTest(FloatArray(0), FloatArray(0), FloatArray(0), 0, 0f, 0f, 24f, 6f))
    }

    @Test
    fun `equally near on the screen, the one in front wins`() {
        val sx = floatArrayOf(110f, 110f)
        val sy = floatArrayOf(100f, 100f)
        assertEquals(1, hitTest(sx, sy, floatArrayOf(4f, 2f), 2, 100f, 100f, 24f, 5f))
        assertEquals(0, hitTest(sx, sy, floatArrayOf(2f, 4f), 2, 100f, 100f, 24f, 5f))
    }

    @Test
    fun `a tap on a projected scene finds the front LED of two in line`() {
        val c = camera(0.0, 0.0)
        // LED 0 behind LED 1 on the line of sight through the middle, LED 2 off to the right
        val positions = floatArrayOf(0f, 0.5f, 0f, 0f, -0.5f, 0f, 0.6f, 0f, 0f)
        val sx = FloatArray(3)
        val sy = FloatArray(3)
        val depth = FloatArray(3)
        c.projectAll(positions, 3, sx, sy, depth)
        assertEquals(1, hitTest(sx, sy, depth, 3, cx, cy, 24f, 6f))
        assertEquals(2, hitTest(sx, sy, depth, 3, sx[2] + 10f, sy[2], 24f, 6f))
        assertEquals(-1, hitTest(sx, sy, depth, 3, 10f, 10f, 24f, 6f))
    }
}

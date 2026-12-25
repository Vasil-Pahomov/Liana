package io.github.vasilpahomov.lianamapper.app.ui.viewer

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The draw path against a recording canvas (the unit tests run on the stubbed android.jar, where Paint does
 * nothing): every placed LED is drawn exactly once whatever the grouping, wires and labels are where they should be.
 */
class SceneRendererTest {
    private val width = 420f
    private val height = 560f

    private class RecordingCanvas : Canvas() {
        val points = mutableListOf<Pair<Float, Float>>()
        var pointCalls = 0
        var lineSegments = 0
        var singleLines = 0
        val texts = mutableListOf<String>()
        val textAt = mutableListOf<Pair<Float, Float>>()
        val circles = mutableListOf<Pair<Float, Float>>()

        /** the arrows of the stations off the view */
        var paths = 0

        override fun drawPath(path: Path, paint: Paint) {
            paths++
        }

        override fun drawPoints(pts: FloatArray, offset: Int, count: Int, paint: Paint) {
            assertTrue(offset >= 0 && count % 2 == 0 && offset + count <= pts.size, "points $offset + $count of ${pts.size}")
            pointCalls++
            for (k in 0 until count / 2) points += pts[offset + 2 * k] to pts[offset + 2 * k + 1]
        }

        override fun drawLines(pts: FloatArray, offset: Int, count: Int, paint: Paint) {
            assertTrue(offset >= 0 && count % 4 == 0 && offset + count <= pts.size, "lines $offset + $count of ${pts.size}")
            for (k in offset until offset + count) assertTrue(pts[k].isFinite())
            lineSegments += count / 4
        }

        override fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) {
            singleLines++
        }

        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            texts += text
            textAt += x to y
        }

        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
            circles += cx to cy
        }
    }

    private val style = ViewerStyle(
        dark = true,
        wireArgb = 0x66FFFFFF,
        wireFaintArgb = 0x22FFFFFF,
        groundArgb = 0x22FFFFFF,
        axisArgb = 0x44FFFFFF,
        stationArgb = 0xFF80CBC4.toInt(),
        ringArgb = 0xFFFFFFFF.toInt(),
        pointPx = 15f,
        wirePx = 3f,
        groundPx = 2f,
        axisPx = 4f,
        stationDotPx = 10f,
        stationLinePx = 5f,
        labelPx = 32f,
        ringPx = 6f,
        ringGapPx = 5f,
    )

    /** a helix of 60 LEDs; 10 and 11 without a position, 20 and 21 interpolated */
    private val scene: MapScene = run {
        val n = 60
        val positions = FloatArray(3 * n)
        val status = MutableList(n) { listOf(LedStatus.MULTI_VIEW, LedStatus.TWO_VIEWS, LedStatus.SINGLE_VIEW)[it % 3] }
        for (i in 0 until n) {
            val a = i * 0.5
            positions[3 * i] = (0.6 * cos(a)).toFloat()
            positions[3 * i + 1] = (0.6 * sin(a)).toFloat()
            positions[3 * i + 2] = (-1.0 + 2.0 * i / (n - 1)).toFloat()
        }
        for (i in listOf(10, 11)) {
            for (k in 0 until 3) positions[3 * i + k] = Float.NaN
            status[i] = LedStatus.UNKNOWN
        }
        status[20] = LedStatus.INTERPOLATED
        status[21] = LedStatus.INTERPOLATED
        MapScene(
            n, positions, status, IntArray(n),
            stations = listOf(
                SceneStation(0, Vec3(0.0, -3.0, 0.0), Vec3(0.0, 1.0, 0.0)),
                SceneStation(3, Vec3(3.0, 0.0, 0.2), Vec3(-1.0, 0.0, 0.0)),
            ),
            hasAxis = true,
        )
    }

    /** where the LEDs of [scene] are drawn; the stations, shown by default, change the framing */
    private fun expectedPoints(yaw: Double, pitch: Double, zoom: Double, showStations: Boolean = true): List<Pair<Float, Float>> {
        val frame = SceneRenderer(scene).frameRadius(showStations)
        val c = OrbitCamera().apply { set(yaw, pitch, zoom, scene.radius, width, height, frame) }
        val out = FloatArray(2)
        return (0 until scene.ledCount).filter { scene.hasPosition(it) }.map {
            c.project(scene.positions[3 * it], scene.positions[3 * it + 1], scene.positions[3 * it + 2], out, 0)
            out[0] to out[1]
        }
    }

    private fun assertSamePoints(expected: List<Pair<Float, Float>>, actual: List<Pair<Float, Float>>, message: String) {
        assertEquals(expected.size, actual.size, "$message: points drawn")
        val order = compareBy<Pair<Float, Float>>({ it.first }, { it.second })
        val e = expected.sortedWith(order)
        val a = actual.sortedWith(order)
        for (k in e.indices) {
            assertEquals(e[k].first, a[k].first, 1e-3f, "$message: point $k")
            assertEquals(e[k].second, a[k].second, 1e-3f, "$message: point $k")
        }
    }

    private fun draw(
        renderer: SceneRenderer,
        mode: ColorMode = ColorMode.STATUS,
        yaw: Double = 0.0,
        pitch: Double = OrbitState.DEFAULT_PITCH_DEG,
        zoom: Double = 1.0,
        showWire: Boolean = true,
        showStations: Boolean = true,
        selected: Int = -1,
        sweep: Sweep? = null,
        label: (Int) -> String = DefaultStationLabel,
        viewWidth: Float = width,
        viewHeight: Float = height,
    ): RecordingCanvas {
        val canvas = RecordingCanvas()
        renderer.draw(canvas, viewWidth, viewHeight, yaw, pitch, zoom, style, mode, showWire, showStations, selected, sweep, label)
        return canvas
    }

    @Test
    fun `every placed LED is drawn exactly once in every mode, view and sweep`() {
        val renderer = SceneRenderer(scene)
        val sweeps = listOf(null, Sweep(SweepAxis.Z, 0f, 0.2f), Sweep(SweepAxis.X, 0.3f, 0.1f), Sweep(SweepAxis.Y, 5f, 0.1f))
        for (mode in ColorMode.entries) for (sweep in sweeps) {
            for ((yaw, pitch, zoom) in listOf(Triple(0.0, 15.0, 1.0), Triple(123.0, -40.0, 3.0), Triple(-77.0, 85.0, 0.3))) {
                for (stations in listOf(true, false)) {
                    val canvas = draw(renderer, mode = mode, yaw = yaw, pitch = pitch, zoom = zoom, sweep = sweep, showStations = stations)
                    assertSamePoints(expectedPoints(yaw, pitch, zoom, stations), canvas.points, "$mode $sweep yaw $yaw stations $stations")
                    assertTrue(canvas.pointCalls in 1..SceneRenderer.KEYS)
                }
            }
        }
    }

    @Test
    fun `the wire joins consecutive placed LEDs, the ground has a circle and a cross`() {
        val renderer = SceneRenderer(scene)
        // 59 neighbour pairs, 3 of them touch LED 10 or 11
        val wire = 56
        val ground = SceneRenderer.GROUND_SEGMENTS + 2
        assertEquals(ground + wire, draw(renderer).lineSegments)
        assertEquals(ground, draw(renderer, showWire = false).lineSegments)
    }

    @Test
    fun `stations are drawn with their labels, the axis when there is one`() {
        val renderer = SceneRenderer(scene)
        val canvas = draw(renderer)
        assertEquals(listOf("0", "3"), canvas.texts.sorted())
        // station 0 in front of the garland gets its marker; station 3, out to the right, an arrow at the edge
        assertEquals(1, canvas.circles.size)
        assertEquals(1, canvas.paths)
        // the axis and the ray of the marker
        assertEquals(2, canvas.singleLines)
        assertEquals(listOf("S1", "S4"), draw(renderer, label = { "S${it + 1}" }).texts.sorted())
        val hidden = draw(renderer, showStations = false)
        assertTrue(hidden.texts.isEmpty())
        assertEquals(0, hidden.paths)
        assertEquals(1, hidden.singleLines)
    }

    @Test
    fun `a station behind the eye gets an arrow instead of its marker`() {
        val renderer = SceneRenderer(scene)
        // zoomed in the eye stays at the framing distance, so the station at 3 on -Y is in front
        val zoomed = draw(renderer, pitch = 0.0, zoom = 4.0)
        assertEquals(2, zoomed.texts.size)
        assertEquals(1, zoomed.circles.size)
        // from +Y the station on the -Y side is beyond the model, still in front of the eye
        assertEquals(2, draw(renderer, yaw = 180.0, pitch = 0.0).texts.size)

        // a station far out on -Y: behind the eye of the front view even zoomed out, in view from the back
        val far = MapScene(
            1, floatArrayOf(0f, 0f, 0f), listOf(LedStatus.MULTI_VIEW), IntArray(1),
            stations = listOf(SceneStation(7, Vec3(0.0, -50.0, 0.0), Vec3(0.0, 1.0, 0.0))),
            hasAxis = false,
        )
        val farRenderer = SceneRenderer(far)
        for (zoom in listOf(1.0, OrbitState.MIN_ZOOM)) {
            val behind = draw(farRenderer, pitch = 0.0, zoom = zoom)
            assertEquals(listOf("7"), behind.texts)
            assertTrue(behind.circles.isEmpty(), "no marker")
            assertEquals(1, behind.paths)
            // straight behind the viewer: the arrow is at the bottom edge, its label inside the view
            val (x, y) = behind.textAt.single()
            assertTrue(y > height * 0.75f && y < height && x > 0f && x < width, "label at $x, $y")
        }
        val back = draw(farRenderer, yaw = 180.0, pitch = 0.0)
        assertEquals(listOf("7"), back.texts)
        assertEquals(1, back.circles.size)
        assertEquals(0, back.paths)
    }

    /** a garland 1.17 in radius and 8 stations 2.8 out around it, every 45 degrees, as a phone that framed it stands */
    private val ring: MapScene = run {
        val n = 40
        val positions = FloatArray(3 * n)
        for (i in 0 until n) {
            val a = i * 0.7
            positions[3 * i] = (0.6 * cos(a)).toFloat()
            positions[3 * i + 1] = (0.6 * sin(a)).toFloat()
            positions[3 * i + 2] = (-1.0 + 2.0 * i / (n - 1)).toFloat()
        }
        val stations = (0 until 8).map { k ->
            val a = Math.toRadians(-90.0 + 45.0 * k)
            val c = Vec3(2.8 * cos(a), 2.8 * sin(a), 0.0)
            SceneStation(k, c, Vec3(-cos(a), -sin(a), 0.0))
        }
        MapScene(n, positions, List(n) { LedStatus.MULTI_VIEW }, IntArray(n), stations, hasAxis = true)
    }

    @Test
    fun `by default every station of a ring is in view, the garland at more than half its size`() {
        val renderer = SceneRenderer(ring)
        // the viewer above the panel of a 360 dp phone is wider than high
        val canvas = draw(renderer, viewWidth = 360f, viewHeight = 260f)
        assertEquals(8, canvas.circles.size, "markers")
        assertEquals(0, canvas.paths, "arrows")
        assertEquals((0 until 8).map { it.toString() }, canvas.texts.sorted())
        val growth = renderer.frameRadius(true) / renderer.frameRadius(false)
        assertTrue(growth > 1f && growth <= OrbitCamera.MAX_FRAME_GROWTH, "growth $growth")
        // the dots shrink with the garland, less than it does
        val dot = renderer.pointDiameterPx(style, 1.0, showStations = true)
        val alone = renderer.pointDiameterPx(style, 1.0, showStations = false)
        assertTrue(dot < alone && dot > alone / growth, "$dot of $alone")
        // framed for the LEDs alone, as before, three of the eight were in view
        val old = OrbitCamera().apply { set(0.0, OrbitState.DEFAULT_PITCH_DEG, 1.0, ring.radius, 360f, 260f) }
        val out = FloatArray(2)
        val inView = ring.stations.count {
            old.project(it.centre.x.toFloat(), it.centre.y.toFloat(), it.centre.z.toFloat(), out, 0)
            out[0] in 0f..360f && out[1] in 0f..260f
        }
        assertEquals(3, inView)
    }

    @Test
    fun `from any view every station shows, as a marker or as an arrow`() {
        val renderer = SceneRenderer(ring)
        for (yaw in listOf(0.0, 30.0, 95.0, -140.0, 180.0)) for (pitch in listOf(-60.0, 0.0, 15.0, 85.0)) {
            for (zoom in listOf(OrbitState.MIN_ZOOM, 1.0, 3.0, OrbitState.MAX_ZOOM)) {
                for ((w, h) in listOf(360f to 260f, 360f to 560f)) {
                    val canvas = draw(renderer, yaw = yaw, pitch = pitch, zoom = zoom, viewWidth = w, viewHeight = h)
                    val at = "yaw $yaw pitch $pitch zoom $zoom $w x $h"
                    assertEquals(8, canvas.texts.size, at)
                    assertEquals(8, canvas.circles.size + canvas.paths, at)
                }
            }
        }
    }

    @Test
    fun `the selected LED gets a dot and a ring at its place`() {
        val renderer = SceneRenderer(scene)
        val expected = expectedPoints(0.0, 15.0, 1.0)[5]
        val canvas = draw(renderer, selected = 5)
        val at = canvas.circles.filter { hypot(it.first - expected.first, it.second - expected.second) < 1e-3f }
        assertEquals(2, at.size)
        // an unplaced LED cannot be shown
        val none = draw(renderer, selected = 10, showStations = false)
        assertTrue(none.circles.isEmpty())
    }

    @Test
    fun `a tap on a LED finds it, a tap on empty space finds nothing`() {
        val renderer = SceneRenderer(scene)
        // the tap is tested against the view as drawn: framed for the LEDs alone, or for the stations too (zoomed
        // in, so that the garland, smaller then, still has LEDs well apart)
        for ((stations, zoom) in listOf(false to 1.0, true to 2.0)) {
            val c = OrbitCamera().apply { set(0.0, 15.0, zoom, scene.radius, width, height, renderer.frameRadius(stations)) }
            val out = FloatArray(2)
            val placed = (0 until scene.ledCount).filter { scene.hasPosition(it) }
            val screen = placed.associateWith {
                c.project(scene.positions[3 * it], scene.positions[3 * it + 1], scene.positions[3 * it + 2], out, 0)
                out[0] to out[1]
            }
            // a LED with no other within 24 px
            val lonely = placed.first { i ->
                placed.none { j -> j != i && hypot(screen[i]!!.first - screen[j]!!.first, screen[i]!!.second - screen[j]!!.second) < 24f }
            }
            val (x, y) = screen[lonely]!!
            assertEquals(lonely, renderer.ledAt(width, height, 0.0, 15.0, zoom, stations, style, x + 3f, y - 2f, 12f), "stations $stations")
            assertEquals(-1, renderer.ledAt(width, height, 0.0, 15.0, zoom, stations, style, 2f, 2f, 24f))
            assertEquals(-1, renderer.ledAt(0f, 0f, 0.0, 15.0, zoom, stations, style, 2f, 2f, 24f))
        }
    }

    @Test
    fun `an empty scene draws nothing and does not fail`() {
        val empty = MapScene(0, FloatArray(0), emptyList(), IntArray(0), emptyList(), false)
        val canvas = draw(SceneRenderer(empty), selected = 0)
        assertTrue(canvas.points.isEmpty() && canvas.lineSegments == 0 && canvas.circles.isEmpty())
        val unplaced = MapScene(2, FloatArray(6) { Float.NaN }, List(2) { LedStatus.UNKNOWN }, IntArray(2), emptyList(), true)
        val nothing = draw(SceneRenderer(unplaced), mode = ColorMode.HEIGHT)
        assertTrue(nothing.points.isEmpty() && nothing.lineSegments == 0 && nothing.singleLines == 0)
    }
}

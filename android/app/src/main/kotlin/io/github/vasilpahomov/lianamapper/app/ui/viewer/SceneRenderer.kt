package io.github.vasilpahomov.lianamapper.app.ui.viewer

import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import android.graphics.Canvas as NativeCanvas

/** Colours (ARGB) and sizes (pixels) of the drawing, resolved from the theme and the density in composition. */
internal class ViewerStyle(
    val dark: Boolean,
    val wireArgb: Int,
    val wireFaintArgb: Int,
    val groundArgb: Int,
    val axisArgb: Int,
    val stationArgb: Int,
    val ringArgb: Int,
    /** diameter of a LED dot on the near side at zoom 1 */
    val pointPx: Float,
    val wirePx: Float,
    val groundPx: Float,
    val axisPx: Float,
    val stationDotPx: Float,
    val stationLinePx: Float,
    val labelPx: Float,
    val ringPx: Float,
    val ringGapPx: Float,
)

/**
 * Draws one [MapScene]. Everything it needs per frame is allocated here, once per scene: the draw path projects
 * into these arrays, sorts the LEDs into (sweep, depth layer, colour) groups with a counting sort and issues one
 * drawPoints per non-empty group, so orbiting a thousand LEDs creates no garbage.
 *
 * Used from the main thread only (drawing and tap handling).
 */
internal class SceneRenderer(val scene: MapScene) {
    private val n = scene.ledCount
    private val camera = OrbitCamera()
    private val fitRadius = if (scene.radius > 0f) scene.radius else 1f

    private val sx = FloatArray(n)
    private val sy = FloatArray(n)
    private val depth = FloatArray(n)

    private val bucket = ByteArray(n)
    private var bucketMode: ColorMode? = null
    private val colors = IntArray(ViewerPalette.RAMP_BUCKETS)
    private var colorsMode: ColorMode? = null
    private var colorsDark = false

    private val inSweep = BooleanArray(n)
    private var sweepFor: Sweep? = null

    private val keys = IntArray(n)
    private val counts = IntArray(KEYS)
    private val starts = IntArray(KEYS)
    private val cursor = IntArray(KEYS)
    private val packed = FloatArray(2 * n)

    // segment start LEDs: those between two measured LEDs first, then those with an interpolated end
    private val wireFrom: IntArray
    private val solidSegments: Int
    private val wireBuf: FloatArray

    private val groundZ: Float
    private val groundR: Float
    private val axisLow: Float
    private val axisHigh: Float
    private val groundBuf = FloatArray(4 * (GROUND_SEGMENTS + 2))
    private val pt = FloatArray(4)

    private val stationCount = scene.stations.size
    private val stationWorld = FloatArray(6 * stationCount)
    private val stationScreen = FloatArray(4 * stationCount)
    private val stationDepth = FloatArray(stationCount)
    private val stationVisible = BooleanArray(stationCount)

    /** a station whose centre is off the view: an arrow at the edge, its tip and the unit direction it points in */
    private val stationArrow = BooleanArray(stationCount)
    private val arrowTip = FloatArray(2 * stationCount)
    private val arrowDir = FloatArray(2 * stationCount)
    private val arrowPath = Path()
    private var labels: Array<String> = emptyArray()
    private var labelsFor: ((Int) -> String)? = null

    /** the largest distance of a station centre from the origin; NaN without a station */
    private val stationReach: Float

    /** more room per dot when there are few LEDs */
    private val sizeFactor = when {
        scene.placedCount <= 200 -> 1.3f
        scene.placedCount <= 500 -> 1.12f
        else -> 1f
    }

    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        typeface = Typeface.DEFAULT_BOLD
    }

    init {
        var solid = 0
        var faint = 0
        for (i in 0 until n - 1) {
            if (!scene.hasPosition(i) || !scene.hasPosition(i + 1)) continue
            if (interpolated(i) || interpolated(i + 1)) faint++ else solid++
        }
        wireFrom = IntArray(solid + faint)
        var s = 0
        var f = solid
        for (i in 0 until n - 1) {
            if (!scene.hasPosition(i) || !scene.hasPosition(i + 1)) continue
            if (interpolated(i) || interpolated(i + 1)) wireFrom[f++] = i else wireFrom[s++] = i
        }
        solidSegments = solid
        wireBuf = FloatArray(4 * wireFrom.size)

        var zMin = Float.POSITIVE_INFINITY
        var zMax = Float.NEGATIVE_INFINITY
        var r2 = 0f
        for (i in 0 until n) {
            if (!scene.hasPosition(i)) continue
            val x = scene.positions[3 * i]
            val y = scene.positions[3 * i + 1]
            val z = scene.positions[3 * i + 2]
            if (z < zMin) zMin = z
            if (z > zMax) zMax = z
            r2 = max(r2, x * x + y * y)
        }
        if (zMin > zMax) {
            zMin = 0f
            zMax = 0f
        }
        groundZ = zMin
        groundR = max(sqrt(r2) * 1.08f, 0.2f * fitRadius)
        axisLow = zMin - AXIS_OVERHANG * fitRadius
        axisHigh = zMax + AXIS_OVERHANG * fitRadius

        val ray = STATION_RAY_SHARE * fitRadius
        var reach = Float.NaN
        for (k in 0 until stationCount) {
            val st = scene.stations[k]
            val c = st.centre
            val d = st.forward.normalized()
            stationWorld[6 * k] = c.x.toFloat()
            stationWorld[6 * k + 1] = c.y.toFloat()
            stationWorld[6 * k + 2] = c.z.toFloat()
            stationWorld[6 * k + 3] = (c.x + d.x * ray).toFloat()
            stationWorld[6 * k + 4] = (c.y + d.y * ray).toFloat()
            stationWorld[6 * k + 5] = (c.z + d.z * ray).toFloat()
            val r = sqrt(c.x * c.x + c.y * c.y + c.z * c.z).toFloat()
            if (r.isFinite() && !(r <= reach)) reach = r
        }
        stationReach = reach
    }

    private fun interpolated(led: Int) = scene.status[led] == LedStatus.INTERPOLATED

    /**
     * The sphere the view frames at zoom 1: the LEDs, or with [showStations] as much more as the stations need
     * within [OrbitCamera.MAX_FRAME_GROWTH] (the stations then do not sit off the view or behind the eye).
     */
    fun frameRadius(showStations: Boolean): Float =
        if (showStations && stationCount > 0) OrbitCamera.frameRadiusFor(fitRadius, stationReach) else fitRadius

    /**
     * Diameter of the dots on the near side, pixels: a little larger when the garland is drawn larger (zoomed in)
     * and smaller when it is drawn smaller (zoomed out, or framed with the stations), never huge.
     */
    fun pointDiameterPx(style: ViewerStyle, zoom: Double, showStations: Boolean): Float {
        val scale = zoom * fitRadius / frameRadius(showStations)
        return style.pointPx * sizeFactor * sqrt(scale).toFloat().coerceIn(0.6f, 2.2f)
    }

    fun draw(
        canvas: NativeCanvas,
        widthPx: Float,
        heightPx: Float,
        yawDeg: Double,
        pitchDeg: Double,
        zoom: Double,
        style: ViewerStyle,
        colorMode: ColorMode,
        showWire: Boolean,
        showStations: Boolean,
        selectedLed: Int,
        sweep: Sweep?,
        stationLabel: (Int) -> String,
    ) {
        if (widthPx <= 0f || heightPx <= 0f) return
        prepare(colorMode, style.dark, sweep)
        camera.set(yawDeg, pitchDeg, zoom, fitRadius, widthPx, heightPx, frameRadius(showStations))
        camera.projectAll(scene.positions, n, sx, sy, depth)
        val diameter = pointDiameterPx(style, zoom, showStations)

        if (scene.placedCount > 0) drawGround(canvas, style)
        if (scene.hasAxis && scene.placedCount > 0) drawAxis(canvas, style)
        if (showStations && stationCount > 0) {
            projectStations(stationLabel, widthPx, heightPx, style)
            drawStations(canvas, style, front = false)
        }
        if (showWire && wireFrom.isNotEmpty()) drawWire(canvas, style, dimmed = sweep != null)
        drawPoints(canvas, diameter, sweep != null)
        if (selectedLed in 0 until n) drawSelection(canvas, style, selectedLed, diameter)
        if (showStations && stationCount > 0) {
            drawStations(canvas, style, front = true)
            drawArrows(canvas, style)
        }
    }

    /** The LED under a tap at ([x], [y]) for the given view, or -1; see [hitTest]. */
    fun ledAt(
        widthPx: Float,
        heightPx: Float,
        yawDeg: Double,
        pitchDeg: Double,
        zoom: Double,
        showStations: Boolean,
        style: ViewerStyle,
        x: Float,
        y: Float,
        radiusPx: Float,
    ): Int {
        if (widthPx <= 0f || heightPx <= 0f) return -1
        camera.set(yawDeg, pitchDeg, zoom, fitRadius, widthPx, heightPx, frameRadius(showStations))
        camera.projectAll(scene.positions, n, sx, sy, depth)
        val overlap = pointDiameterPx(style, zoom, showStations) * LAYER_SIZE[LAYERS - 1] / 2f
        return hitTest(sx, sy, depth, n, x, y, radiusPx, overlap)
    }

    private fun prepare(mode: ColorMode, dark: Boolean, sweep: Sweep?) {
        if (bucketMode != mode) {
            ViewerPalette.assignBuckets(scene, mode, bucket)
            bucketMode = mode
        }
        if (colorsMode != mode || colorsDark != dark) {
            ViewerPalette.bucketColors(mode, dark, colors)
            colorsMode = mode
            colorsDark = dark
        }
        if (sweep != null && sweep != sweepFor) {
            val axis = sweep.axis.ordinal
            for (i in 0 until n) inSweep[i] = scene.inSlab(i, axis, sweep)
        }
        sweepFor = sweep
    }

    private fun drawGround(canvas: NativeCanvas, style: ViewerStyle) {
        var k = 0
        for (s in 0 until GROUND_SEGMENTS) {
            k = segment(
                groundR * UNIT_COS[s], groundR * UNIT_SIN[s], groundZ,
                groundR * UNIT_COS[s + 1], groundR * UNIT_SIN[s + 1], groundZ, k,
            )
        }
        // the X and Y axes on the ground: which side is the front shows at a glance
        k = segment(-groundR, 0f, groundZ, groundR, 0f, groundZ, k)
        k = segment(0f, -groundR, groundZ, 0f, groundR, groundZ, k)
        linePaint.color = style.groundArgb
        linePaint.strokeWidth = style.groundPx
        if (k > 0) canvas.drawLines(groundBuf, 0, k, linePaint)
    }

    /** Projects one ground segment into [groundBuf] at [at]; returns the next free index (unchanged when clipped). */
    private fun segment(x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float, at: Int): Int {
        camera.project(x0, y0, z0, pt, 0)
        camera.project(x1, y1, z1, pt, 2)
        if (pt[0].isNaN() || pt[2].isNaN()) return at
        groundBuf[at] = pt[0]
        groundBuf[at + 1] = pt[1]
        groundBuf[at + 2] = pt[2]
        groundBuf[at + 3] = pt[3]
        return at + 4
    }

    private fun drawAxis(canvas: NativeCanvas, style: ViewerStyle) {
        camera.project(0f, 0f, axisLow, pt, 0)
        camera.project(0f, 0f, axisHigh, pt, 2)
        if (pt[0].isNaN() || pt[2].isNaN()) return
        linePaint.color = style.axisArgb
        linePaint.strokeWidth = style.axisPx
        canvas.drawLine(pt[0], pt[1], pt[2], pt[3], linePaint)
    }

    /**
     * Projects the stations: a station whose centre is in the view gets its marker ([stationVisible]), any other
     * one (off the view, or behind the eye) an arrow at the edge that points to it ([stationArrow]).
     */
    private fun projectStations(stationLabel: (Int) -> String, widthPx: Float, heightPx: Float, style: ViewerStyle) {
        if (labelsFor !== stationLabel) {
            labels = Array(stationCount) { stationLabel(scene.stations[it].id) }
            labelsFor = stationLabel
        }
        val inset = style.stationDotPx * ARROW_INSET
        for (k in 0 until stationCount) {
            val w = 6 * k
            stationDepth[k] = camera.project(stationWorld[w], stationWorld[w + 1], stationWorld[w + 2], stationScreen, 4 * k)
            camera.project(stationWorld[w + 3], stationWorld[w + 4], stationWorld[w + 5], stationScreen, 4 * k + 2)
            val x = stationScreen[4 * k]
            val y = stationScreen[4 * k + 1]
            stationVisible[k] = x in 0f..widthPx && y in 0f..heightPx
            stationArrow[k] = false
            if (stationVisible[k] || inset * 2f >= widthPx || inset * 2f >= heightPx) continue
            if (!camera.directionTo(stationWorld[w], stationWorld[w + 1], stationWorld[w + 2], arrowDir, 2 * k)) {
                // straight behind the eye (straight ahead is in the view): down, behind the viewer
                arrowDir[2 * k] = 0f
                arrowDir[2 * k + 1] = 1f
            }
            val dx = arrowDir[2 * k]
            val dy = arrowDir[2 * k + 1]
            val length = sqrt(dx * dx + dy * dy)
            if (!(length > 0f) || !length.isFinite()) continue
            arrowDir[2 * k] = dx / length
            arrowDir[2 * k + 1] = dy / length
            edgePoint(
                camera.centerX, camera.centerY, arrowDir[2 * k], arrowDir[2 * k + 1],
                inset, inset, widthPx - inset, heightPx - inset, arrowTip, 2 * k,
            )
            stationArrow[k] = true
        }
    }

    /** The stations behind the middle of the model before the LEDs ([front] false), the others after them. */
    private fun drawStations(canvas: NativeCanvas, style: ViewerStyle, front: Boolean) {
        val middle = camera.eyeDistance
        linePaint.color = style.stationArgb
        linePaint.strokeWidth = style.stationLinePx
        fillPaint.color = style.stationArgb
        textPaint.color = style.stationArgb
        textPaint.textSize = style.labelPx
        for (k in 0 until stationCount) {
            if (!stationVisible[k] || (stationDepth[k] < middle) != front) continue
            val x = stationScreen[4 * k]
            val y = stationScreen[4 * k + 1]
            // the ray only when its end is in front of the eye too
            if (!stationScreen[4 * k + 2].isNaN()) canvas.drawLine(x, y, stationScreen[4 * k + 2], stationScreen[4 * k + 3], linePaint)
            canvas.drawCircle(x, y, style.stationDotPx, fillPaint)
            canvas.drawText(labels[k], x + style.stationDotPx * 1.5f, y - style.stationDotPx * 1.5f, textPaint)
        }
    }

    /** A filled triangle at the edge per station off the view, pointing to it, with its label on the inner side. */
    private fun drawArrows(canvas: NativeCanvas, style: ViewerStyle) {
        val length = style.stationDotPx * ARROW_LENGTH
        val halfWidth = style.stationDotPx * ARROW_HALF_WIDTH
        fillPaint.color = style.stationArgb
        textPaint.color = style.stationArgb
        textPaint.textSize = style.labelPx
        for (k in 0 until stationCount) {
            if (!stationArrow[k]) continue
            val tipX = arrowTip[2 * k]
            val tipY = arrowTip[2 * k + 1]
            val ux = arrowDir[2 * k]
            val uy = arrowDir[2 * k + 1]
            val baseX = tipX - ux * length
            val baseY = tipY - uy * length
            arrowPath.rewind()
            arrowPath.moveTo(tipX, tipY)
            arrowPath.lineTo(baseX - uy * halfWidth, baseY + ux * halfWidth)
            arrowPath.lineTo(baseX + uy * halfWidth, baseY - ux * halfWidth)
            arrowPath.close()
            canvas.drawPath(arrowPath, fillPaint)
            // centred on a point a label's height further in, so that it never leaves the view
            val labelX = baseX - ux * style.labelPx
            val labelY = baseY - uy * style.labelPx
            val text = labels[k]
            canvas.drawText(text, labelX - textPaint.measureText(text) / 2f, labelY + style.labelPx * 0.35f, textPaint)
        }
    }

    private fun drawWire(canvas: NativeCanvas, style: ViewerStyle, dimmed: Boolean) {
        var k = 0
        var solidFloats = 0
        for (j in wireFrom.indices) {
            if (j == solidSegments) solidFloats = k
            val i = wireFrom[j]
            val x0 = sx[i]
            val x1 = sx[i + 1]
            if (x0.isNaN() || x1.isNaN()) continue
            wireBuf[k] = x0
            wireBuf[k + 1] = sy[i]
            wireBuf[k + 2] = x1
            wireBuf[k + 3] = sy[i + 1]
            k += 4
        }
        if (solidSegments == wireFrom.size) solidFloats = k
        val alpha = if (dimmed) WIRE_DIMMED_ALPHA else 1f
        linePaint.strokeWidth = style.wirePx
        if (solidFloats > 0) {
            linePaint.color = scaleAlpha(style.wireArgb, alpha)
            canvas.drawLines(wireBuf, 0, solidFloats, linePaint)
        }
        if (k > solidFloats) {
            linePaint.color = scaleAlpha(style.wireFaintArgb, alpha)
            canvas.drawLines(wireBuf, solidFloats, k - solidFloats, linePaint)
        }
    }

    private fun drawPoints(canvas: NativeCanvas, diameter: Float, sweepOn: Boolean) {
        val buckets = ViewerPalette.RAMP_BUCKETS
        for (i in 0 until n) {
            val b = bucket[i].toInt()
            if (b < 0 || sx[i].isNaN()) {
                keys[i] = -1
                continue
            }
            val layer = camera.layerOf(depth[i], LAYERS)
            val bright = if (!sweepOn || inSweep[i]) 1 else 0
            keys[i] = (bright * LAYERS + layer) * buckets + b
        }
        counts.fill(0)
        for (i in 0 until n) if (keys[i] >= 0) counts[keys[i]]++
        var sum = 0
        for (k in 0 until KEYS) {
            starts[k] = sum
            cursor[k] = sum
            sum += counts[k]
        }
        for (i in 0 until n) {
            val key = keys[i]
            if (key < 0) continue
            val at = 2 * cursor[key]++
            packed[at] = sx[i]
            packed[at + 1] = sy[i]
        }
        // dimmed groups first, and within each the far side first, so that what matters is drawn on top
        for (k in 0 until KEYS) {
            val c = counts[k]
            if (c == 0) continue
            val b = k % buckets
            val layer = (k / buckets) % LAYERS
            val bright = k >= buckets * LAYERS
            pointPaint.color = ViewerPalette.withAlpha(
                colors[b],
                LAYER_ALPHA[layer] * (if (bright) 1f else DIMMED_ALPHA),
            )
            pointPaint.strokeWidth = diameter * LAYER_SIZE[layer] * (if (bright) 1f else DIMMED_SIZE)
            canvas.drawPoints(packed, 2 * starts[k], 2 * c, pointPaint)
        }
    }

    private fun drawSelection(canvas: NativeCanvas, style: ViewerStyle, led: Int, diameter: Float) {
        val x = sx[led]
        val y = sy[led]
        if (x.isNaN() || y.isNaN()) return
        val b = bucket[led].toInt()
        val radius = diameter * SELECTED_SCALE / 2f
        fillPaint.color = if (b >= 0) colors[b] else style.ringArgb
        canvas.drawCircle(x, y, radius, fillPaint)
        linePaint.color = style.ringArgb
        linePaint.strokeWidth = style.ringPx
        canvas.drawCircle(x, y, radius + style.ringGapPx + style.ringPx / 2f, linePaint)
    }

    private fun scaleAlpha(argb: Int, factor: Float): Int =
        if (factor >= 1f) argb else ViewerPalette.withAlpha(argb, ((argb ushr 24) / 255f) * factor)

    companion object {
        /** depth layers of the depth cue, far to near */
        const val LAYERS = 4
        val LAYER_ALPHA = floatArrayOf(0.42f, 0.62f, 0.82f, 1f)
        val LAYER_SIZE = floatArrayOf(0.78f, 0.88f, 0.98f, 1.1f)

        /** sweep on: the LEDs outside the slab */
        const val DIMMED_ALPHA = 0.2f
        const val DIMMED_SIZE = 0.75f
        const val WIRE_DIMMED_ALPHA = 0.5f

        const val SELECTED_SCALE = 1.9f
        const val STATION_RAY_SHARE = 0.35f

        /** the arrow of a station off the view, in station dot radii: its tip inside the edge, its length, half its base */
        const val ARROW_INSET = 4f
        const val ARROW_LENGTH = 3f
        const val ARROW_HALF_WIDTH = 1.75f
        const val AXIS_OVERHANG = 0.12f
        const val GROUND_SEGMENTS = 64

        /** (bright or dimmed) x depth layer x colour bucket */
        const val KEYS = 2 * LAYERS * ViewerPalette.RAMP_BUCKETS

        private val UNIT_COS = FloatArray(GROUND_SEGMENTS + 1) { cos(2.0 * PI * it / GROUND_SEGMENTS).toFloat() }
        private val UNIT_SIN = FloatArray(GROUND_SEGMENTS + 1) { sin(2.0 * PI * it / GROUND_SEGMENTS).toFloat() }
    }
}

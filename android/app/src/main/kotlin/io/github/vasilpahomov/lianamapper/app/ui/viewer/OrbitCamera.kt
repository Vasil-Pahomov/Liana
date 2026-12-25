package io.github.vasilpahomov.lianamapper.app.ui.viewer

import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * A perspective camera orbiting the origin of the canonical frame (the vertical axis of the model at mid-height),
 * with Z up on the screen. Pure arithmetic on preallocated arrays: the viewer calls it every frame.
 *
 * The eye is at azimuth yaw - 90 degrees, so yaw 0 looks along +Y from the -Y side, where the first station
 * stood, with X to the right; positive pitch puts the eye above the model. At zoom 1 the sphere of [set]'s
 * frameRadius (the LEDs' fitRadius, or more to take in the stations: [frameRadiusFor]) fills [FIT_SHARE] of the
 * shorter side of the view. Zooming in narrows the field of view (the eye stays outside the model, so no LED ever
 * gets behind it); zooming out moves the eye back, which also brings the stations, a few model radii away, in
 * front of it.
 *
 * Screen coordinates are pixels of the view, (0, 0) at its top left corner, y down. Depth is the distance along
 * the viewing direction: smaller is nearer.
 */
internal class OrbitCamera {
    var eyeDistance = 1f
        private set
    var fitRadius = 1f
        private set
    var focalPx = 1f
        private set
    var centerX = 0f
        private set
    var centerY = 0f
        private set

    private var eyeX = 0f
    private var eyeY = 0f
    private var eyeZ = 0f

    // screen right (it has no Z component: the horizon stays level), screen up and the viewing direction
    private var rightX = 1f
    private var rightY = 0f
    private var upX = 0f
    private var upY = 0f
    private var upZ = 1f
    private var fwdX = 0f
    private var fwdY = 1f
    private var fwdZ = 0f

    /**
     * @param fitRadius the sphere of the LEDs: the depth layers span it and the near plane is a share of it
     * @param frameRadius the sphere framed at zoom 1; never less than [fitRadius]
     */
    fun set(
        yawDeg: Double,
        pitchDeg: Double,
        zoom: Double,
        fitRadius: Float,
        widthPx: Float,
        heightPx: Float,
        frameRadius: Float = fitRadius,
    ) {
        val r = if (fitRadius.isFinite() && fitRadius > MIN_RADIUS) fitRadius else MIN_RADIUS
        val frame = if (frameRadius.isFinite() && frameRadius > r) frameRadius else r
        val z = if (zoom.isFinite() && zoom > 0.0) zoom else 1.0
        val halfFov = Math.toRadians(FIELD_OF_VIEW_DEG / 2.0)
        val fitDistance = frame / sin(halfFov)
        val fitFocal = (min(widthPx, heightPx) / 2.0 * FIT_SHARE) / tan(halfFov)
        this.fitRadius = r
        eyeDistance = (if (z < 1.0) fitDistance / z else fitDistance).toFloat()
        focalPx = (if (z > 1.0) fitFocal * z else fitFocal).toFloat()
        centerX = widthPx / 2f
        centerY = heightPx / 2f

        val azimuth = Math.toRadians(yawDeg - 90.0)
        val pitch = Math.toRadians(pitchDeg.coerceIn(-MAX_ABS_PITCH_DEG, MAX_ABS_PITCH_DEG))
        val ca = cos(azimuth)
        val sa = sin(azimuth)
        val cp = cos(pitch)
        val sp = sin(pitch)
        // unit vector from the origin to the eye
        val ex = cp * ca
        val ey = cp * sa
        val ez = sp
        eyeX = (eyeDistance * ex).toFloat()
        eyeY = (eyeDistance * ey).toFloat()
        eyeZ = (eyeDistance * ez).toFloat()
        fwdX = (-ex).toFloat()
        fwdY = (-ey).toFloat()
        fwdZ = (-ez).toFloat()
        // right = forward x Z, normalised; up = right x forward
        rightX = (-sa).toFloat()
        rightY = ca.toFloat()
        upX = (-sp * ca).toFloat()
        upY = (-sp * sa).toFloat()
        upZ = cp.toFloat()
    }

    fun depthOf(x: Float, y: Float, z: Float): Float = (x - eyeX) * fwdX + (y - eyeY) * fwdY + (z - eyeZ) * fwdZ

    /**
     * Projects ([x], [y], [z]) into out[at], out[at + 1] and returns its depth. A point closer than the near plane
     * (or behind the eye) gets NaN screen coordinates.
     */
    fun project(x: Float, y: Float, z: Float, out: FloatArray, at: Int): Float {
        val dx = x - eyeX
        val dy = y - eyeY
        val dz = z - eyeZ
        val depth = dx * fwdX + dy * fwdY + dz * fwdZ
        if (!(depth > nearPlane())) {
            out[at] = Float.NaN
            out[at + 1] = Float.NaN
            return depth
        }
        val k = focalPx / depth
        out[at] = centerX + (dx * rightX + dy * rightY) * k
        out[at + 1] = centerY - (dx * upX + dy * upY + dz * upZ) * k
        return depth
    }

    /**
     * The screen direction (x right, y down, not normalised) from the middle of the view towards ([x], [y], [z])
     * into out[at], out[at + 1]: the way to turn to see it. For a point in front of the eye it points at its
     * projection; for one behind the eye, which [project] leaves out, it still points to its side. Returns false
     * when the point is straight ahead or straight behind (or not finite): there is no direction then.
     */
    fun directionTo(x: Float, y: Float, z: Float, out: FloatArray, at: Int): Boolean {
        val dx = x - eyeX
        val dy = y - eyeY
        val dz = z - eyeZ
        val right = dx * rightX + dy * rightY
        val down = -(dx * upX + dy * upY + dz * upZ)
        out[at] = right
        out[at + 1] = down
        val side = right * right + down * down
        val distance = dx * dx + dy * dy + dz * dz
        return side.isFinite() && side > distance * MIN_SIDE_SHARE_SQ
    }

    /** Projects [count] points of [positions] (x, y, z each); NaN positions give NaN everywhere. */
    fun projectAll(positions: FloatArray, count: Int, sx: FloatArray, sy: FloatArray, depth: FloatArray) {
        val near = nearPlane()
        for (i in 0 until count) {
            val dx = positions[3 * i] - eyeX
            val dy = positions[3 * i + 1] - eyeY
            val dz = positions[3 * i + 2] - eyeZ
            val d = dx * fwdX + dy * fwdY + dz * fwdZ
            if (d > near) {
                val k = focalPx / d
                sx[i] = centerX + (dx * rightX + dy * rightY) * k
                sy[i] = centerY - (dx * upX + dy * upY + dz * upZ) * k
                depth[i] = d
            } else {
                sx[i] = Float.NaN
                sy[i] = Float.NaN
                depth[i] = if (d.isNaN()) Float.NaN else d
            }
        }
    }

    /**
     * The depth layer of a LED for the depth cue: 0 for the far side of the framed sphere .. [layers] - 1 for its
     * near side.
     */
    fun layerOf(depth: Float, layers: Int): Int {
        val t = (eyeDistance + fitRadius - depth) / (2f * fitRadius)
        return (t * layers).toInt().coerceIn(0, layers - 1)
    }

    private fun nearPlane(): Float = NEAR_SHARE * fitRadius

    companion object {
        /** over the shorter side of the view: moderate perspective, the far side visibly smaller but not distorted */
        const val FIELD_OF_VIEW_DEG = 36.0

        /** share of the half of the shorter side that the framed sphere takes at zoom 1 */
        const val FIT_SHARE = 0.92

        const val MAX_ABS_PITCH_DEG = OrbitState.MAX_PITCH_DEG
        const val MIN_RADIUS = 1e-3f

        /** points nearer than this share of the framed radius are not drawn (stations close to the eye) */
        const val NEAR_SHARE = 0.05f

        /**
         * With the stations shown the view frames at most this many times the radius of the LEDs: the garland
         * keeps more than half of its size (the stations of a phone that framed the garland stand about 2.4 times
         * as far out); a station further out gets an arrow at the edge instead.
         */
        const val MAX_FRAME_GROWTH = 1.8f

        /** a direction this small against the distance (sine of the angle off the line of sight) is none */
        private const val MIN_SIDE_SHARE_SQ = 1e-8f

        /**
         * The sphere to frame at zoom 1 when the stations are shown: large enough for the station centres, which
         * are at most [stationReach] from the origin, never smaller than the LEDs' [ledRadius] and never more than
         * [MAX_FRAME_GROWTH] times it. Without a finite reach (no station) it is [ledRadius].
         */
        fun frameRadiusFor(ledRadius: Float, stationReach: Float): Float {
            if (!stationReach.isFinite() || stationReach <= ledRadius) return ledRadius
            return minOf(stationReach, ledRadius * MAX_FRAME_GROWTH)
        }
    }
}

/**
 * Where the arrow for a point off the view goes: the point at which the ray from ([fromX], [fromY]) along
 * ([dirX], [dirY]) leaves the rectangle [left]..[right] x [top]..[bottom], which holds the start. Writes x and y
 * into out[at], out[at + 1]; without a direction, the middle of the bottom edge (behind the viewer).
 */
internal fun edgePoint(
    fromX: Float,
    fromY: Float,
    dirX: Float,
    dirY: Float,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    out: FloatArray,
    at: Int,
) {
    var t = Float.POSITIVE_INFINITY
    if (dirX.isFinite() && dirY.isFinite()) {
        if (dirX > 0f) t = min(t, (right - fromX) / dirX) else if (dirX < 0f) t = min(t, (left - fromX) / dirX)
        if (dirY > 0f) t = min(t, (bottom - fromY) / dirY) else if (dirY < 0f) t = min(t, (top - fromY) / dirY)
    }
    if (!t.isFinite() || t < 0f) {
        out[at] = fromX.coerceIn(left, right)
        out[at + 1] = bottom
        return
    }
    out[at] = (fromX + dirX * t).coerceIn(left, right)
    out[at + 1] = (fromY + dirY * t).coerceIn(top, bottom)
}

/**
 * The LED for a tap at ([x], [y]), or -1: of the dots under the finger (screen distance at most [overlapPx], the
 * drawn radius) the front-most one, otherwise the nearest one within [radiusPx], the nearer in depth on a tie.
 * Entries with NaN screen coordinates are not on the screen.
 */
internal fun hitTest(
    sx: FloatArray,
    sy: FloatArray,
    depth: FloatArray,
    count: Int,
    x: Float,
    y: Float,
    radiusPx: Float,
    overlapPx: Float,
): Int {
    val r2 = radiusPx * radiusPx
    val o2 = overlapPx * overlapPx
    var under = -1
    var underDepth = Float.POSITIVE_INFINITY
    var nearest = -1
    var nearestD2 = Float.POSITIVE_INFINITY
    var nearestDepth = Float.POSITIVE_INFINITY
    for (i in 0 until count) {
        val px = sx[i]
        val py = sy[i]
        if (px.isNaN() || py.isNaN()) continue
        val dx = px - x
        val dy = py - y
        val d2 = dx * dx + dy * dy
        if (d2 > r2) continue
        val d = depth[i]
        if (d2 <= o2 && d < underDepth) {
            under = i
            underDepth = d
        }
        if (d2 < nearestD2 || (d2 == nearestD2 && d < nearestDepth)) {
            nearest = i
            nearestD2 = d2
            nearestDepth = d
        }
    }
    return if (under >= 0) under else nearest
}

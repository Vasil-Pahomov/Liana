package io.github.vasilpahomov.lianamapper.app.camera

import io.github.vasilpahomov.lianamapper.base.math.Vec2
import kotlin.math.min

/**
 * Where the pixels of the analysis image are on a PreviewView that shows the same camera with
 * `ScaleType.FIT_CENTER`: the overlay draws the LEDs found in a frame over the live picture with it.
 *
 * It relies on what [CameraFrameSource] sets up: the preview and the analysis stream have the same aspect ratio
 * and the same field of view (both 4:3, no view port), so the preview is the analysis image rotated upright,
 * scaled by one factor and centred in the view.
 *
 * Image coordinates are those of LumaFrame and LedObservation: x right, y down, integer values at pixel centres,
 * so the image covers -0.5 .. width - 0.5. View coordinates are pixels of the view, (0, 0) at its top left corner.
 *
 * @param rotationDegrees the clockwise rotation that makes the raw image upright on the display, a multiple of
 *   90: [CameraFrameSource.rotationDegrees] while the display is in the natural orientation of the device (the
 *   activity is locked to portrait); in general [uprightRotationDegrees]
 */
class PreviewMapping(
    val imageWidth: Int,
    val imageHeight: Int,
    rotationDegrees: Int,
    val viewWidth: Float,
    val viewHeight: Float,
) {
    val rotationDegrees: Int = ((rotationDegrees % 360) + 360) % 360

    /** view pixels per image pixel; sizes (the radius of a spot) are multiplied by it */
    val scale: Float

    /** the rectangle of the view that the picture covers */
    val contentLeft: Float
    val contentTop: Float
    val contentWidth: Float
    val contentHeight: Float

    init {
        require(imageWidth > 0 && imageHeight > 0) { "empty image ${imageWidth}x$imageHeight" }
        require(viewWidth > 0f && viewHeight > 0f) { "empty view ${viewWidth}x$viewHeight" }
        require(this.rotationDegrees % 90 == 0) { "rotation $rotationDegrees is not a multiple of 90" }
        val sideways = this.rotationDegrees == 90 || this.rotationDegrees == 270
        val uprightWidth = if (sideways) imageHeight else imageWidth
        val uprightHeight = if (sideways) imageWidth else imageHeight
        scale = min(viewWidth / uprightWidth, viewHeight / uprightHeight)
        contentWidth = uprightWidth * scale
        contentHeight = uprightHeight * scale
        contentLeft = (viewWidth - contentWidth) / 2f
        contentTop = (viewHeight - contentHeight) / 2f
    }

    /** The view x of the image point ([x], [y]); two functions instead of a pair to keep the drawing loop free of garbage. */
    fun viewX(x: Double, y: Double): Float {
        // distances from the left and the top edge of the image
        val u = x + 0.5
        val v = y + 0.5
        val upright = when (rotationDegrees) {
            90 -> imageHeight - v
            180 -> imageWidth - u
            270 -> v
            else -> u
        }
        return contentLeft + (upright * scale).toFloat()
    }

    fun viewY(x: Double, y: Double): Float {
        val u = x + 0.5
        val v = y + 0.5
        val upright = when (rotationDegrees) {
            90 -> u
            180 -> imageHeight - v
            270 -> imageWidth - u
            else -> v
        }
        return contentTop + (upright * scale).toFloat()
    }

    fun toView(x: Double, y: Double): Vec2 = Vec2(viewX(x, y).toDouble(), viewY(x, y).toDouble())

    /**
     * Maps [count] points given as x0, y0, x1, y1, ... in [imagePoints] into [viewPoints] in the same layout (the
     * two may be the same array): what Canvas.drawPoints takes, without an allocation per frame.
     */
    fun mapPoints(imagePoints: FloatArray, viewPoints: FloatArray, count: Int = imagePoints.size / 2) {
        require(count >= 0 && imagePoints.size >= 2 * count && viewPoints.size >= 2 * count) {
            "$count points, arrays of ${imagePoints.size} and ${viewPoints.size}"
        }
        for (i in 0 until count) {
            val x = imagePoints[2 * i].toDouble()
            val y = imagePoints[2 * i + 1].toDouble()
            viewPoints[2 * i] = viewX(x, y)
            viewPoints[2 * i + 1] = viewY(x, y)
        }
    }

    /** The image point shown at a point of the view (a tap, for one); it lies outside the image for a point of the bars. */
    fun toImage(viewX: Float, viewY: Float): Vec2 {
        val ux = ((viewX - contentLeft) / scale).toDouble()
        val uy = ((viewY - contentTop) / scale).toDouble()
        val u: Double
        val v: Double
        when (rotationDegrees) {
            90 -> {
                u = uy
                v = imageHeight - ux
            }

            180 -> {
                u = imageWidth - ux
                v = imageHeight - uy
            }

            270 -> {
                u = imageWidth - uy
                v = ux
            }

            else -> {
                u = ux
                v = uy
            }
        }
        return Vec2(u - 0.5, v - 0.5)
    }

    companion object {
        /**
         * The clockwise turn that makes the raw image of the back camera upright on the screen.
         *
         * @param sensorRotationDegrees the turn for a device in its natural orientation: the rotationDegrees of
         *   frames taken with the target rotation ROTATION_0 ([CameraFrameSource.rotationDegrees])
         * @param displayRotationDegrees how far the content of the display is turned from that orientation: 0, 90,
         *   180 or 270 for Surface.ROTATION_0 .. ROTATION_270
         */
        fun uprightRotationDegrees(sensorRotationDegrees: Int, displayRotationDegrees: Int): Int =
            (((sensorRotationDegrees - displayRotationDegrees) % 360) + 360) % 360
    }
}

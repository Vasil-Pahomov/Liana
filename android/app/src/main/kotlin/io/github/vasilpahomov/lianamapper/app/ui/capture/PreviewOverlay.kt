package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.unit.dp
import io.github.vasilpahomov.lianamapper.app.camera.PreviewMapping
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** a spot at least this bright (linear light, share of the full scale) is drawn as clipped */
private const val CLIPPED_PEAK = 0.95

/**
 * What the camera found, drawn over the live picture: a ring around every bright spot of the last preview (red
 * where it is clipped), a dashed frame around the garland, and optionally the LEDs decoded at the last station
 * as small dots. The positions are those of the unrotated analysis image; [mapping] places them on the preview,
 * so lay the overlay over the PreviewView at the same size and build [mapping] for that size (a different size
 * is stretched to fit). Draws nothing without a [mapping].
 *
 * The rings and dots grow and shrink with the picture ([OverlayMarks]): on the small picture of a small phone the
 * LEDs are only a few dp apart, and marks of a fixed size would run into one blob.
 */
@Composable
fun PreviewOverlay(
    preview: PreviewStats?,
    mapping: PreviewMapping?,
    modifier: Modifier = Modifier,
    decoded: List<LedObservation>? = null,
) {
    if (mapping == null) return
    // decoded LEDs do not move until the next station: mapped once, drawn as raw points
    val decodedPoints = remember(decoded, mapping) {
        decoded?.takeIf { it.isNotEmpty() }?.let { leds ->
            val points = FloatArray(2 * leds.size)
            for ((i, led) in leds.withIndex()) {
                points[2 * i] = led.x.toFloat()
                points[2 * i + 1] = led.y.toFloat()
            }
            mapping.mapPoints(points, points, leds.size)
            points
        }
    }
    val paint = remember { Paint().apply { strokeCap = StrokeCap.Round } }

    Canvas(modifier.fillMaxSize()) {
        val sx = size.width / mapping.viewWidth
        val sy = size.height / mapping.viewHeight
        val marks = OverlayMarks.forPicture(min(mapping.contentWidth * sx, mapping.contentHeight * sy).toDp().value)
        preview?.bounds?.let { drawBounds(it, mapping, sx, sy, marks) }
        preview?.let { drawBlobs(it, mapping, sx, sy, marks) }
        decodedPoints?.let { points ->
            val scaled = if (abs(sx - 1f) < 1e-3f && abs(sy - 1f) < 1e-3f) {
                points
            } else {
                FloatArray(points.size) { i -> points[i] * if (i % 2 == 0) sx else sy }
            }
            drawIntoCanvas { canvas ->
                paint.color = CaptureColors.overlayShadow
                paint.strokeWidth = marks.decodedShadowDp.dp.toPx()
                canvas.drawRawPoints(PointMode.Points, scaled, paint)
                paint.color = CaptureColors.overlayDecoded
                paint.strokeWidth = marks.decodedDotDp.dp.toPx()
                canvas.drawRawPoints(PointMode.Points, scaled, paint)
            }
        }
    }
}

/**
 * The sizes of the overlay's marks, dp, for a picture whose shorter side is [scale] times [REFERENCE_DP]: the
 * sizes designed for a picture of a large phone, scaled with the picture within [MIN_SCALE]..[MAX_SCALE]. The
 * strokes keep a width that still shows.
 */
internal class OverlayMarks private constructor(val scale: Float) {
    /** the smallest radius of the ring around a spot, and its gap to the spot */
    val ringMinRadiusDp: Float get() = 5f * scale
    val ringGapDp: Float get() = 3f * scale
    val ringStrokeDp: Float get() = max(MIN_STROKE_DP, 1.5f * scale)
    val ringShadowDp: Float get() = max(2f * MIN_STROKE_DP, 3.5f * scale)

    /** the LEDs decoded at the last station: the dot and its dark outline */
    val decodedDotDp: Float get() = max(2f * MIN_STROKE_DP, 3.5f * scale)
    val decodedShadowDp: Float get() = decodedDotDp + max(MIN_STROKE_DP, 2.5f * scale)

    /** room around the frame of the garland for the rings of its outermost spots */
    val boundsPadDp: Float get() = 14f * scale

    companion object {
        /** the shorter side of the picture on a large phone, where the marks have their designed size */
        const val REFERENCE_DP = 400f

        /** the 3:4 picture of a 360 x 640 dp phone is about 160 to 220 dp wide: half size keeps its rings apart */
        const val MIN_SCALE = 0.5f
        const val MAX_SCALE = 1.25f
        const val MIN_STROKE_DP = 1f

        /** The marks for a picture whose shorter side is [shorterSideDp]; the designed sizes when it is unknown. */
        fun forPicture(shorterSideDp: Float): OverlayMarks {
            val scale = if (shorterSideDp.isFinite() && shorterSideDp > 0f) shorterSideDp / REFERENCE_DP else 1f
            return OverlayMarks(scale.coerceIn(MIN_SCALE, MAX_SCALE))
        }
    }
}

private fun DrawScope.drawBounds(bounds: DoubleArray, mapping: PreviewMapping, sx: Float, sy: Float, marks: OverlayMarks) {
    if (bounds.size < 4) return
    // shares of the frame back to image pixels (pixel centres at integers), then both corners to the view: a
    // rotation may swap them
    val x0 = bounds[0] * mapping.imageWidth - 0.5
    val y0 = bounds[1] * mapping.imageHeight - 0.5
    val x1 = bounds[2] * mapping.imageWidth - 0.5
    val y1 = bounds[3] * mapping.imageHeight - 0.5
    val ax = mapping.viewX(x0, y0) * sx
    val ay = mapping.viewY(x0, y0) * sy
    val bx = mapping.viewX(x1, y1) * sx
    val by = mapping.viewY(x1, y1) * sy
    // the bounds run through the centres of the outermost spots: leave room for the rings around them
    val pad = marks.boundsPadDp.dp.toPx()
    val left = max(0f, min(ax, bx) - pad)
    val top = max(0f, min(ay, by) - pad)
    val right = min(size.width, max(ax, bx) + pad)
    val bottom = min(size.height, max(ay, by) + pad)
    if (right <= left || bottom <= top) return
    val corner = CornerRadius(8.dp.toPx())
    val topLeft = Offset(left, top)
    val box = Size(right - left, bottom - top)
    drawRoundRect(CaptureColors.overlayShadow, topLeft, box, corner, style = Stroke(width = 4.dp.toPx()))
    val dash = PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 6.dp.toPx()))
    drawRoundRect(
        CaptureColors.overlayBounds.copy(alpha = 0.9f), topLeft, box, corner,
        style = Stroke(width = 2.dp.toPx(), pathEffect = dash),
    )
}

private fun DrawScope.drawBlobs(preview: PreviewStats, mapping: PreviewMapping, sx: Float, sy: Float, marks: OverlayMarks) {
    if (preview.blobs.isEmpty()) return
    val ring = Stroke(width = marks.ringStrokeDp.dp.toPx())
    val shadow = Stroke(width = marks.ringShadowDp.dp.toPx())
    val gap = marks.ringGapDp.dp.toPx()
    val minRadius = marks.ringMinRadiusDp.dp.toPx()
    val scale = mapping.scale * min(sx, sy)
    for (blob in preview.blobs) {
        val center = Offset(mapping.viewX(blob.x, blob.y) * sx, mapping.viewY(blob.x, blob.y) * sy)
        // a ring outside the spot, so that the LED itself stays visible in the picture
        val radius = max(minRadius, (blob.radiusPx * scale).toFloat() + gap)
        val color: Color = if (blob.peak >= CLIPPED_PEAK) CaptureColors.overlayClipped else CaptureColors.overlayBlob
        drawCircle(CaptureColors.overlayShadow, radius, center, style = shadow)
        drawCircle(color, radius, center, style = ring)
    }
}

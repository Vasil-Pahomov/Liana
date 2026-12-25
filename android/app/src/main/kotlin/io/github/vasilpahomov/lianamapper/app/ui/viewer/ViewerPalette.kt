package io.github.vasilpahomov.lianamapper.app.ui.viewer

import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The colours of the LEDs as ARGB ints, without Android, so that they can be tested on the JVM.
 *
 * Every mode has a small set of buckets (the viewer draws each bucket with one call): four statuses, or
 * [RAMP_BUCKETS] steps of a ramp. Each colour comes in a variant for a dark background (lighter) and one for a
 * light background (darker), both chosen to stand out from the surface of the theme.
 */
internal object ViewerPalette {
    const val RAMP_BUCKETS = 16

    /** the statuses that have a position, in the order of the legend; the bucket of a LED in STATUS mode */
    val PLACED_STATUSES = listOf(LedStatus.MULTI_VIEW, LedStatus.TWO_VIEWS, LedStatus.SINGLE_VIEW, LedStatus.INTERPOLATED)

    /** the wire starts red and ends violet: a hue ramp that does not come back to its start colour */
    const val INDEX_HUE_START = 0.0
    const val INDEX_HUE_SPAN = 270.0

    /** blue at the bottom, through magenta, to orange at the top: unlike the rainbow of the wire order */
    const val HEIGHT_HUE_START = 210.0
    const val HEIGHT_HUE_SPAN = 180.0

    private const val RAMP_SATURATION_DARK = 0.85
    private const val RAMP_LIGHTNESS_DARK = 0.62
    private const val RAMP_SATURATION_LIGHT = 0.85
    private const val RAMP_LIGHTNESS_LIGHT = 0.36

    // green / yellow / orange / violet, the hues of the capture statistics (CaptureColors.status), so that a status
    // looks the same on both screens; grey stays for "no position" there. On a light surface yellow has to turn
    // olive to stay visible.
    private val STATUS_DARK = intArrayOf(0xFF5CCB7E.toInt(), 0xFFFFEE58.toInt(), 0xFFFFA726.toInt(), 0xFFB39DDB.toInt())
    private val STATUS_LIGHT = intArrayOf(0xFF1E7B45.toInt(), 0xFFA68B00.toInt(), 0xFFE65100.toInt(), 0xFF6A4FB0.toInt())

    fun bucketCount(mode: ColorMode): Int = if (mode == ColorMode.STATUS) PLACED_STATUSES.size else RAMP_BUCKETS

    /** UNKNOWN (a placed LED should not have it) is drawn as INTERPOLATED: a position of unknown quality. */
    fun statusBucket(status: LedStatus): Int = when (status) {
        LedStatus.MULTI_VIEW -> 0
        LedStatus.TWO_VIEWS -> 1
        LedStatus.SINGLE_VIEW -> 2
        LedStatus.INTERPOLATED, LedStatus.UNKNOWN -> 3
    }

    fun statusArgb(status: LedStatus, dark: Boolean): Int =
        (if (dark) STATUS_DARK else STATUS_LIGHT)[statusBucket(status)]

    /** The wire-order colour at [t] = 0 (first LED) .. 1 (last LED). */
    fun indexArgb(t: Float, dark: Boolean): Int = rampArgb(INDEX_HUE_START + t.coerceIn(0f, 1f) * INDEX_HUE_SPAN, dark)

    /** The height colour at [t] = 0 (lowest placed LED) .. 1 (highest). */
    fun heightArgb(t: Float, dark: Boolean): Int = rampArgb(HEIGHT_HUE_START + t.coerceIn(0f, 1f) * HEIGHT_HUE_SPAN, dark)

    /** The ramp bucket of [t] in 0..1: the first and the last bucket hold the exact ends of the ramp. */
    fun rampBucket(t: Float): Int =
        if (t.isNaN()) 0 else (t * (RAMP_BUCKETS - 1)).roundToInt().coerceIn(0, RAMP_BUCKETS - 1)

    /** The colour of every bucket of [mode]; [out] needs [RAMP_BUCKETS] entries. */
    fun bucketColors(mode: ColorMode, dark: Boolean, out: IntArray = IntArray(RAMP_BUCKETS)): IntArray {
        when (mode) {
            ColorMode.STATUS -> for (b in PLACED_STATUSES.indices) out[b] = statusArgb(PLACED_STATUSES[b], dark)
            ColorMode.INDEX -> for (b in 0 until RAMP_BUCKETS) out[b] = indexArgb(b / (RAMP_BUCKETS - 1f), dark)
            ColorMode.HEIGHT -> for (b in 0 until RAMP_BUCKETS) out[b] = heightArgb(b / (RAMP_BUCKETS - 1f), dark)
        }
        return out
    }

    /** The bucket of every LED of [scene] in [mode] into [out] ([MapScene.ledCount] entries); -1 for an unplaced LED. */
    fun assignBuckets(scene: MapScene, mode: ColorMode, out: ByteArray) {
        val n = scene.ledCount
        val heights = if (mode == ColorMode.HEIGHT) scene.extent(SweepAxis.Z) else null
        for (i in 0 until n) {
            if (!scene.hasPosition(i)) {
                out[i] = -1
                continue
            }
            val bucket = when (mode) {
                ColorMode.STATUS -> statusBucket(scene.status[i])
                ColorMode.INDEX -> rampBucket(if (n > 1) i / (n - 1f) else 0f)
                ColorMode.HEIGHT -> {
                    val low = heights!!.start
                    val span = heights.endInclusive - low
                    rampBucket(if (span > 0f) (scene.positions[3 * i + 2] - low) / span else 0.5f)
                }
            }
            out[i] = bucket.toByte()
        }
    }

    /** [argb] with its alpha replaced by [alpha] (0..1). */
    fun withAlpha(argb: Int, alpha: Float): Int =
        (argb and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255f).roundToInt() shl 24)

    private fun rampArgb(hueDeg: Double, dark: Boolean): Int =
        if (dark) hslArgb(hueDeg, RAMP_SATURATION_DARK, RAMP_LIGHTNESS_DARK)
        else hslArgb(hueDeg, RAMP_SATURATION_LIGHT, RAMP_LIGHTNESS_LIGHT)

    /** Opaque ARGB of a colour given by hue (degrees, any value), saturation and lightness (0..1). */
    fun hslArgb(hueDeg: Double, saturation: Double, lightness: Double): Int {
        val h = ((hueDeg % 360.0) + 360.0) % 360.0 / 60.0
        val c = (1.0 - abs(2.0 * lightness - 1.0)) * saturation
        val x = c * (1.0 - abs(h % 2.0 - 1.0))
        val m = lightness - c / 2.0
        val r: Double
        val g: Double
        val b: Double
        when (h.toInt()) {
            0 -> { r = c; g = x; b = 0.0 }
            1 -> { r = x; g = c; b = 0.0 }
            2 -> { r = 0.0; g = c; b = x }
            3 -> { r = 0.0; g = x; b = c }
            4 -> { r = x; g = 0.0; b = c }
            else -> { r = c; g = 0.0; b = x }
        }
        return (0xFF shl 24) or (channel(r + m) shl 16) or (channel(g + m) shl 8) or channel(b + m)
    }

    private fun channel(v: Double): Int = (v * 255.0).roundToInt().coerceIn(0, 255)
}

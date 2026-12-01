package io.github.vasilpahomov.lianamapper.vision

import kotlin.math.pow

/**
 * The sRGB tone curve. The decoder assumes it for the luma plane of the camera: nothing in a frame says which
 * curve was applied, and every phone is close to it. Only the amplitude tests depend on the curve; the value of
 * a bit (pattern against its complement) does not.
 */
internal object Srgb {
    /** Luma codes at and above this one count as clipped. */
    const val CLIP_LUMA = 254

    /** luma 0..255 -> linear light 0..1 */
    val toLinear: FloatArray = FloatArray(256) { decode(it / 255.0).toFloat() }

    /** Linear light of the lowest luma code that counts as clipped. */
    val clipLinear: Float = toLinear[CLIP_LUMA]

    /** encoded 0..1 -> linear 0..1 */
    fun decode(encoded: Double): Double =
        if (encoded <= 0.04045) encoded / 12.92 else ((encoded + 0.055) / 1.055).pow(2.4)

    /** linear 0..1 -> encoded 0..1 */
    fun encode(linear: Double): Double =
        if (linear <= 0.0031308) 12.92 * linear else 1.055 * linear.pow(1.0 / 2.4) - 0.055
}

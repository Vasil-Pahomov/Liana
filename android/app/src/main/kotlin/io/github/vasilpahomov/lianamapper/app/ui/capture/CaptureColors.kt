package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import io.github.vasilpahomov.lianamapper.base.model.LedStatus

/**
 * The colours whose meaning does not follow the theme: the status of a LED position and the coverage of the
 * ring go from bad (red) to good (green) in light and dark mode alike, and the camera overlay is drawn over the
 * picture, not over a themed surface. Mid tones, so that they stand out on white as well as on near black.
 */
object CaptureColors {
    val verified = Color(0xFF2EAD6B)
    val twoViews = Color(0xFFE0A800)
    val singleView = Color(0xFFEF7A2E)
    val interpolated = Color(0xFF8E7CC3)
    val unknown = Color(0xFF9A9A9A)

    /** coverage 0, 0.5 and 1 of the ring of the coverage diagram */
    private val coverageNone = Color(0xFFE5484D)
    private val coverageHalf = Color(0xFFF2A324)
    private val coverageFull = Color(0xFF2EAD6B)

    /** the spots of the live picture: well exposed, clipped; the LEDs decoded at the last station */
    val overlayBlob = Color(0xFF5CF08F)
    val overlayClipped = Color(0xFFFF6B5C)
    val overlayDecoded = Color(0xFFFF5CE1)
    val overlayBounds = Color(0xFFFFFFFF)

    /** the outline that keeps the overlay readable over a bright picture */
    val overlayShadow = Color(0x99000000)

    fun status(status: LedStatus): Color = when (status) {
        LedStatus.MULTI_VIEW -> verified
        LedStatus.TWO_VIEWS -> twoViews
        LedStatus.SINGLE_VIEW -> singleView
        LedStatus.INTERPOLATED -> interpolated
        LedStatus.UNKNOWN -> unknown
    }

    /** The colour of a share of verified LEDs, 0..1; the caller draws NaN (nothing faces that way) neutral. */
    fun coverage(share: Double): Color {
        val s = share.coerceIn(0.0, 1.0).toFloat()
        return if (s < 0.5f) lerp(coverageNone, coverageHalf, s * 2f) else lerp(coverageHalf, coverageFull, (s - 0.5f) * 2f)
    }
}

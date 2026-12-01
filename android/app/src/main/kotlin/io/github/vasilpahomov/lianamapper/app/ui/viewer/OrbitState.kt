package io.github.vasilpahomov.lianamapper.app.ui.viewer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * Where the viewer looks from: yaw about Z, pitch above the horizon and zoom. Snapshot state, so the viewer
 * redraws (without recomposing) when it changes; [Saver] keeps it across configuration changes.
 *
 * Yaw 0 is the view of the first station: from the -Y side, looking along +Y, X to the right. The eye is at the
 * canonical azimuth yaw - 90 degrees.
 */
@Stable
class OrbitState(yawDeg: Double = 0.0, pitchDeg: Double = DEFAULT_PITCH_DEG, zoom: Double = 1.0) {
    /** degrees in (-180, 180] */
    var yawDeg: Double by mutableDoubleStateOf(normalizeDeg(finiteOr(yawDeg, 0.0)))
        private set

    /** degrees, [MIN_PITCH_DEG]..[MAX_PITCH_DEG]; positive = the eye above the model */
    var pitchDeg: Double by mutableDoubleStateOf(clampPitch(finiteOr(pitchDeg, DEFAULT_PITCH_DEG)))
        private set

    /** 1 = the model fills the view; [MIN_ZOOM]..[MAX_ZOOM] */
    var zoom: Double by mutableDoubleStateOf(clampZoom(finiteOr(zoom, 1.0)))
        private set

    /** The canonical azimuth of the eye, degrees in (-180, 180]. */
    val eyeAzimuthDeg: Double get() = normalizeDeg(yawDeg - 90.0)

    /** Back to the view of the first station, slightly from above, the whole model in view. */
    fun reset() {
        yawDeg = 0.0
        pitchDeg = DEFAULT_PITCH_DEG
        zoom = 1.0
    }

    /** Puts the eye at the canonical [azimuthDeg] (e.g. a station's), keeping pitch and zoom; non-finite is ignored. */
    fun lookFrom(azimuthDeg: Double) {
        if (azimuthDeg.isFinite()) yawDeg = normalizeDeg(azimuthDeg + 90.0)
    }

    /** Turns the view; non-finite steps are ignored. */
    fun orbitBy(deltaYawDeg: Double, deltaPitchDeg: Double) {
        if (deltaYawDeg.isFinite()) yawDeg = normalizeDeg(yawDeg + deltaYawDeg)
        if (deltaPitchDeg.isFinite()) pitchDeg = clampPitch(pitchDeg + deltaPitchDeg)
    }

    /** Multiplies the zoom by [factor]; zero, negative or non-finite factors are ignored. */
    fun zoomBy(factor: Double) {
        if (factor.isFinite() && factor > 0.0) zoom = clampZoom(zoom * factor)
    }

    /** Sets all three at once (clamped as everywhere else). */
    fun snapTo(yawDeg: Double, pitchDeg: Double, zoom: Double) {
        if (yawDeg.isFinite()) this.yawDeg = normalizeDeg(yawDeg)
        if (pitchDeg.isFinite()) this.pitchDeg = clampPitch(pitchDeg)
        if (zoom.isFinite() && zoom > 0.0) this.zoom = clampZoom(zoom)
    }

    companion object {
        /** a little from above: the ground circle shows as an ellipse and the model reads as 3D at once */
        const val DEFAULT_PITCH_DEG = 15.0
        /** short of straight above or below, where "screen up" would lose its meaning */
        const val MIN_PITCH_DEG = -85.0
        const val MAX_PITCH_DEG = 85.0

        /** far enough out to see stations a few model radii away */
        const val MIN_ZOOM = 0.25
        const val MAX_ZOOM = 8.0

        val Saver: Saver<OrbitState, Any> = listSaver(
            save = { listOf(it.yawDeg, it.pitchDeg, it.zoom) },
            restore = { OrbitState(it[0], it[1], it[2]) },
        )

        private fun clampPitch(deg: Double) = deg.coerceIn(MIN_PITCH_DEG, MAX_PITCH_DEG)
        private fun clampZoom(zoom: Double) = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        private fun finiteOr(v: Double, fallback: Double) = if (v.isFinite()) v else fallback
    }
}

/** An [OrbitState] that survives configuration changes and process death. */
@Composable
fun rememberOrbitState(): OrbitState = rememberSaveable(saver = OrbitState.Saver) { OrbitState() }

/** [deg] in (-180, 180]. */
internal fun normalizeDeg(deg: Double): Double {
    var r = deg % 360.0
    if (r <= -180.0) r += 360.0
    if (r > 180.0) r -= 360.0
    return r
}

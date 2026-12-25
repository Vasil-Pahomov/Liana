package io.github.vasilpahomov.lianamapper.app.ui.viewer

import androidx.compose.runtime.saveable.SaverScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class OrbitStateTest {
    private val eps = 1e-9

    @Test
    fun `starts at the view of the first station, slightly from above, and reset goes back there`() {
        val orbit = OrbitState()
        assertEquals(0.0, orbit.yawDeg)
        assertEquals(OrbitState.DEFAULT_PITCH_DEG, orbit.pitchDeg)
        assertEquals(1.0, orbit.zoom)
        assertEquals(-90.0, orbit.eyeAzimuthDeg, eps)

        orbit.orbitBy(123.0, -40.0)
        orbit.zoomBy(3.0)
        orbit.reset()
        assertEquals(0.0, orbit.yawDeg)
        assertEquals(OrbitState.DEFAULT_PITCH_DEG, orbit.pitchDeg)
        assertEquals(1.0, orbit.zoom)
    }

    @Test
    fun `yaw wraps to -180 exclusive to 180 inclusive, pitch and zoom are clamped`() {
        val orbit = OrbitState()
        orbit.orbitBy(270.0, 0.0)
        assertEquals(-90.0, orbit.yawDeg, eps)
        orbit.orbitBy(-90.0, 0.0)
        assertEquals(180.0, orbit.yawDeg, eps)
        orbit.orbitBy(0.0, 200.0)
        assertEquals(OrbitState.MAX_PITCH_DEG, orbit.pitchDeg)
        orbit.orbitBy(0.0, -500.0)
        assertEquals(OrbitState.MIN_PITCH_DEG, orbit.pitchDeg)
        orbit.zoomBy(1000.0)
        assertEquals(OrbitState.MAX_ZOOM, orbit.zoom)
        orbit.zoomBy(1e-6)
        assertEquals(OrbitState.MIN_ZOOM, orbit.zoom)
        val clamped = OrbitState(yawDeg = 540.0, pitchDeg = -100.0, zoom = 50.0)
        assertEquals(180.0, clamped.yawDeg, eps)
        assertEquals(OrbitState.MIN_PITCH_DEG, clamped.pitchDeg)
        assertEquals(OrbitState.MAX_ZOOM, clamped.zoom)
    }

    @Test
    fun `non-finite or non-positive input is ignored`() {
        val orbit = OrbitState(yawDeg = 10.0, pitchDeg = 20.0, zoom = 2.0)
        orbit.orbitBy(Double.NaN, Double.POSITIVE_INFINITY)
        orbit.zoomBy(0.0)
        orbit.zoomBy(-2.0)
        orbit.zoomBy(Double.NaN)
        orbit.lookFrom(Double.NaN)
        assertEquals(10.0, orbit.yawDeg)
        assertEquals(20.0, orbit.pitchDeg)
        assertEquals(2.0, orbit.zoom)
        val fallback = OrbitState(Double.NaN, Double.NaN, Double.NaN)
        assertEquals(0.0, fallback.yawDeg)
        assertEquals(OrbitState.DEFAULT_PITCH_DEG, fallback.pitchDeg)
        assertEquals(1.0, fallback.zoom)
    }

    @Test
    fun `lookFrom keeps pitch and zoom`() {
        val orbit = OrbitState(pitchDeg = 30.0, zoom = 2.5)
        orbit.lookFrom(45.0)
        assertEquals(135.0, orbit.yawDeg, eps)
        assertEquals(45.0, orbit.eyeAzimuthDeg, eps)
        assertEquals(30.0, orbit.pitchDeg)
        assertEquals(2.5, orbit.zoom)
        orbit.lookFrom(-170.0)
        assertEquals(-80.0, orbit.yawDeg, eps)
        assertEquals(-170.0, orbit.eyeAzimuthDeg, eps)
    }

    @Test
    fun `the saver restores the view`() {
        val orbit = OrbitState(yawDeg = -33.0, pitchDeg = 41.0, zoom = 3.25)
        val saved = with(OrbitState.Saver) { SaverScope { true }.save(orbit) }
        val restored = assertNotNull(OrbitState.Saver.restore(assertNotNull(saved)))
        assertEquals(orbit.yawDeg, restored.yawDeg)
        assertEquals(orbit.pitchDeg, restored.pitchDeg)
        assertEquals(orbit.zoom, restored.zoom)
    }

    @Test
    fun `normalizeDeg maps every angle above -180 and up to 180`() {
        assertEquals(180.0, normalizeDeg(-180.0), eps)
        assertEquals(180.0, normalizeDeg(180.0), eps)
        assertEquals(-179.0, normalizeDeg(181.0), eps)
        assertEquals(0.0, normalizeDeg(720.0), eps)
        assertEquals(10.0, normalizeDeg(-710.0), eps)
    }
}

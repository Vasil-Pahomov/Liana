package io.github.vasilpahomov.lianamapper.app.ui.capture

import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MapVerdictTest {
    private fun model(stats: ReconStats, complete: Boolean) = Reconstruction(
        ledCount = stats.ledCount,
        leds = emptyList(),
        stations = emptyList(),
        axis = null,
        stats = stats,
        guidance = Guidance(advice = emptyList(), complete = complete),
    )

    /** 150 LEDs from 8 stations, almost all of them from three views or more */
    private val done = ReconStats(
        ledCount = 150, seen = 148, multiView = 140, twoViews = 6, singleView = 2, interpolated = 2, unknown = 0,
        stationsTotal = 8, stationsRegistered = 8, medianRelError = 0.003,
    )

    @Test
    fun `an excellent figure of an incomplete map reads as incomplete`() {
        // the map of the emulator screenshot: 3 stations, a third of the LEDs from neighbours or nowhere
        val threeStations = ReconStats(
            ledCount = 150, seen = 102, multiView = 30, twoViews = 37, singleView = 35, interpolated = 45, unknown = 3,
            stationsTotal = 3, stationsRegistered = 3, medianRelError = 0.003,
        )
        assertEquals(MapVerdict.INCOMPLETE, MapVerdict.of(model(threeStations, complete = false)))
    }

    @Test
    fun `a complete map is judged by its figure`() {
        assertEquals(MapVerdict.EXCELLENT, MapVerdict.of(model(done, complete = true)))
        assertEquals(MapVerdict.EXCELLENT, MapVerdict.of(model(done.copy(medianRelError = MapVerdict.EXCELLENT_MAX), true)))
        assertEquals(MapVerdict.GOOD, MapVerdict.of(model(done.copy(medianRelError = 0.01), true)))
        assertEquals(MapVerdict.FAIR, MapVerdict.of(model(done.copy(medianRelError = 0.02), true)))
        assertEquals(MapVerdict.ROUGH, MapVerdict.of(model(done.copy(medianRelError = 0.05), true)))
        // the same figures before the map is complete
        for (median in listOf(0.001, 0.01, 0.02, 0.05)) {
            assertEquals(MapVerdict.INCOMPLETE, MapVerdict.of(model(done.copy(medianRelError = median), false)))
        }
    }

    @Test
    fun `an unreliable model is unreliable whatever else`() {
        for (warning in ReconWarning.entries) {
            val stats = done.copy(warnings = listOf(warning))
            assertEquals(MapVerdict.UNRELIABLE, MapVerdict.of(model(stats, complete = false)))
            // a complete flag that disagrees does not hide the warning
            assertEquals(MapVerdict.UNRELIABLE, MapVerdict.of(model(stats, complete = true)))
        }
        // fewer than two stations in the model
        assertEquals(MapVerdict.UNRELIABLE, MapVerdict.of(model(done.copy(stationsRegistered = 1), complete = true)))
    }

    @Test
    fun `no figure, no verdict`() {
        assertNull(MapVerdict.of(model(done.copy(medianRelError = Double.NaN), complete = true)))
        assertNull(MapVerdict.of(model(done.copy(medianRelError = Double.POSITIVE_INFINITY), complete = false)))
        assertNull(MapVerdict.of(Reconstruction.empty(150, emptyList(), Guidance(emptyList(), complete = false))))
    }
}

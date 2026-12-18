package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationDiagnostics
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.base.rig.FrameMeta
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure helpers: the power rule, the station summaries, the camera checks. */
class HelpersTest {

    @Test
    fun `the power cap is 255 times the budget over N times 60 mA, at least 1, at most maxLevel`() {
        assertEquals(35, PowerBudget.levelCap(24, 0.2, 255))
        assertEquals(100, PowerBudget.levelCap(24, 2.0, 100))
        // the default budget on 200 LEDs: 42.5
        assertEquals(42, PowerBudget.levelCap(200, PowerBudget.DEFAULT_BUDGET_A, 255))
        assertEquals(8, PowerBudget.levelCap(1024, 2.0, 255))
        assertEquals(1, PowerBudget.levelCap(1024, 0.05, 255))
        assertEquals(1, PowerBudget.levelCap(1024, 0.0, 255))
        assertEquals(255, PowerBudget.levelCap(0, 2.0, 255))
        assertEquals(1, PowerBudget.levelCap(10, 2.0, 0))
        assertEquals(60, PowerBudget.levelCap(10, Double.NaN, 60))
        assertEquals(200 * 0.060 * 42 / 255, PowerBudget.currentA(200, 42), 1e-12)
        assertEquals(6.0, PowerBudget.currentA(100, 255), 1e-12)
        assertEquals(0.0, PowerBudget.currentA(100, 0))
        // never above the budget at the cap
        for (n in listOf(1, 24, 100, 300, 1024)) for (budget in listOf(0.1, 0.5, 2.0, 5.0)) {
            val cap = PowerBudget.levelCap(n, budget, 255)
            if (cap > 1) assertTrue(PowerBudget.currentA(n, cap) <= budget + 1e-12, "$n LEDs, $budget A")
        }
    }

    @Test
    fun `lit LEDs are counted as the unit counts them`() {
        assertEquals(24, PowerBudget.litCount(LedPattern.all(24), 24))
        assertEquals(0, PowerBudget.litCount(LedPattern.none(24), 24))
        assertEquals(1, PowerBudget.litCount(LedPattern.single(24, 23), 24))
        // the bits beyond the last LED are ignored
        assertEquals(20, PowerBudget.litCount(byteArrayOf(-1, -1, -1), 20))
        assertEquals(8, PowerBudget.litCount(byteArrayOf(-1), 20))
    }

    @Test
    fun `heading changes are wrapped to more than -180 and at most 180 degrees`() {
        assertEquals(30.0, headingChangeDeg(-90.0, -60.0))
        assertEquals(20.0, headingChangeDeg(170.0, -170.0))
        assertEquals(-20.0, headingChangeDeg(-170.0, 170.0))
        assertEquals(180.0, headingChangeDeg(0.0, 180.0))
        assertEquals(180.0, headingChangeDeg(0.0, -180.0))
        assertEquals(10.0, headingChangeDeg(0.0, 730.0), 1e-9)
        assertTrue(headingChangeDeg(Double.NaN, 3.0).isNaN())
        assertTrue(headingChangeDeg(3.0, Double.POSITIVE_INFINITY).isNaN())
    }

    private fun station(id: Int, leds: Iterable<Int>, heading: Double = Double.NaN, spread: Double = Double.NaN, problems: List<StationProblem> = emptyList()) =
        StationCapture(
            id = id,
            observations = leds.map { LedObservation(it, 1.0, 2.0) },
            upInCamera = null,
            diagnostics = StationDiagnostics(problems = problems, driftPx = 0.5 * id),
            meta = StationMeta(headingDeg = heading, gravitySpreadDeg = spread),
        )

    @Test
    fun `shared LEDs and summaries`() {
        val a = station(0, 0..9, heading = 10.0, spread = 0.5)
        val b = station(1, 5..14, heading = 40.0, spread = 4.0, problems = listOf(StationProblem.REFLECTIONS))
        val c = station(5, listOf(0, 1, 12, 13, 20, 20), spread = Double.NaN)
        assertEquals(5, sharedLeds(a, b))
        assertEquals(5, sharedLeds(b, a))
        assertEquals(2, sharedLeds(a, c))
        assertEquals(setOf(0, 1, 12, 13, 20), ledsOf(c))

        val (sa, sb, sc) = summarizeStations(listOf(a, b, c), maxGravitySpreadDeg = 2.0)
        assertEquals(StationSummary(0, 10, 10, 0, 0, emptyList(), false, 0.5, 0.0, null), sa)
        assertEquals(StationSummary(1, 10, 5, 5, 5, listOf(StationProblem.REFLECTIONS), true, 4.0, 0.5, 30.0), sb)
        // a duplicate observation is one LED; "best overlap" is the most shared with one earlier station
        assertEquals(5, sc.ledsDecoded)
        assertEquals(1, sc.newLeds)
        assertEquals(4, sc.sharedWithEarlier)
        assertEquals(2, sc.bestOverlap)
        assertFalse(sc.phoneMoved)
        assertNull(sc.headingChangeDeg)
        assertEquals(emptyList(), summarizeStations(emptyList(), 2.0))
    }

    @Test
    fun `each station may have its own limit of sway`() {
        val stations = listOf(0.5, 1.5, 3.0, 6.0).mapIndexed { i, spread -> station(i, 0..9, spread = spread) }
        // the limits of a tripod, steady hands, a free hand, and the default for a station whose mode is not known
        val config = CaptureConfig()
        val limits = listOf(
            config.gravitySpreadLimitDeg(MotionTolerance.TRIPOD),
            config.gravitySpreadLimitDeg(MotionTolerance.STEADY),
            config.gravitySpreadLimitDeg(MotionTolerance.HANDHELD),
            config.gravitySpreadLimitDeg(null),
        )
        assertEquals(listOf(1.0, 2.0, 5.0, 2.0), limits)
        assertEquals(listOf(false, false, false, true), summarizeStations(stations, 2.0, null, limits).map { it.phoneMoved })
        // without them one limit for all, as before
        assertEquals(listOf(false, false, true, true), summarizeStations(stations, 2.0).map { it.phoneMoved })
        assertFailsWith<IllegalArgumentException> { summarizeStations(stations, 2.0, null, listOf(1.0)) }
    }

    @Test
    fun `a turn is measured only between headings of the same reference`() {
        val stations = listOf(10.0, 40.0, 70.0, 100.0, 130.0).mapIndexed { i, h -> station(i, 0..9, heading = h) }
        val turns = summarizeStations(stations, 2.0, listOf(1, 1, 2, null, null)).map { it.headingChangeDeg }
        // 1 -> 1 is measured; 1 -> 2 is another zero; nothing is known of a null reference, not even against another null
        assertEquals(listOf(null, 30.0, null, null, null), turns)
        // without references every heading is comparable, as before
        assertEquals(listOf(null, 30.0, 30.0, 30.0, 30.0), summarizeStations(stations, 2.0).map { it.headingChangeDeg })
        assertFailsWith<IllegalArgumentException> { summarizeStations(stations, 2.0, listOf(1)) }
    }

    @Test
    fun `the camera of a station must be the camera of the first one`() {
        val first = StationMeta(focalLengthMm = 4.38, physicalCameraId = "0")
        assertTrue(sameCamera(first, FrameMeta(focalLengthMm = 4.385, physicalCameraId = "0")))
        assertFalse(sameCamera(first, FrameMeta(focalLengthMm = 6.0, physicalCameraId = "0")))
        assertFalse(sameCamera(first, FrameMeta(focalLengthMm = 4.38, physicalCameraId = "2")))
        assertFalse(sameCamera(first, FrameMeta(physicalCameraId = "0")))
        assertTrue(sameCamera(StationMeta(), FrameMeta()))

        val k = CameraIntrinsics.centered(1600, 1200, 1300.0)
        assertTrue(sameGeometry(k, k.scaledFocal(1.005)))
        assertFalse(sameGeometry(k, k.scaledFocal(1.05)))
        assertFalse(sameGeometry(k, CameraIntrinsics.centered(1200, 1600, 1300.0)))
    }
}

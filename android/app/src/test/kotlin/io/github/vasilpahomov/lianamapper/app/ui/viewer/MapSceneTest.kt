package io.github.vasilpahomov.lianamapper.app.ui.viewer

import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.AxisFit
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.LedMap
import io.github.vasilpahomov.lianamapper.base.model.LedMapEntry
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationPose
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MapSceneTest {
    private val eps = 1e-5

    private val guidance = Guidance(advice = listOf(Advice(AdviceKind.SHOOT_FIRST_STATION)), complete = false)

    private fun reconstruction(leds: List<LedPoint>, stations: List<StationPose> = emptyList(), axis: AxisFit? = null) =
        Reconstruction(leds.size, leds, stations, axis, ReconStats(ledCount = leds.size), guidance)

    private fun assertVec(expected: Vec3, actual: Vec3) {
        assertEquals(expected.x, actual.x, eps, "x of $actual")
        assertEquals(expected.y, actual.y, eps, "y of $actual")
        assertEquals(expected.z, actual.z, eps, "z of $actual")
    }

    private fun assertPosition(scene: MapScene, led: Int, x: Double, y: Double, z: Double) {
        assertEquals(x, scene.positions[3 * led].toDouble(), eps)
        assertEquals(y, scene.positions[3 * led + 1].toDouble(), eps)
        assertEquals(z, scene.positions[3 * led + 2].toDouble(), eps)
    }

    private fun assertNoPosition(scene: MapScene, led: Int) {
        assertFalse(scene.hasPosition(led), "LED $led")
        for (k in 0 until 3) assertTrue(scene.positions[3 * led + k].isNaN(), "coordinate $k of LED $led")
    }

    @Test
    fun `a reconstruction gives positions, statuses, used views and the registered stations`() {
        val front = Pose.lookAt(Vec3(0.0, -3.0, 0.2), Vec3.ZERO)
        val side = Pose.lookAt(Vec3(3.0, 0.0, 0.0), Vec3.ZERO)
        val scene = MapScene.of(
            reconstruction(
                leds = listOf(
                    LedPoint(0, Vec3(0.5, -0.25, 0.125), LedStatus.MULTI_VIEW, seenBy = 4, usedViews = 3),
                    LedPoint(1, null, LedStatus.UNKNOWN, seenBy = 1),
                    LedPoint(2, Vec3(-1.0, 0.0, 0.5), LedStatus.INTERPOLATED),
                    LedPoint(3, Vec3(0.0, 1.0, -1.0), LedStatus.TWO_VIEWS, seenBy = 2, usedViews = 2),
                ),
                stations = listOf(
                    StationPose(0, registered = true, pose = front, azimuthDeg = -90.0),
                    StationPose(1, registered = false),
                    StationPose(2, registered = true, pose = side, azimuthDeg = 0.0),
                ),
                axis = AxisFit(0.3, 0.0, 0.0, 0.05, 1),
            )
        )
        assertEquals(4, scene.ledCount)
        assertPosition(scene, 0, 0.5, -0.25, 0.125)
        assertNoPosition(scene, 1)
        assertPosition(scene, 2, -1.0, 0.0, 0.5)
        assertPosition(scene, 3, 0.0, 1.0, -1.0)
        assertEquals(
            listOf(LedStatus.MULTI_VIEW, LedStatus.UNKNOWN, LedStatus.INTERPOLATED, LedStatus.TWO_VIEWS),
            scene.status,
        )
        assertContentEquals(intArrayOf(3, 0, 0, 2), scene.views)
        assertTrue(scene.hasAxis)
        assertEquals(3, scene.placedCount)
        assertEquals(1, scene.countOf(LedStatus.UNKNOWN))
        assertEquals(1, scene.countOf(LedStatus.MULTI_VIEW))
        assertEquals(0, scene.countOf(LedStatus.SINGLE_VIEW))
        assertEquals(sqrt(2.0), scene.radius.toDouble(), eps)

        // the unregistered station is left out; centre = -R^T t, forward = R^T (0, 0, 1)
        assertEquals(listOf(0, 2), scene.stations.map { it.id })
        assertVec(Vec3(0.0, -3.0, 0.2), scene.stations[0].centre)
        assertVec(Vec3(0.0, 3.0, -0.2).normalized(), scene.stations[0].forward)
        assertVec(Vec3(3.0, 0.0, 0.0), scene.stations[1].centre)
        assertVec(Vec3(-1.0, 0.0, 0.0), scene.stations[1].forward)
        assertVec(-(side.r.transpose() * side.t), scene.stations[1].centre)
        assertVec(side.r.transpose() * Vec3.Z, scene.stations[1].forward)
    }

    @Test
    fun `a LED without a usable position is unknown, an unknown LED gets no position`() {
        val scene = MapScene.of(
            reconstruction(
                listOf(
                    LedPoint(0, Vec3(Double.NaN, 0.0, 0.0), LedStatus.SINGLE_VIEW, usedViews = 1),
                    LedPoint(1, Vec3(0.1, 0.2, 0.3), LedStatus.UNKNOWN),
                    LedPoint(2, Vec3(0.1, 0.2, Double.POSITIVE_INFINITY), LedStatus.TWO_VIEWS),
                )
            )
        )
        for (led in 0 until 3) assertNoPosition(scene, led)
        assertEquals(List(3) { LedStatus.UNKNOWN }, scene.status)
        assertEquals(1, scene.views[0])
        assertEquals(0, scene.placedCount)
        assertEquals(0f, scene.radius)
        assertFalse(scene.hasAxis)
    }

    @Test
    fun `an empty reconstruction has nothing to draw`() {
        val stations = listOf(StationCapture(0, emptyList(), null), StationCapture(1, emptyList(), null))
        val scene = MapScene.of(Reconstruction.empty(5, stations, guidance))
        assertEquals(5, scene.ledCount)
        assertEquals(0, scene.placedCount)
        assertEquals(5, scene.countOf(LedStatus.UNKNOWN))
        assertTrue(scene.stations.isEmpty())
        for (led in 0 until 5) assertNoPosition(scene, led)
    }

    @Test
    fun `a map file gives positions, statuses and views, unknown entries get NaN`() {
        val scene = MapScene.of(
            LedMap(
                entries = listOf(
                    LedMapEntry(Vec3(0.25, 0.5, -0.75), LedStatus.MULTI_VIEW, 5),
                    LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0),
                    LedMapEntry(Vec3(-0.5, 0.0, 1.0), LedStatus.INTERPOLATED, 0),
                    LedMapEntry(Vec3(0.0, 0.0, 0.0), LedStatus.SINGLE_VIEW, 1),
                ),
                zIsAxis = true,
            )
        )
        assertEquals(4, scene.ledCount)
        assertPosition(scene, 0, 0.25, 0.5, -0.75)
        assertNoPosition(scene, 1)
        assertPosition(scene, 2, -0.5, 0.0, 1.0)
        // a measured LED may sit at the origin: only the status says "unknown"
        assertPosition(scene, 3, 0.0, 0.0, 0.0)
        assertEquals(LedStatus.UNKNOWN, scene.status[1])
        assertContentEquals(intArrayOf(5, 0, 0, 1), scene.views)
        assertTrue(scene.hasAxis)
        assertTrue(scene.stations.isEmpty())
        assertEquals(3, scene.placedCount)
        assertFalse(MapScene.of(LedMap(emptyList())).hasAxis)
    }

    @Test
    fun `the constructor checks the sizes`() {
        assertFailsWith<IllegalArgumentException> {
            MapScene(2, FloatArray(5), List(2) { LedStatus.UNKNOWN }, IntArray(2), emptyList(), false)
        }
        assertFailsWith<IllegalArgumentException> {
            MapScene(2, FloatArray(6), List(1) { LedStatus.UNKNOWN }, IntArray(2), emptyList(), false)
        }
        assertFailsWith<IllegalArgumentException> {
            MapScene(2, FloatArray(6), List(2) { LedStatus.UNKNOWN }, IntArray(3), emptyList(), false)
        }
    }

    private val nan = Float.NaN

    /** six LEDs, the third without a position */
    private val slabScene = MapScene(
        ledCount = 6,
        positions = floatArrayOf(
            0f, 0f, -1f,
            0.5f, 0f, -0.5f,
            nan, nan, nan,
            -0.5f, 0.2f, 0f,
            0f, -0.2f, 0.5f,
            0.1f, 0.1f, 1f,
        ),
        status = List(6) { if (it == 2) LedStatus.UNKNOWN else LedStatus.MULTI_VIEW },
        views = IntArray(6),
        stations = emptyList(),
        hasAxis = false,
    )

    @Test
    fun `ledsIn returns the placed LEDs inside the slab in ascending order, edges included`() {
        assertContentEquals(intArrayOf(1, 3, 4), slabScene.ledsIn(Sweep(SweepAxis.Z, 0f, 0.5f)))
        assertContentEquals(intArrayOf(0, 4, 5), slabScene.ledsIn(Sweep(SweepAxis.X, 0f, 0.1f)))
        assertContentEquals(intArrayOf(3), slabScene.ledsIn(Sweep(SweepAxis.Y, 0.2f, 0f)))
        assertContentEquals(intArrayOf(0, 1, 3, 4, 5), slabScene.ledsIn(Sweep(SweepAxis.Y, 0f, 5f)))
        assertContentEquals(intArrayOf(), slabScene.ledsIn(Sweep(SweepAxis.Y, 1f, 0.1f)))
        assertContentEquals(intArrayOf(), slabScene.ledsIn(Sweep(SweepAxis.Z, 0f, -1f)))
        assertContentEquals(intArrayOf(), slabScene.ledsIn(Sweep(SweepAxis.Z, Float.NaN, 1f)))
    }

    @Test
    fun `extent spans the placed LEDs, 0 to 0 without any`() {
        assertEquals(-1f..1f, slabScene.extent(SweepAxis.Z))
        assertEquals(-0.5f..0.5f, slabScene.extent(SweepAxis.X))
        assertEquals(-0.2f..0.2f, slabScene.extent(SweepAxis.Y))
        val empty = MapScene(0, FloatArray(0), emptyList(), IntArray(0), emptyList(), false)
        assertEquals(0f..0f, empty.extent(SweepAxis.Z))
        val unplaced = MapScene(1, floatArrayOf(nan, nan, nan), listOf(LedStatus.UNKNOWN), IntArray(1), emptyList(), false)
        assertEquals(0f..0f, unplaced.extent(SweepAxis.X))
        assertContentEquals(intArrayOf(), unplaced.ledsIn(Sweep(SweepAxis.X, 0f, 10f)))
    }
}

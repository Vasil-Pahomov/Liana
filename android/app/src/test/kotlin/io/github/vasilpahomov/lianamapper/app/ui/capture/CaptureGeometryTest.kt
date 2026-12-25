package io.github.vasilpahomov.lianamapper.app.ui.capture

import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.pose
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.ready
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.reconstruction
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureFixtures.record
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptureGeometryTest {
    private val eps = 1e-9

    private fun assertDeg(expected: Double, actual: Double?) {
        assertNotNull(actual)
        assertEquals(expected, actual, eps)
    }

    @Test
    fun `wrap to the half-open range`() {
        assertEquals(180.0, wrapDeg(180.0), eps)
        assertEquals(180.0, wrapDeg(-180.0), eps)
        assertEquals(-170.0, wrapDeg(190.0), eps)
        assertEquals(170.0, wrapDeg(-190.0), eps)
        assertEquals(0.0, wrapDeg(720.0), eps)
        assertEquals(-90.0, wrapDeg(270.0), eps)
        assertTrue(wrapDeg(Double.NaN).isNaN())
    }

    @Test
    fun `degrees round to 5, halves up`() {
        assertEquals(35, roundDegrees(33.0))
        assertEquals(35, roundDegrees(-33.0))
        assertEquals(30, roundDegrees(32.49))
        assertEquals(5, roundDegrees(2.5))
        assertEquals(0, roundDegrees(2.49))
        assertEquals(180, roundDegrees(179.0))
        assertEquals(-1, roundDegrees(Double.NaN))
    }

    // ---- where the phone is ----

    @Test
    fun `current azimuth is the last registered station plus the walked turn`() {
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), listOf(Advice(AdviceKind.MOVE_AROUND, 30.0, 1)))
        val state = ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = 25.0)
        assertDeg(-35.0, estimateCurrentAzimuthDeg(state))
        // walking to the left (clockwise from above) lowers the azimuth
        assertDeg(-80.0, estimateCurrentAzimuthDeg(state.copy(headingChangeDeg = -20.0)))
    }

    @Test
    fun `current azimuth wraps around the back`() {
        fun at(stationDeg: Double, walked: Double) = estimateCurrentAzimuthDeg(
            ready(listOf(record(0)), reconstruction(listOf(pose(0, stationDeg)), emptyList()), headingChangeDeg = walked),
        )
        assertDeg(-160.0, at(170.0, 30.0))
        assertDeg(160.0, at(-170.0, -30.0))
        assertDeg(180.0, at(150.0, 30.0))
        assertDeg(180.0, at(-150.0, -30.0))
    }

    @Test
    fun `current azimuth is unknown without a gyroscope, a model or a station`() {
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), emptyList())
        assertNull(estimateCurrentAzimuthDeg(ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = null)))
        assertNull(estimateCurrentAzimuthDeg(ready(listOf(record(0), record(1, 30.0)), null, headingChangeDeg = 10.0)))
        assertNull(estimateCurrentAzimuthDeg(ready(emptyList(), null, headingChangeDeg = 10.0)))
        val nothingRegistered = reconstruction(listOf(pose(0, null)), emptyList())
        assertNull(estimateCurrentAzimuthDeg(ready(listOf(record(0)), nothingRegistered, headingChangeDeg = 10.0)))
    }

    @Test
    fun `an unregistered last station is carried from the last registered one by the gyroscope`() {
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0), pose(2, null)), emptyList())
        // station 2 is 50 degrees to the right of station 1, the phone 10 more
        val state = ready(listOf(record(0), record(1, 30.0), record(2, 50.0)), recon, headingChangeDeg = 10.0)
        assertDeg(0.0, estimateCurrentAzimuthDeg(state))
        assertDeg(-10.0, estimateStationAzimuthsDeg(state)[2])
        // without the turn to it, the last station cannot be placed
        val unknownTurn = state.copy(stations = listOf(record(0), record(1, 30.0), record(2, null)))
        assertNull(estimateCurrentAzimuthDeg(unknownTurn))
    }

    @Test
    fun `stations before the first registered one are carried backwards`() {
        val recon = reconstruction(listOf(pose(0, null), pose(1, -90.0)), emptyList())
        val state = ready(listOf(record(0), record(1, 40.0)), recon)
        assertDeg(-130.0, estimateStationAzimuthsDeg(state)[0])
    }

    @Test
    fun `a stale model is matched by station id`() {
        // the model still has station 1, which was removed; station 3 is new and not modelled yet
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0), pose(2, -30.0)), emptyList())
        val state = ready(listOf(record(0), record(2, 60.0), record(3, 25.0)), recon, headingChangeDeg = 5.0).copy(reconstructing = true)
        val azimuths = estimateStationAzimuthsDeg(state)
        assertEquals(setOf(0, 2, 3), azimuths.keys)
        assertDeg(-5.0, azimuths[3])
        assertDeg(0.0, estimateCurrentAzimuthDeg(state))
    }

    // ---- the advice that applies and the walk towards it ----

    @Test
    fun `static advice without a model`() {
        assertEquals(AdviceKind.SHOOT_FIRST_STATION, staticAdvice(ready()).kind)
        assertEquals(Advice(AdviceKind.SHOOT_SECOND_STATION, degrees = 30.0), staticAdvice(ready(listOf(record(0)))))
        val small = ready(listOf(record(0))).copy(sessionLedCount = 80)
        assertEquals(25.0, staticAdvice(small).degrees, eps)
        // a failed computation with several stations: keep going the way the user went
        val left = staticAdvice(ready(listOf(record(0), record(1, -30.0))))
        assertEquals(Advice(AdviceKind.MOVE_AROUND, degrees = -30.0, stationId = 1), left)
    }

    @Test
    fun `walk progress needs the advice and the heading to start at the same station`() {
        val recon = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0), pose(2, null)),
            listOf(Advice(AdviceKind.MOVE_AROUND, 35.0, 1)),
        )
        val fromLast = ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = 12.0)
        assertEquals(WalkProgress(12.0, 35.0), walkProgress(fromLast))
        // the heading counts from station 2, the advice from station 1
        assertNull(walkProgress(ready(listOf(record(0), record(1, 30.0), record(2, 20.0)), recon, headingChangeDeg = 12.0)))
        assertNull(walkProgress(fromLast.copy(reconstructing = true)))
        assertNull(walkProgress(fromLast.copy(phase = CapturePhase.Capturing)))
        assertNull(walkProgress(fromLast.copy(headingChangeDeg = null)))
    }

    @Test
    fun `walk progress towards the second station and for more parallax`() {
        assertEquals(WalkProgress(-8.0, 30.0), walkProgress(ready(listOf(record(0)), headingChangeDeg = -8.0)))
        val parallax = reconstruction(listOf(pose(0, null), pose(1, null)), listOf(Advice(AdviceKind.MORE_PARALLAX, 30.0)))
        // "further the same way": the walked direction decides
        assertEquals(WalkProgress(-12.0, -30.0), walkProgress(ready(listOf(record(0), record(1, -10.0)), parallax, -12.0)))
    }

    @Test
    fun `walk progress takes a turn beyond half a turn the shorter way, as the advice tells it`() {
        // after a turned station the model counts the net turn of the object; the walk goes the other way round
        val recon = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0)),
            listOf(Advice(AdviceKind.MOVE_AROUND, -210.0, 1)),
        )
        val walking = ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = 12.0)
        assertEquals(WalkProgress(12.0, 150.0), walkProgress(walking))
    }

    @Test
    fun `walk progress states`() {
        assertTrue(WalkProgress(33.0, 35.0).arrived)
        assertTrue(WalkProgress(-33.0, -35.0).arrived)
        assertTrue(WalkProgress(45.0, 35.0).tooFar)
        assertTrue(WalkProgress(-11.0, 35.0).wrongWay)
        val onTheWay = WalkProgress(10.0, 35.0)
        assertTrue(!onTheWay.arrived && !onTheWay.tooFar && !onTheWay.wrongWay)
        assertEquals(25.0, onTheWay.remainingDeg, eps)
    }

    // ---- the plan of the coverage diagram ----

    @Test
    fun `coverage plan with a model`() {
        val sectors = DoubleArray(36) { if (it < 18) 1.0 else Double.NaN }
        val recon = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0), pose(2, null), pose(3, null)),
            listOf(Advice(AdviceKind.STATION_NOT_REGISTERED, stationId = 2)),
            recommendedDeg = -20.0,
            sectors = sectors,
        )
        val state = ready(listOf(record(0), record(1, 30.0), record(2, 45.0), record(3, null)), recon, headingChangeDeg = null)
        val plan = coveragePlan(state)
        assertEquals(listOf(-90.0, -60.0), plan.stations)
        assertEquals(1, plan.estimatedStations.size)
        assertEquals(-15.0, plan.estimatedStations[0], eps)
        assertEquals(listOf(4), plan.unplacedStations)
        assertEquals(-20.0, plan.targetDeg)
        assertEquals(36, plan.sectorCoverage?.size)
        assertNull(plan.phoneDeg)
        assertNull(plan.hintArc)
        // the target of a model being recomputed is stale
        assertNull(coveragePlan(state.copy(reconstructing = true)).targetDeg)
    }

    @Test
    fun `the key names only the marks the diagram draws`() {
        // before the first station: the front is the target, the phone is nowhere yet
        assertEquals(listOf(CoverageMark.TARGET), coveragePlan(ready()).legend())
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), emptyList(), recommendedDeg = -30.0)
        val both = coveragePlan(ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = 20.0))
        assertEquals(listOf(CoverageMark.PHONE, CoverageMark.TARGET), both.legend())
        // a complete model advises no point, and a phone without a gyroscope is not placed
        val complete = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), emptyList(), recommendedDeg = null)
        assertEquals(emptyList<CoverageMark>(), coveragePlan(ready(listOf(record(0), record(1, 30.0)), complete)).legend())
    }

    @Test
    fun `coverage plan shows the walked arc ending at the phone`() {
        val recon = reconstruction(listOf(pose(0, -90.0), pose(1, -60.0)), emptyList(), recommendedDeg = -30.0)
        val plan = coveragePlan(ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = 20.0))
        assertDeg(-40.0, plan.phoneDeg)
        assertEquals(AzimuthArc(-60.0, 20.0), plan.walkedArc)
    }

    @Test
    fun `coverage plan without a model - the first station at the front and the advised step`() {
        val empty = coveragePlan(ready())
        assertEquals(FRONT_AZIMUTH_DEG, empty.targetDeg)
        assertTrue(empty.stations.isEmpty())

        val one = coveragePlan(ready(listOf(record(0)), headingChangeDeg = 12.0))
        assertEquals(listOf(FRONT_AZIMUTH_DEG), one.stations)
        assertEquals(AzimuthArc(FRONT_AZIMUTH_DEG, 30.0), one.hintArc)
        assertDeg(-60.0, one.targetDeg)
        assertDeg(-78.0, one.phoneDeg)
        assertEquals(AzimuthArc(FRONT_AZIMUTH_DEG, 12.0), one.walkedArc)

        // the step of the reconstruction of one station wins over the static rule
        val recon = reconstruction(listOf(pose(0, null)), listOf(Advice(AdviceKind.SHOOT_SECOND_STATION, -25.0)))
        assertEquals(AzimuthArc(FRONT_AZIMUTH_DEG, -25.0), coveragePlan(ready(listOf(record(0)), recon)).hintArc)

        // two stations and no model (too little parallax): placed by the turns from the first one
        val parallax = reconstruction(listOf(pose(0, null), pose(1, null)), listOf(Advice(AdviceKind.MORE_PARALLAX, 30.0)))
        val two = coveragePlan(ready(listOf(record(0), record(1, 10.0)), parallax, headingChangeDeg = 5.0))
        assertEquals(listOf(-80.0), two.estimatedStations)
        assertDeg(-75.0, two.phoneDeg)
        assertNull(two.hintArc)
    }

    @Test
    fun `no phone and no walked turn while the object is turned`() {
        // the phone stands on a tripod: a heading, should one come, measures nothing
        val recon = reconstruction(
            listOf(pose(0, -90.0), pose(1, -60.0)),
            listOf(Advice(AdviceKind.MOVE_AROUND, 35.0, 1)),
            recommendedDeg = -25.0,
        )
        val walking = ready(listOf(record(0), record(1, 30.0)), recon, headingChangeDeg = 20.0)
        val turning = walking.copy(method = CaptureMethod.TURN_OBJECT)
        assertEquals(20.0, walkedDeg(walking))
        assertNull(walkedDeg(turning))
        assertNull(estimateCurrentAzimuthDeg(turning))
        assertNull(walkProgress(turning))
        val plan = coveragePlan(turning)
        assertNull(plan.phoneDeg)
        assertNull(plan.walkedArc)
        // the next point stays: it is where the camera would be, the object turned the other way; it is named as
        // the next view, not as a place to walk to
        assertEquals(listOf(CoverageMark.TARGET), plan.legend())
        assertTrue(plan.turned)
        assertFalse(coveragePlan(walking).turned)

        val first = ready(listOf(record(0)), headingChangeDeg = 12.0).copy(method = CaptureMethod.TURN_OBJECT)
        val one = coveragePlan(first)
        assertNull(one.phoneDeg)
        assertNull(one.walkedArc)
        assertEquals(AzimuthArc(FRONT_AZIMUTH_DEG, 30.0), one.hintArc)
        assertTrue(one.turned)
        assertTrue(coveragePlan(ready().copy(method = CaptureMethod.TURN_OBJECT)).turned)
    }
}

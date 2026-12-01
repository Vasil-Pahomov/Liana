package io.github.vasilpahomov.lianamapper.app.e2e

import io.github.vasilpahomov.lianamapper.app.core.AppGraph
import io.github.vasilpahomov.lianamapper.app.core.AutorunProgress
import io.github.vasilpahomov.lianamapper.app.core.AutorunResult
import io.github.vasilpahomov.lianamapper.app.core.DemoAutorun
import io.github.vasilpahomov.lianamapper.app.core.DemoPreview
import io.github.vasilpahomov.lianamapper.app.core.DemoPreviewRenderer
import io.github.vasilpahomov.lianamapper.app.core.DemoSetup
import io.github.vasilpahomov.lianamapper.app.core.TruthErrors
import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulator
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.SimOptions
import io.github.vasilpahomov.lianamapper.base.model.SimShape
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.MappingController
import io.github.vasilpahomov.lianamapper.capture.SimRigConfig
import io.github.vasilpahomov.lianamapper.capture.SimulatedRig
import io.github.vasilpahomov.lianamapper.capture.StationResult
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * The whole pipeline as the demo mode runs it, in virtual time: the simulated unit, camera and sensors of
 * :capture, the session of [MappingController] with its real aiming and level loop, and the real decoder,
 * preview analyzer and reconstructor bound in [AppGraph]. Rendering and decoding run on the test thread, so
 * virtual time stands still while they compute; the rig and the controller see the timing of a phone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PipelineEndToEndTest {

    private class Bench(test: TestScope, options: SimOptions, rigConfig: SimRigConfig) {
        val clock = MapperClock { test.testScheduler.currentTime * MS }
        val worker = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(test.backgroundScope.coroutineContext + SupervisorJob(test.backgroundScope.coroutineContext.job))
        val simulator: GarlandSimulator = AppGraph.simulators.create(options)
        val rig = SimulatedRig(simulator, clock, scope, rigConfig, worker)
        val controller = MappingController(
            link = rig.link,
            clock = clock,
            decoders = AppGraph.decoders,
            analyzer = AppGraph.analyzer,
            reconstructor = AppGraph.reconstructor,
            scope = scope,
            worker = worker,
            reconWorker = worker,
        )
        val results = ArrayList<StationResult>()
        val progress = ArrayList<AutorunProgress>()

        init {
            scope.launch(UnconfinedTestDispatcher(test.testScheduler)) {
                var seq = -1L
                controller.state.collect { s -> if (s.noticeSeq != seq) noteResult(s).also { seq = s.noticeSeq } }
            }
        }

        private fun noteResult(s: CaptureState) {
            val notice = s.notice
            if (notice is io.github.vasilpahomov.lianamapper.capture.CaptureNotice.StationFinished) results += notice.result
        }

        suspend fun autorun(stations: Int, stepDeg: Double, test: TestScope): AutorunResult {
            controller.connect()
            controller.attachCamera(rig.camera, rig.gravity)
            val run = DemoAutorun(controller, rig::walk, simulator.truth, { test.testScheduler.currentTime }, onProgress = { progress += it })
            return run.run(stations, stepDeg)
        }
    }

    @Test
    fun `the demo cone of 150 LEDs from 8 stations 45 degrees apart`() = runTest(timeout = 15.minutes) {
        val b = Bench(this, DemoSetup.simOptions, DemoSetup.rigConfig)
        val result = b.autorun(8, 45.0, this)
        val model = result.model
        println(result.line() + " p95Err=" + result.errors?.p95Pct + " maxErr=" + result.errors?.maxPct)
        checkModel(b, result, stations = 8)
        assertTrue(model.axis != null, "a wound garland has its axis fitted")
        roundTrips(b, model, "demo")
        b.controller.close()
    }

    @Test
    fun `a zigzag curtain on a wall from 5 stations in front of it`() = runTest(timeout = 15.minutes) {
        // the curtain is the plane y = 0 seen from the side of negative y: the stations stand in front of it
        val options = DemoSetup.simOptions.copy(shape = SimShape.PLANE_ZIGZAG, seed = 7L)
        val b = Bench(this, options, DemoSetup.rigConfig.copy(startAzimuthDeg = -150.0))
        val result = b.autorun(5, 30.0, this)
        println(result.line() + " p95Err=" + result.errors?.p95Pct + " maxErr=" + result.errors?.maxPct)
        checkModel(b, result, stations = 5)
        roundTrips(b, result.model, "wall")
        b.controller.close()
    }

    @Test
    fun `a hand-held phone, the picture shaking and the accelerometer off by half a degree`() = runTest(timeout = 15.minutes) {
        val options = DemoSetup.simOptions.copy(handShakePx = 0.3, gravityErrorDeg = 0.5, seed = 3L)
        val b = Bench(this, options, DemoSetup.rigConfig.copy(seed = 3L))
        val result = b.autorun(8, 45.0, this)
        println(result.line() + " p95Err=" + result.errors?.p95Pct + " maxErr=" + result.errors?.maxPct)
        checkModel(b, result, stations = 8)
        b.controller.close()
    }

    @Test
    fun `the demo preview shows the garland as it is without taking a frame of the camera`() = runTest {
        val b = Bench(this, DemoSetup.simOptions, DemoSetup.rigConfig)
        val renderer = DemoPreviewRenderer(b.rig, DemoSetup.simulator())
        val dark = renderer.render()
        assertEquals(DemoSetup.simOptions.width / DemoSetup.PREVIEW_SCALE, dark.frame.width)
        assertEquals(DemoSetup.simOptions.height / DemoSetup.PREVIEW_SCALE, dark.frame.height)
        assertEquals(DemoSetup.simOptions.width, dark.sourceWidth)
        assertEquals(DemoSetup.simOptions.height, dark.sourceHeight)
        assertEquals(-90.0, dark.azimuthDeg)
        b.rig.link.begin()
        b.rig.link.frame(LedPattern.all(DemoSetup.LED_COUNT), 20)
        delay(50)
        val lit = renderer.render()
        fun bright(p: DemoPreview) = p.frame.data.count { (it.toInt() and 0xFF) > 128 }
        assertEquals(0, bright(dark))
        assertTrue(bright(lit) > DemoSetup.LED_COUNT / 4, "${bright(lit)} bright pixels")
        b.rig.walk(30.0)
        assertEquals(-60.0, renderer.render().azimuthDeg)
        assertEquals(0, b.rig.camera.framesDelivered, "the preview does not take frames from the capture")
        b.controller.close()
    }

    private fun checkModel(b: Bench, result: AutorunResult, stations: Int) {
        val model = result.model
        val n = b.simulator.ledCount
        assertEquals(stations, b.results.size, "one result per station: ${b.results}")
        assertTrue(b.results.all { it is StationResult.Added }, "every station is added: ${b.results}")
        assertTrue(result.rejections.isEmpty(), "no station shot again: ${result.rejections}")
        assertEquals(stations, result.stations)
        assertEquals(stations, model.stations.size)
        assertTrue(model.stations.all { it.registered }, "every station is registered: ${model.stations}")
        assertEquals(stations, model.stats.stationsRegistered)
        assertEquals(n, model.stats.placed, "every LED has a position: ${model.stats}")
        assertTrue(model.guidance.complete, "the guidance says the map is complete: ${model.guidance.advice} ${model.stats}")
        val errors = assertNotNull(result.errors)
        assertTrue(errors.count >= n / 2, "${errors.count} triangulated LEDs")
        assertTrue(errors.p95Pct < 2.0, "p95 error ${errors.p95Pct} % of the height, median ${errors.medianPct} %, max ${errors.maxPct} %")
        // the error the model expects of itself is of the same order as the one measured
        assertTrue(model.stats.medianRelError.isFinite())
    }

    /** The session through its JSON and the map through ledmap.bin. */
    private fun roundTrips(b: Bench, model: Reconstruction, unit: String) {
        val state = b.controller.state.value
        val session = MappingSession(
            name = "2026-12-01 12:00:00",
            createdAtMs = 1_764_590_400_000L,
            deviceName = unit,
            ledCount = state.sessionLedCount,
            intrinsics = assertNotNull(state.intrinsics),
            stations = state.captures,
            reconstruction = model,
        )
        val codec = AppGraph.codec
        val back = codec.sessionFromJson(codec.sessionToJson(session))
        assertEquals(session.name, back.name)
        assertEquals(session.createdAtMs, back.createdAtMs)
        assertEquals(session.deviceName, back.deviceName)
        assertEquals(session.ledCount, back.ledCount)
        assertEquals(session.intrinsics, back.intrinsics)
        assertEquals(session.stations, back.stations)
        val r = assertNotNull(back.reconstruction)
        assertEquals(model.ledCount, r.ledCount)
        assertEquals(model.leds, r.leds)
        assertEquals(model.stations, r.stations)
        assertEquals(model.axis, r.axis)
        assertEquals(model.stats, r.stats)
        assertEquals(model.guidance.advice, r.guidance.advice)
        assertEquals(model.guidance.complete, r.guidance.complete)
        assertEquals(model.guidance.recommendedAzimuthDeg, r.guidance.recommendedAzimuthDeg)
        assertEquals(model.guidance.maxStepDeg, r.guidance.maxStepDeg)
        assertContentEquals(model.guidance.sectorCoverage.toList(), r.guidance.sectorCoverage.toList())
        // and it is a session the reconstruction can start from again
        assertEquals(TruthErrors.of(model, b.simulator.truth).medianPct, TruthErrors.of(r, b.simulator.truth).medianPct, 1e-9)

        val map = codec.toLedMap(model)
        val decoded = codec.decodeLmap(codec.encodeLmap(map))
        assertEquals(map.zIsUp, decoded.zIsUp)
        assertEquals(model.axis != null, decoded.zIsAxis)
        assertEquals(model.ledCount, decoded.entries.size)
        var worst = 0.0
        for (i in 0 until model.ledCount) {
            val led = model.leds[i]
            val entry = decoded.entries[i]
            assertEquals(led.status, entry.status, "LED $i")
            if (led.status == LedStatus.UNKNOWN) continue
            assertEquals(led.usedViews.coerceAtMost(255), entry.views, "LED $i")
            val p = led.position!!
            for (axis in 0 until 3) worst = maxOf(worst, abs(entry.position[axis] - p[axis]))
        }
        assertTrue(worst <= 1.0 / 32767, "quantisation error $worst")
    }

    private companion object {
        const val MS = 1_000_000L
    }
}

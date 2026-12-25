package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.AimHint
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The LED level while aiming: calibration, the power cap, the override, the exposure as the last resort. */
class LevelTest {

    @Test
    fun `the level follows the analyzer but never exceeds the power cap or maxLevel`() = runTest {
        val h = Harness(this, SimRigConfig(maxLevel = 60))
        // an analyzer that asks for far more than it was told is allowed
        h.analyzer.suggest = { _, _ -> 1000 }
        h.controller.connect()
        h.attach()
        // 24 LEDs on 2 A would allow 354: the unit's limit decides
        val top = h.await("the level at maxLevel") { it.phase == CapturePhase.Aiming && it.level == 60 && it.levelSettled }
        assertEquals(60, top.levelCap)
        assertEquals(24 * 0.060 * 60 / 255, top.estimatedCurrentA, 1e-12)
        assertTrue(h.analyzer.calls.all { it.maxLevel == 60 }, "the analyzer is told the cap")

        // 255 * 0.2 A / (24 * 60 mA) = 35.4
        h.controller.setCurrentBudget(0.2)
        val capped = h.await("the budget cap") { it.levelCap == 35 && it.level == 35 }
        assertEquals(0.2, capped.currentBudgetA)
        // a pattern already on its way may arrive with the old level; the next one cannot
        delay(1_000)
        val from = h.commands.size
        delay(5_000)
        val after = h.commandsSince(from).filter { it.isAll(h.ledCount) }
        assertTrue(after.isNotEmpty() && after.all { it.level <= 35 }, "levels sent: ${after.map { it.level }.distinct()}")
        assertTrue(h.analyzer.calls.last().maxLevel == 35)
        assertEquals(24 * 0.060 * 35 / 255, h.state.estimatedCurrentA, 1e-12)

        // and down when the spots clip
        h.analyzer.suggest = { _, _ -> 3 }
        h.await("the level down") { it.level == 3 && it.levelSettled }
        // what the session asked for: the unit would have clamped anything above its maxLevel silently
        assertTrue(h.requestedLevels.all { it <= 60 }, "levels asked for: ${h.requestedLevels.distinct()}")
        // "settled" means: the last pair asked for the level in use
        assertTrue(h.states.filter { it.levelSettled && it.preview != null }.all { it.preview!!.suggestedLevel.coerceIn(1, it.levelCap) == it.level })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the analyzer only gets pairs that show ALL and NONE`() = runTest {
        // A pipeline slower than the half-period (200 ms) delivers the previous state at the end of a half. Several
        // link seeds: one bad pair in thirty is what a wrong rule costs, and a single seed can miss it.
        for (seed in 1L..4L) for (offset in listOf(0L, 30L, 500L, -500L)) for (latency in listOf(0L, 140L, 250L, 400L)) {
            val h = Harness(
                this,
                SimRigConfig(timestampOffsetNs = offset * Harness.MS, pipelineLatencyNs = latency * Harness.MS, roundTripMaxMs = 60, seed = seed),
            )
            // an analyzer that raises the level whenever it sees nothing, as a real one does
            h.analyzer.suggest = { level, max -> minOf(max, level * 2) }
            h.analyzer.hints = { _, _ -> emptyList() }
            h.controller.connect()
            h.attach()
            delay(20_000)
            val calls = h.analyzer.calls
            val what = "seed $seed, offset $offset, latency $latency"
            // a 400 ms pipeline on a 60 ms link manages 19 pairs in 20 s: each half waits until the change shows
            assertTrue(calls.size >= 18, "$what: ${calls.size} pairs analysed")
            val wrong = calls.count { !it.allShown || !it.noneShown }
            assertEquals(0, wrong, "$what: $wrong of ${calls.size} pairs did not show ALL and NONE")
            h.controller.close()
            h.cancelScope()
        }
    }

    @Test
    fun `the cap counts every LED lit, at least level 1`() = runTest {
        val h = Harness(this, SimRigConfig(maxLevel = 255), ledCount = 100)
        h.analyzer.suggest = { level, max -> minOf(max, level * 2) }
        h.controller.setCurrentBudget(0.05)
        h.controller.connect()
        h.attach()
        // 255 * 0.05 / (100 * 0.06) = 2.1
        val s = h.await("the cap of a tiny budget") { it.phase == CapturePhase.Aiming && it.levelCap == 2 && it.level == 2 }
        assertEquals(100 * 0.060 * 2 / 255, s.estimatedCurrentA, 1e-12)
        h.controller.setCurrentBudget(1000.0)
        h.await("the unit's limit") { it.levelCap == 255 }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a level override wins over the analyzer, within the cap`() = runTest {
        val h = Harness(this, SimRigConfig(maxLevel = 60))
        h.analyzer.suggest = { _, _ -> 20 }
        h.aimed()
        assertEquals(20, h.state.level)
        h.controller.setLevelOverride(5)
        h.await("the override") { it.level == 5 && it.levelOverride == 5 }
        val from = h.commands.size
        delay(3_000)
        assertTrue(h.commandsSince(from).filter { it.isAll(h.ledCount) }.all { it.level == 5 })
        assertEquals(5, h.state.level)
        h.controller.setLevelOverride(500)
        h.await("the override capped") { it.level == 60 }
        h.controller.setLevelOverride(null)
        h.await("back to the analyzer") { it.level == 20 && it.levelOverride == null }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the level does not change during a station`() = runTest {
        val h = Harness(this)
        h.aimed()
        val level = h.state.level
        assertEquals(8, level)
        val from = h.commands.size
        h.controller.captureStation()
        h.await("a station under way") { (it.progress?.framesDone ?: 0) >= 3 }
        h.controller.setCurrentBudget(0.1)
        h.controller.setLevelOverride(3)
        h.analyzer.suggest = { _, _ -> 2 }
        val done = h.await("the end of the station") { it.phase != CapturePhase.Capturing && it.lastStation != null }
        assertIs<StationResult.Added>(done.lastStation)
        val station = h.commandsSince(from).filter { it.phase == CapturePhase.Capturing }
        assertEquals(h.decoders.created.single().framesTotal, station.size)
        assertTrue(station.all { it.level == level }, "levels: ${station.map { it.level }}")
        assertEquals(level, done.stations.single().capture.meta.level)
        assertTrue(h.states.filter { it.phase == CapturePhase.Capturing }.all { it.level == level })
        // what was asked for meanwhile applies afterwards
        h.await("the override after the station") { it.phase == CapturePhase.Aiming && it.level == 3 && it.levelCap == 17 }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the exposure is stepped up when the level is at its cap and still too dim`() = runTest {
        val h = Harness(this, SimRigConfig(maxLevel = 20))
        h.analyzer.suggest = { _, max -> max }
        h.analyzer.hints = { level, max -> if (level >= max) listOf(AimHint.TOO_DIM) else listOf(AimHint.LOOKS_GOOD) }
        h.controller.connect()
        h.attach()
        h.until("the longest exposure and the highest sensitivity") {
            h.rig.camera.exposureNs == SimulatedCamera.MAX_EXPOSURE_NS && h.rig.camera.iso == SimulatedCamera.MAX_ISO
        }
        val steps = h.states.mapNotNull { it.notice as? CaptureNotice.ExposureStepped }
        assertTrue(steps.isNotEmpty() && steps.all { it.direction == +1 })
        // nothing more to step: no further notices
        val seq = h.state.noticeSeq
        delay(5_000)
        assertEquals(seq, h.state.noticeSeq)
        assertTrue(h.state.level == 20)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the exposure is stepped down when level 1 still clips`() = runTest {
        val h = Harness(this)
        h.analyzer.suggest = { _, _ -> 1 }
        h.analyzer.hints = { level, _ -> if (level <= 1) listOf(AimHint.TOO_BRIGHT) else listOf(AimHint.LOOKS_GOOD) }
        h.controller.connect()
        h.attach()
        h.until("the shortest exposure and the lowest sensitivity") {
            h.rig.camera.exposureNs == SimulatedCamera.MIN_EXPOSURE_NS && h.rig.camera.iso == SimulatedCamera.MIN_ISO
        }
        assertTrue(h.states.any { (it.notice as? CaptureNotice.ExposureStepped)?.direction == -1 })
        assertTrue(h.states.none { (it.notice as? CaptureNotice.ExposureStepped)?.direction == +1 })
        assertEquals(1, h.state.level)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `a background that shows lowers the exposure whatever the level`() = runTest {
        // the exposure was raised for faint LEDs some time ago
        val h = Harness(this, SimRigConfig(maxLevel = 20, exposureNs = SimulatedCamera.MAX_EXPOSURE_NS, iso = 400))
        // the LEDs look fine at a middle level, but the room is lit up by the exposure
        h.analyzer.suggest = { _, _ -> 6 }
        h.analyzer.background = { 60.0 }
        h.controller.connect()
        h.attach()
        h.until("the shortest exposure and the lowest sensitivity") {
            h.rig.camera.exposureNs == SimulatedCamera.MIN_EXPOSURE_NS && h.rig.camera.iso == SimulatedCamera.MIN_ISO
        }
        assertTrue(h.states.any { (it.notice as? CaptureNotice.ExposureStepped)?.direction == -1 })
        assertTrue(h.states.none { (it.notice as? CaptureNotice.ExposureStepped)?.direction == +1 })
        assertEquals(6, h.state.level)
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `the exposure is not raised while the background shows`() = runTest {
        val h = Harness(this, SimRigConfig(maxLevel = 20))
        h.analyzer.suggest = { _, max -> max }
        h.analyzer.hints = { level, max -> if (level >= max) listOf(AimHint.TOO_DIM) else listOf(AimHint.LOOKS_GOOD) }
        // between the two limits: neither up nor down
        h.analyzer.background = { 24.0 }
        val exposure = h.rig.camera.exposureNs
        val iso = h.rig.camera.iso
        h.controller.connect()
        h.attach()
        h.await("the level at the cap") { it.phase == CapturePhase.Aiming && it.level == 20 }
        val calls = h.analyzer.calls.size
        h.until("a dozen more pairs") { h.analyzer.calls.size >= calls + 12 }
        assertEquals(exposure, h.rig.camera.exposureNs)
        assertEquals(iso, h.rig.camera.iso)
        assertTrue(h.states.none { it.notice is CaptureNotice.ExposureStepped })
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }

    @Test
    fun `one faint pair at the cap does not raise the exposure, two in a row do`() = runTest {
        val h = Harness(this, SimRigConfig(maxLevel = 20))
        h.analyzer.suggest = { _, max -> max }
        // every other pair at the cap is a little too faint: a median at the edge of the band
        var pairs = 0
        h.analyzer.hints = { level, max ->
            if (level >= max && pairs++ % 2 == 0) listOf(AimHint.TOO_DIM) else listOf(AimHint.LOOKS_GOOD)
        }
        val exposure = h.rig.camera.exposureNs
        h.controller.connect()
        h.attach()
        h.await("the level at the cap") { it.phase == CapturePhase.Aiming && it.level == 20 }
        val calls = h.analyzer.calls.size
        h.until("a dozen more pairs") { h.analyzer.calls.size >= calls + 12 }
        assertEquals(exposure, h.rig.camera.exposureNs)
        assertTrue(h.states.none { it.notice is CaptureNotice.ExposureStepped })

        // now faint every time: up it goes
        h.analyzer.hints = { level, max -> if (level >= max) listOf(AimHint.TOO_DIM) else listOf(AimHint.LOOKS_GOOD) }
        h.until("a brighter exposure") { h.rig.camera.exposureNs > exposure }
        assertEquals(emptyList(), h.violations)
        h.controller.close()
    }
}

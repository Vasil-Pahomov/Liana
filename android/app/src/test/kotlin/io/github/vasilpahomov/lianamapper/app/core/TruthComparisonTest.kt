package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TruthComparisonTest {

    private val random = Random(5)

    private fun cloud(n: Int) = List(n) { Vec3(random.nextDouble(-1.0, 1.0), random.nextDouble(-1.0, 1.0), random.nextDouble(0.0, 2.0)) }

    private fun model(points: List<Vec3?>, status: LedStatus = LedStatus.MULTI_VIEW) = Reconstruction(
        ledCount = points.size,
        leds = points.mapIndexed { i, p -> LedPoint(i, p, if (p == null) LedStatus.UNKNOWN else status) },
        stations = emptyList(),
        axis = null,
        stats = ReconStats(ledCount = points.size),
        guidance = Guidance(listOf(Advice(AdviceKind.SHOOT_FIRST_STATION)), complete = false),
    )

    @Test
    fun `the fit undoes a rotation, a scale and a shift`() {
        val truth = cloud(60)
        val r = Mat3.rodrigues(Vec3(0.3, -1.1, 0.7))
        val moved = truth.map { r * it * 0.37 + Vec3(5.0, -2.0, 0.5) }
        val fit = SimilarityFit.fit(moved, truth)
        for (i in truth.indices) assertEquals(0.0, fit.apply(moved[i]).distanceTo(truth[i]), 1e-9)
        assertEquals(1.0 / 0.37, fit.scale, 1e-9)
        assertEquals(1.0, fit.rotation.determinant(), 1e-9)
        val errors = TruthErrors.of(model(moved), truth)
        assertEquals(60, errors.count)
        assertEquals(0.0, errors.maxPct, 1e-7)
    }

    @Test
    fun `a half turn is found too`() {
        val truth = cloud(20)
        val r = Mat3.rotZ(Math.PI)
        val fit = SimilarityFit.fit(truth.map { r * it }, truth)
        assertEquals(0.0, truth.indices.maxOf { fit.apply(r * truth[it]).distanceTo(truth[it]) }, 1e-9)
    }

    @Test
    fun `a mirrored model is not fitted away`() {
        // a helix, which has a handedness
        val truth = List(80) { i -> val a = i * 0.3; Vec3(cos(a), sin(a), i * 0.02) }
        val mirrored = truth.map { Vec3(-it.x, it.y, it.z) }
        val errors = TruthErrors.of(model(mirrored), truth)
        assertTrue(errors.medianPct > 10.0, "a mirror image is ${errors.medianPct} % off")
        assertEquals(1.0, errors.similarity!!.rotation.determinant(), 1e-9)
    }

    @Test
    fun `only triangulated LEDs are measured, and a few gross ones do not tilt the fit`() {
        val truth = cloud(100)
        val points: MutableList<Vec3?> = truth.toMutableList()
        points[0] = null
        // three LEDs far from where they are
        for (i in 1..3) points[i] = truth[i] + Vec3(0.0, 0.0, 1.0)
        val errors = TruthErrors.of(model(points), truth)
        assertEquals(99, errors.count)
        val height = truth.maxOf { it.z } - truth.minOf { it.z }
        assertEquals(1.0 / height * 100.0, errors.maxPct, 1e-6)
        assertEquals(0.0, errors.medianPct, 1e-9)
        val single = TruthErrors.of(model(truth, LedStatus.SINGLE_VIEW), truth)
        assertEquals(0, single.count)
        assertNull(single.similarity)
        assertTrue(single.medianPct.isNaN())
    }

    @Test
    fun `percentiles interpolate`() {
        assertEquals(2.5, TruthErrors.percentile(listOf(1.0, 2.0, 3.0, 4.0), 0.5), 1e-12)
        assertEquals(4.0, TruthErrors.percentile(listOf(1.0, 2.0, 3.0, 4.0), 1.0), 1e-12)
        assertEquals(1.0, TruthErrors.percentile(listOf(1.0), 0.9), 1e-12)
        assertTrue(TruthErrors.percentile(emptyList(), 0.5).isNaN())
    }
}

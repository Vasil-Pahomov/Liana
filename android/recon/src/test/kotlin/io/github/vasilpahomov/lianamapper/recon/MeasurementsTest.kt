package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconOptions
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import java.io.File
import java.util.Locale
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The configurations of the prototype's experiments (results_*.txt), run through the Kotlin core, so that the
 * numbers can be compared. The tables go to build/recon-measurements*.txt and to the standard output of the
 * test. The tables assert nothing but that the runs complete (the asserted rates are in ReconstructionTest and
 * IndependentSceneTest); [timing] holds the speed requirement.
 */
class MeasurementsTest {
    private val lines = ArrayList<String>()

    private fun line(s: String) {
        lines += s
        println(s)
    }

    private class Batch(
        val runs: Int,
        var attached: Int = 0,
        var good: Int = 0,
        val p95: ArrayList<Double> = ArrayList(),
        var gross: Int = 0,
        var twoViews: Int = 0,
        var multiView: Int = 0,
        val focal: ArrayList<Double> = ArrayList(),
        var millis: Double = 0.0,
        var warned: Int = 0,
        var badWarned: Int = 0,
        var complete: Int = 0,
        var single: Int = 0,
        var interpolated: Int = 0,
        var rejectedShare: Double = 0.0,
    )

    /** One prototype "trial": a jittered ring or arc, default scene noise, and the error of the triangulated LEDs. */
    private fun batch(
        name: String,
        n: Int,
        azimuths: DoubleArray,
        shape: Shape = Shape.CONE,
        runs: Int = RUNS,
        jitter: Double = 10.0,
        seed0: Long = 1000,
        gravityErrorDeg: Double = 1.5,
        noisePx: Double = 1.0,
        outliers: Double = 0.03,
        visDeg: Double = 85.0,
        focalFactor: Double = 1.0,
        withUp: Boolean = true,
        refineFocal: Boolean = true,
        outlierSpanPx: Double = 150.0,
    ): Batch {
        val b = Batch(runs)
        for (i in 0 until runs) {
            val rng = Random(seed0 + i)
            val garland = Scene.garland(n, shape, rng)
            val cams = Scene.cameras(Scene.jittered(azimuths, rng, jitter), rng, gravityErrorDeg = gravityErrorDeg)
            val obs = Scene.observe(garland, cams, rng, noisePx = noisePx, outliers = outliers, visDeg = visDeg, withUp = withUp, outlierSpanPx = outlierSpanPx)
            val input = Scene.input(n, obs.stations, Scene.FOCAL * focalFactor, ReconOptions(refineFocal = refineFocal))
            val t0 = System.nanoTime()
            val rec = DefaultReconstructor().compute(input)
            b.millis += (System.nanoTime() - t0) / 1e6
            if (rec.stats.stationsRegistered != azimuths.size) continue
            val al = Alignment.of(rec, garland.points) ?: continue
            b.attached++
            val p95 = al.percentile(rec.leds, 95.0)
            b.p95 += p95
            if (p95 < 2.0) b.good++
            if (rec.stats.warnings.isNotEmpty()) b.warned++
            if (p95 >= 2.0 && rec.stats.warnings.isNotEmpty()) b.badWarned++
            if (rec.guidance.complete) b.complete++
            b.single += rec.stats.singleView
            b.interpolated += rec.stats.interpolated
            b.rejectedShare += rec.stats.rejectedObservations.toDouble() / rec.stats.observationsTotal
            b.gross += rec.leds.count { it.status.triangulated && al.errorPct[it.index] > 5.0 }
            b.twoViews += rec.stats.twoViews
            b.multiView += rec.stats.multiView
            b.focal += rec.stats.focalPx / Scene.FOCAL
        }
        val p = b.p95.toDoubleArray()
        val f = b.focal.toDoubleArray()
        val fm = if (f.isEmpty()) Double.NaN else f.average()
        val fsd = if (f.isEmpty()) Double.NaN else kotlin.math.sqrt(f.sumOf { (it - fm) * (it - fm) } / f.size)
        line(
            String.format(
                Locale.ROOT,
                "%-46s attached %3d/%d good(p95<2%%H) %3d/%d | p95 med %5.2f worst %6.2f | gross(>5%%H) %3d | 2v/3v+/1v/int %3.0f/%3.0f/%2.0f/%2.0f | f/f_true med %.3f sd %.3f | warned %d (of the bad: %d) complete %d rejected %.1f%% | %.0f ms/run",
                name, b.attached, runs, b.good, runs, if (p.isEmpty()) Double.NaN else p.median(), p.maxOrNull() ?: Double.NaN,
                b.gross, b.twoViews.toDouble() / maxOf(1, b.attached), b.multiView.toDouble() / maxOf(1, b.attached),
                b.single.toDouble() / maxOf(1, b.attached), b.interpolated.toDouble() / maxOf(1, b.attached),
                if (f.isEmpty()) Double.NaN else f.median(), fsd, b.warned, b.badWarned, b.complete,
                100.0 * b.rejectedShare / maxOf(1, b.attached), b.millis / runs,
            )
        )
        return b
    }

    @Test
    fun prototypeConfigurations() {
        line("== rings (prototype: results_rings.txt, base)")
        for (n in intArrayOf(50, 100, 150)) for (m in intArrayOf(4, 5, 6, 8, 10)) {
            batch("ring $m, N=$n, vis 85", n, Scene.ring(m), refineFocal = false)
        }
        line("== narrow visibility (prototype: results_rings.txt, vis)")
        for (n in intArrayOf(50, 150)) for (m in intArrayOf(6, 8, 10)) {
            batch("ring $m, N=$n, vis 70", n, Scene.ring(m), visDeg = 70.0, refineFocal = false)
        }
        line("== hard cases (prototype: results_rings.txt, hard)")
        batch("ring 6 N=150 gravity error 3 deg", 150, Scene.ring(6), gravityErrorDeg = 3.0, refineFocal = false)
        batch("ring 6 N=150 gravity error 6 deg", 150, Scene.ring(6), gravityErrorDeg = 6.0, refineFocal = false)
        batch("ring 6 N=150 outliers 5%", 150, Scene.ring(6), outliers = 0.05, refineFocal = false)
        batch("ring 6 N=150 outliers 10%", 150, Scene.ring(6), outliers = 0.10, refineFocal = false)
        batch("ring 6 N=150 noise 3 px", 150, Scene.ring(6), noisePx = 3.0, refineFocal = false)
        batch("ring 8 N=50 outliers 5%", 50, Scene.ring(8), outliers = 0.05, refineFocal = false)
        batch("ring 8 N=50 noise 3 px", 50, Scene.ring(8), noisePx = 3.0, refineFocal = false)
        line("== two views (prototype: results_twoview.txt), no jitter")
        for (base in doubleArrayOf(15.0, 20.0, 30.0, 45.0)) {
            batch("2 views, baseline ${base.toInt()} deg", 150, doubleArrayOf(-base / 2, base / 2), jitter = 0.0, seed0 = 2000)
        }
        batch("2 views 30 deg, gravity error 6", 150, doubleArrayOf(-15.0, 15.0), jitter = 0.0, seed0 = 2000, gravityErrorDeg = 6.0)
        for (base in doubleArrayOf(20.0, 30.0)) {
            batch("plane, 2 views, baseline ${base.toInt()} deg", 150, doubleArrayOf(-90 - base / 2, -90 + base / 2), Shape.PLANE, jitter = 0.0, seed0 = 2000)
        }
        line("== focal length (prototype: results_focal.txt)")
        for (m in intArrayOf(3, 6, 10)) {
            val az = if (m == 3) doubleArrayOf(0.0, 40.0, 80.0) else Scene.ring(m)
            batch("ring $m f x1.10 fixed", 150, az, focalFactor = 1.1, refineFocal = false)
            batch("ring $m f x1.10 refined", 150, az, focalFactor = 1.1)
            batch("ring $m f x0.90 refined", 150, az, focalFactor = 0.9)
        }
        line("== no accelerometer (prototype: results_nograv_distortion.txt)")
        batch("2 views 30 deg, up := image top", 150, doubleArrayOf(-15.0, 15.0), jitter = 0.0, seed0 = 7000, withUp = false)
        batch("ring 6, up := image top", 150, Scene.ring(6), jitter = 8.0, seed0 = 7000, withUp = false, refineFocal = false)
        batch("ring 8, up := image top", 150, Scene.ring(8), jitter = 8.0, seed0 = 7000, withUp = false, refineFocal = false)
        line("== outliers anywhere in the image, up to 600 px off (not in the prototype, whose outliers are within 150 px)")
        batch("ring 8 N=150 outliers 3%, up to 600 px", 150, Scene.ring(8), outliers = 0.03, outlierSpanPx = 600.0, refineFocal = false)
        batch("ring 8 N=150 outliers 5%, up to 600 px", 150, Scene.ring(8), outliers = 0.05, outlierSpanPx = 600.0, refineFocal = false)
        batch("ring 6 N=150 outliers 5%, up to 600 px", 150, Scene.ring(6), outliers = 0.05, outlierSpanPx = 600.0, refineFocal = false)
        batch("ring 8 N=50 outliers 3%, up to 600 px", 50, Scene.ring(8), outliers = 0.03, outlierSpanPx = 600.0, refineFocal = false)
        batch("ring 8 N=50 outliers 5%, up to 600 px", 50, Scene.ring(8), outliers = 0.05, outlierSpanPx = 600.0, refineFocal = false)

        File("build").mkdirs()
        File("build/recon-measurements.txt").writeText(lines.joinToString("\n") + "\n")
        assertTrue(lines.isNotEmpty())
    }

    /** results_placement.txt: stations on an arc only; how well the LEDs that were not triangulated are placed. */
    @Test
    fun placementOnArcs() {
        line("== placement (prototype: results_placement.txt): error of the placed LEDs, % of the height, median/p90")
        val arc4 = doubleArrayOf(-60.0, -20.0, 20.0, 60.0)
        val arc5 = doubleArrayOf(-90.0, -45.0, 0.0, 45.0, 90.0)
        val cases = listOf(Triple(150, arc4, 0.10), Triple(150, arc4, 0.03), Triple(400, arc4, 0.10), Triple(150, arc5, 0.10), Triple(150, Scene.ring(8), 0.10))
        for ((n, az, scatter) in cases) {
            val single = ArrayList<Double>()
            val interpolated = ArrayList<Double>()
            val straight = ArrayList<Double>()
            var runs = 0
            var withAxis = 0
            var wound = 0
            var unknown = 0
            for (i in 0 until RUNS) {
                val rng = Random(4000L + i)
                val garland = Scene.garland(n, Shape.CONE, rng, scatter = scatter)
                val cams = Scene.cameras(Scene.jittered(az, rng, 8.0), rng)
                val obs = Scene.observe(garland, cams, rng, outliers = 0.0)
                val rec = DefaultReconstructor().compute(Scene.input(n, obs.stations))
                if (rec.stats.stationsRegistered != az.size) continue
                val al = Alignment.of(rec, garland.points) ?: continue
                runs++
                if (rec.axis != null) withAxis++
                if (rec.axis?.winding == 1) wound++
                unknown += rec.stats.unknown
                for (led in rec.leds) {
                    if (led.status == LedStatus.SINGLE_VIEW) single += al.errorPct[led.index]
                    if (led.status == LedStatus.INTERPOLATED) interpolated += al.errorPct[led.index]
                }
                // what a straight line between the triangulated neighbours would have given for the same LEDs
                val known = rec.leds.filter { it.status.triangulated }.map { it.index }
                for (led in rec.leds) {
                    if (led.status != LedStatus.INTERPOLATED) continue
                    val a = known.last { it < led.index }
                    val b = known.first { it > led.index }
                    val w = (led.index - a).toDouble() / (b - a)
                    val p = rec.leds[a].position!! * (1 - w) + rec.leds[b].position!! * w
                    straight += al.toTruth(p).distanceTo(garland.points[led.index]) / Scene.H * 100.0
                }
            }
            fun stat(v: List<Double>): String {
                val a = v.toDoubleArray()
                java.util.Arrays.sort(a)
                return String.format(Locale.ROOT, "n=%5d %4.1f/%4.1f", a.size, LinAlg.percentileSorted(a, a.size, 50.0), LinAlg.percentileSorted(a, a.size, 90.0))
            }
            line(
                String.format(
                    Locale.ROOT, "N=%d stations %s scatter %.2f: %d runs, axis %d, winding +1 %d | single view %s | interpolated %s (a straight line: %s) | unknown/run %.1f",
                    n, az.map { it.toInt() }, scatter, runs, withAxis, wound, stat(single), stat(interpolated), stat(straight), unknown.toDouble() / maxOf(1, runs),
                )
            )
        }
        save("placement")
    }

    /** results_mirror.txt: a window behind the tree. */
    @Test
    fun mirrorImages() {
        line("== reflections (prototype: results_mirror.txt): LEDs reconstructed on their mirror image")
        val variants = listOf(
            "radial filter on" to Tuning(),
            "radial filter off" to Tuning(radialFilter = false),
            "radial filter and wire rule off" to Tuning(wireRule = false, radialFilter = false),
        )
        for ((name, tuning) in variants) {
            var runs = 0
            var triangulated = 0
            var onImage = 0
            var onImage3 = 0
            var goodDropped = 0
            var warned = 0
            for (i in 0 until RUNS) {
                val rng = Random(6000L + i)
                val n = 150
                val garland = Scene.garland(n, Shape.CONE, rng, scatter = 0.03)
                val az = DoubleArray(7) { -170.0 + it * 160.0 / 6 }
                val cams = Scene.cameras(Scene.jittered(az, rng, 8.0), rng, distance = 1.8..2.6)
                val obs = Scene.observeWithWindow(garland, cams, rng)
                val rec = DefaultReconstructor(tuning).compute(Scene.input(n, obs.stations))
                if (rec.stats.stationsRegistered != az.size) continue
                val al = Alignment.of(rec, garland.points) ?: continue
                runs++
                if (rec.stats.warnings.isNotEmpty()) warned++
                for (led in rec.leds) {
                    if (!led.status.triangulated) continue
                    triangulated++
                    val p = al.toTruth(led.position!!)
                    if (p.distanceTo(Scene.mirrored(garland.points[led.index])) < 0.05 && p.distanceTo(garland.points[led.index]) > 0.15) {
                        onImage++
                        if (led.status == LedStatus.MULTI_VIEW) onImage3++
                    }
                }
                if (tuning.radialFilter) {
                    // a LED the run without the filter has right and this run does not have at all
                    val ref = DefaultReconstructor(Tuning(radialFilter = false)).compute(Scene.input(n, obs.stations))
                    val alRef = Alignment.of(ref, garland.points)
                    if (alRef != null) {
                        for (led in ref.leds) {
                            val right = led.status.triangulated && alRef.errorPct[led.index] < 100.0 * 0.05 / Scene.H
                            if (right && !rec.leds[led.index].status.triangulated) goodDropped++
                        }
                    }
                }
            }
            line("$name: all stations registered in $runs/$RUNS runs, with warnings $warned; triangulated LEDs $triangulated, on their mirror image $onImage ($onImage3 of them from >= 3 views), good LEDs lost to the filter $goodDropped")
        }
        save("mirror")
    }

    /** The size the app must handle after every station: 300 LEDs, 12 stations. */
    @Test
    fun timing() {
        val rng = Random(1)
        val n = 300
        val garland = Scene.garland(n, Shape.CONE, rng)
        val cams = Scene.cameras(Scene.jittered(Scene.ring(12), rng, 5.0), rng)
        val obs = Scene.observe(garland, cams, rng)
        val input = Scene.input(n, obs.stations)
        val r = DefaultReconstructor()
        repeat(5) { r.compute(input) }
        val times = DoubleArray(10) {
            val t0 = System.nanoTime()
            r.compute(input)
            (System.nanoTime() - t0) / 1e6
        }
        val rec = r.compute(input)
        line(
            String.format(
                Locale.ROOT, "== timing: 300 LEDs x 12 stations (%d observations): median %.0f ms, max %.0f ms; registered %d/12, focal %.1f",
                rec.stats.observationsTotal, times.median(), times.max(), rec.stats.stationsRegistered, rec.stats.focalPx,
            )
        )
        save("timing")
        // the requirement is "well under a second" on the development PC (a phone is 3..5 times slower and the app
        // runs this after every station); about 0.1..0.25 s is measured, the bound leaves room for a loaded machine
        assertTrue(rec.stats.stationsRegistered == 12, "registered ${rec.stats.stationsRegistered}")
        assertTrue(times.median() < 1000.0, "median ${times.median()} ms")
    }

    private fun save(name: String) {
        File("build").mkdirs()
        File("build/recon-measurements-$name.txt").writeText(lines.joinToString("\n") + "\n")
    }

    companion object {
        /**
         * Runs per configuration. The prototype's logs have 40; that takes minutes, so the suite runs fewer
         * unless RECON_MEASURE_RUNS is set in the environment (RECON_MEASURE_RUNS=40 ./gradlew :recon:test).
         */
        val RUNS: Int = System.getenv("RECON_MEASURE_RUNS")?.toIntOrNull()?.coerceIn(1, 400) ?: 10
    }
}

internal fun Reconstruction.count(status: LedStatus): Int = leds.count { it.status == status }

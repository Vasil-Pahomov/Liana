package io.github.vasilpahomov.lianamapper.app.ui.viewer

import androidx.compose.runtime.Immutable
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.LedMap
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Immutable snapshot of what the viewer draws, in the canonical frame of [Reconstruction]: +Z up, the first
 * registered station on the -Y side (azimuth -90 degrees), the largest |coordinate| of a placed LED is 1.
 *
 * A LED is placed when its three coordinates are finite. The arrays belong to the scene: nobody writes to them
 * after construction. The viewer caches its buffers per scene instance, so build a scene once per reconstruction
 * or map (`remember(reconstruction) { MapScene.of(reconstruction) }`), not on every recomposition.
 *
 * @param positions 3 * [ledCount] floats: x, y, z of LED i at 3 i; NaN for a LED without a position
 * @param status [ledCount] entries
 * @param views observations used per LED, 0 when unknown
 * @param stations the registered stations only
 * @param hasAxis Z is the fitted axis of a wound garland
 */
@Immutable
class MapScene(
    val ledCount: Int,
    val positions: FloatArray,
    val status: List<LedStatus>,
    val views: IntArray,
    val stations: List<SceneStation>,
    val hasAxis: Boolean,
) {
    /** LEDs that have a position */
    val placedCount: Int

    /** the largest distance of a placed LED from the origin, 0 without one: the orbit camera frames this sphere */
    val radius: Float

    private val statusCounts = IntArray(LedStatus.entries.size)

    init {
        require(ledCount >= 0) { "negative LED count $ledCount" }
        require(positions.size == 3 * ledCount) { "${positions.size} coordinates for $ledCount LEDs" }
        require(status.size == ledCount) { "${status.size} statuses for $ledCount LEDs" }
        require(views.size == ledCount) { "${views.size} view counts for $ledCount LEDs" }
        var placed = 0
        var r2 = 0f
        for (i in 0 until ledCount) {
            statusCounts[status[i].ordinal]++
            if (!hasPosition(i)) continue
            placed++
            val x = positions[3 * i]
            val y = positions[3 * i + 1]
            val z = positions[3 * i + 2]
            val d2 = x * x + y * y + z * z
            if (d2 > r2) r2 = d2
        }
        placedCount = placed
        radius = sqrt(r2)
    }

    fun hasPosition(led: Int): Boolean =
        positions[3 * led].isFinite() && positions[3 * led + 1].isFinite() && positions[3 * led + 2].isFinite()

    /** LEDs with [status] (UNKNOWN included). */
    fun countOf(status: LedStatus): Int = statusCounts[status.ordinal]

    companion object {
        /**
         * The LED positions and the registered stations of [reconstruction]. A LED whose position is missing or
         * not finite gets NaN and the status UNKNOWN, an UNKNOWN LED never gets a position, so that the status
         * counts agree with what is drawn.
         */
        fun of(reconstruction: Reconstruction): MapScene {
            val n = reconstruction.ledCount.coerceAtLeast(0)
            val positions = FloatArray(3 * n) { Float.NaN }
            val status = Array(n) { LedStatus.UNKNOWN }
            val views = IntArray(n)
            for (led in reconstruction.leds) {
                val i = led.index
                if (i !in 0 until n) continue
                views[i] = led.usedViews.coerceAtLeast(0)
                val p = led.position
                if (led.status == LedStatus.UNKNOWN || p == null || !p.isFinite) continue
                positions[3 * i] = p.x.toFloat()
                positions[3 * i + 1] = p.y.toFloat()
                positions[3 * i + 2] = p.z.toFloat()
                status[i] = led.status
            }
            val stations = reconstruction.stations.mapNotNull { s ->
                val pose = s.pose
                if (!s.registered || pose == null) return@mapNotNull null
                val centre = pose.center
                val forward = pose.forward
                if (!centre.isFinite || !forward.isFinite) null else SceneStation(s.stationId, centre, forward)
            }
            return MapScene(n, positions, status.asList(), views, stations, reconstruction.axis != null)
        }

        /** The content of a map file; it carries no stations. UNKNOWN entries (zero coordinates in the file) get NaN. */
        fun of(map: LedMap): MapScene {
            val n = map.entries.size
            val positions = FloatArray(3 * n) { Float.NaN }
            val status = Array(n) { LedStatus.UNKNOWN }
            val views = IntArray(n)
            map.entries.forEachIndexed { i, e ->
                views[i] = e.views.coerceAtLeast(0)
                if (e.status == LedStatus.UNKNOWN || !e.position.isFinite) return@forEachIndexed
                positions[3 * i] = e.position.x.toFloat()
                positions[3 * i + 1] = e.position.y.toFloat()
                positions[3 * i + 2] = e.position.z.toFloat()
                status[i] = e.status
            }
            return MapScene(n, positions, status.asList(), views, emptyList(), map.zIsAxis)
        }
    }
}

/** A registered station: the camera centre and its viewing direction (a unit vector), canonical frame. */
@Immutable
data class SceneStation(val id: Int, val centre: Vec3, val forward: Vec3)

enum class ColorMode {
    /** by [LedStatus]: how well the position is known */
    STATUS,

    /** a hue ramp along the wire, so that the order of the LEDs shows */
    INDEX,

    /** a ramp from the lowest placed LED to the highest */
    HEIGHT,
}

enum class SweepAxis { X, Y, Z }

/** A slab |coordinate on [axis] - [center]| <= [halfWidth], canonical units. */
@Immutable
data class Sweep(val axis: SweepAxis, val center: Float, val halfWidth: Float)

/** The placed LEDs inside the slab of [sweep], in ascending order; empty for a negative or NaN width. */
fun MapScene.ledsIn(sweep: Sweep): IntArray {
    val axis = sweep.axis.ordinal
    var n = 0
    for (i in 0 until ledCount) if (inSlab(i, axis, sweep)) n++
    val out = IntArray(n)
    var k = 0
    for (i in 0 until ledCount) if (inSlab(i, axis, sweep)) out[k++] = i
    return out
}

/** min..max of the coordinate on [axis] over the placed LEDs; 0..0 when no LED is placed. */
fun MapScene.extent(axis: SweepAxis): ClosedFloatingPointRange<Float> {
    val a = axis.ordinal
    var min = Float.POSITIVE_INFINITY
    var max = Float.NEGATIVE_INFINITY
    for (i in 0 until ledCount) {
        if (!hasPosition(i)) continue
        val v = positions[3 * i + a]
        if (v < min) min = v
        if (v > max) max = v
    }
    return if (min > max) 0f..0f else min..max
}

internal fun MapScene.inSlab(led: Int, axisOrdinal: Int, sweep: Sweep): Boolean =
    hasPosition(led) && abs(positions[3 * led + axisOrdinal] - sweep.center) <= sweep.halfWidth

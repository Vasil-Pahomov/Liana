package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.LumaFrame

/**
 * A coarse picture of where a frame is bright: the largest luma of each cell of a [COLS] x [ROWS] grid.
 *
 * It answers one question cheaply, for every frame of the aiming phase: has the garland changed between ALL
 * and NONE yet? LED spots are a few pixels wide and their peaks dominate the cells they fall into, so the cell
 * maxima follow the garland and hardly anything else; cells are large enough that hand shake does not move a
 * spot out of its cell. No spot detection is needed, which matters before the timing is known: the spots can
 * only be found from a pair of frames that are already known to show ALL and NONE.
 */
internal class FrameSignature private constructor(private val cells: IntArray) {

    /**
     * How much brighter ([direction] > 0) or darker (< 0) the cells of [later] are, summed over the cells that
     * changed by [CELL_THRESHOLD] or more: sensor noise and LED flicker stay below it.
     */
    fun change(later: FrameSignature, direction: Int): Double {
        var sum = 0
        for (i in cells.indices) {
            val d = if (direction > 0) later.cells[i] - cells[i] else cells[i] - later.cells[i]
            if (d >= CELL_THRESHOLD) sum += d
        }
        return sum.toDouble()
    }

    /** How much the cells of [other] differ, brighter or darker: "something happened in front of the camera". */
    fun difference(other: FrameSignature): Double = change(other, +1) + change(other, -1)

    companion object {
        const val COLS = 16
        const val ROWS = 12
        const val CELL_THRESHOLD = 12

        /** A change smaller than two cells at the threshold is not a garland switching. */
        const val MIN_CHANGE = 2.0 * CELL_THRESHOLD

        fun of(frame: LumaFrame): FrameSignature {
            val w = frame.width
            val h = frame.height
            val data = frame.data
            // Every second pixel of every second row still hits the core of a spot in a 2 Mp frame.
            val step = if (w.toLong() * h >= 640L * 480L) 2 else 1
            val colOf = IntArray(w) { it * COLS / w }
            val cells = IntArray(COLS * ROWS)
            var y = 0
            while (y < h) {
                val rowBase = (y * ROWS / h) * COLS
                val lineBase = y * w
                var x = 0
                while (x < w) {
                    val v = data[lineBase + x].toInt() and 0xFF
                    val c = rowBase + colOf[x]
                    if (v > cells[c]) cells[c] = v
                    x += step
                }
                y += step
            }
            return FrameSignature(cells)
        }
    }
}

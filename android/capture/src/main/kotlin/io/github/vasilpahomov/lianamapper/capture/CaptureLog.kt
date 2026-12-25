package io.github.vasilpahomov.lianamapper.capture

import io.github.vasilpahomov.lianamapper.base.model.FrameFeedback
import io.github.vasilpahomov.lianamapper.base.model.PreviewStats
import io.github.vasilpahomov.lianamapper.base.model.StationDiagnostics
import java.util.Locale

/**
 * Lines about what a session does, for diagnosing a phone in the field: what aiming saw and did with the level and
 * the exposure, and what the decoder said to every frame of a station. The app writes them to logcat; [NONE]
 * drops them.
 */
fun interface CaptureLog {
    fun line(text: String)

    companion object {
        val NONE = CaptureLog { }

        internal fun num(value: Double, digits: Int = 2): String =
            if (value.isNaN()) "-" else String.format(Locale.ROOT, "%.${digits}f", value)

        internal fun preview(stats: PreviewStats): String =
            "spots ${stats.blobCount} median ${num(stats.medianPeak)} clipped ${num(stats.clippedShare)}" +
                " background ${num(stats.backgroundLevel, 1)} suggested ${stats.suggestedLevel} hints ${stats.hints}"

        internal fun feedback(f: FrameFeedback): String =
            "${f.verdict}" + (f.problem?.let { " $it" } ?: "") +
                " spots ${f.peaks} shift ${num(f.shiftPx, 1)} px residual ${num(f.residualPx)} px matched ${num(f.matchedShare)}"

        internal fun diagnostics(d: StationDiagnostics): String =
            "peaks ${d.peaksInReference} decoded ${d.ledsDecoded} needed ${d.ledsNeeded} drift ${num(d.driftPx)} px max shift ${num(d.maxShiftPx, 1)} px" +
                " residual ${num(d.registrationResidualPx)} px retried ${d.retriedFrames} invalid ${num(d.invalidShare)}" +
                " both ${num(d.worstBothLitShare)} neither ${num(d.worstNeitherLitShare)} clipped ${num(d.clippedPeakShare)}" +
                " median ${num(d.medianPeak)} background ${num(d.backgroundLevel, 1)} core ${num(d.medianCoreRadiusPx, 1)} px" +
                " ambiguous ${d.ambiguousLeds} problems ${d.problems}"
    }
}

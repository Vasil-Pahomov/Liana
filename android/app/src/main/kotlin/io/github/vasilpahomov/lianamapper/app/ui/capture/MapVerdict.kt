package io.github.vasilpahomov.lianamapper.app.ui.capture

import io.github.vasilpahomov.lianamapper.base.model.Reconstruction

/**
 * The one judgement of a model that the screens show beside its accuracy figure: the subtitle of the viewer and
 * the statistics of the session sheet. Both take it from [of], so that they never disagree.
 *
 * The figure, ReconStats.medianRelError, is the expected error of the triangulated LEDs only. It says nothing about
 * the LEDs that no third view confirms (two views, one view, placed from the neighbours, no position), so it is
 * judged only for a complete map. The rule, first match wins:
 *
 * 1. no LED triangulated, so no figure: no verdict (null);
 * 2. the model is not reliable (ReconStats.reliable: a warning, or fewer than two stations in it): [UNRELIABLE];
 * 3. the map is not complete (Guidance.complete, the rule of docs/mapping.md: every station in the model, no
 *    warning, three or more views for at least 90 % of the LEDs seen): [INCOMPLETE]. The LEDs never seen
 *    (placed from the neighbours or without a position) do not count here, as in that rule: no further station
 *    can show a LED hidden inside the tree;
 * 4. otherwise the figure: [EXCELLENT] up to 0.5 % of the model height, [GOOD] up to 1.5 %, [FAIR] up to 3 %,
 *    [ROUGH] above.
 */
enum class MapVerdict {
    EXCELLENT,
    GOOD,
    FAIR,
    ROUGH,
    INCOMPLETE,
    UNRELIABLE,
    ;

    companion object {
        /** under 0.5 % is about a millimetre per 20 cm of garland */
        const val EXCELLENT_MAX = 0.005
        const val GOOD_MAX = 0.015

        /** above 3 % is more than the spacing of the LEDs on a small tree */
        const val FAIR_MAX = 0.03

        fun of(reconstruction: Reconstruction): MapVerdict? {
            val stats = reconstruction.stats
            val median = stats.medianRelError
            if (!median.isFinite()) return null
            return when {
                !stats.reliable -> UNRELIABLE
                !reconstruction.guidance.complete -> INCOMPLETE
                median <= EXCELLENT_MAX -> EXCELLENT
                median <= GOOD_MAX -> GOOD
                median <= FAIR_MAX -> FAIR
                else -> ROUGH
            }
        }
    }
}

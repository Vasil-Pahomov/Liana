package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.model.DecodeOptions
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import kotlin.math.max

/**
 * The tests by which the decoder tells a frame it can read from one that the camera moved too much for, by how
 * still the camera is said to be held ([MotionTolerance]) and by the size of the spots.
 *
 * A frame is read at the mask pixels where the registration puts them. The registration fits one affine transform
 * to all spots; what a hand adds beyond that (the parallax of a tree whose near and far LEDs move apart as the
 * phone moves, the distortion of the lens) is left over as an error of every sample. A large spot forgives more of
 * it than a small one: the share of its mask that reads dark at an error of one sigma is the same at any size. So
 * the registration residual a frame may have grows with the radius of the cores of the spots (sqrt(area / pi) of
 * the pixels at half of the peak or more: about 1.18 sigma of a Gaussian spot), between a floor and a ceiling per
 * mode, and the distance within which spots are matched grows with it. TRIPOD keeps the tests that were the only
 * ones before: a residual of 1 px, 60 % of the spots matched within 2 px.
 *
 * A frame also has spots that are no LEDs: the glow of the garland on walls and branches, reflections, and many
 * more in a picture that brightened. They lower the share of its spots that is matched, however well the LEDs are;
 * so the share is counted as well of the spots near the garland only (see StreamingStationDecoder.registered).
 *
 * Positions are not affected by any of this: they come from the reference frames alone. A looser test lets frames
 * through whose samples are a little off the LEDs; what that costs is LEDs whose bits come out invalid, and in the
 * worst case a wrong bit where LEDs stand closer than the error.
 */
internal class MotionLimits private constructor(
    /** the largest median registration residual of a frame, pixels */
    val maxResidualPx: Double,
    /** how far from its reference spot a spot of a frame may be to be matched to it, pixels (the registrar may lower it) */
    val matchGatePx: Double,
    /** a frame is registered when this share of its spots (of those near the garland, see the decoder) is matched */
    val minInlierShare: Double,
    /**
     * The test of a pair: a complement is rejected when more than [maxNeitherShare] of the mask is dark in both
     * frames, or when the shares lit in both and dark in both together exceed [maxFaultShare] with at least
     * [minFaultNeitherShare] dark in both. A stale complement gives both + neither = 1; a complement whose pattern
     * was stale gives about 0.25 + 0.25, which every mode still rejects.
     */
    val maxNeitherShare: Double,
    val maxFaultShare: Double,
    val minFaultNeitherShare: Double,
    /** how many times in a row a frame may be answered with RETRY before the station is aborted */
    val retries: Int,
) {
    override fun toString(): String =
        "residual $maxResidualPx px, gate $matchGatePx px, inliers $minInlierShare, " +
            "pair $maxNeitherShare / $maxFaultShare / $minFaultNeitherShare, retries $retries"

    companion object {
        /** [coreRadiusPx]: the median radius of the cores of the reference spots, 0 when not known yet */
        fun of(motion: MotionTolerance, coreRadiusPx: Double, maxRetries: Int): MotionLimits = when (motion) {
            MotionTolerance.TRIPOD -> MotionLimits(
                maxResidualPx = 1.0,
                matchGatePx = 2.0,
                minInlierShare = 0.6,
                maxNeitherShare = 0.3,
                maxFaultShare = 0.35,
                minFaultNeitherShare = 0.1,
                retries = maxRetries,
            )

            MotionTolerance.STEADY -> {
                val residual = (0.4 * coreRadiusPx).coerceIn(1.0, 2.0)
                MotionLimits(
                    maxResidualPx = residual,
                    matchGatePx = (1.5 * residual).coerceIn(2.0, 4.0),
                    minInlierShare = 0.5,
                        maxNeitherShare = 0.3,
                    maxFaultShare = 0.35,
                    minFaultNeitherShare = 0.1,
                    retries = maxRetries,
                )
            }

            MotionTolerance.HANDHELD -> {
                val residual = (0.6 * coreRadiusPx).coerceIn(1.5, 3.0)
                MotionLimits(
                    maxResidualPx = residual,
                    matchGatePx = (1.5 * residual).coerceIn(2.0, 4.0),
                    minInlierShare = 0.4,
                    maxNeitherShare = 0.4,
                    maxFaultShare = 0.45,
                    minFaultNeitherShare = 0.12,
                    retries = max(maxRetries, DecodeOptions.HANDHELD_RETRIES),
                )
            }
        }
    }
}

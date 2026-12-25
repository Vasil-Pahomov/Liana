package io.github.vasilpahomov.lianamapper.app.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** A manual exposure: SENSOR_EXPOSURE_TIME and SENSOR_SENSITIVITY. */
data class ExposureSetting(val exposureNs: Long, val iso: Int) {
    /** what the brightness of a frame is proportional to */
    val product: Double get() = exposureNs.toDouble() * iso
}

/**
 * The manual exposures a capture may use, and how to get from one to the next brighter or darker one.
 *
 * The exposure time stays within 5..33 ms: shorter than 5 ms and the 400 Hz PWM of the LEDs no longer averages
 * out, longer than 33 ms and the frame rate drops. The sensitivity goes up to [MAX_GAIN] times the lowest: bare
 * LEDs need nowhere near that much (they are in the band at level 2..12 of 255 at 10 ms and the lowest
 * sensitivity), and what more gain would show is the room, its noise and the false spots in it. A step is a factor
 * of two in brightness. Going up, the exposure time is raised first and the sensitivity only when the time is at
 * its limit; going down, the sensitivity is lowered first: the sensitivity stays as low as the wanted brightness
 * allows.
 *
 * @param exposureRangeNs SENSOR_INFO_EXPOSURE_TIME_RANGE of the camera
 * @param isoRange SENSOR_INFO_SENSITIVITY_RANGE of the camera
 */
class ExposureLadder(exposureRangeNs: LongRange, isoRange: IntRange) {
    val minExposureNs: Long
    val maxExposureNs: Long
    val minIso: Int = max(1, isoRange.first)
    val maxIso: Int = max(minIso, min(isoRange.last, minIso * MAX_GAIN))

    init {
        val lo = max(MIN_EXPOSURE_NS, exposureRangeNs.first)
        val hi = min(MAX_EXPOSURE_NS, exposureRangeNs.last)
        if (lo <= hi) {
            minExposureNs = lo
            maxExposureNs = hi
        } else {
            // a camera that cannot do anything within 5..33 ms: the one value of its own range nearest to it
            val only = DEFAULT_EXPOSURE_NS.coerceIn(exposureRangeNs.first, max(exposureRangeNs.first, exposureRangeNs.last))
            minExposureNs = only
            maxExposureNs = only
        }
    }

    /** Where a capture starts: 10 ms at the lowest sensitivity. */
    val initial: ExposureSetting = ExposureSetting(DEFAULT_EXPOSURE_NS.coerceIn(minExposureNs, maxExposureNs), minIso)

    /** [setting] moved into the range of this camera. */
    fun clamp(setting: ExposureSetting): ExposureSetting =
        ExposureSetting(setting.exposureNs.coerceIn(minExposureNs, maxExposureNs), setting.iso.coerceIn(minIso, maxIso))

    /**
     * The next brighter ([direction] > 0) or darker (< 0) setting; null at the end of the ladder, that is when
     * less than a quarter of a step is left.
     */
    fun step(from: ExposureSetting, direction: Int): ExposureSetting? {
        if (direction == 0) return null
        val start = clamp(from)
        var exposure = start.exposureNs
        var iso = start.iso
        if (direction > 0) {
            val byTime = min(STEP, maxExposureNs.toDouble() / exposure)
            exposure = (exposure * byTime).roundToLong().coerceAtMost(maxExposureNs)
            val rest = STEP / byTime
            // 20 ms -> 33 ms is a step already: a sensitivity of 1.2 x the minimum would only add noise
            if (rest > NEGLIGIBLE) iso = (iso * rest).roundToInt().coerceAtMost(maxIso)
        } else {
            val bySensitivity = min(STEP, iso.toDouble() / minIso)
            iso = (iso / bySensitivity).roundToInt().coerceAtLeast(minIso)
            val rest = STEP / bySensitivity
            if (rest > NEGLIGIBLE) exposure = (exposure / rest).roundToLong().coerceAtLeast(minExposureNs)
        }
        val next = ExposureSetting(exposure, iso)
        val change = if (direction > 0) next.product / start.product else start.product / next.product
        return if (change < WORTH_A_STEP) null else next
    }

    companion object {
        const val MIN_EXPOSURE_NS = 5_000_000L

        /** just under the frame period of 30 fps */
        const val MAX_EXPOSURE_NS = 33_000_000L
        const val DEFAULT_EXPOSURE_NS = 10_000_000L

        /** the highest sensitivity of the ladder, in multiples of the lowest one of the camera */
        const val MAX_GAIN = 8

        private const val STEP = 2.0
        private const val NEGLIGIBLE = 1.26
        private const val WORTH_A_STEP = 1.2
    }
}

/**
 * One step of a camera control that is first requested and then confirmed from the capture results.
 *
 * Returns true only when [confirm] saw [next] in effect. Otherwise the control is requested at [before] again,
 * and that is waited for too, so the frames after the return are at the old value; the answer is then false and
 * the caller must not assume the frames changed. A camera that never confirms a value therefore cannot run its
 * exposure ladder ahead of its frames.
 *
 * @param set requests a value; false when the request was not taken
 * @param confirm waits for a capture result that shows the value; false when none did in time
 */
internal suspend fun <T> stepConfirmed(
    before: T,
    next: T,
    set: suspend (T) -> Boolean,
    confirm: suspend (T) -> Boolean,
): Boolean {
    if (set(next) && confirm(next)) return true
    if (set(before)) confirm(before)
    return false
}

/**
 * Remembers the step a camera did not take. The aiming loop asks for the same step on every pair of frames while
 * the spots stay faint, and a camera that takes a request but never shows it costs a few seconds each time: the
 * step is not tried again for [retryAfterNs], or until [clear] (the camera settled again) or a step was taken.
 */
internal class RefusedStep(private val retryAfterNs: Long) {
    private var value: Any? = null
    private var atNs = 0L

    /** true when [next] was refused less than [retryAfterNs] before [nowNs] */
    fun refuses(next: Any, nowNs: Long): Boolean = value == next && nowNs - atNs < retryAfterNs

    fun record(next: Any, taken: Boolean, nowNs: Long) {
        if (taken) {
            value = null
        } else {
            value = next
            atNs = nowNs
        }
    }

    fun clear() {
        value = null
    }
}

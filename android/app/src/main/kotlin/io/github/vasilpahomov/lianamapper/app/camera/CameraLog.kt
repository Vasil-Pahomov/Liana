package io.github.vasilpahomov.lianamapper.app.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * What the camera does, in logcat under [TAG], for a phone in the field: what it can do and the plan for it when
 * it opens, its state transitions, the settles and the exposure steps, and every change of what its capture
 * results report together with what was asked of it. `adb logcat -s LianaMapper.cam` shows it.
 *
 * The capture results come 30 times a second and an automatic exposure changes with nearly every one: a line is
 * written when the modes or states change, when the exposure moves by more than a few per cent (at most twice a
 * second), and every few seconds otherwise.
 */
internal object CameraLog {
    const val TAG = "LianaMapper.cam"

    fun i(message: String) {
        Log.i(TAG, message)
    }

    fun w(message: String) {
        Log.w(TAG, message)
    }

    /** One line about what the camera says it can do. */
    fun traits(id: String, chars: CameraCharacteristics, traits: CameraTraits): String = buildString {
        append("camera ").append(id)
        append(" level ").append(hardwareLevel(chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)))
        append(" caps ").append(traits.capabilities.joinToString(",", "[", "]"))
        append(" ae ").append(traits.aeModes.joinToString(",", "[", "]"))
        append(" af ").append(traits.afModes.joinToString(",", "[", "]"))
        traits.exposureRangeNs?.let { append(" exposure ").append(ms(it.first)).append("..").append(ms(it.last)).append(" ms") }
        traits.sensitivityRange?.let { append(" iso ").append(it.first).append("..").append(it.last) }
        chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)?.let { append(" analog<=").append(it) }
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { r ->
            append(" comp ").append(r.lower).append("..").append(r.upper)
            chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { append(" x ").append(it) }
        }
        append(" aeLock ").append(traits.aeLockAvailable).append(" awbLock ").append(traits.awbLockAvailable)
        append(" tonemap ").append(traits.tonemapModes.joinToString(",", "[", "]"))
        append(" fps ").append(traits.fpsRanges.joinToString(",", "[", "]") { "${it.first}-${it.last}" })
        append(" ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" Android ").append(Build.VERSION.RELEASE)
    }

    fun plan(plan: ControlPlan): String = buildString {
        append("plan exposure ").append(if (plan.manualExposure) "manual" else "locked")
        plan.ladder?.let { l ->
            append(' ').append(ms(l.minExposureNs)).append("..").append(ms(l.maxExposureNs)).append(" ms")
            append(" iso ").append(l.minIso).append("..").append(l.maxIso)
            append(" start ").append(setting(l.initial))
        }
        append(" focus ").append(plan.focus)
        if (plan.focus == FocusControl.MANUAL_DISTANCE) append(' ').append(plan.focusDioptres).append(" dpt")
        append(" aeLock ").append(plan.aeLock).append(" awbLock ").append(plan.awbLock)
        append(" nr ").append(plan.noiseReductionMode).append(" edge ").append(plan.edgeMode)
        append(" srgb ").append(plan.srgbToneCurve).append(" fps ").append(plan.fixedFps)
    }

    fun setting(e: ExposureSetting): String = "${ms(e.exposureNs)} ms ISO ${e.iso}"

    fun ms(ns: Long): String = String.format(Locale.ROOT, "%.2f", ns / 1e6)

    /**
     * The modes and states of a capture result, everything but the exposure itself: a change of this string is
     * always worth a line.
     */
    fun modes(result: TotalCaptureResult): String = buildString {
        append("mode ").append(result.get(CaptureResult.CONTROL_MODE))
        append(" ae ").append(aeMode(result.get(CaptureResult.CONTROL_AE_MODE)))
        append('/').append(aeState(result.get(CaptureResult.CONTROL_AE_STATE)))
        append(" lock ").append(result.get(CaptureResult.CONTROL_AE_LOCK))
        append(" comp ").append(result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION))
        append(" awb ").append(result.get(CaptureResult.CONTROL_AWB_MODE))
        append('/').append(awbState(result.get(CaptureResult.CONTROL_AWB_STATE)))
        append(" awbLock ").append(result.get(CaptureResult.CONTROL_AWB_LOCK))
        append(" af ").append(result.get(CaptureResult.CONTROL_AF_MODE))
        append('/').append(result.get(CaptureResult.CONTROL_AF_STATE))
        append(" lens ").append(result.get(CaptureResult.LENS_STATE))
        append(" tonemap ").append(result.get(CaptureResult.TONEMAP_MODE))
        append(" scene ").append(result.get(CaptureResult.CONTROL_SCENE_MODE))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            append(" boost ").append(result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST))
        }
    }

    private fun hardwareLevel(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        else -> level.toString()
    }

    private fun aeMode(mode: Int?): String = when (mode) {
        CaptureResult.CONTROL_AE_MODE_OFF -> "OFF"
        CaptureResult.CONTROL_AE_MODE_ON -> "ON"
        else -> mode.toString()
    }

    private fun aeState(state: Int?): String = when (state) {
        CaptureResult.CONTROL_AE_STATE_INACTIVE -> "INACTIVE"
        CaptureResult.CONTROL_AE_STATE_SEARCHING -> "SEARCHING"
        CaptureResult.CONTROL_AE_STATE_CONVERGED -> "CONVERGED"
        CaptureResult.CONTROL_AE_STATE_LOCKED -> "LOCKED"
        CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> "FLASH_REQUIRED"
        CaptureResult.CONTROL_AE_STATE_PRECAPTURE -> "PRECAPTURE"
        else -> state.toString()
    }

    private fun awbState(state: Int?): String = when (state) {
        CaptureResult.CONTROL_AWB_STATE_INACTIVE -> "INACTIVE"
        CaptureResult.CONTROL_AWB_STATE_SEARCHING -> "SEARCHING"
        CaptureResult.CONTROL_AWB_STATE_CONVERGED -> "CONVERGED"
        CaptureResult.CONTROL_AWB_STATE_LOCKED -> "LOCKED"
        else -> state.toString()
    }
}

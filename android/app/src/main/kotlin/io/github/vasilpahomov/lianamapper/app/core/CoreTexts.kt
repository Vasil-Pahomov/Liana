package io.github.vasilpahomov.lianamapper.app.core

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import io.github.vasilpahomov.lianamapper.app.R

/**
 * The texts of the states of [MapperViewModel] that are not errors ([MapperError.text], [cameraErrorText]):
 * typed here so that every screen says the same thing in both languages.
 */
object CoreTexts {
    /** "Continue the saved session?" with [resumeBody], [resumeContinue] and [resumeStartOver] */
    @StringRes val resumeTitle = R.string.resume_title

    /** "The session of %1$s has %2$s": the session's name and [stationsCount] of its stations */
    @StringRes val resumeBody = R.string.resume_body

    @StringRes val resumeContinue = R.string.resume_continue

    @StringRes val resumeStartOver = R.string.resume_start_over

    /** "%d stations" */
    @PluralsRes val stationsCount = R.plurals.stations_count

    /** "%d LEDs" */
    @PluralsRes val ledsCount = R.plurals.leds_count

    @StringRes val autorunTitle = R.string.autorun_title

    /** "Station %1$d of %2$d": the station being worked on (done + 1, at most the wanted) and the wanted */
    @StringRes val autorunProgress = R.string.autorun_progress

    /** What is under way, null when there is nothing to say (idle, or a failure with its own [MapperError]). */
    @StringRes
    fun mapTransfer(transfer: MapTransfer): Int? = when (transfer) {
        is MapTransfer.Running -> when (transfer.direction) {
            MapTransfer.Direction.UPLOAD -> R.string.map_uploading
            MapTransfer.Direction.DOWNLOAD -> R.string.map_downloading
        }
        is MapTransfer.Done -> if (transfer.direction == MapTransfer.Direction.UPLOAD) R.string.map_uploaded else null
        is MapTransfer.Failed -> transfer.problem.error.text
        MapTransfer.Idle -> null
    }

    @StringRes
    fun export(state: ExportState): Int? = when (state) {
        is ExportState.Running -> R.string.export_running
        is ExportState.Done -> R.string.export_done
        is ExportState.Failed -> state.problem.error.text
        ExportState.Idle -> null
    }

    @StringRes
    fun autorunStep(step: AutorunStep): Int = when (step) {
        AutorunStep.STARTING -> R.string.autorun_step_starting
        AutorunStep.AIMING -> R.string.autorun_step_aiming
        AutorunStep.CAPTURING -> R.string.autorun_step_capturing
        AutorunStep.WALKING -> R.string.autorun_step_walking
        AutorunStep.RECONSTRUCTING -> R.string.autorun_step_reconstructing
        AutorunStep.DONE -> R.string.autorun_step_done
        AutorunStep.FAILED -> R.string.autorun_step_failed
    }
}

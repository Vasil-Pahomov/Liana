package io.github.vasilpahomov.lianamapper.app.core

import androidx.annotation.StringRes
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.app.camera.CameraException
import io.github.vasilpahomov.lianamapper.base.model.LedMap
import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction

/** What the app is connected to. */
sealed interface SessionMode {
    data object None : SessionMode

    /** a unit at this IPv4 address */
    data class Device(val address: String) : SessionMode

    /** the simulated garland: no unit, no camera, no CAMERA permission */
    data object Demo : SessionMode
}

/** The camera of the capture screen. */
sealed interface CameraStatus {
    data object Off : CameraStatus

    /** being bound and settled; takes a second or two */
    data object Opening : CameraStatus

    /**
     * Frames come. [frameWidth] x [frameHeight] and [rotationDegrees] are those of the analysis frames, the
     * coordinates of PreviewStats and of the observations: what a PreviewMapping is built from. [simulated]: the
     * demo camera, which has no preview surface (DemoPreview stands in for it).
     */
    data class Open(val frameWidth: Int, val frameHeight: Int, val rotationDegrees: Int, val simulated: Boolean) : CameraStatus

    data class Failed(val reason: CameraException.Reason, val detail: String = "") : CameraStatus
}

@StringRes
fun cameraErrorText(reason: CameraException.Reason): Int = when (reason) {
    CameraException.Reason.NO_PERMISSION -> R.string.camera_error_no_permission
    CameraException.Reason.NO_CAMERA -> R.string.camera_error_no_camera
    CameraException.Reason.UNAVAILABLE -> R.string.camera_error_unavailable
    CameraException.Reason.NO_FRAMES -> R.string.camera_error_no_frames
    CameraException.Reason.CLOSED -> R.string.camera_error_closed
}

/** What the viewer shows now. */
data class ViewerContent(
    val source: ViewerSource,
    /** the unit the map belongs to; null while unknown */
    val unit: String?,
    /** the session it was made in; null for a map fetched from a unit */
    val sessionName: String?,
    val ledCount: Int,
    /** the model (Live and Saved); null while there is none */
    val reconstruction: Reconstruction?,
    /** the map file (UnitMap) */
    val map: LedMap?,
    /** being loaded or computed; the previous content (if any) stays meanwhile */
    val busy: Boolean,
    val problem: MapperProblem? = null,
    /**
     * UnitMap only: the unit has no map (rewriting its file system erases it), and [map] is the copy the phone
     * kept when it was last saved there; MapperViewModel.restoreMapToUnit puts it back.
     */
    val phoneCopy: Boolean = false,
)

/** A map going to or coming from a unit. */
sealed interface MapTransfer {
    enum class Direction { UPLOAD, DOWNLOAD }

    data object Idle : MapTransfer
    data class Running(val direction: Direction) : MapTransfer
    data class Done(val direction: Direction) : MapTransfer
    data class Failed(val direction: Direction, val problem: MapperProblem) : MapTransfer
}

enum class ExportKind(val mimeType: String, val extension: String) {
    /** the session as MapCodec JSON: stations, intrinsics, model */
    SESSION_JSON("application/json", "json"),

    /** the map as "index,x,y,z,status,views,sigma" */
    MAP_CSV("text/csv", "csv"),

    /** session.json, ledmap.bin and the frame dumps of the session, for a bug report */
    DIAGNOSTICS_ZIP("application/zip", "zip"),
}

sealed interface ExportState {
    data object Idle : ExportState
    data class Running(val kind: ExportKind) : ExportState
    data class Done(val kind: ExportKind) : ExportState
    data class Failed(val kind: ExportKind, val problem: MapperProblem) : ExportState
}

/** A stored session opened in the viewer, or the map of a unit; held while its viewer is on the back stack. */
internal class LoadedContent(
    val source: ViewerSource,
    val unit: String?,
    val session: MappingSession? = null,
    val model: Reconstruction? = null,
    val map: LedMap? = null,
    val busy: Boolean = false,
    val problem: MapperProblem? = null,
    /** the file of [map] as the phone kept it, when the unit has none: what restoring it uploads */
    val phoneCopy: ByteArray? = null,
)

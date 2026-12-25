package io.github.vasilpahomov.lianamapper.app.core

import androidx.annotation.StringRes
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.app.net.OkHttpMapperLink
import io.github.vasilpahomov.lianamapper.app.net.httpStatus
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException

/** What went wrong with something the user asked the app for (outside the capture, which has its own texts). */
enum class MapperError(@StringRes val text: Int) {
    INVALID_ADDRESS(R.string.error_invalid_address),
    NOT_CONNECTED(R.string.error_not_connected),
    NO_MODEL(R.string.error_no_model),
    NO_MAP_IN_UNIT(R.string.error_no_map_in_unit),

    /** the unit says it has no room for a map at all (maxCount 0, the 1 MB boards) */
    MAP_CANNOT_BE_STORED(R.string.error_map_cannot_be_stored),

    /** more LEDs than the unit has room for (its maxCount); the unit itself answers that with HTTP 507 */
    MAP_TOO_LARGE(R.string.error_map_too_large),

    /** the map is of another number of LEDs than the garland of the unit */
    MAP_LED_COUNT_MISMATCH(R.string.error_map_led_count_mismatch),
    UNIT_UNREACHABLE(R.string.error_unit_unreachable),
    NOT_A_UNIT(R.string.error_not_a_unit),
    UNIT_BUSY(R.string.error_unit_busy),
    UNIT_TIMEOUT(R.string.error_unit_timeout),

    /** HTTP 507: no room on the unit's flash for the map */
    UNIT_NO_ROOM(R.string.error_unit_no_room),

    /** HTTP 400 or 413: the unit did not take the file (not a map, or longer than its header says) */
    UNIT_REJECTED_FILE(R.string.error_unit_rejected_file),
    UNIT_PROTOCOL(R.string.error_unit_protocol),
    BAD_MAP_FILE(R.string.error_bad_map_file),
    BAD_SESSION_FILE(R.string.error_bad_session_file),
    SESSION_NOT_FOUND(R.string.error_session_not_found),
    STORAGE(R.string.error_storage),
    NOTHING_TO_EXPORT(R.string.error_nothing_to_export),
    INTERNAL(R.string.error_internal),
}

/** An error and the details for a log or a "more" line; [detail] is not meant to be translated. */
data class MapperProblem(val error: MapperError, val detail: String = "")

/** The text for a failure of the link outside the capture: storing, fetching a map, asking who the unit is. */
fun errorOf(e: MapperLinkException): MapperError = when (e.failure) {
    LinkFailure.UNREACHABLE -> MapperError.UNIT_UNREACHABLE
    LinkFailure.NOT_A_UNIT -> MapperError.NOT_A_UNIT
    LinkFailure.REFUSED, LinkFailure.MAPPING_ENDED -> MapperError.UNIT_BUSY
    LinkFailure.TIMEOUT -> MapperError.UNIT_TIMEOUT
    LinkFailure.NO_ROOM -> MapperError.UNIT_NO_ROOM
    // The HTTP answers the link has no failure of its own for carry their status (OkHttpMapperLink); the detail is
    // for the log only. The firmware answers "size" (413) for a file longer than its header, not for a large map.
    LinkFailure.PROTOCOL -> when (e.httpStatus) {
        OkHttpMapperLink.HTTP_MAP_REJECTED, OkHttpMapperLink.HTTP_MAP_TOO_LONG -> MapperError.UNIT_REJECTED_FILE
        OkHttpMapperLink.HTTP_NO_ROOM -> MapperError.UNIT_NO_ROOM
        else -> MapperError.UNIT_PROTOCOL
    }
}

fun problemOf(e: MapperLinkException) = MapperProblem(errorOf(e), e.message.orEmpty())

/**
 * Why a map of [count] LEDs cannot go to a unit that reports room for [maxCount] (GET /api/info map.maxCount);
 * null when the unit may take it. The unit refuses a larger map itself (507 "space"); asking first names the real
 * cause instead of a full storage. Its own answer still decides: the room can have shrunk since it was reported.
 */
fun mapRoomProblem(count: Int, maxCount: Int): MapperProblem? = when {
    maxCount <= 0 -> MapperProblem(MapperError.MAP_CANNOT_BE_STORED)
    count > maxCount -> MapperProblem(MapperError.MAP_TOO_LARGE, "$count / $maxCount")
    else -> null
}

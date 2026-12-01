package io.github.vasilpahomov.lianamapper.base.model

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Vec3

/** A mapping session as the app keeps it: the raw stations and what was computed from them. */
data class MappingSession(
    val name: String,
    /** milliseconds since the epoch */
    val createdAtMs: Long,
    /** host name of the unit, e.g. "liana-a1b2c3"; "demo" for the simulated one */
    val deviceName: String,
    val ledCount: Int,
    val intrinsics: CameraIntrinsics,
    val stations: List<StationCapture>,
    val reconstruction: Reconstruction?,
)

/** One LED of a map file. */
data class LedMapEntry(val position: Vec3, val status: LedStatus, val views: Int)

/** The content of `ledmap.bin`, the map as the unit stores it. */
data class LedMap(
    val entries: List<LedMapEntry>,
    /** +Z is up */
    val zIsUp: Boolean = true,
    /** the Z axis is the fitted axis of a surface of revolution */
    val zIsAxis: Boolean = false,
)

/**
 * File formats of the map.
 *
 * `ledmap.bin` (little-endian), the file the unit stores (see docs/mapping.md in the firmware repository):
 * ```
 *  0  char[4] "LMAP"
 *  4  u8  version = 1
 *  5  u8  flags: bit 0 = +Z is up, bit 1 = the Z axis is the fitted axis of revolution
 *  6  u16 count
 *  8  u16 record size = 8
 * 10  u8[6] reserved, 0
 * 16  count records: i16 x, i16 y, i16 z, u8 quality (LedStatus.code), u8 views
 * ```
 * Coordinates are the canonical ones (largest |coordinate| = 1) multiplied by 32767 and rounded; a LED with
 * quality 0 has zero coordinates. Quality: 0 unknown, 1 interpolated along the wire, 2 one view, 3 two views,
 * 4 three or more views. `views` is the number of observations used, at most 255.
 */
interface MapCodec {
    /** [LedMap.zIsAxis] is set when the reconstruction has a fitted axis. */
    fun toLedMap(reconstruction: Reconstruction): LedMap

    fun encodeLmap(map: LedMap): ByteArray

    /** @throws IllegalArgumentException when the bytes are not a valid map file */
    fun decodeLmap(bytes: ByteArray): LedMap

    /**
     * The whole session as JSON: every field of every station (observations, "up", diagnostics, meta), the
     * intrinsics and the reconstruction. Non-finite numbers are written as null.
     */
    fun sessionToJson(session: MappingSession): String

    /** @throws IllegalArgumentException when the text is not a session written by [sessionToJson] */
    fun sessionFromJson(json: String): MappingSession

    /** "index,x,y,z,status,views,sigma" with a header line; LEDs without a position have empty coordinates. */
    fun toCsv(reconstruction: Reconstruction): String
}

const val LMAP_HEADER_SIZE = 16
const val LMAP_RECORD_SIZE = 8
const val LMAP_FLAG_Z_UP = 1
const val LMAP_FLAG_Z_AXIS = 2

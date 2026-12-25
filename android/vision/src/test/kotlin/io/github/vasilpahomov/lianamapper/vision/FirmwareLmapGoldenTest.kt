package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.LedMapEntry
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ledmap.bin bytes checked on the firmware side: written by a host build against src/map_codec.h (the header
 * layout and LMAP_* constants; the records as docs/mapping.md section 3 gives them, since the firmware itself
 * writes and reads no records) and accepted there by lmapHeaderCount() and the upload checks of src/ledmap.cpp.
 * The app must read every field of them and write the same map back to the same bytes.
 */
class FirmwareLmapGoldenTest {
    private val codec = DefaultMapCodec()

    private val firmwareHex =
        "4c4d4150" + "01" + "03" + "0500" + "0800" + "000000000000" +
            "ff7f" + "0180" + "0000" + "04" + "ff" + // x 32767, y -32767, z 0, quality 4, 255 views
            "0040" + "c7cf" + "0100" + "03" + "02" + // x 16384, y -12345, z 1, quality 3, 2 views
            "ffff" + "0001" + "00ff" + "02" + "01" + // x -1, y 256, z -256, quality 2, 1 view
            "e803" + "30f8" + "b80b" + "01" + "00" + // x 1000, y -2000, z 3000, quality 1, no views
            "0000" + "0000" + "0000" + "00" + "00" //    no position

    private val firmwareBytes = ByteArray(firmwareHex.length / 2) { firmwareHex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun at(x: Int, y: Int, z: Int) = Vec3(x / 32767.0, y / 32767.0, z / 32767.0)

    @Test
    fun `the firmware's map file decodes field by field`() {
        assertEquals(56, firmwareBytes.size)
        val map = codec.decodeLmap(firmwareBytes)
        assertTrue(map.zIsUp)
        assertTrue(map.zIsAxis)
        assertEquals(
            listOf(
                LedMapEntry(at(32767, -32767, 0), LedStatus.MULTI_VIEW, 255),
                LedMapEntry(at(16384, -12345, 1), LedStatus.TWO_VIEWS, 2),
                LedMapEntry(at(-1, 256, -256), LedStatus.SINGLE_VIEW, 1),
                LedMapEntry(at(1000, -2000, 3000), LedStatus.INTERPOLATED, 0),
                LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0),
            ),
            map.entries,
        )
        assertEquals(Vec3(1.0, -1.0, 0.0), map.entries[0].position)
    }

    @Test
    fun `the decoded map encodes back to the firmware's bytes`() {
        assertContentEquals(firmwareBytes, codec.encodeLmap(codec.decodeLmap(firmwareBytes)))
    }
}

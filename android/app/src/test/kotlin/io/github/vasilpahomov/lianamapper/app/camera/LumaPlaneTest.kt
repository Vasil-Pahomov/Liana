package io.github.vasilpahomov.lianamapper.app.camera

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LumaPlaneTest {
    private val padding = 0xEE.toByte()

    /** the value of pixel (x, y) in the test planes */
    private fun pixel(x: Int, y: Int) = (x * 3 + y * 17 + 1).toByte()

    private fun expected(width: Int, height: Int) = ByteArray(width * height) { pixel(it % width, it / width) }

    /**
     * A plane as a camera delivers it: [rowStride] bytes per row, pixels [pixelStride] bytes apart, the padding
     * filled with a value that must never show up in the copy. With [shortLastRow] the buffer ends right after the
     * last pixel.
     */
    private fun plane(
        width: Int,
        height: Int,
        rowStride: Int,
        shortLastRow: Boolean,
        pixelStride: Int = 1,
        direct: Boolean = false,
        lead: Int = 0,
    ): ByteBuffer {
        val rowBytes = (width - 1) * pixelStride + 1
        val size = if (shortLastRow) rowStride * (height - 1) + rowBytes else rowStride * height
        val buffer = if (direct) ByteBuffer.allocateDirect(lead + size) else ByteBuffer.allocate(lead + size)
        repeat(lead) { buffer.put(padding) }
        for (i in 0 until size) {
            val inRow = i % rowStride
            val isPixel = inRow < rowBytes && inRow % pixelStride == 0
            buffer.put(if (isPixel) pixel(inRow / pixelStride, i / rowStride) else padding)
        }
        buffer.position(lead)
        return buffer
    }

    @Test
    fun `a plane without padding is copied whole`() {
        val dst = ByteArray(8 * 5)
        copyLumaPlane(plane(8, 5, rowStride = 8, shortLastRow = false), 8, 1, 8, 5, dst)
        assertContentEquals(expected(8, 5), dst)
    }

    @Test
    fun `the padding of the rows is left out`() {
        val dst = ByteArray(6 * 4)
        copyLumaPlane(plane(6, 4, rowStride = 16, shortLastRow = false), 16, 1, 6, 4, dst)
        assertContentEquals(expected(6, 4), dst)
    }

    @Test
    fun `the last row may end after its pixels`() {
        // rowStride * height bytes are not there: a copy by stride would run off the end
        val src = plane(6, 4, rowStride = 16, shortLastRow = true)
        assertEquals(16 * 3 + 6, src.remaining())
        val dst = ByteArray(6 * 4)
        copyLumaPlane(src, 16, 1, 6, 4, dst)
        assertContentEquals(expected(6, 4), dst)
    }

    @Test
    fun `a camera size with a typical stride`() {
        // 1600 wide, rows padded to 1664 bytes, the last one short
        val src = plane(1600, 12, rowStride = 1664, shortLastRow = true, direct = true)
        val dst = ByteArray(1600 * 12)
        copyLumaPlane(src, 1664, 1, 1600, 12, dst)
        assertContentEquals(expected(1600, 12), dst)
    }

    @Test
    fun `pixels further apart than one byte`() {
        // never the case for the Y plane of YUV_420_888, but the stride is read from the plane all the same
        val src = plane(5, 3, rowStride = 12, shortLastRow = true, pixelStride = 2)
        assertEquals(12 * 2 + 9, src.remaining())
        val dst = ByteArray(5 * 3)
        copyLumaPlane(src, 12, 2, 5, 3, dst)
        assertContentEquals(expected(5, 3), dst)
    }

    @Test
    fun `a direct buffer with a position is read from that position and left as it was`() {
        val src = plane(5, 3, rowStride = 8, shortLastRow = true, direct = true, lead = 7)
        val position = src.position()
        val limit = src.limit()
        val dst = ByteArray(5 * 3)
        copyLumaPlane(src, 8, 1, 5, 3, dst)
        assertContentEquals(expected(5, 3), dst)
        assertEquals(position, src.position())
        assertEquals(limit, src.limit())
    }

    @Test
    fun `a destination larger than the image keeps its tail`() {
        val dst = ByteArray(4 * 2 + 3) { 9 }
        copyLumaPlane(plane(4, 2, rowStride = 6, shortLastRow = true), 6, 1, 4, 2, dst)
        assertContentEquals(expected(4, 2) + byteArrayOf(9, 9, 9), dst)
    }

    @Test
    fun `one row`() {
        val dst = ByteArray(7)
        copyLumaPlane(plane(7, 1, rowStride = 32, shortLastRow = true), 32, 1, 7, 1, dst)
        assertContentEquals(expected(7, 1), dst)
    }

    @Test
    fun `wrong sizes are refused before anything is copied`() {
        val dst = ByteArray(6 * 4)
        // one byte short of the last pixel
        val short = plane(6, 4, rowStride = 16, shortLastRow = true)
        short.limit(short.limit() - 1)
        assertFailsWith<IllegalArgumentException> { copyLumaPlane(short, 16, 1, 6, 4, dst) }
        // a stride shorter than a row
        assertFailsWith<IllegalArgumentException> { copyLumaPlane(plane(6, 4, 16, false), 5, 1, 6, 4, dst) }
        assertFailsWith<IllegalArgumentException> { copyLumaPlane(plane(6, 4, 16, false), 16, 0, 6, 4, dst) }
        assertFailsWith<IllegalArgumentException> { copyLumaPlane(plane(6, 4, 16, false), 16, 1, 6, 4, ByteArray(23)) }
        assertFailsWith<IllegalArgumentException> { copyLumaPlane(plane(6, 4, 16, false), 16, 1, 0, 4, dst) }
    }
}

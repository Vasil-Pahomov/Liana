package io.github.vasilpahomov.lianamapper.app.data

import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PgmTest {
    private fun write(frame: LumaFrame, label: String = ""): ByteArray =
        ByteArrayOutputStream().also { Pgm.write(it, frame, label) }.toByteArray()

    @Test
    fun `a frame survives the round trip, its timestamp and label too`() {
        // every byte value, the ones that look like white space and '#' included
        val frame = LumaFrame(32, 8, ByteArray(256) { it.toByte() }, timestampNs = 123_456_789_012_345L)
        val bytes = write(frame, "BIT_ON 3")
        val back = Pgm.read(ByteArrayInputStream(bytes))
        assertEquals(32, back.width)
        assertEquals(8, back.height)
        assertEquals(123_456_789_012_345L, back.timestampNs)
        assertContentEquals(frame.data, back.data)
        assertEquals("BIT_ON 3", Pgm.readLabel(ByteArrayInputStream(bytes)))
    }

    @Test
    fun `an image that begins with white space bytes is not eaten by the header`() {
        val frame = LumaFrame(4, 1, byteArrayOf(' '.code.toByte(), '\n'.code.toByte(), '#'.code.toByte(), 9))
        assertContentEquals(frame.data, Pgm.read(ByteArrayInputStream(write(frame))).data)
    }

    @Test
    fun `a label cannot break the header`() {
        val frame = LumaFrame(2, 2, byteArrayOf(1, 2, 3, 4), timestampNs = 7)
        val bytes = write(frame, "first\nP5 9 9\r\nsecond")
        val back = Pgm.read(ByteArrayInputStream(bytes))
        assertEquals(2, back.width)
        assertContentEquals(frame.data, back.data)
        assertEquals(7L, back.timestampNs)
    }

    @Test
    fun `files of other programs are read`() {
        val plain = "P5\n3 2\n255\n".toByteArray() + byteArrayOf(1, 2, 3, 4, 5, 6)
        val a = Pgm.read(ByteArrayInputStream(plain))
        assertEquals(3, a.width)
        assertEquals(2, a.height)
        assertEquals(0L, a.timestampNs)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6), a.data)

        val commented = "P5 # made by hand\n# another comment\n3\t2 # size\n255\n".toByteArray() + byteArrayOf(1, 2, 3, 4, 5, 6)
        val b = Pgm.read(ByteArrayInputStream(commented))
        assertEquals(3, b.width)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6), b.data)
        assertEquals("", Pgm.readLabel(ByteArrayInputStream(commented)))
    }

    @Test
    fun `what is not an 8-bit binary PGM is refused`() {
        fun read(text: String, pixels: Int = 0) = Pgm.read(ByteArrayInputStream(text.toByteArray() + ByteArray(pixels)))
        assertFailsWith<IOException> { read("P2\n2 2\n255\n", 4) }
        assertFailsWith<IOException> { read("P5\n2 2\n65535\n", 8) }
        assertFailsWith<IOException> { read("P5\n0 2\n255\n") }
        assertFailsWith<IOException> { read("P5\ntwo 2\n255\n", 4) }
        assertFailsWith<IOException> { read("P5\n2 2\n255\n", 3) }
        assertFailsWith<IOException> { read("P5\n2") }
        assertFailsWith<IOException> { read("") }
        assertFailsWith<IOException> { read("P5\n100000 100000\n255\n") }
    }
}

package io.github.vasilpahomov.lianamapper.app.data

import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Luma frames as binary PGM files ("P5"): every image viewer opens them, and a test can read them back.
 * The timestamp of the frame and a free label travel in a comment line of the header.
 */
object Pgm {
    /** Does not close [out]. */
    fun write(out: OutputStream, frame: LumaFrame, label: String = "") {
        // a line break would end the comment and corrupt the header
        val cleanLabel = label.replace('\n', ' ').replace('\r', ' ').trim()
        val header = buildString {
            append("P5\n")
            append("# ").append(TIMESTAMP_KEY).append(frame.timestampNs)
            if (cleanLabel.isNotEmpty()) append(' ').append(cleanLabel)
            append('\n')
            append(frame.width).append(' ').append(frame.height).append('\n')
            append("255\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(frame.data)
    }

    /**
     * Reads a file written by [write] or any other 8-bit binary PGM. Does not close [input].
     *
     * @throws IOException when the stream is not such a file
     */
    fun read(input: InputStream): LumaFrame {
        val reader = HeaderReader(input)
        if (reader.token() != "P5") throw IOException("not a binary PGM file")
        val width = reader.number()
        val height = reader.number()
        val maxValue = reader.number()
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS) throw IOException("bad size ${width}x$height")
        if (maxValue !in 1..255) throw IOException("only 8-bit PGM files are supported, the maximum is $maxValue")
        val data = ByteArray(width * height)
        var filled = 0
        while (filled < data.size) {
            val n = input.read(data, filled, data.size - filled)
            if (n < 0) throw EOFException("the image is cut short: $filled of ${data.size} bytes")
            filled += n
        }
        return LumaFrame(width, height, data, reader.timestampNs)
    }

    /** The label [write] stored with a frame; empty when there is none. Does not close [input]. */
    fun readLabel(input: InputStream): String {
        val reader = HeaderReader(input)
        if (reader.token() != "P5") throw IOException("not a binary PGM file")
        repeat(3) { reader.number() }
        return reader.label
    }

    /**
     * The header of a PGM file: tokens separated by white space, with comments from '#' to the end of the line;
     * exactly one white space character follows the last token.
     */
    private class HeaderReader(private val input: InputStream) {
        var timestampNs = 0L
            private set
        var label = ""
            private set

        fun token(): String {
            val text = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) {
                    if (text.isEmpty()) throw EOFException("the header is cut short")
                    return text.toString()
                }
                val ch = c.toChar()
                when {
                    ch == '#' && text.isEmpty() -> comment()
                    ch.isWhitespace() -> if (text.isNotEmpty()) return text.toString()
                    else -> {
                        text.append(ch)
                        if (text.length > MAX_TOKEN) throw IOException("not a PGM header")
                    }
                }
            }
        }

        fun number(): Int = token().toIntOrNull() ?: throw IOException("not a PGM header")

        private fun comment() {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) break
                if (bytes.size() < MAX_COMMENT) bytes.write(c)
            }
            val text = bytes.toString(Charsets.UTF_8.name()).trim()
            if (!text.startsWith(TIMESTAMP_KEY)) return
            val rest = text.substring(TIMESTAMP_KEY.length)
            val end = rest.indexOf(' ').let { if (it < 0) rest.length else it }
            timestampNs = rest.substring(0, end).toLongOrNull() ?: return
            label = rest.substring(end).trim()
        }
    }

    private const val TIMESTAMP_KEY = "t="
    private const val MAX_TOKEN = 16
    private const val MAX_COMMENT = 1024
    private const val MAX_PIXELS = 64L * 1024 * 1024
}

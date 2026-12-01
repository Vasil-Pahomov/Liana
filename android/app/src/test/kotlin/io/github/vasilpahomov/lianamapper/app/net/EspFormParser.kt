package io.github.vasilpahomov.lianamapper.app.net

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * How the web server of a unit reads a multipart/form-data upload: a port, statement by statement, of the
 * request header handling and of `_parseForm()` in ESP8266WebServer (Arduino core 3.1.2, Parsing-impl.h). The
 * WebServer of the ESP32 core 2.0.17 (Parsing.cpp) has the same code. Only the path of a single file part is
 * ported, which is all a map upload is.
 *
 * The parser is strict about the shape of a part: a Content-Disposition line, optionally a Content-Type line
 * followed by exactly one more line (meant to be the empty one), then the data up to "\r\n--boundary".
 */
object EspFormParser {
    class Upload(val name: String, val filename: String, val data: ByteArray)

    /** @return what the upload handler of the firmware would be given; null when the parser gives the request up */
    fun parse(contentTypeHeader: String, body: ByteArray): Upload? {
        // headerValue.substring(headerValue.indexOf('=') + 1), then the quotes removed
        if (!contentTypeHeader.startsWith("multipart/")) return null
        val boundary = contentTypeHeader.substring(contentTypeHeader.indexOf('=') + 1).replace("\"", "")

        val client = ByteArrayInputStream(body)
        fun readStringUntil(terminator: Char): String {
            val text = StringBuilder()
            while (true) {
                val c = client.read()
                if (c < 0 || c == terminator.code) break
                text.append(c.toChar())
            }
            return text.toString()
        }

        var line: String
        var retry = 0
        do {
            line = readStringUntil('\r')
            ++retry
        } while (line.isEmpty() && retry < 3)
        readStringUntil('\n')
        if (line != "--$boundary") return null

        line = readStringUntil('\r')
        readStringUntil('\n')
        if (!(line.length > 19 && line.substring(0, 19).equals("Content-Disposition", ignoreCase = true))) return null
        var nameStart = line.indexOf('=')
        if (nameStart == -1) return null
        var argName = line.substring(nameStart + 2)
        nameStart = argName.indexOf('=')
        // a part without a file name is a plain form field: not what the map upload handler is called for
        if (nameStart == -1) return null
        val argFilename = argName.substring(nameStart + 2, argName.length - 1)
        argName = argName.substring(0, argName.indexOf('"'))

        line = readStringUntil('\r')
        readStringUntil('\n')
        if (line.length > 12 && line.substring(0, 12).equals("Content-Type", ignoreCase = true)) {
            // "skip next line"
            readStringUntil('\r')
            readStringUntil('\n')
        }

        val fastBoundary = "\r\n--$boundary"
        val file = ByteArrayOutputStream()
        var boundaryPtr = 0
        while (true) {
            val ret = client.read()
            if (ret < 0) return null
            val input = ret.toChar()
            if (input == fastBoundary[boundaryPtr]) {
                boundaryPtr++
                if (boundaryPtr == fastBoundary.length) break
            } else {
                for (i in 0 until boundaryPtr) file.write(fastBoundary[i].code)
                if (input == fastBoundary[0]) {
                    boundaryPtr = 1
                } else {
                    file.write(ret)
                    boundaryPtr = 0
                }
            }
        }
        line = readStringUntil('\r')
        readStringUntil('\n')
        // two more dashes: the end of the form; anything else would be a further part
        if (line != "--") return null
        return Upload(argName, argFilename, file.toByteArray())
    }
}

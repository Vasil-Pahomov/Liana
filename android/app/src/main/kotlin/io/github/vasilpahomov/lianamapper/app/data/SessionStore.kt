package io.github.vasilpahomov.lianamapper.app.data

import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.SyncFailedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * What the app keeps on disk, as plain files under [root] (`context.filesDir` in the app):
 *
 * ```
 * units/<unit>/ledmap.bin                         the last map made for the unit
 * units/<unit>/sessions/<session>.json            a mapping session (the text MapCodec.sessionToJson produces)
 * units/<unit>/frames/<session>/station-003/      debug dump: the luma frames of a station,
 *     00-NONE.pgm, 01-ALL.pgm, ...                one PGM file per frame
 * ```
 *
 * Units are named by their host name ("liana-a1b2c3", "demo"); the unit forgets its map when its file system
 * image is rewritten, and the app offers to upload the stored one again. Sessions are saved after every station,
 * because the app is likely to be killed while the user is away in the Wi-Fi settings.
 *
 * Unit and session names may be any non-blank text; in file names every byte outside `A-Z a-z 0-9 - _` is
 * written as %XX. Files are replaced atomically (written to a temporary file, then renamed), so a crash leaves
 * either the old or the new content. Uses java.io and java.nio.file only. All functions are blocking: call them
 * off the main thread. They are safe to call from several threads.
 */
class SessionStore(private val root: File) {

    data class SessionEntry(
        val unit: String,
        val name: String,
        /** when the session was last saved, milliseconds since the epoch */
        val modifiedAtMs: Long,
        /** size of the session text, bytes */
        val sizeBytes: Long,
        /** size of the frame dumps that belong to the session, bytes; 0 when there are none */
        val dumpBytes: Long,
    )

    // ---- sessions ----

    /** Saves (or replaces) a session of [unit]. */
    @Synchronized
    @Throws(IOException::class)
    fun saveSession(unit: String, name: String, text: String) {
        writeAtomically(sessionFile(unit, name)) { it.write(text.toByteArray(Charsets.UTF_8)) }
    }

    /** The text of a session; null when there is no such session. */
    @Synchronized
    @Throws(IOException::class)
    fun loadSession(unit: String, name: String): String? {
        val file = sessionFile(unit, name)
        return if (file.isFile) file.readText(Charsets.UTF_8) else null
    }

    /** The stored sessions of [unit], or of every unit when it is null; the most recently saved first. */
    @Synchronized
    fun listSessions(unit: String? = null): List<SessionEntry> {
        val units = if (unit != null) listOf(unit) else units()
        val entries = ArrayList<SessionEntry>()
        for (u in units) {
            val files = File(unitDir(u), SESSIONS).listFiles() ?: continue
            for (file in files) {
                if (!file.isFile || !file.name.endsWith(SESSION_SUFFIX)) continue
                val name = decodeName(file.name.removeSuffix(SESSION_SUFFIX)) ?: continue
                entries += SessionEntry(u, name, file.lastModified(), file.length(), sizeOf(dumpDir(u, name)))
            }
        }
        return entries.sortedWith(compareByDescending<SessionEntry> { it.modifiedAtMs }.thenBy { it.unit }.thenBy { it.name })
    }

    /** Deletes a session and its frame dumps. @return false when there was no such session */
    @Synchronized
    fun deleteSession(unit: String, name: String): Boolean {
        dumpDir(unit, name).deleteRecursively()
        return sessionFile(unit, name).delete()
    }

    /** The units something is stored for, sorted. */
    @Synchronized
    fun units(): List<String> =
        File(root, UNITS).listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { decodeName(it.name) }.sorted()

    // ---- the map of a unit ----

    /** Keeps [lmap] (the bytes of ledmap.bin) as the map of [unit], replacing the previous one. */
    @Synchronized
    @Throws(IOException::class)
    fun saveMap(unit: String, lmap: ByteArray) {
        writeAtomically(mapFile(unit)) { it.write(lmap) }
    }

    /** The last map saved for [unit]; null when there is none. */
    @Synchronized
    @Throws(IOException::class)
    fun loadMap(unit: String): ByteArray? {
        val file = mapFile(unit)
        return if (file.isFile) file.readBytes() else null
    }

    /** When the map of [unit] was saved, milliseconds since the epoch; null when there is none. */
    @Synchronized
    fun mapSavedAtMs(unit: String): Long? = mapFile(unit).takeIf { it.isFile }?.lastModified()

    @Synchronized
    fun deleteMap(unit: String): Boolean = mapFile(unit).delete()

    // ---- debug dumps of the frames of a station ----

    /**
     * Writes one frame of a station as a PGM file. A station of 25 frames of 1600 x 1200 takes 48 MB, so this is
     * for a debug switch, not for every capture.
     *
     * @param index position of the frame in the station, 0-based; a frame written again replaces the earlier one
     * @param label goes into the file name and the header: the role of the pattern ("ALL", "BIT_ON-3"), "retry", ...
     */
    @Synchronized
    @Throws(IOException::class)
    fun dumpFrame(unit: String, session: String, stationId: Int, index: Int, frame: LumaFrame, label: String = ""): File {
        require(stationId >= 0 && index >= 0) { "station $stationId, frame $index" }
        val dir = stationDir(unit, session, stationId)
        // the label is part of the name: an older file of the same index would otherwise stay beside the new one
        dir.listFiles().orEmpty().filter { frameIndexOf(it.name) == index }.forEach { it.delete() }
        val safeLabel = label.filter { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }.take(MAX_LABEL)
        // not String.format: its digits depend on the locale
        val name = index.toString().padStart(2, '0') + (if (safeLabel.isEmpty()) "" else "-$safeLabel") + FRAME_SUFFIX
        val file = File(dir, name)
        writeAtomically(file) { out ->
            val buffered = BufferedOutputStream(out, IO_BUFFER)
            Pgm.write(buffered, frame, label)
            buffered.flush()
        }
        return file
    }

    /** Writes the frames of a station, replacing an earlier dump of it. [labels] may be shorter than [frames]. */
    @Synchronized
    @Throws(IOException::class)
    fun dumpFrames(unit: String, session: String, stationId: Int, frames: List<LumaFrame>, labels: List<String> = emptyList()) {
        stationDir(unit, session, stationId).deleteRecursively()
        frames.forEachIndexed { index, frame -> dumpFrame(unit, session, stationId, index, frame, labels.getOrElse(index) { "" }) }
    }

    /** The stations of a session that have a dump, ascending. */
    @Synchronized
    fun dumpedStations(unit: String, session: String): List<Int> =
        dumpDir(unit, session).listFiles().orEmpty()
            .filter { it.isDirectory }
            .mapNotNull { stationIdOf(it.name) }
            .sorted()

    /** The dumped frames of a station in the order of their indices; empty when there is no dump. */
    @Synchronized
    @Throws(IOException::class)
    fun loadDump(unit: String, session: String, stationId: Int): List<LumaFrame> =
        frameFiles(stationDir(unit, session, stationId)).map { file ->
            BufferedInputStream(FileInputStream(file), IO_BUFFER).use { Pgm.read(it) }
        }

    /** Deletes the dumps of a session (of one station, when [stationId] is given); the session itself stays. */
    @Synchronized
    fun deleteDumps(unit: String, session: String, stationId: Int? = null) {
        val dir = if (stationId != null) stationDir(unit, session, stationId) else dumpDir(unit, session)
        dir.deleteRecursively()
    }

    /** Bytes taken by the frame dumps of a session. */
    @Synchronized
    fun dumpBytes(unit: String, session: String): Long = sizeOf(dumpDir(unit, session))

    // ---- export ----

    /**
     * Writes a zip archive with everything known about a session to [out], for a bug report:
     * `session.json`, `ledmap.bin` (the stored map of the unit, when there is one) and the frame dumps as
     * `frames/station-003/00-NONE.pgm`. [out] is flushed but not closed: it belongs to the caller (the stream of
     * a document created with ActivityResultContracts.CreateDocument, for one).
     *
     * @throws FileNotFoundException when there is no such session
     */
    @Synchronized
    @Throws(IOException::class)
    fun exportSession(unit: String, session: String, out: OutputStream) {
        val sessionFile = sessionFile(unit, session)
        if (!sessionFile.isFile) throw FileNotFoundException("no session \"$session\" of \"$unit\"")
        val zip = ZipOutputStream(BufferedOutputStream(out, IO_BUFFER))
        zip.addFile(ZIP_SESSION, sessionFile)
        mapFile(unit).takeIf { it.isFile }?.let { zip.addFile(ZIP_MAP, it) }
        for (stationId in dumpedStations(unit, session)) {
            val dir = stationDir(unit, session, stationId)
            for (frame in frameFiles(dir)) zip.addFile("$ZIP_FRAMES/${dir.name}/${frame.name}", frame)
        }
        // finish, not close: the archive is complete, the stream stays open
        zip.finish()
        zip.flush()
    }

    // ---- files ----

    private fun unitDir(unit: String) = File(File(root, UNITS), encodeName(unit))

    private fun sessionFile(unit: String, name: String) =
        File(File(unitDir(unit), SESSIONS), encodeName(name) + SESSION_SUFFIX)

    private fun mapFile(unit: String) = File(unitDir(unit), MAP_FILE)

    private fun dumpDir(unit: String, session: String) = File(File(unitDir(unit), FRAMES), encodeName(session))

    private fun stationDir(unit: String, session: String, stationId: Int) =
        File(dumpDir(unit, session), STATION_PREFIX + stationId.toString().padStart(3, '0'))

    private fun stationIdOf(dirName: String): Int? =
        if (dirName.startsWith(STATION_PREFIX)) dirName.removePrefix(STATION_PREFIX).toIntOrNull() else null

    private fun frameIndexOf(fileName: String): Int? =
        if (fileName.endsWith(FRAME_SUFFIX)) fileName.takeWhile { it.isDigit() }.toIntOrNull() else null

    private fun frameFiles(stationDir: File): List<File> =
        stationDir.listFiles().orEmpty()
            .filter { it.isFile && frameIndexOf(it.name) != null }
            .sortedWith(compareBy<File> { frameIndexOf(it.name) }.thenBy { it.name })

    private fun sizeOf(dir: File): Long = if (dir.exists()) dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L

    private fun ZipOutputStream.addFile(entryName: String, file: File) {
        val entry = ZipEntry(entryName)
        entry.time = file.lastModified()
        putNextEntry(entry)
        FileInputStream(file).use { it.copyTo(this, IO_BUFFER) }
        closeEntry()
    }

    /** Writes to a temporary file beside [target] and renames it over [target] when [write] has returned. */
    internal fun writeAtomically(target: File, write: (OutputStream) -> Unit) {
        val dir = target.parentFile ?: throw IOException("no directory for $target")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("cannot create $dir")
        val temporary = File(dir, target.name + TEMP_SUFFIX)
        try {
            FileOutputStream(temporary).use { out ->
                write(out)
                out.flush()
                try {
                    // on the disk before the rename, or a power cut could leave the new name with no content
                    out.fd.sync()
                } catch (e: SyncFailedException) {
                    // a file system that cannot sync: the rename is still atomic for a crash of the app
                }
            }
            try {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }

    companion object {
        private const val UNITS = "units"
        private const val SESSIONS = "sessions"
        private const val FRAMES = "frames"
        private const val MAP_FILE = "ledmap.bin"
        private const val SESSION_SUFFIX = ".json"
        private const val FRAME_SUFFIX = ".pgm"
        private const val TEMP_SUFFIX = ".tmp"
        private const val STATION_PREFIX = "station-"
        private const val ZIP_SESSION = "session.json"
        private const val ZIP_MAP = "ledmap.bin"
        private const val ZIP_FRAMES = "frames"
        private const val MAX_LABEL = 24
        private const val IO_BUFFER = 64 * 1024

        /** File names are limited to 255 bytes; the suffixes need a few of them. */
        private const val MAX_ENCODED_NAME = 200
        private const val HEX = "0123456789ABCDEF"

        /**
         * A unit or session name as a file name: bytes of its UTF-8 form outside `A-Z a-z 0-9 - _` become %XX,
         * so that no name can leave its directory or collide with another one.
         *
         * @throws IllegalArgumentException when the name is blank or too long for a file name
         */
        fun encodeName(name: String): String {
            require(name.isNotBlank()) { "an empty name" }
            val encoded = StringBuilder()
            for (byte in name.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xFF
                val plain = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code ||
                    c == '-'.code || c == '_'.code
                if (plain) encoded.append(c.toChar()) else encoded.append('%').append(HEX[c shr 4]).append(HEX[c and 15])
            }
            require(encoded.length <= MAX_ENCODED_NAME) { "the name \"$name\" is too long" }
            return encoded.toString()
        }

        /** The inverse of [encodeName]; null for a file name that [encodeName] cannot have produced. */
        fun decodeName(fileName: String): String? {
            val bytes = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < fileName.length) {
                val ch = fileName[i]
                if (ch == '%') {
                    if (i + 2 >= fileName.length) return null
                    val value = fileName.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
                    bytes.write(value)
                    i += 3
                } else {
                    val plain = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_'
                    if (!plain) return null
                    bytes.write(ch.code)
                    i++
                }
            }
            if (bytes.size() == 0) return null
            val name = String(bytes.toByteArray(), Charsets.UTF_8)
            // only what encodes back to the same file name: malformed UTF-8 and lower-case hex are not ours
            return name.takeIf { it.isNotBlank() && runCatching { encodeName(it) }.getOrNull() == fileName }
        }
    }
}

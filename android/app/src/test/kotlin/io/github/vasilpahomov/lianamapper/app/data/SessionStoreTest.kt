package io.github.vasilpahomov.lianamapper.app.data

import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionStoreTest {
    private val root: File = Files.createTempDirectory("liana-store").toFile()
    private val store = SessionStore(root)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun frame(width: Int, height: Int, seed: Int, timestampNs: Long = 0L) =
        LumaFrame(width, height, ByteArray(width * height) { (it * 31 + seed).toByte() }, timestampNs)

    private fun allFiles(): List<String> =
        root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.sorted().toList()

    // ---- sessions ----

    @Test
    fun `a session is saved, loaded, replaced and deleted`() {
        assertNull(store.loadSession("liana-a1b2c3", "tree"))
        store.saveSession("liana-a1b2c3", "tree", """{"stations":1}""")
        assertEquals("""{"stations":1}""", store.loadSession("liana-a1b2c3", "tree"))

        // after the next station
        store.saveSession("liana-a1b2c3", "tree", """{"stations":2, "note":"ёлка"}""")
        assertEquals("""{"stations":2, "note":"ёлка"}""", store.loadSession("liana-a1b2c3", "tree"))
        assertEquals(listOf("units/liana-a1b2c3/sessions/tree.json"), allFiles(), "no temporary file is left behind")

        assertTrue(store.deleteSession("liana-a1b2c3", "tree"))
        assertNull(store.loadSession("liana-a1b2c3", "tree"))
        assertFalse(store.deleteSession("liana-a1b2c3", "tree"))
    }

    @Test
    fun `sessions are listed with their date and size, the newest first`() {
        assertEquals(emptyList(), store.listSessions())
        store.saveSession("liana-a1b2c3", "first", "1234567890")
        store.saveSession("liana-a1b2c3", "second", "12345")
        store.saveSession("demo", "try", "xyz")
        // file times have a coarse resolution: set them apart by hand
        val now = System.currentTimeMillis() / 1000 * 1000
        File(root, "units/liana-a1b2c3/sessions/first.json").setLastModified(now - 60_000)
        File(root, "units/liana-a1b2c3/sessions/second.json").setLastModified(now - 10_000)
        File(root, "units/demo/sessions/try.json").setLastModified(now - 30_000)

        val all = store.listSessions()
        assertEquals(listOf("second", "try", "first"), all.map { it.name })
        assertEquals(listOf("liana-a1b2c3", "demo", "liana-a1b2c3"), all.map { it.unit })
        assertEquals(listOf(5L, 3L, 10L), all.map { it.sizeBytes })
        assertEquals(listOf(now - 10_000, now - 30_000, now - 60_000), all.map { it.modifiedAtMs })
        assertTrue(all.all { it.dumpBytes == 0L })

        assertEquals(listOf("second", "first"), store.listSessions("liana-a1b2c3").map { it.name })
        assertEquals(emptyList(), store.listSessions("liana-ffffff"))
        assertEquals(listOf("demo", "liana-a1b2c3"), store.units())
    }

    @Test
    fun `names may be any text and cannot leave their directory`() {
        val names = listOf("Ёлка 2026", "a/b", "..", ".", "name.with.dots", "tab\tand\nline", "100%", "  padded ")
        for (name in names) store.saveSession("liana-a1b2c3", name, "text of $name")
        for (name in names) assertEquals("text of $name", store.loadSession("liana-a1b2c3", name), name)
        assertEquals(names.sorted(), store.listSessions("liana-a1b2c3").map { it.name }.sorted())
        // everything is where it belongs, under names made of harmless characters
        for (path in allFiles()) {
            assertTrue(path.startsWith("units/liana-a1b2c3/sessions/"), path)
            assertTrue(path.substringAfterLast('/').matches(Regex("[A-Za-z0-9_%-]+\\.json")), path)
        }
        // the same goes for unit names
        store.saveSession("../../evil", "s", "x")
        assertEquals("x", store.loadSession("../../evil", "s"))
        assertTrue(allFiles().all { it.startsWith("units/") })
        assertTrue("../../evil" in store.units())
    }

    @Test
    fun `file names are encoded reversibly`() {
        assertEquals("liana-a1b2c3", SessionStore.encodeName("liana-a1b2c3"))
        assertEquals("a%20b%2Fc%2E", SessionStore.encodeName("a b/c."))
        assertEquals("%D0%81", SessionStore.encodeName("Ё"))
        for (name in listOf("liana-a1b2c3", "a b/c.", "Ёлка", "%41", "x_y-z")) {
            assertEquals(name, SessionStore.decodeName(SessionStore.encodeName(name)))
        }
        // not produced by encodeName: left alone when listing
        for (foreign in listOf("", "a.b", "%4", "%zz", "%d0%81", "%FF", "a b")) {
            assertNull(SessionStore.decodeName(foreign), foreign)
        }
        assertFailsWith<IllegalArgumentException> { SessionStore.encodeName("") }
        assertFailsWith<IllegalArgumentException> { SessionStore.encodeName("   ") }
        assertFailsWith<IllegalArgumentException> { SessionStore.encodeName("x".repeat(300)) }
    }

    @Test
    fun `files that are not sessions are not listed`() {
        store.saveSession("demo", "real", "x")
        val dir = File(root, "units/demo/sessions")
        File(dir, "real.json.tmp").writeText("half written")
        File(dir, "notes.txt").writeText("x")
        File(dir, "bad name.json").writeText("x")
        assertEquals(listOf("real"), store.listSessions().map { it.name })
    }

    @Test
    fun `a failed write leaves the old content`() {
        store.saveSession("demo", "s", "old")
        val file = File(root, "units/demo/sessions/s.json")
        // the writer dies half way: only the temporary file is affected
        val failure = assertFailsWith<IOException> {
            store.writeAtomically(file) { out: OutputStream ->
                out.write("ne".toByteArray())
                throw IOException("disk full")
            }
        }
        assertEquals("disk full", failure.message)
        assertEquals("old", store.loadSession("demo", "s"))
        assertEquals(listOf("units/demo/sessions/s.json"), allFiles())
    }

    // ---- the map ----

    @Test
    fun `the last map of a unit is kept`() {
        assertNull(store.loadMap("liana-a1b2c3"))
        assertNull(store.mapSavedAtMs("liana-a1b2c3"))
        val first = ByteArray(16 + 8 * 2) { it.toByte() }
        val second = ByteArray(16 + 8 * 3) { (200 - it).toByte() }
        store.saveMap("liana-a1b2c3", first)
        assertContentEquals(first, store.loadMap("liana-a1b2c3"))
        store.saveMap("liana-a1b2c3", second)
        assertContentEquals(second, store.loadMap("liana-a1b2c3"))
        assertNotNull(store.mapSavedAtMs("liana-a1b2c3"))
        // maps are per unit
        assertNull(store.loadMap("liana-ffffff"))
        assertEquals(listOf("units/liana-a1b2c3/ledmap.bin"), allFiles())
        assertEquals(listOf("liana-a1b2c3"), store.units())

        assertTrue(store.deleteMap("liana-a1b2c3"))
        assertNull(store.loadMap("liana-a1b2c3"))
        assertFalse(store.deleteMap("liana-a1b2c3"))
    }

    // ---- frame dumps ----

    @Test
    fun `the frames of a station are dumped as PGM files and read back`() {
        val frames = List(4) { frame(8, 6, seed = it, timestampNs = 1000L + it) }
        store.dumpFrames("demo", "tree", 3, frames, listOf("NONE", "ALL", "BIT_ON-7"))
        assertEquals(
            listOf(
                "units/demo/frames/tree/station-003/00-NONE.pgm",
                "units/demo/frames/tree/station-003/01-ALL.pgm",
                "units/demo/frames/tree/station-003/02-BIT_ON-7.pgm",
                "units/demo/frames/tree/station-003/03.pgm",
            ),
            allFiles(),
        )
        // a real PGM file: the header, then the pixels
        val bytes = File(root, "units/demo/frames/tree/station-003/01-ALL.pgm").readBytes()
        val header = "P5\n# t=1001 ALL\n8 6\n255\n".toByteArray()
        assertContentEquals(header + frames[1].data, bytes)

        val loaded = store.loadDump("demo", "tree", 3)
        assertEquals(4, loaded.size)
        for ((i, frame) in loaded.withIndex()) {
            assertEquals(8, frame.width)
            assertEquals(6, frame.height)
            assertEquals(1000L + i, frame.timestampNs)
            assertContentEquals(frames[i].data, frame.data)
        }
        assertEquals(listOf(3), store.dumpedStations("demo", "tree"))
        assertEquals(emptyList(), store.loadDump("demo", "tree", 4))
        assertEquals(emptyList(), store.dumpedStations("demo", "other"))
    }

    @Test
    fun `frames can be dumped one by one, a frame taken again replaces the earlier one`() {
        store.dumpFrame("demo", "tree", 0, 0, frame(4, 4, 1), "NONE")
        store.dumpFrame("demo", "tree", 0, 1, frame(4, 4, 2), "ALL")
        // the frame was stale: the decoder asked for another one
        val again = frame(4, 4, 3)
        store.dumpFrame("demo", "tree", 0, 1, again, "ALL retry / 2")
        store.dumpFrame("demo", "tree", 12, 0, frame(4, 4, 4))
        val loaded = store.loadDump("demo", "tree", 0)
        assertEquals(2, loaded.size)
        assertContentEquals(again.data, loaded[1].data)
        assertEquals(listOf(0, 12), store.dumpedStations("demo", "tree"))
        assertTrue("units/demo/frames/tree/station-000/01-ALLretry2.pgm" in allFiles(), allFiles().toString())

        // more than a hundred frames still come back in order
        for (i in 0 until 120) store.dumpFrame("demo", "long", 1, i, frame(2, 2, i, timestampNs = i.toLong()))
        assertEquals((0 until 120).map { it.toLong() }, store.loadDump("demo", "long", 1).map { it.timestampNs })
    }

    @Test
    fun `dumps are counted with their session and go when it goes`() {
        store.saveSession("demo", "tree", "{}")
        store.dumpFrames("demo", "tree", 0, List(3) { frame(10, 10, it) })
        store.dumpFrames("demo", "tree", 1, List(2) { frame(10, 10, it) })
        val size = store.dumpBytes("demo", "tree")
        assertTrue(size > 5 * 100, "size $size")
        assertEquals(size, store.listSessions().single().dumpBytes)

        store.deleteDumps("demo", "tree", stationId = 1)
        assertEquals(listOf(0), store.dumpedStations("demo", "tree"))
        store.deleteDumps("demo", "tree")
        assertEquals(0L, store.dumpBytes("demo", "tree"))
        assertEquals("{}", store.loadSession("demo", "tree"))

        store.dumpFrames("demo", "tree", 0, List(1) { frame(10, 10, it) })
        store.deleteSession("demo", "tree")
        assertEquals(emptyList(), allFiles())
    }

    // ---- export ----

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
            }
        }
        return entries
    }

    @Test
    fun `a session is exported with the map and the dumps as a zip archive`() {
        val lmap = ByteArray(32) { it.toByte() }
        store.saveSession("liana-a1b2c3", "Ёлка", """{"name":"Ёлка"}""")
        store.saveMap("liana-a1b2c3", lmap)
        val frames = List(2) { frame(16, 12, it, timestampNs = 5L + it) }
        store.dumpFrames("liana-a1b2c3", "Ёлка", 0, frames, listOf("NONE", "ALL"))
        store.dumpFrames("liana-a1b2c3", "Ёлка", 2, frames.take(1))
        // what belongs to other sessions stays out
        store.saveSession("liana-a1b2c3", "other", "{}")
        store.dumpFrames("liana-a1b2c3", "other", 0, frames)

        var closed = false
        val out = object : ByteArrayOutputStream() {
            override fun close() {
                closed = true
            }
        }
        store.exportSession("liana-a1b2c3", "Ёлка", out)
        assertFalse(closed, "the stream belongs to the caller")

        val entries = unzip(out.toByteArray())
        assertEquals(
            listOf(
                "session.json",
                "ledmap.bin",
                "frames/station-000/00-NONE.pgm",
                "frames/station-000/01-ALL.pgm",
                "frames/station-002/00.pgm",
            ),
            entries.keys.toList(),
        )
        assertEquals("""{"name":"Ёлка"}""", String(entries.getValue("session.json"), Charsets.UTF_8))
        assertContentEquals(lmap, entries.getValue("ledmap.bin"))
        val frame = Pgm.read(ByteArrayInputStream(entries.getValue("frames/station-000/01-ALL.pgm")))
        assertContentEquals(frames[1].data, frame.data)
        assertEquals(6L, frame.timestampNs)
    }

    @Test
    fun `a session without a map or dumps exports as its text alone`() {
        store.saveSession("demo", "s", "{}")
        val out = ByteArrayOutputStream()
        store.exportSession("demo", "s", out)
        assertEquals(listOf("session.json"), unzip(out.toByteArray()).keys.toList())
        assertFailsWith<FileNotFoundException> { store.exportSession("demo", "missing", ByteArrayOutputStream()) }
    }
}

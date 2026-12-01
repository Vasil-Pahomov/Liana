package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.app.data.SessionStore
import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionLibraryTest {
    private val root: File = Files.createTempDirectory("liana-library").toFile()
    private val library = SessionLibrary(SessionStore(root), AppGraph.codec)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun session(unit: String, name: String, ledCount: Int, stations: Int, withModel: Boolean = false, createdAtMs: Long = 1_000L): MappingSession {
        val captures = List(stations) { id ->
            StationCapture(id, List(5) { LedObservation(it, 10.0 * it, 20.0 + id, 0.5) }, Vec3(0.0, -1.0, 0.0))
        }
        val model = if (!withModel) null else Reconstruction(
            ledCount = ledCount,
            leds = List(ledCount) { i -> if (i < 3) LedPoint(i, null, LedStatus.UNKNOWN) else LedPoint(i, Vec3(0.1, 0.2, 0.3), LedStatus.TWO_VIEWS) },
            stations = emptyList(),
            axis = null,
            stats = ReconStats(ledCount = ledCount, twoViews = ledCount - 3, unknown = 3),
            guidance = Guidance(listOf(Advice(AdviceKind.COMPLETE)), complete = true),
        )
        return MappingSession(name, createdAtMs, unit, ledCount, CameraIntrinsics.centered(960, 720, 750.0), captures, model)
    }

    @Test
    fun `saved sessions are listed with a summary of their content`() {
        assertEquals(emptyList(), library.list())
        library.save(session("liana-a1b2c3", "2026-12-01 20:00:00", 150, 3, createdAtMs = 1_764_619_200_000L))
        library.save(session("demo", "2026-12-01 21:00:00", 150, 8, withModel = true))
        val all = library.list()
        assertEquals(2, all.size)
        val tree = all.single { it.unit == "liana-a1b2c3" }
        assertEquals("2026-12-01 20:00:00", tree.name)
        assertEquals(150, tree.ledCount)
        assertEquals(3, tree.stations)
        assertEquals(1_764_619_200_000L, tree.createdAtMs)
        assertNull(tree.placed)
        assertNull(tree.complete)
        assertTrue(tree.readable)
        assertTrue(tree.sizeBytes > 0)
        val demo = all.single { it.unit == "demo" }
        assertEquals(8, demo.stations)
        assertEquals(147, demo.placed)
        assertEquals(true, demo.complete)
        assertEquals(listOf(demo), library.list("demo"))
        assertEquals(setOf("2026-12-01 21:00:00"), library.names("demo"))
    }

    @Test
    fun `a session comes back as it was saved`() {
        val saved = session("liana-a1b2c3", "tree", 60, 2, withModel = true)
        library.save(saved)
        val loaded = assertNotNull(library.load("liana-a1b2c3", "tree"))
        assertEquals(saved.stations, loaded.stations)
        assertEquals(saved.intrinsics, loaded.intrinsics)
        assertEquals(saved.reconstruction!!.leds, loaded.reconstruction!!.leds)
        assertNull(library.load("liana-a1b2c3", "other"))
        assertEquals(AppGraph.codec.sessionToJson(saved), library.text("liana-a1b2c3", "tree"))
    }

    @Test
    fun `the session to continue is the latest of the unit with the same LED count`() {
        library.save(session("liana-a1b2c3", "old", 150, 2))
        Thread.sleep(20)
        library.save(session("liana-a1b2c3", "other garland", 300, 4))
        Thread.sleep(20)
        library.save(session("liana-ffffff", "elsewhere", 150, 4))
        // a file's time stamp may be coarse: make the order unambiguous
        File(root, "units/liana-a1b2c3/sessions/old.json").setLastModified(1_000_000L)
        File(root, "units/liana-a1b2c3/sessions/other%20garland.json").setLastModified(2_000_000L)
        assertEquals("old", library.latestToContinue("liana-a1b2c3", 150)?.name)
        assertEquals("other garland", library.latestToContinue("liana-a1b2c3", 300)?.name)
        assertNull(library.latestToContinue("liana-a1b2c3", 200))
        library.save(session("liana-a1b2c3", "empty", 150, 0))
        File(root, "units/liana-a1b2c3/sessions/empty.json").setLastModified(3_000_000L)
        assertEquals("old", library.latestToContinue("liana-a1b2c3", 150)?.name, "a session without stations is not worth continuing")
    }

    @Test
    fun `a file that is not a session is listed as unreadable and can be deleted`() {
        SessionStore(root).saveSession("demo", "broken", "{\"format\":")
        val broken = library.list().single()
        assertFalse(broken.readable)
        assertEquals("broken", broken.name)
        assertNull(library.latestToContinue("demo", 0))
        assertTrue(library.delete("demo", "broken"))
        assertEquals(emptyList(), library.list())
    }

    @Test
    fun `the summary follows a session saved again`() {
        library.save(session("demo", "s", 150, 1))
        assertEquals(1, library.list().single().stations)
        library.save(session("demo", "s", 150, 2))
        File(root, "units/demo/sessions/s.json").setLastModified(5_000_000L)
        assertEquals(2, library.list().single().stations)
    }

    @Test
    fun `a stored session is exported as a zip with its map`() {
        library.save(session("demo", "s", 150, 2))
        library.saveMap("demo", byteArrayOf(1, 2, 3))
        val out = ByteArrayOutputStream()
        library.exportZip("demo", "s", out)
        val names = ArrayList<String>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) names += (zip.nextEntry ?: break).name
        }
        assertTrue("session.json" in names, "$names")
        assertTrue("ledmap.bin" in names, "$names")
    }

    @Test
    fun `the copy of a unit's map is kept per unit, to be put back`() {
        assertNull(library.loadMap("liana-a1b2c3"))
        val lmap = byteArrayOf(0x4C, 0x4D, 0x41, 0x50, 1, 2, 3)
        library.saveMap("liana-a1b2c3", lmap)
        assertTrue(lmap.contentEquals(library.loadMap("liana-a1b2c3")))
        assertNull(library.loadMap("liana-ffffff"))
    }
}

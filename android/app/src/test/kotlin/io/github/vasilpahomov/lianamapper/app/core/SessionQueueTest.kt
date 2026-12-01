package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.app.data.SessionStore
import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SessionQueueTest {
    private val root: File = Files.createTempDirectory("liana-queue").toFile()
    private val library = SessionLibrary(SessionStore(root), AppGraph.codec)
    private val problems = ArrayList<MapperProblem>()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    // Not in backgroundScope: advanceUntilIdle leaves the background work alone. A scope of its own on the test
    // scheduler, which the test does not wait for: the queue's loop only ends with close().
    private fun TestScope.queue() =
        SessionQueue(library, CoroutineScope(StandardTestDispatcher(testScheduler))) { problems += it }

    private fun session(unit: String, name: String, stations: Int = 2) = MappingSession(
        name, 1_000L, unit, 150, CameraIntrinsics.centered(960, 720, 750.0),
        List(stations) { id -> StationCapture(id, List(5) { LedObservation(it, 10.0 * it, 20.0 + id, 0.5) }, Vec3(0.0, -1.0, 0.0)) },
        null,
    )

    private fun names(q: SessionQueue) = q.sessions.value.map { it.unit + "/" + it.name }.toSet()

    @Test
    fun `a listing asked for after a delete does not bring the session back`() = runTest {
        library.save(session("demo", "a"))
        library.save(session("demo", "b"))
        val q = queue()
        q.refresh()
        advanceUntilIdle()
        assertEquals(setOf("demo/a", "demo/b"), names(q))

        q.delete("demo", "a")
        // gone from the list at once, before the file is
        assertEquals(setOf("demo/b"), names(q))
        q.refresh()
        advanceUntilIdle()
        assertEquals(setOf("demo/b"), names(q))
        assertNull(library.load("demo", "a"))
        assertTrue(problems.isEmpty())
    }

    @Test
    fun `a listing asked for after a save shows it with its last content`() = runTest {
        val q = queue()
        q.save(session("liana-a1b2c3", "s", stations = 1))
        q.save(session("liana-a1b2c3", "s", stations = 3))
        q.refresh()
        advanceUntilIdle()
        assertEquals(3, q.sessions.value.single().stations)
    }

    @Test
    fun `what is queued before close is still carried out, nothing after it`() = runTest {
        val q = queue()
        q.save(session("demo", "kept"))
        q.close()
        q.save(session("demo", "late"))
        advanceUntilIdle()
        assertEquals(setOf("kept"), library.names("demo"))
    }

    @Test
    fun `a save the store refuses is reported, and the queue goes on`() = runTest {
        val q = queue()
        // the store takes names up to 200 characters once encoded
        q.save(session("demo", "x".repeat(300)))
        q.save(session("demo", "next"))
        advanceUntilIdle()
        assertEquals(MapperError.STORAGE, problems.single().error)
        assertEquals(setOf("next"), library.names("demo"))
    }
}

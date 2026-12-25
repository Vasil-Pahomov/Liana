package io.github.vasilpahomov.lianamapper.app.camera

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class FrameHandoffTest {
    private val width = 4
    private val height = 3

    /** Offers a frame whose pixels all have the value [fill]; counts the copies in [copies]. */
    private fun FrameHandoff.frame(timestampNs: Long, fill: Byte = 1, copies: IntArray = IntArray(1)): Boolean =
        offer(timestampNs, width, height) { dst ->
            copies[0]++
            dst.fill(fill)
        }

    /**
     * A consumer that is waiting by the time this returns. Under a job of its own: a consumer that fails is
     * checked through await(), and must not fail the whole test scope.
     */
    private fun TestScope.waiting(handoff: FrameHandoff, afterNs: Long) =
        async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { handoff.frameAfter(afterNs) }

    private fun open() = FrameHandoff(poolSize = 2)

    @Test
    fun `nothing is copied while nobody waits`() = runTest {
        val handoff = open()
        val copies = IntArray(1)
        assertFalse(handoff.frame(100, copies = copies))
        assertEquals(0, copies[0])
    }

    @Test
    fun `the first frame later than the time asked for is delivered`() = runTest {
        val handoff = open()
        val copies = IntArray(1)
        val consumer = waiting(handoff, afterNs = 1000)
        // exposed before the pattern was on: not wanted, and not copied
        assertFalse(handoff.frame(900, copies = copies))
        assertFalse(handoff.frame(1000, copies = copies))
        assertEquals(0, copies[0])
        assertTrue(handoff.frame(1033, fill = 7, copies = copies))
        runCurrent()
        val frame = consumer.await()
        assertEquals(1033, frame.timestampNs)
        assertEquals(width, frame.width)
        assertEquals(height, frame.height)
        assertContentEquals(ByteArray(width * height) { 7 }, frame.data)
        assertEquals(1, copies[0])
        // delivered once: the next consumer gets a later frame
        assertFalse(handoff.frame(1066, copies = copies))
    }

    @Test
    fun `a frame delivered before the call is not returned again`() = runTest {
        val handoff = open()
        val first = waiting(handoff, afterNs = 0)
        handoff.frame(500)
        runCurrent()
        assertEquals(500, first.await().timestampNs)
        // asked again with an older time: still only what comes from now on
        val second = waiting(handoff, afterNs = 0)
        runCurrent()
        assertFalse(second.isCompleted)
        handoff.frame(533)
        runCurrent()
        assertEquals(533, second.await().timestampNs)
    }

    @Test
    fun `recycled buffers are used again, never shared`() = runTest {
        val handoff = open()
        val a = waiting(handoff, 0).also { handoff.frame(1) }.await()
        val b = waiting(handoff, 0).also { handoff.frame(2) }.await()
        assertNotSame(a.data, b.data)
        handoff.recycle(a)
        // given back twice by mistake: it must not go to two frames
        handoff.recycle(a)
        val c = waiting(handoff, 0).also { handoff.frame(3) }.await()
        assertSame(a.data, c.data)
        val d = waiting(handoff, 0).also { handoff.frame(4) }.await()
        assertNotSame(a.data, d.data)
    }

    @Test
    fun `a buffer of another size is not used`() = runTest {
        val handoff = open()
        val small = waiting(handoff, 0).also { handoff.frame(1) }.await()
        handoff.recycle(small)
        val other = waiting(handoff, 0)
        handoff.offer(2, 8, 6) { it.fill(3) }
        val big = other.await()
        assertEquals(48, big.data.size)
        assertNotSame(small.data, big.data)
    }

    @Test
    fun `frames from before a change of the settings are held back`() = runTest {
        val handoff = open()
        handoff.notBefore(2000)
        val consumer = waiting(handoff, afterNs = 1000)
        assertFalse(handoff.frame(1500))
        assertTrue(handoff.frame(2000))
        assertEquals(2000, consumer.await().timestampNs)

        // the floor only rises; clearFloor drops it
        handoff.notBefore(1000)
        val next = waiting(handoff, afterNs = 0)
        assertFalse(handoff.frame(1999))
        handoff.clearFloor()
        assertTrue(handoff.frame(1999))
        assertEquals(1999, next.await().timestampNs)
    }

    @Test
    fun `nothing is handed out while the camera settles again`() = runTest {
        val handoff = open()
        val copies = IntArray(1)
        val consumer = waiting(handoff, afterNs = 100)
        // the camera came back after another app had it: exposure and white balance are found anew
        handoff.hold()
        assertFalse(handoff.frame(200, copies = copies))
        assertFalse(handoff.frame(233, copies = copies))
        assertEquals(0, copies[0])
        // the settings are held again; the frames from before the capture result that confirmed it stay out
        handoff.notBefore(300)
        handoff.release()
        assertFalse(handoff.frame(266, copies = copies))
        assertTrue(handoff.frame(300, copies = copies))
        assertEquals(300, consumer.await().timestampNs)

        // a new stream does not inherit a hold
        handoff.hold()
        handoff.close(IllegalStateException("closed"))
        handoff.reopen()
        val next = waiting(handoff, afterNs = 0)
        assertTrue(handoff.frame(1))
        assertEquals(1, next.await().timestampNs)
    }

    @Test
    fun `a consumer that gives up is not served`() = runTest {
        val handoff = open()
        val consumer = waiting(handoff, 0)
        consumer.cancel()
        runCurrent()
        val copies = IntArray(1)
        assertFalse(handoff.frame(10, copies = copies))
        assertEquals(0, copies[0])
        // and the next one may wait
        val next = waiting(handoff, 0)
        handoff.frame(20)
        assertEquals(20, next.await().timestampNs)
    }

    @Test
    fun `one consumer at a time`() = runTest {
        val handoff = open()
        val first = waiting(handoff, 0)
        assertFailsWith<IllegalStateException> { handoff.frameAfter(0) }
        handoff.frame(1)
        assertEquals(1, first.await().timestampNs)
    }

    @Test
    fun `closing fails the consumer and every later call, until reopened`() = runTest {
        val handoff = open()
        val consumer = waiting(handoff, 0)
        // (compared by message: the coroutines may hand over a copy with a recovered stack trace)
        handoff.close(IllegalStateException("closed"))
        runCurrent()
        assertEquals("closed", assertFailsWith<IllegalStateException> { consumer.await() }.message)
        assertEquals("closed", assertFailsWith<IllegalStateException> { handoff.frameAfter(0) }.message)
        assertFalse(handoff.frame(5))

        handoff.reopen()
        val again = waiting(handoff, 0)
        handoff.frame(6)
        assertEquals(6, again.await().timestampNs)
    }

    @Test
    fun `a plane that cannot be copied fails the consumer instead of starving it`() = runTest {
        val handoff = open()
        val consumer = waiting(handoff, 0)
        assertFalse(handoff.offer(1, width, height) { throw IllegalArgumentException("short plane") })
        runCurrent()
        assertFailsWith<IllegalArgumentException> { consumer.await() }
    }
}

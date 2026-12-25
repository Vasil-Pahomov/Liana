package io.github.vasilpahomov.lianamapper.app.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SerialResolveQueueTest {
    @Test
    fun `services are resolved one at a time, in the order they were found`() {
        val queue = SerialResolveQueue<String>()
        queue.offer("liana-a")
        queue.offer("liana-b")
        queue.offer("liana-c")
        assertEquals("liana-a", queue.poll())
        assertEquals("liana-a", queue.active)
        // a second resolve would fail with FAILURE_ALREADY_ACTIVE up to Android 13
        assertNull(queue.poll())
        assertEquals(2, queue.waitingCount)

        assertFalse(queue.finish("liana-a", retry = false))
        assertEquals("liana-b", queue.poll())
        queue.finish("liana-b", retry = false)
        assertEquals("liana-c", queue.poll())
        queue.finish("liana-c", retry = false)
        assertNull(queue.poll())
        assertNull(queue.active)
    }

    @Test
    fun `a service is not queued twice`() {
        val queue = SerialResolveQueue<String>()
        queue.offer("liana-a")
        queue.offer("liana-b")
        queue.offer("liana-b")
        assertEquals("liana-a", queue.poll())
        // announced again while it is being resolved: the answer on its way serves
        queue.offer("liana-a")
        assertEquals(1, queue.waitingCount)
        queue.finish("liana-a", retry = false)
        assertEquals("liana-b", queue.poll())
        queue.finish("liana-b", retry = false)
        assertNull(queue.poll())
    }

    @Test
    fun `a failed resolve is tried again after the others, a limited number of times`() {
        val queue = SerialResolveQueue<String>(maxAttempts = 3)
        queue.offer("liana-a")
        queue.offer("liana-b")
        assertEquals("liana-a", queue.poll())
        // FAILURE_ALREADY_ACTIVE, say
        assertTrue(queue.finish("liana-a", retry = true))
        assertNull(queue.active)
        assertEquals("liana-b", queue.poll())
        queue.finish("liana-b", retry = false)
        assertEquals("liana-a", queue.poll())
        assertTrue(queue.finish("liana-a", retry = true))
        assertEquals("liana-a", queue.poll())
        // the third attempt was the last one
        assertFalse(queue.finish("liana-a", retry = true))
        assertNull(queue.poll())

        // announced anew, it gets its attempts back
        queue.offer("liana-a")
        assertEquals("liana-a", queue.poll())
        assertTrue(queue.finish("liana-a", retry = true))
    }

    @Test
    fun `a service that disappears is dropped, also while it is being resolved`() {
        val queue = SerialResolveQueue<String>()
        queue.offer("liana-a")
        queue.offer("liana-b")
        queue.offer("liana-c")
        assertEquals("liana-a", queue.poll())
        queue.drop("liana-b")
        // the one in flight runs out, and is not tried again
        queue.drop("liana-a")
        assertEquals("liana-a", queue.active)
        assertFalse(queue.finish("liana-a", retry = true))
        assertEquals("liana-c", queue.poll())
        queue.finish("liana-c", retry = false)
        assertNull(queue.poll())
    }

    @Test
    fun `a service that comes back while its resolve runs out is tried again`() {
        val queue = SerialResolveQueue<String>()
        queue.offer("liana-a")
        assertEquals("liana-a", queue.poll())
        queue.drop("liana-a")
        queue.offer("liana-a")
        assertTrue(queue.finish("liana-a", retry = true))
        assertEquals("liana-a", queue.poll())
    }

    @Test
    fun `results for something that is not in flight are ignored`() {
        val queue = SerialResolveQueue<String>()
        queue.offer("liana-a")
        queue.offer("liana-b")
        assertEquals("liana-a", queue.poll())
        assertFalse(queue.finish("liana-b", retry = true))
        assertEquals("liana-a", queue.active)
        assertNull(queue.poll())
        assertEquals(1, queue.waitingCount)
    }

    @Test
    fun `clear forgets everything`() {
        val queue = SerialResolveQueue<String>()
        queue.offer("liana-a")
        queue.offer("liana-b")
        queue.poll()
        queue.clear()
        assertNull(queue.active)
        assertEquals(0, queue.waitingCount)
        assertNull(queue.poll())
        queue.offer("liana-b")
        assertEquals("liana-b", queue.poll())
    }

    @Test
    fun `at least one attempt`() {
        assertFailsWith<IllegalArgumentException> { SerialResolveQueue<String>(maxAttempts = 0) }
    }
}

package io.github.vasilpahomov.lianamapper.app.camera

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExposureStepTest {
    /** A camera control that records what was asked and confirms only what [seen] allows. */
    private class FakeControl(
        var value: Int,
        val taken: (Int) -> Boolean = { true },
        val seen: (Int) -> Boolean = { true },
    ) {
        val log = ArrayList<String>()

        suspend fun step(next: Int): Boolean = stepConfirmed(
            value,
            next,
            set = { v ->
                log += "set $v"
                taken(v).also { if (it) value = v }
            },
            confirm = { v ->
                log += "confirm $v"
                seen(v)
            },
        )
    }

    @Test
    fun `a confirmed step is kept`() = runBlocking {
        val c = FakeControl(10)
        assertTrue(c.step(20))
        assertEquals(20, c.value)
        assertEquals(listOf("set 20", "confirm 20"), c.log)
    }

    @Test
    fun `a step the frames never show is taken back and reported as not done`() = runBlocking {
        val c = FakeControl(10, seen = { it != 20 })
        assertFalse(c.step(20))
        assertEquals(10, c.value)
        // the old value is waited for as well, so the frames after the return are at it again
        assertEquals(listOf("set 20", "confirm 20", "set 10", "confirm 10"), c.log)
    }

    @Test
    fun `a request the camera does not take is not confirmed and is taken back`() = runBlocking {
        val c = FakeControl(10, taken = { it != 20 })
        assertFalse(c.step(20))
        assertEquals(10, c.value)
        assertEquals(listOf("set 20", "set 10", "confirm 10"), c.log)
    }

    @Test
    fun `a camera that takes nothing is not waited for`() = runBlocking {
        val c = FakeControl(10, taken = { false })
        assertFalse(c.step(20))
        assertEquals(listOf("set 20", "set 10"), c.log)
    }

    @Test
    fun `a refused step is not asked for again on every pair, only after a while`() {
        val s = 1_000_000_000L
        val refused = RefusedStep(retryAfterNs = 10 * s)
        assertFalse(refused.refuses(20, 0))
        refused.record(20, taken = false, nowNs = 1 * s)
        assertTrue(refused.refuses(20, 2 * s))
        // another step (the other direction) is tried
        assertFalse(refused.refuses(5, 2 * s))
        assertTrue(refused.refuses(20, 10 * s))
        assertFalse(refused.refuses(20, 11 * s))
    }

    @Test
    fun `a step taken or a camera settled again forgets the refusal`() {
        val refused = RefusedStep(retryAfterNs = Long.MAX_VALUE)
        refused.record(20, taken = false, nowNs = 0)
        refused.record(5, taken = true, nowNs = 1)
        assertFalse(refused.refuses(20, 2))
        refused.record(20, taken = false, nowNs = 3)
        refused.clear()
        assertFalse(refused.refuses(20, 4))
    }
}

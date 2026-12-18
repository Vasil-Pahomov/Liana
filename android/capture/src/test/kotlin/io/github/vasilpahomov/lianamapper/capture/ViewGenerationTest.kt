package io.github.vasilpahomov.lianamapper.capture

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

/** A jump of the view (MappingController.cameraMoved) against a preview being published on another thread. */
class ViewGenerationTest {

    @Test
    fun `a jump while a preview of the old view is published leaves the aim unsettled`() {
        // not settled: the jump has nothing to change in the state, the case where it used to be lost
        val state = MutableStateFlow(CaptureState(phase = CapturePhase.Aiming))
        val views = ViewGeneration(state)
        val view = views.current
        val jumped = CountDownLatch(1)
        var jump: Thread? = null
        var jumpedInside = false
        views.publish(view) { s, sameView ->
            // the UI thread jumps after this pair has read the number and before its state is out
            if (jump == null) jump = thread { views.moved().also { jumped.countDown() } }
            if (jumped.await(300, TimeUnit.MILLISECONDS)) jumpedInside = true
            s.copy(levelSettled = sameView)
        }
        assertFalse(jumpedInside, "the jump came in between the number and the state")
        jump!!.join(10_000)
        assertEquals(0L, jumped.count)
        // the jump came after the preview and unsettled it
        assertFalse(state.value.levelSettled)
        assertEquals(view + 1, views.current)
        // a pair that began before the jump settles nothing, one that began after it does
        views.publish(view) { s, sameView -> s.copy(levelSettled = sameView) }
        assertFalse(state.value.levelSettled)
        views.publish(views.current) { s, sameView -> s.copy(levelSettled = sameView) }
        assertTrue(state.value.levelSettled)
        views.moved()
        assertFalse(state.value.levelSettled)
        // whether the spots stand as at the latest station is for the previews to say, whatever the view
        state.value = state.value.copy(objectSettled = true, objectMoved = true)
        views.moved()
        assertFalse(state.value.objectSettled)
        assertTrue(state.value.objectMoved)
    }
}

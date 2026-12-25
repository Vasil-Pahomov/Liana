package io.github.vasilpahomov.lianamapper.capture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * What the camera looks at, as a number that grows with every jump of the view (MappingController.cameraMoved),
 * kept in step with the state of the session.
 *
 * A jump and the publication of a preview exclude each other. Otherwise a preview whose pair began before a jump
 * could read the old number, the jump could find nothing to change (the aim not settled at that moment) and
 * return, and the preview would then settle the aim on a picture of the view before, after the jump had returned.
 */
internal class ViewGeneration(private val state: MutableStateFlow<CaptureState>) {
    private val lock = Any()

    @Volatile
    private var generation = 0

    /** The number now; a pair reads it when it begins. */
    val current: Int get() = generation

    /**
     * The view jumped: [CaptureState.levelSettled] and [CaptureState.objectSettled] are false when this returns.
     * [CaptureState.objectMoved] is left to the previews: it compares the spots with those of the latest station,
     * whatever the view.
     */
    fun moved() = synchronized(lock) {
        generation++
        state.update {
            if (it.levelSettled || it.objectSettled) it.copy(levelSettled = false, objectSettled = false) else it
        }
    }

    /** Publishes what a pair that began under [view] led to; [transform] is told whether that is still the view. */
    fun publish(view: Int, transform: (CaptureState, sameView: Boolean) -> CaptureState) = synchronized(lock) {
        state.update { transform(it, view == generation) }
    }
}

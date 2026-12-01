package io.github.vasilpahomov.lianamapper.app.net

/**
 * Which discovered service to resolve next.
 *
 * NsdManager resolves one service at a time: up to Android 13 a second resolveService() while the first is
 * running fails with FAILURE_ALREADY_ACTIVE, and several units on one network are found within the same
 * instant. So the services wait here and are resolved one after another; one that fails goes to the back of the
 * queue a few times before it is given up (it comes back when the unit announces itself again).
 *
 * Pure bookkeeping, not thread-safe: [UnitDiscovery] calls it from one thread.
 */
internal class SerialResolveQueue<K : Any>(private val maxAttempts: Int = 4) {

    init {
        require(maxAttempts >= 1)
    }

    private val waiting = ArrayDeque<K>()
    private val attempts = HashMap<K, Int>()
    private var activeDropped = false

    /** the service being resolved */
    var active: K? = null
        private set

    val waitingCount: Int get() = waiting.size

    /** A service appeared, or announced itself again: it is resolved (again) when its turn comes. */
    fun offer(key: K) {
        if (key == active) {
            // the answer on its way is for this service after all
            activeDropped = false
            return
        }
        if (key !in waiting) waiting.addLast(key)
    }

    /** The service went away. A resolve of it that is running runs out; it is not tried again. */
    fun drop(key: K) {
        waiting.remove(key)
        attempts.remove(key)
        if (key == active) activeDropped = true
    }

    /** The service to resolve now; null while one is being resolved or none waits. */
    fun poll(): K? {
        if (active != null) return null
        val key = waiting.removeFirstOrNull() ?: return null
        active = key
        activeDropped = false
        attempts[key] = (attempts[key] ?: 0) + 1
        return key
    }

    /**
     * The resolve of [key] is over. With [retry] the service goes to the back of the queue, unless it has had
     * its attempts or went away meanwhile.
     *
     * @return true when it will be resolved again
     */
    fun finish(key: K, retry: Boolean): Boolean {
        if (key != active) return false
        active = null
        if (retry && !activeDropped && (attempts[key] ?: 0) < maxAttempts) {
            waiting.addLast(key)
            return true
        }
        attempts.remove(key)
        return false
    }

    fun clear() {
        waiting.clear()
        attempts.clear()
        active = null
        activeDropped = false
    }
}

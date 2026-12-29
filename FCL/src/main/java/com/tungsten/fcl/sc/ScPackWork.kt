package com.tungsten.fcl.sc

/**
 * A single pack writer. A Wi-Fi check can pass its slot directly to one play or repair request.
 * A user cancellation suppresses that request. An obsolete prefetch only stops the background I/O.
 */
internal class ScPackWork<T : Any> {
    private enum class Phase { IDLE, PREFETCH, USER }
    @Volatile private var phase = Phase.IDLE
    private var pending: T? = null

    @Volatile var cancelled = false
        private set

    val background get() = phase == Phase.PREFETCH

    @Synchronized
    fun locked() = phase == Phase.USER || pending != null

    @Synchronized
    fun beginPrefetch(): Boolean {
        if (phase != Phase.IDLE) return false
        cancelled = false
        phase = Phase.PREFETCH
        return true
    }

    // Notifications only post to the UI thread. Enqueue them before a worker can finish.
    @Synchronized
    fun request(value: T, onWait: () -> Unit): Boolean {
        if (phase == Phase.IDLE) {
            cancelled = false
            phase = Phase.USER
            return true
        }
        if (background && pending == null) {
            pending = value
            onWait()
        }
        return false
    }

    @Synchronized
    fun cancel(): Boolean {
        if (!locked() || cancelled) return false
        cancelled = true
        return true
    }

    @Synchronized
    fun finishPrefetch(onCancelled: () -> Unit): T? {
        check(background)
        val next = pending
        pending = null
        if (cancelled) {
            phase = Phase.IDLE
            onCancelled()
            return null
        }
        phase = if (next == null) Phase.IDLE else Phase.USER
        return next
    }

    @Synchronized
    fun finish() {
        check(phase == Phase.USER)
        phase = Phase.IDLE
    }
}

/** Check the selected profile and network on the worker, at most once per second while streaming. */
internal class ScPrefetchGuard(private val valid: () -> Boolean) {
    private var last: Long? = null
    private var stopped = false

    fun stop(now: Long = System.nanoTime(), force: Boolean = false): Boolean {
        val previous = last
        if (!stopped && (force || previous == null || now - previous >= 1_000_000_000L)) {
            last = now
            stopped = !valid()
        }
        return stopped
    }
}

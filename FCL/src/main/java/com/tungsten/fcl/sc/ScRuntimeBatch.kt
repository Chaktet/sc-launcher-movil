package com.tungsten.fcl.sc

/** Main-thread callbacks of one group of parallel first-run tasks. */
internal class ScRuntimeBatch(components: Int) {
    private var remaining = components
    private var nextDetailMs = 0L
    var failure: Throwable? = null
        private set

    init { require(components > 0) }

    // A tap must never start another extraction while one of the siblings is writing.
    fun finished(error: Throwable?): Boolean {
        check(remaining > 0)
        if (failure == null) failure = error
        remaining--
        return remaining == 0
    }

    // The WebView shares a single detail line across all component workers.
    fun showDetail(nowMs: Long): Boolean {
        if (remaining == 0 || nowMs < nextDetailMs) return false
        nextDetailMs = nowMs + 100L
        return true
    }
}

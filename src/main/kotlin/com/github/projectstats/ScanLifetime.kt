package com.github.projectstats

/**
 * Ties background scans to the panel that started them.
 *
 * The IDE cancels a project's background tasks when the project closes, but not when only this
 * plugin goes away (update, disable). A scan that is still running then keeps the plugin's classes
 * loaded, and the IDE asks for a restart to finish the update.
 */
internal class ScanLifetime {

    /** How to cancel each running scan. */
    private val running = ArrayList<() -> Unit>()

    /** True once the panel is gone: no scan may start, and results that still arrive are dropped. */
    @get:Synchronized
    var isOver: Boolean = false
        private set

    /**
     * Runs [scan] on the calling thread. [cancel] is called from another thread if the panel goes
     * away meanwhile. If it is already gone, [cancel] is called first, so that a scan that was
     * still queued stops at its first cancellation check.
     */
    fun <T> run(cancel: () -> Unit, scan: () -> T): T {
        if (!started(cancel)) cancel()
        try {
            return scan()
        } finally {
            finished(cancel)
        }
    }

    /** Cancels the running scans. They end on their own threads shortly after. */
    fun end() {
        for (cancel in takeRunning()) cancel()
    }

    @Synchronized
    private fun started(cancel: () -> Unit): Boolean {
        if (isOver) return false
        return running.add(cancel)
    }

    @Synchronized
    private fun finished(cancel: () -> Unit) {
        running.remove(cancel)
    }

    @Synchronized
    private fun takeRunning(): List<() -> Unit> {
        isOver = true
        return running.toList().also { running.clear() }
    }
}

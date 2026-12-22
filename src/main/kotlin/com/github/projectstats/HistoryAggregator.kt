package com.github.projectstats

/**
 * Rolls up [HistoryCommit] file-level deltas into cumulative per-directory series for charting,
 * mirroring [StatsAggregator]'s directory-tree key convention (path split on `/`, each segment a
 * node keyed by its own name) so drill-down stays consistent with the treemap's directory view.
 */
object HistoryAggregator {

    /**
     * Cumulative series for the scope at [path] (empty = project root): the scope's own running
     * total, plus one series per immediate child (subdirectory or direct file) under it.
     */
    fun seriesFor(data: HistoryData, path: List<String>): HistorySeriesSet {
        val commits = data.commits
        val n = commits.size
        val prefix = if (path.isEmpty()) "" else path.joinToString("/", postfix = "/")
        val totalArr = LongArray(n)
        val slots = LinkedHashMap<String, Slot>()
        // The same file path shows up in many commits; resolve it to its child slot once instead
        // of re-splitting the path for every delta (this loop runs over the entire history).
        val slotByFile = HashMap<String, Slot>()
        var totalCum = 0L

        for (i in 0 until n) {
            for ((filePath, delta) in commits[i].fileDeltas) {
                if (delta == 0L) continue
                val slot = slotByFile.getOrPut(filePath) { resolveSlot(filePath, prefix, slots, n) }
                if (slot === OUT_OF_SCOPE) continue
                totalCum += delta
                slot.cum += delta
            }
            totalArr[i] = totalCum
            for (slot in slots.values) slot.values[i] = slot.cum
        }

        val children = slots.values
            .map { ChildSeries(it.name, it.values, it.hasChildren) }
            .sortedByDescending { it.values.lastOrNull() ?: 0L }
        return HistorySeriesSet(commits, totalArr, children)
    }

    /** Running state for one immediate child of the scope being aggregated. */
    private class Slot(val name: String, val values: LongArray) {
        var cum = 0L
        var hasChildren = false
    }

    private val OUT_OF_SCOPE = Slot("", LongArray(0))

    /** Maps [filePath] to the slot of the immediate child of [prefix] that contains it. */
    private fun resolveSlot(filePath: String, prefix: String, slots: MutableMap<String, Slot>, n: Int): Slot {
        if (!filePath.startsWith(prefix)) return OUT_OF_SCOPE
        val start = prefix.length
        if (start >= filePath.length) return OUT_OF_SCOPE
        val slash = filePath.indexOf('/', start)
        val name = if (slash < 0) filePath.substring(start) else filePath.substring(start, slash)
        if (name.isEmpty()) return OUT_OF_SCOPE
        val slot = slots.getOrPut(name) { Slot(name, LongArray(n)) }
        // Drillable only if something sits at least two levels below the child (child/dir/file).
        if (slash >= 0 && filePath.indexOf('/', slash + 1) >= 0) slot.hasChildren = true
        return slot
    }
}

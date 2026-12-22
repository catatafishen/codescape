package com.github.projectstats

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HistoryAggregatorTest {

    private val data = HistoryData(
        listOf(
            HistoryCommit("a", 1, mapOf("src/main/App.kt" to 10L, "README.md" to 5L)),
            HistoryCommit("b", 2, mapOf("src/main/App.kt" to -3L, "src/Util.kt" to 7L, "srcx/Other.kt" to 2L)),
            HistoryCommit("c", 3, mapOf("docs/guide/intro/a.md" to 4L, "README.md" to 0L)),
        )
    )

    @Test
    fun `root scope accumulates totals and one series per top-level child`() {
        val series = HistoryAggregator.seriesFor(data, emptyList())

        assertArrayEquals(longArrayOf(15, 21, 25), series.total)
        assertEquals(listOf("src", "README.md", "docs", "srcx"), series.children.map { it.name })
        val byName = series.children.associateBy { it.name }
        assertArrayEquals(longArrayOf(10, 14, 14), byName.getValue("src").values)
        assertArrayEquals(longArrayOf(5, 5, 5), byName.getValue("README.md").values)
        assertArrayEquals(longArrayOf(0, 0, 4), byName.getValue("docs").values)
        assertArrayEquals(longArrayOf(0, 2, 2), byName.getValue("srcx").values)
    }

    @Test
    fun `hasChildren requires a nested directory below the child`() {
        val byName = HistoryAggregator.seriesFor(data, emptyList()).children.associateBy { it.name }

        assertTrue(byName.getValue("src").hasChildren)
        assertTrue(byName.getValue("docs").hasChildren)
        assertFalse(byName.getValue("srcx").hasChildren)
        assertFalse(byName.getValue("README.md").hasChildren)
    }

    @Test
    fun `drilled scope only includes paths under the full directory prefix`() {
        val series = HistoryAggregator.seriesFor(data, listOf("src"))

        // "srcx/Other.kt" shares the string prefix "src" but is a different directory.
        assertArrayEquals(longArrayOf(10, 14, 14), series.total)
        assertEquals(listOf("main", "Util.kt"), series.children.map { it.name })
        assertArrayEquals(longArrayOf(10, 7, 7), series.children[0].values)
        assertArrayEquals(longArrayOf(0, 7, 7), series.children[1].values)
        assertFalse(series.children[0].hasChildren)
    }

    @Test
    fun `empty history yields empty series`() {
        val series = HistoryAggregator.seriesFor(HistoryData(emptyList()), listOf("src"))

        assertEquals(0, series.total.size)
        assertTrue(series.children.isEmpty())
    }
}

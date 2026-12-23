package com.github.projectstats

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UiHelpersTest {

    @Test
    fun `compactCount handles zero and negatives`() {
        assertEquals("0", compactCount(0))
        assertEquals("-1.5K", compactCount(-1_500))
        assertEquals("133.1K", compactCount(133_100))
    }

    @Test
    fun `niceStep snaps to 1-2-5 steps`() {
        assertEquals(50_000, niceStep(133_100))
        assertEquals(20, niceStep(66))
        assertEquals(1, niceStep(0))
        assertEquals(1, niceStep(-5))
    }

    @Test
    fun `niceStep never yields more than about eight ticks`() {
        for (range in listOf(1L, 7L, 99L, 1_234L, 987_654L, 12_345_678L)) {
            val step = niceStep(range)
            assertTrue(step >= 1)
            assertTrue(range / step <= 8, "range=$range step=$step")
        }
    }

    @Test
    fun `extra column text formats values`() {
        val g = StatGroup("x", 1200, 1000, 800, 12, 2048, 3, 4, emptyList(), 50, 100)
        assertEquals("3", ExtraColumn.FILES.text(g))
        assertEquals("1.2K", ExtraColumn.LOC.text(g))
        assertEquals("2.0 KB", ExtraColumn.SIZE.text(g))
        assertEquals("50%", ExtraColumn.COVERAGE.text(g))
    }

    @Test
    fun `coverage column shows a dash without coverage data`() {
        val g = StatGroup("x", 10, 10, 10, 0, 1, 1, 0)
        assertEquals("–", ExtraColumn.COVERAGE.text(g))
    }
}

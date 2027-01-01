package com.github.projectstats

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ScanLifetimeTest {

    private val lifetime = ScanLifetime()

    @Test
    fun `a scan returns its result and is not cancelled while the panel exists`() {
        var cancelled = false

        assertEquals(42, lifetime.run({ cancelled = true }) { 42 })

        assertFalse(cancelled)
        assertFalse(lifetime.isOver)
    }

    @Test
    fun `ending the lifetime cancels every running scan`() {
        val bothRunning = CountDownLatch(2)
        val scans = List(2) { index ->
            val cancelled = CountDownLatch(1)
            CompletableFuture.supplyAsync {
                lifetime.run({ cancelled.countDown() }) {
                    bothRunning.countDown()
                    if (cancelled.await(10, TimeUnit.SECONDS)) index else -1
                }
            }
        }
        assertTrue(bothRunning.await(10, TimeUnit.SECONDS))

        lifetime.end()

        assertEquals(listOf(0, 1), scans.map { it.get(10, TimeUnit.SECONDS) })
    }

    @Test
    fun `a scan that was still queued is cancelled before it starts`() {
        lifetime.end()
        val events = ArrayList<String>()

        lifetime.run({ events += "cancel" }) { events += "scan" }

        assertTrue(lifetime.isOver)
        assertEquals(listOf("cancel", "scan"), events)
    }

    @Test
    fun `a finished or failed scan is not cancelled afterwards`() {
        var cancelled = 0
        lifetime.run({ cancelled++ }) { }
        assertThrows(IllegalStateException::class.java) {
            lifetime.run({ cancelled++ }) { throw IllegalStateException("scan failed") }
        }

        lifetime.end()

        assertEquals(0, cancelled)
    }

    @Test
    fun `ending twice cancels a scan only once`() {
        var cancelled = 0

        lifetime.run({ cancelled++ }) {
            lifetime.end()
            lifetime.end()
        }

        assertEquals(1, cancelled)
    }
}

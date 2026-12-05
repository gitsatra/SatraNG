package com.v2ray.ang.handler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdleAutoStopTest {

    private val t0 = 1_700_000_000_000L
    private val minute = 60_000L

    @Test
    fun `disabled never stops`() {
        assertFalse(
            IdleAutoStop.shouldStop(
                enabled = false,
                nowMs = t0 + 5 * 60 * minute,
                screenOffSinceMs = t0,
                lastActivityMs = t0,
                timeoutMinutes = 60L,
            ),
        )
    }

    @Test
    fun `screen on never stops`() {
        assertFalse(
            IdleAutoStop.shouldStop(
                enabled = true,
                nowMs = t0 + 5 * 60 * minute,
                screenOffSinceMs = 0L,
                lastActivityMs = t0,
                timeoutMinutes = 60L,
            ),
        )
    }

    @Test
    fun `stops after the whole window with no activity`() {
        assertFalse(
            IdleAutoStop.shouldStop(true, t0 + 59 * minute, t0, t0, 60L),
        )
        assertTrue(
            IdleAutoStop.shouldStop(true, t0 + 60 * minute, t0, t0, 60L),
        )
    }

    @Test
    fun `recent activity keeps the tunnel up`() {
        assertFalse(
            IdleAutoStop.shouldStop(true, t0 + 90 * minute, t0, t0 + 45 * minute, 60L),
        )
        assertTrue(
            IdleAutoStop.shouldStop(true, t0 + 106 * minute, t0, t0 + 45 * minute, 60L),
        )
    }

    @Test
    fun `traffic window separates a stream from a sync burst`() {
        val w = IdleAutoStop.TrafficWindow()
        w.add(t0, 1024L)
        assertFalse(w.isActive())

        // A short sync burst stays below the sustained-traffic threshold.
        w.add(t0 + 2 * minute, 200L * 1024L)
        assertFalse(w.isActive())

        // A stream adds up over the window.
        repeat(5) { i -> w.add(t0 + (3 + i) * minute, 512L * 1024L) }
        assertTrue(w.isActive())
    }

    @Test
    fun `traffic window forgets old minutes`() {
        val w = IdleAutoStop.TrafficWindow()
        w.add(t0, 4L * 1024L * 1024L)
        assertTrue(w.isActive())

        w.add(t0 + 6 * minute, 0L)
        assertEquals(0L, w.bytes())
        assertFalse(w.isActive())
    }
}

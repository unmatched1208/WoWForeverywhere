package com.winlator.xserver.extensions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresentPacerTest {
    private fun vsyncTime(index: Int, hz: Double): Long = (index * 1_000_000_000.0 / hz).toLong()

    private fun period(hz: Double): Long = (1_000_000_000.0 / hz).toLong()

    /**
     * A game that always has a frame waiting: three pixmaps held, and a new one presented as soon as one comes back.
     * Returns the indices of the vsyncs that released a pixmap. [configuredHz] is the rate the pacer is told,
     * [actualHz] the one the vsyncs really arrive at.
     */
    private fun releaseVsyncs(fps: Int, actualHz: Double, vsyncs: Int, configuredHz: Double = actualHz): List<Int> {
        val pacer = PresentPacer<Int>()
        var next = 0
        repeat(3) { pacer.enqueue(1, next++) }
        val released = mutableListOf<Int>()
        for (i in 0 until vsyncs) {
            val out = pacer.onVsync(vsyncTime(i, actualHz), fps, period(configuredHz))
            if (out.isNotEmpty()) {
                assertEquals("at most one pixmap per window and vsync", 1, out.size)
                released += i
                pacer.enqueue(1, next++)
            }
        }
        return released
    }

    private fun gaps(indices: List<Int>): List<Int> = indices.zipWithNext { a, b -> b - a }

    @Test
    fun `a cap that divides the refresh rate releases on every n-th vsync`() {
        assertEquals(setOf(2), gaps(releaseVsyncs(fps = 60, actualHz = 120.0, vsyncs = 240)).toSet())
        assertEquals(setOf(3), gaps(releaseVsyncs(fps = 40, actualHz = 120.0, vsyncs = 240)).toSet())
        assertEquals(setOf(1), gaps(releaseVsyncs(fps = 60, actualHz = 60.0, vsyncs = 240)).toSet())
    }

    @Test
    fun `a panel slightly off its nominal rate does not drift out of the grid`() {
        // Ten minutes at 119.88 Hz, once with the true rate and once with the nominal one.
        assertEquals(setOf(2), gaps(releaseVsyncs(fps = 60, actualHz = 119.88, vsyncs = 72_000)).toSet())
        assertEquals(setOf(2), gaps(releaseVsyncs(fps = 60, actualHz = 119.88, vsyncs = 72_000, configuredHz = 120.0)).toSet())
    }

    @Test
    fun `a stale refresh rate that is too low does not let the game run at the panel rate`() {
        // Told 60 Hz while the panel switched to 120: after a short warm-up the 60 cap holds again.
        val released = releaseVsyncs(fps = 60, actualHz = 120.0, vsyncs = 600, configuredHz = 60.0)
        assertEquals(setOf(2), gaps(released.filter { it >= 40 }).toSet())
    }

    @Test
    fun `a cap between two vsync multiples alternates as evenly as the panel allows`() {
        val released = releaseVsyncs(fps = 50, actualHz = 120.0, vsyncs = 1200)
        assertEquals(setOf(2, 3), gaps(released).toSet())
        // Ten seconds of 50 fps.
        assertTrue("released ${released.size}", released.size in 499..501)
    }

    @Test
    fun `a game slower than the cap gets its pixmap back at the next vsync`() {
        val pacer = PresentPacer<String>()
        pacer.enqueue(1, "first")
        assertEquals(listOf("first"), pacer.onVsync(vsyncTime(0, 120.0), 60, period(120.0)))
        for (i in 1..4) assertTrue(pacer.onVsync(vsyncTime(i, 120.0), 60, period(120.0)).isEmpty())
        // The next frame took five refreshes; nothing to wait for.
        pacer.enqueue(1, "late")
        assertEquals(listOf("late"), pacer.onVsync(vsyncTime(5, 120.0), 60, period(120.0)))
        assertFalse(pacer.hasPending())
    }

    @Test
    fun `a stalled pacer thread does not release pixmaps back to back afterwards`() {
        val pacer = PresentPacer<Int>()
        var next = 0
        repeat(3) { pacer.enqueue(1, next++) }
        val released = mutableListOf<Int>()
        for (i in 0 until 120) {
            if (i in 40..45) continue // no vsync callback for six refreshes
            if (pacer.onVsync(vsyncTime(i, 120.0), 50, period(120.0)).isNotEmpty()) {
                released += i
                pacer.enqueue(1, next++)
            }
        }
        assertTrue(gaps(released).toString(), gaps(released).all { it >= 2 })
    }

    @Test
    fun `no cap hands everything back at once, oldest first`() {
        val pacer = PresentPacer<String>()
        pacer.enqueue(1, "a")
        pacer.enqueue(1, "b")
        pacer.enqueue(2, "c")
        assertEquals(listOf("a", "b", "c"), pacer.onVsync(vsyncTime(0, 120.0), 0, period(120.0)))
        assertFalse(pacer.hasPending())
    }

    @Test
    fun `windows are paced independently`() {
        val pacer = PresentPacer<String>()
        pacer.enqueue(1, "a1")
        pacer.enqueue(1, "a2")
        pacer.enqueue(2, "b1")
        pacer.enqueue(2, "b2")
        assertEquals(listOf("a1", "b1"), pacer.onVsync(vsyncTime(0, 120.0), 60, period(120.0)))
        assertTrue(pacer.onVsync(vsyncTime(1, 120.0), 60, period(120.0)).isEmpty())
        assertEquals(listOf("a2", "b2"), pacer.onVsync(vsyncTime(2, 120.0), 60, period(120.0)))
    }

    @Test
    fun `releasing one window leaves the others held`() {
        val pacer = PresentPacer<String>()
        pacer.enqueue(1, "a1")
        pacer.enqueue(1, "a2")
        pacer.enqueue(2, "b1")
        assertEquals(listOf("a1", "a2"), pacer.releaseWindow(1))
        assertTrue(pacer.hasPending())
        assertEquals(listOf("b1"), pacer.drainAll())
        assertFalse(pacer.hasPending())
    }
}

package app.gamenative.utils

import app.gamenative.utils.FramePacingPolicy.FrameGeneration
import app.gamenative.utils.FramePacingPolicy.Plan
import org.junit.Assert.assertEquals
import org.junit.Test

class FramePacingPolicyTest {
    private val panel = listOf(60f, 120f)

    @Test
    fun `native frame generation caps the game at panel divided by the multiplier`() {
        assertEquals(Plan(60, 120f), FramePacingPolicy.plan(0, FrameGeneration.NATIVE, 2, panel, 120f))
        assertEquals(Plan(40, 120f), FramePacingPolicy.plan(0, FrameGeneration.NATIVE, 3, panel, 120f))
        assertEquals(Plan(30, 120f), FramePacingPolicy.plan(0, FrameGeneration.NATIVE, 4, panel, 120f))
    }

    @Test
    fun `a lower player limit wins under native frame generation`() {
        assertEquals(Plan(45, 120f), FramePacingPolicy.plan(45, FrameGeneration.NATIVE, 2, panel, 120f))
        // A limit above what the panel can show doubled is held to it.
        assertEquals(Plan(60, 120f), FramePacingPolicy.plan(90, FrameGeneration.NATIVE, 2, panel, 120f))
    }

    @Test
    fun `native frame generation asks for the fast mode while the panel still runs at 60 Hz`() {
        // Android 15+ starts games at 60 Hz: cap for what the panel shows now, but ask for 120.
        assertEquals(Plan(30, 120f), FramePacingPolicy.plan(0, FrameGeneration.NATIVE, 2, panel, 60f))
    }

    @Test
    fun `a panel just under its nominal rate keeps the round cap`() {
        val rates = listOf(59.94f, 119.88f)
        assertEquals(Plan(60, 119.88f), FramePacingPolicy.plan(0, FrameGeneration.NATIVE, 2, rates, 119.88f))
    }

    @Test
    fun `without frame generation the limit passes through and the display matches it`() {
        assertEquals(Plan(60, 60f), FramePacingPolicy.plan(60, FrameGeneration.OFF, 2, panel, 120f))
        assertEquals(Plan(40, 120f), FramePacingPolicy.plan(40, FrameGeneration.OFF, 2, panel, 120f))
        assertEquals(Plan(45, 120f), FramePacingPolicy.plan(45, FrameGeneration.OFF, 2, panel, 120f))
        // No limit: let the game have the fastest mode.
        assertEquals(Plan(0, 120f), FramePacingPolicy.plan(0, FrameGeneration.OFF, 2, panel, 60f))
    }

    @Test
    fun `the legacy layer keeps pacing itself and gets the multiplied rate`() {
        assertEquals(Plan(0, 120f), FramePacingPolicy.plan(60, FrameGeneration.LEGACY, 2, panel, 120f))
        assertEquals(Plan(0, 120f), FramePacingPolicy.plan(0, FrameGeneration.LEGACY, 2, panel, 120f))
    }

    @Test
    fun `an unknown display changes nothing`() {
        assertEquals(Plan(60, 0f), FramePacingPolicy.plan(60, FrameGeneration.OFF, 2, emptyList(), 0f))
        assertEquals(Plan(0, 0f), FramePacingPolicy.plan(0, FrameGeneration.NATIVE, 2, emptyList(), 0f))
    }

    @Test
    fun `the display rate is the lowest one that shows every frame equally long`() {
        val rates = listOf(60f, 90f, 120f)
        assertEquals(60f, FramePacingPolicy.displayRateFor(30, rates))
        assertEquals(90f, FramePacingPolicy.displayRateFor(45, rates))
        assertEquals(120f, FramePacingPolicy.displayRateFor(40, rates))
        assertEquals(120f, FramePacingPolicy.displayRateFor(50, rates))
        assertEquals(120f, FramePacingPolicy.displayRateFor(240, rates))
    }
}

package app.gamenative.utils

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Turns the player's FPS limit and frame-generation setup into what the engines get: the cap the X server paces
 * the game's presents to, and the refresh rate the game surface asks the display for.
 */
object FramePacingPolicy {
    enum class FrameGeneration { OFF, LEGACY, NATIVE }

    data class Plan(
        /** Cap for the X server's present pacing; 0 lets the game run free. */
        val presentLimit: Int,
        /** Refresh rate to ask the display for; 0 leaves it to the system. */
        val displayRate: Float,
    )

    /**
     * [userLimit] is the limiter's target (0 when it is off). [supportedRates] are the display's refresh rates and
     * [currentRate] the one it runs at now (0 if unknown).
     */
    fun plan(
        userLimit: Int,
        frameGeneration: FrameGeneration,
        multiplier: Int,
        supportedRates: List<Float>,
        currentRate: Float,
    ): Plan {
        val limit = userLimit.coerceAtLeast(0)
        return when (frameGeneration) {
            FrameGeneration.OFF -> Plan(limit, displayRateFor(limit, supportedRates))
            // The layer in the game paces itself (fps_limit, phase-locked to vsync.txt) and presents limit × multiplier
            // through the X server, so held-back pixmaps would only starve it of images.
            FrameGeneration.LEGACY -> {
                val output = if (limit > 0) limit * multiplier.coerceAtLeast(2) else 0
                Plan(0, displayRateFor(output, supportedRates))
            }
            // The renderer adds (multiplier − 1) frames to every game frame, so the game itself has to stay at or below
            // panel ÷ multiplier. Faster game frames never reach the screen, they only take GPU time from the generator.
            FrameGeneration.NATIVE -> {
                val mult = multiplier.coerceAtLeast(2)
                val maxRate = supportedRates.maxOrNull() ?: currentRate
                val panelNow = if (currentRate > 1f) currentRate else maxRate
                // Ask for the rate the base would need at the best panel rate, even while the display still runs slower:
                // on Android 15+ it only switches up once asked.
                val wanted = capped(limit, framesPerRefreshes(maxRate, mult))
                val base = capped(limit, framesPerRefreshes(panelNow, mult))
                Plan(base, displayRateFor(wanted * mult, supportedRates))
            }
        }
    }

    /** The lowest refresh rate that shows each frame for a whole number of refreshes, else the highest; 0 if none. */
    internal fun displayRateFor(outputFps: Int, supportedRates: List<Float>): Float {
        val max = supportedRates.maxOrNull() ?: return 0f
        if (outputFps <= 0) return max
        return supportedRates.filter { it + 0.5f >= outputFps && isWholeMultiple(it, outputFps) }.minOrNull() ?: max
    }

    /** rate ÷ divisor in whole frames, rounding a panel just under its nominal rate (119.88 Hz) up. */
    private fun framesPerRefreshes(rate: Float, divisor: Int): Int {
        if (rate <= 1f) return 0
        val exact = rate / divisor
        val nearest = exact.roundToInt()
        return (if (abs(exact - nearest) <= exact * 0.01f) nearest else floor(exact).toInt()).coerceAtLeast(1)
    }

    private fun capped(limit: Int, ceiling: Int): Int = when {
        ceiling <= 0 -> limit
        limit <= 0 -> ceiling
        else -> minOf(limit, ceiling)
    }

    private fun isWholeMultiple(rate: Float, fps: Int): Boolean {
        val refreshes = (rate / fps).roundToInt()
        return refreshes >= 1 && abs(rate - refreshes * fps) <= rate * 0.01f
    }
}

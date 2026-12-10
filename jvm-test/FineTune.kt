package com.therondunn007.sdr

/**
 * Fine-tune step sizes (v1.5). Pure Kotlin — no Android imports, so
 * the JVM suite can test the cycling and clamping.
 *
 * The step sizes are the same ±1 kHz / ±5 kHz / ±25 kHz the app has
 * had since v1.0 (sensible for voice: 1 kHz fine, 25 kHz fast). v1.5
 * adds a dedicated fine-tune row right under the frequency readout
 * with − / + buttons stepping by the selected size and a step button
 * that cycles 1 kHz -> 5 kHz -> 25 kHz -> 1 kHz. The old "Fine tune"
 * step row and fine slider further down the screen are kept as-is.
 *
 * The frequency limits mirror MainActivity's FREQ_MIN_HZ /
 * FREQ_MAX_HZ (the RTL-SDR range, 500 kHz–1.766 GHz): a step never
 * tunes outside the receiver's range.
 */
object FineTune {

    const val FREQ_MIN_HZ = 500_000L
    const val FREQ_MAX_HZ = 1_766_000_000L

    /** Step sizes in Hz, smallest first. */
    val STEP_SIZES_HZ = listOf(1_000L, 5_000L, 25_000L)

    /** Default step size (fine). */
    const val DEFAULT_STEP_HZ = 1_000L

    /** Next step size in the cycle 1 kHz -> 5 kHz -> 25 kHz -> 1 kHz.
     *  An unknown current size restarts at the default. */
    fun nextStepSize(currentHz: Long): Long {
        val idx = STEP_SIZES_HZ.indexOf(currentHz)
        return if (idx < 0) DEFAULT_STEP_HZ
        else STEP_SIZES_HZ[(idx + 1) % STEP_SIZES_HZ.size]
    }

    /** Short label for a step size, e.g. "±1 kHz". */
    fun stepLabel(stepHz: Long): String = when (stepHz) {
        1_000L -> "±1 kHz"
        5_000L -> "±5 kHz"
        25_000L -> "±25 kHz"
        else -> "±${stepHz / 1_000} kHz"
    }

    /** Apply one step to a tuned frequency, clamped to the radio range. */
    fun applyStep(freqHz: Long, deltaHz: Long): Long =
        (freqHz + deltaHz).coerceIn(FREQ_MIN_HZ, FREQ_MAX_HZ)
}

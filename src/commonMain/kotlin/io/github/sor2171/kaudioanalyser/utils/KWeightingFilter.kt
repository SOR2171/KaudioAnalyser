package io.github.sor2171.kaudioanalyser.utils

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.tan

/**
 * ITU-R BS.1770-4 K-weighting cascaded biquad filter (Stage 1 high-shelf pre-filter +
 * Stage 2 RLB high-pass weighting) derived via exact bilinear transform from the analog
 * prototype for arbitrary sample rates.
 *
 * Uses [Double] Direct Form II Transposed state to avoid numerical drift in the low-frequency
 * RLB section.
 */
class KWeightingFilter(sampleRate: Int) {

    // Stage 1: High-shelf pre-filter coefficients
    private val s1b0: Double
    private val s1b1: Double
    private val s1b2: Double
    private val s1a1: Double
    private val s1a2: Double

    // Stage 2: RLB high-pass filter coefficients
    private val s2b0: Double
    private val s2b1: Double
    private val s2b2: Double
    private val s2a1: Double
    private val s2a2: Double

    // Direct Form II Transposed state
    private var s1z1 = 0.0
    private var s1z2 = 0.0
    private var s2z1 = 0.0
    private var s2z2 = 0.0

    init {
        val fs = sampleRate.coerceAtLeast(8000).toDouble()

        // Stage 1: High-shelf pre-filter (BS.1770-4)
        val f0Shelf = 1681.974450955533
        val gainDb = 3.999843853973347
        val qShelf = 0.7071752369554196
        val vh = 10.0.pow(gainDb / 20.0)
        val vb = vh.pow(0.4996667741545416)
        val kShelf = tan(PI * f0Shelf / fs)
        val a0Shelf = 1.0 + kShelf / qShelf + kShelf * kShelf

        s1b0 = (vh + vb * kShelf / qShelf + kShelf * kShelf) / a0Shelf
        s1b1 = 2.0 * (kShelf * kShelf - vh) / a0Shelf
        s1b2 = (vh - vb * kShelf / qShelf + kShelf * kShelf) / a0Shelf
        s1a1 = 2.0 * (kShelf * kShelf - 1.0) / a0Shelf
        s1a2 = (1.0 - kShelf / qShelf + kShelf * kShelf) / a0Shelf

        // Stage 2: RLB high-pass filter (BS.1770-4)
        val f0Hp = 38.13547087602444
        val qHp = 0.5003270373238773
        val kHp = tan(PI * f0Hp / fs)
        val a0Hp = 1.0 + kHp / qHp + kHp * kHp
        // Matches BS.1770-4 Table 2 (b0 = 1.0 at 48 kHz) without drift at other sample rates
        val hpGain = 1.00499489 / a0Hp

        s2b0 = hpGain
        s2b1 = -2.0 * hpGain
        s2b2 = hpGain
        s2a1 = 2.0 * (kHp * kHp - 1.0) / a0Hp
        s2a2 = (1.0 - kHp / qHp + kHp * kHp) / a0Hp
    }

    fun processSample(x: Double): Double {
        // Stage 1 (DF-II Transposed)
        val y1 = s1b0 * x + s1z1
        s1z1 = s1b1 * x - s1a1 * y1 + s1z2
        s1z2 = s1b2 * x - s1a2 * y1

        // Stage 2 (DF-II Transposed)
        val y2 = s2b0 * y1 + s2z1
        s2z1 = s2b1 * y1 - s2a1 * y2 + s2z2
        s2z2 = s2b2 * y1 - s2a2 * y2

        return y2
    }

    fun reset() {
        s1z1 = 0.0
        s1z2 = 0.0
        s2z1 = 0.0
        s2z2 = 0.0
    }
}

package io.github.sor2171.kaudioanalyser.utils

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * IEC 61672-1 A-weighting and C-weighting IIR filters designed for arbitrary sample rates
 * using cascaded Direct Form II Transposed biquad sections normalized to exactly `0.000 dB`
 * at 1000 Hz.
 */
class FrequencyWeightingFilter private constructor(
    private val sections: Array<Biquad>
) {

    private class FirstOrder(
        val b0: Double,
        val b1: Double,
        val a1: Double
    )

    private class Biquad(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double
    ) {
        var z1 = 0.0
        var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }

        fun magnitudeAt(omega: Double): Double {
            val cos1 = cos(omega)
            val sin1 = -sin(omega)
            val cos2 = cos(2.0 * omega)
            val sin2 = -sin(2.0 * omega)

            val numR = b0 + b1 * cos1 + b2 * cos2
            val numI = b1 * sin1 + b2 * sin2
            val denR = 1.0 + a1 * cos1 + a2 * cos2
            val denI = a1 * sin1 + a2 * sin2

            val numMag = sqrt(numR * numR + numI * numI)
            val denMag = sqrt(denR * denR + denI * denI)
            return if (denMag > 0.0) numMag / denMag else 1.0
        }
    }

    fun processSample(x: Double): Double {
        var y = x
        for (i in sections.indices) {
            y = sections[i].process(y)
        }
        return y
    }

    fun reset() {
        for (i in sections.indices) {
            sections[i].reset()
        }
    }

    companion object {
        // IEC 61672-1 analog pole frequencies (Hz)
        private const val F1 = 20.598997
        private const val F2 = 107.65265
        private const val F3 = 737.86223
        private const val F4 = 12194.217

        /**
         * Creates an IEC 61672-1 A-weighting filter normalized to 0 dB at 1 kHz.
         */
        fun createA(sampleRate: Int): FrequencyWeightingFilter {
            val fs = sampleRate.coerceAtLeast(8000).toDouble()
            val c = 2.0 * fs
            val w1 = analogOmega(F1, fs)
            val w2 = analogOmega(F2, fs)
            val w3 = analogOmega(F3, fs)
            val w4 = analogOmega(F4, fs)

            val hp1 = highPass1(w1, c)
            val hp2 = highPass1(w2, c)
            val hp3 = highPass1(w3, c)
            val lp4 = lowPass1(w4, c)

            val raw = arrayOf(
                multiply(hp1, hp1),
                multiply(lp4, lp4),
                multiply(hp2, hp3)
            )
            return normalizeAt1kHz(raw, fs)
        }

        /**
         * Creates an IEC 61672-1 C-weighting filter normalized to 0 dB at 1 kHz.
         */
        fun createC(sampleRate: Int): FrequencyWeightingFilter {
            val fs = sampleRate.coerceAtLeast(8000).toDouble()
            val c = 2.0 * fs
            val w1 = analogOmega(F1, fs)
            val w4 = analogOmega(F4, fs)

            val hp1 = highPass1(w1, c)
            val lp4 = lowPass1(w4, c)

            val raw = arrayOf(
                multiply(hp1, hp1),
                multiply(lp4, lp4)
            )
            return normalizeAt1kHz(raw, fs)
        }

        private fun analogOmega(freqHz: Double, fs: Double): Double {
            return if (freqHz < 0.45 * fs) {
                2.0 * fs * tan(PI * freqHz / fs)
            } else {
                2.0 * PI * freqHz
            }
        }

        private fun highPass1(w: Double, c: Double): FirstOrder {
            val denom = c + w
            val b0 = c / denom
            return FirstOrder(b0 = b0, b1 = -b0, a1 = (w - c) / denom)
        }

        private fun lowPass1(w: Double, c: Double): FirstOrder {
            val denom = c + w
            val b0 = w / denom
            return FirstOrder(b0 = b0, b1 = b0, a1 = (w - c) / denom)
        }

        private fun multiply(x: FirstOrder, y: FirstOrder): Biquad {
            return Biquad(
                b0 = x.b0 * y.b0,
                b1 = x.b0 * y.b1 + x.b1 * y.b0,
                b2 = x.b1 * y.b1,
                a1 = x.a1 + y.a1,
                a2 = x.a1 * y.a1
            )
        }

        private fun normalizeAt1kHz(sections: Array<Biquad>, fs: Double): FrequencyWeightingFilter {
            val omega1k = 2.0 * PI * 1000.0 / fs
            var mag1k = 1.0
            for (section in sections) {
                mag1k *= section.magnitudeAt(omega1k)
            }
            val gain = if (mag1k > 0.0) 1.0 / mag1k else 1.0
            val first = sections[0]
            sections[0] = Biquad(
                b0 = first.b0 * gain,
                b1 = first.b1 * gain,
                b2 = first.b2 * gain,
                a1 = first.a1,
                a2 = first.a2
            )
            return FrequencyWeightingFilter(sections)
        }
    }
}

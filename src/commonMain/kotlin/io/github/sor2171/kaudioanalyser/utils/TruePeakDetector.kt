package io.github.sor2171.kaudioanalyser.utils

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * ITU-R BS.1770-4 Annex 2 style 4x oversampling polyphase FIR true-peak detector
 * (4 phases × 12 taps per channel).
 *
 * Phase 0 is an exact unit impulse so the original discrete sample is always evaluated,
 * guaranteeing `truePeak >= samplePeak`. Phases 1–3 use Blackman-windowed sinc interpolation
 * normalized to unity DC gain.
 */
class TruePeakDetector(channelCount: Int) {

    private val channels = channelCount.coerceAtLeast(1)
    private val delayLines = Array(channels) { FloatArray(TAPS) }
    private val writeIndices = IntArray(channels)

    fun processSample(channel: Int, sample: Float): Float {
        val ch = channel.coerceIn(0, channels - 1)
        val line = delayLines[ch]
        val wIdx = writeIndices[ch]
        line[wIdx] = sample

        var maxPeak = 0f
        for (p in 0 until PHASES) {
            val coeffs = KERNEL[p]
            var acc = 0.0
            var readIdx = wIdx
            for (k in 0 until TAPS) {
                acc += line[readIdx].toDouble() * coeffs[k]
                readIdx--
                if (readIdx < 0) readIdx = TAPS - 1
            }
            val mag = abs(acc).toFloat()
            if (mag > maxPeak) maxPeak = mag
        }

        writeIndices[ch] = if (wIdx + 1 >= TAPS) 0 else wIdx + 1
        return maxPeak
    }

    fun processBlock(
        channelsData: Array<FloatArray>,
        startIndex: Int = 0,
        length: Int = channelsData.firstOrNull()?.size ?: 0
    ): Float {
        val activeChannels = minOf(channels, channelsData.size)
        var maxPeak = 0f
        val endIndex = startIndex + length
        for (ch in 0 until activeChannels) {
            val data = channelsData[ch]
            val safeEnd = minOf(endIndex, data.size)
            for (i in startIndex until safeEnd) {
                val p = processSample(ch, data[i])
                if (p > maxPeak) maxPeak = p
            }
        }
        return maxPeak
    }

    fun reset() {
        for (ch in 0 until channels) {
            delayLines[ch].fill(0f)
            writeIndices[ch] = 0
        }
    }

    companion object {
        private const val PHASES = 4
        private const val TAPS = 12
        private const val CENTER_TAP = 5

        private val KERNEL: Array<DoubleArray> = Array(PHASES) { phase ->
            val coeffs = DoubleArray(TAPS)
            if (phase == 0) {
                coeffs[CENTER_TAP] = 1.0
            } else {
                val frac = phase * 0.25
                var sum = 0.0
                for (k in 0 until TAPS) {
                    val t = (k - CENTER_TAP) - frac
                    val sinc = if (abs(t) < 1e-9) 1.0 else sin(PI * t) / (PI * t)
                    val u = (k - (CENTER_TAP + frac)) / 6.0
                    val window = if (abs(u) <= 1.0) {
                        0.42 + 0.5 * cos(PI * u) + 0.08 * cos(2.0 * PI * u)
                    } else {
                        0.0
                    }
                    val v = sinc * window
                    coeffs[k] = v
                    sum += v
                }
                if (sum != 0.0) {
                    for (k in 0 until TAPS) coeffs[k] /= sum
                }
            }
            coeffs
        }
    }
}

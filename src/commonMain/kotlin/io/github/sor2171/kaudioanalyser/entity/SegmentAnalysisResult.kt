package io.github.sor2171.kaudioanalyser.entity

/**
 * Acoustic analysis summary for a time slice `[startSec, endSec]` of an audio buffer.
 *
 * @property startSec Start timestamp of the analyzed segment in seconds.
 * @property endSec End timestamp of the analyzed segment in seconds.
 * @property rmsDb Root-mean-square level in dBFS (clamped to `[-80, 0]`).
 * @property peakDb Peak sample amplitude in dBFS (clamped to `[-80, 0]`).
 * @property dominantFrequencyHz Median detected fundamental frequency in Hz, or `0f` if unvoiced.
 * @property noteName Formatted musical note name corresponding to [dominantFrequencyHz], or `"--"`.
 * @property cents Cent deviation from the nearest equal-temperament pitch.
 * @property spectrumBins Log-spaced normalized frequency band magnitudes in `[0.0, 1.0]`.
 */
data class SegmentAnalysisResult(
    val startSec: Float,
    val endSec: Float,
    val rmsDb: Float,
    val peakDb: Float,
    val dominantFrequencyHz: Float,
    val noteName: String,
    val cents: Float,
    val spectrumBins: FloatArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as SegmentAnalysisResult

        if (startSec != other.startSec) return false
        if (endSec != other.endSec) return false
        if (rmsDb != other.rmsDb) return false
        if (peakDb != other.peakDb) return false
        if (dominantFrequencyHz != other.dominantFrequencyHz) return false
        if (cents != other.cents) return false
        if (noteName != other.noteName) return false
        if (!spectrumBins.contentEquals(other.spectrumBins)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = startSec.hashCode()
        result = 31 * result + endSec.hashCode()
        result = 31 * result + rmsDb.hashCode()
        result = 31 * result + peakDb.hashCode()
        result = 31 * result + dominantFrequencyHz.hashCode()
        result = 31 * result + cents.hashCode()
        result = 31 * result + noteName.hashCode()
        result = 31 * result + spectrumBins.contentHashCode()
        return result
    }
}

package io.github.sor2171.kaudioanalyser.entity

/**
 * Snapshot of instantaneous and cumulative loudness, digital level, dynamic,
 * and IEC 61672-1 frequency-weighted measurements.
 *
 * Silent or uninitialized level fields use [SILENCE_DB] (`-120f`).
 */
data class LoudnessSnapshot(
    val momentaryLufs: Float = SILENCE_DB,
    val shortTermLufs: Float = SILENCE_DB,
    val integratedLufs: Float = SILENCE_DB,
    val loudnessRangeLu: Float = 0f,
    val maxMomentaryLufs: Float = SILENCE_DB,
    val maxShortTermLufs: Float = SILENCE_DB,
    val rmsDb: Float = SILENCE_DB,
    val samplePeakDb: Float = SILENCE_DB,
    val maxSamplePeakDb: Float = SILENCE_DB,
    val truePeakDbTp: Float = SILENCE_DB,
    val maxTruePeakDbTp: Float = SILENCE_DB,
    val crestFactorDb: Float = 0f,
    val plrLu: Float = 0f,
    val aWeightedRmsDb: Float = SILENCE_DB,
    val aWeightedLeqDb: Float = SILENCE_DB,
    val aWeightedMaxDb: Float = SILENCE_DB,
    val cWeightedRmsDb: Float = SILENCE_DB,
    val cWeightedLeqDb: Float = SILENCE_DB,
    val cWeightedPeakDb: Float = SILENCE_DB,
    val cWeightedMaxPeakDb: Float = SILENCE_DB,
    val zWeightedLeqDb: Float = SILENCE_DB,
    val elapsedSec: Float = 0f
) {
    companion object {
        const val SILENCE_DB = -120f
        val Empty = LoudnessSnapshot()
    }
}

package io.github.sor2171.kaudioanalyser.entity

/**
 * Single point along a loudness and level timeline (typically 100 ms resolution).
 */
data class LoudnessTimelinePoint(
    val timeSec: Float,
    val momentaryLufs: Float,
    val shortTermLufs: Float,
    val rmsDb: Float,
    val peakDb: Float,
    val aWeightedDb: Float,
    val cWeightedDb: Float
)

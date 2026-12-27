package io.github.sor2171.kaudioanalyser.entity

/**
 * Offline loudness analysis report for an audio file or a selected time range.
 */
data class FileLoudnessReport(
    val startSec: Float,
    val endSec: Float,
    val summary: LoudnessSnapshot,
    val timeline: List<LoudnessTimelinePoint>
)

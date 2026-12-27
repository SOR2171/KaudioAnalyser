package io.github.sor2171.kaudioanalyser.entity

/**
 * Industry loudness target presets pairing target integrated loudness with true-peak ceiling
 * and conventional display unit.
 */
enum class LoudnessTargetPreset(
    val targetLufs: Float,
    val truePeakCeilingDbTp: Float,
    val defaultUnit: LoudnessUnit
) {
    EbuR128(
        targetLufs = -23f,
        truePeakCeilingDbTp = -1f,
        defaultUnit = LoudnessUnit.LUFS
    ),
    AtscA85(
        targetLufs = -24f,
        truePeakCeilingDbTp = -2f,
        defaultUnit = LoudnessUnit.LKFS
    ),
    Streaming(
        targetLufs = -14f,
        truePeakCeilingDbTp = -1f,
        defaultUnit = LoudnessUnit.LUFS
    ),
    Podcast(
        targetLufs = -16f,
        truePeakCeilingDbTp = -1f,
        defaultUnit = LoudnessUnit.LUFS
    )
}

package io.github.sor2171.kaudioanalyser.entity

/**
 * Display unit for ITU-R BS.1770 loudness readings (`1 LUFS ≡ 1 LKFS`).
 */
enum class LoudnessUnit(val label: String) {
    LUFS("LUFS"),
    LKFS("LKFS")
}

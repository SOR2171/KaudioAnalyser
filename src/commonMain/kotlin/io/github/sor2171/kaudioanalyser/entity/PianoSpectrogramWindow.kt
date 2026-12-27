package io.github.sor2171.kaudioanalyser.entity

/**
 * 88-key piano-aligned spectrogram slice covering the time interval `[startSec, endSec]`.
 *
 * @property startSec Start timestamp of the computed window in seconds.
 * @property endSec End timestamp of the computed window in seconds.
 * @property hopDurationSec Time duration of one native `bufferSize / 2` hop in seconds.
 * @property columns Spectrogram columns evenly covering `[startSec, endSec]`, each of size 88 (`A0..C8`, `0f..1f`).
 */
data class PianoSpectrogramWindow(
    val startSec: Float,
    val endSec: Float,
    val hopDurationSec: Float,
    val columns: List<FloatArray>
)

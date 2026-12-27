package io.github.sor2171.kaudioanalyser.service

import io.github.sor2171.kaudioanalyser.entity.NoteData
import io.github.sor2171.kaudioanalyser.entity.NoteNameStyle
import io.github.sor2171.kaudioanalyser.entity.PianoSpectrogramWindow
import io.github.sor2171.kaudioanalyser.entity.SegmentAnalysisResult
import io.github.sor2171.kaudioanalyser.entity.WindowType
import io.github.sor2171.kaudioanalyser.utils.NoteNameFormatter
import io.github.sor2171.kaudioanalyser.utils.performFFT
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure-DSP offline audio analysis utilities operating on normalized mono PCM [FloatArray] buffers.
 *
 * Provides waveform peak downsampling, linear sample-rate resampling, 88-key piano-aligned STFT
 * spectrogram generation, and time-range acoustic analysis (RMS/Peak dBFS, median YIN pitch,
 * note name/cents, and log-spaced frequency band energy).
 */
object AudioSegmentAnalyzer {

    /**
     * Downsamples normalized PCM [samples] into [peakCount] maximum-absolute amplitude buckets
     * in `[0f, 1f]` for waveform envelope rendering.
     */
    fun buildWaveformPeaks(samples: FloatArray, peakCount: Int = 1200): FloatArray {
        if (samples.isEmpty() || peakCount <= 0) return FloatArray(0)
        val count = peakCount.coerceAtMost(samples.size)
        val peaks = FloatArray(count)
        val samplesPerBin = samples.size.toFloat() / count
        for (i in 0 until count) {
            val start = (i * samplesPerBin).toInt().coerceIn(0, samples.size - 1)
            val end = ((i + 1) * samplesPerBin).toInt().coerceIn(start + 1, samples.size)
            var peak = 0f
            for (j in start until end) {
                val amp = abs(samples[j])
                if (amp > peak) peak = amp
            }
            peaks[i] = peak.coerceIn(0f, 1f)
        }
        return peaks
    }

    /**
     * Linearly resamples a mono PCM buffer from [srcRate] to [dstRate].
     */
    fun downsampleLinear(samples: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (samples.isEmpty() || srcRate <= 0 || dstRate <= 0 || srcRate == dstRate) return samples
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val dstLen = (samples.size / ratio).toInt().coerceAtLeast(1)
        val out = FloatArray(dstLen)
        val lastIdx = samples.size - 1
        for (i in 0 until dstLen) {
            val pos = i * ratio
            val idx0 = pos.toInt().coerceIn(0, lastIdx)
            val idx1 = (idx0 + 1).coerceIn(0, lastIdx)
            val frac = (pos - idx0).toFloat()
            out[i] = samples[idx0] * (1f - frac) + samples[idx1] * frac
        }
        return out
    }

    /**
     * Builds FFT bin index ranges for each of the 88 standard piano keys (A0..C8) given
     * [sampleRate], [bufferSize], and [a4Frequency].
     */
    fun buildPianoBinRanges(
        sampleRate: Int,
        bufferSize: Int,
        a4Frequency: Float = 440f
    ): List<IntRange> {
        val ranges = ArrayList<IntRange>(88)
        val resolution = sampleRate.toFloat() / bufferSize
        val maxBin = (bufferSize / 2 - 1).coerceAtLeast(0)
        for (n in 1..88) {
            val fLow = a4Frequency * 2f.pow((n - 0.5f - 49) / 12f)
            val fHigh = a4Frequency * 2f.pow((n + 0.5f - 49) / 12f)
            val binLow = (fLow / resolution).toInt().coerceIn(0, maxBin)
            val binHigh = (fHigh / resolution).toInt().coerceIn(0, maxBin)
            if (binLow > binHigh) {
                val fCenter = a4Frequency * 2f.pow((n - 49) / 12f)
                val binCenter = (fCenter / resolution).toInt().coerceIn(0, maxBin)
                ranges.add(binCenter..binCenter)
            } else {
                ranges.add(binLow..binHigh)
            }
        }
        return ranges
    }

    /**
     * Computes an 88-key piano-aligned offline spectrogram matrix for the full PCM buffer.
     *
     * @return Up to [maxColumns] columns, each an 88-element [FloatArray] normalized to `[0f, 1f]`
     *   (index `0` = A0, index `87` = C8).
     */
    fun computePianoSpectrogram(
        samples: FloatArray,
        sampleRate: Int,
        a4Frequency: Float = 440f,
        bufferSize: Int = 2048,
        maxColumns: Int = 240
    ): List<FloatArray> {
        if (samples.isEmpty() || sampleRate <= 0 || maxColumns <= 0) return emptyList()

        val fftSize = normalizePowerOfTwo(bufferSize)
        val analyzer = SpectrumAnalyzer(bufferSize = fftSize, minDb = -80f, maxDb = 0f)
        val pianoBinRanges = buildPianoBinRanges(sampleRate, fftSize, a4Frequency)

        val columnCount = if (samples.size <= fftSize) {
            1
        } else {
            val maxHopFrames = ((samples.size - fftSize) / (fftSize / 2) + 1).coerceAtLeast(1)
            maxHopFrames.coerceAtMost(maxColumns)
        }
        val step = if (columnCount <= 1) 0f else (samples.size - fftSize).toFloat() / (columnCount - 1)

        val windowBuf = FloatArray(fftSize)
        val columns = ArrayList<FloatArray>(columnCount)

        for (col in 0 until columnCount) {
            val offset = (col * step).toInt().coerceIn(0, (samples.size - 1).coerceAtLeast(0))
            val copyLen = (samples.size - offset).coerceAtMost(fftSize)
            windowBuf.fill(0f)
            samples.copyInto(windowBuf, 0, offset, offset + copyLen)

            val spectrum = analyzer.processAudioWindow(windowBuf)
            val pianoSlice = FloatArray(88)
            for (keyIdx in 0 until 88) {
                var maxEnergy = 0f
                for (b in pianoBinRanges[keyIdx]) {
                    if (b < spectrum.size && spectrum[b] > maxEnergy) {
                        maxEnergy = spectrum[b]
                    }
                }
                pianoSlice[keyIdx] = maxEnergy
            }
            columns.add(pianoSlice)
        }

        return columns
    }

    /**
     * Computes 88-key piano-aligned spectrogram columns on demand for the visible time window
     * `[startSec, endSec]` using `hopSize = bufferSize / 2` stepping.
     *
     * When the visible range contains fewer than or equal to [maxColumns] hop frames, every single
     * `bufferSize / 2` frame is computed losslessly so changing `bufferSize` directly changes the
     * horizontal block density. When zoomed far out, frames are subsampled to [maxColumns] to keep
     * rendering and memory usage bounded.
     */
    fun computePianoSpectrogramRange(
        samples: FloatArray,
        sampleRate: Int,
        startSec: Float,
        endSec: Float,
        a4Frequency: Float = 440f,
        bufferSize: Int = 2048,
        maxColumns: Int = 480
    ): PianoSpectrogramWindow {
        if (samples.isEmpty() || sampleRate <= 0 || maxColumns <= 0) {
            return PianoSpectrogramWindow(0f, 0f, 0f, emptyList())
        }

        val fftSize = normalizePowerOfTwo(bufferSize)
        val hopSize = (fftSize / 2).coerceAtLeast(1)
        val hopDurationSec = hopSize.toFloat() / sampleRate
        val durationSec = samples.size.toFloat() / sampleRate

        val safeStart = startSec.coerceIn(0f, durationSec)
        val safeEnd = endSec.coerceIn(safeStart, durationSec)
        val startSample = (safeStart * sampleRate).toInt().coerceIn(0, (samples.size - 1).coerceAtLeast(0))
        val endSample = (safeEnd * sampleRate).toInt().coerceIn(startSample + 1, samples.size)
        val rangeSamples = endSample - startSample

        // Align to hopSize = bufferSize / 2 grid
        val rawFrameCount = if (rangeSamples <= fftSize) {
            1
        } else {
            ((rangeSamples - fftSize) / hopSize + 1).coerceAtLeast(1)
        }
        val columnCount = rawFrameCount.coerceAtMost(maxColumns)
        val stepSamples = if (columnCount <= 1) {
            0f
        } else if (rawFrameCount <= maxColumns) {
            hopSize.toFloat()
        } else {
            (rangeSamples - fftSize).coerceAtLeast(1).toFloat() / (columnCount - 1)
        }

        val analyzer = SpectrumAnalyzer(bufferSize = fftSize, minDb = -80f, maxDb = 0f)
        val pianoBinRanges = buildPianoBinRanges(sampleRate, fftSize, a4Frequency)
        val windowBuf = FloatArray(fftSize)
        val columns = ArrayList<FloatArray>(columnCount)

        for (col in 0 until columnCount) {
            val offset = (startSample + col * stepSamples).toInt()
                .coerceIn(0, (samples.size - 1).coerceAtLeast(0))
            val copyLen = (samples.size - offset).coerceAtMost(fftSize)
            windowBuf.fill(0f)
            samples.copyInto(windowBuf, 0, offset, offset + copyLen)

            val spectrum = analyzer.processAudioWindow(windowBuf)
            val pianoSlice = FloatArray(88)
            for (keyIdx in 0 until 88) {
                var maxEnergy = 0f
                for (b in pianoBinRanges[keyIdx]) {
                    if (b < spectrum.size && spectrum[b] > maxEnergy) {
                        maxEnergy = spectrum[b]
                    }
                }
                pianoSlice[keyIdx] = maxEnergy
            }
            columns.add(pianoSlice)
        }

        return PianoSpectrogramWindow(
            startSec = safeStart,
            endSec = safeEnd,
            hopDurationSec = hopDurationSec,
            columns = columns
        )
    }

    /**
     * Analyzes the acoustic properties of the time range `[startSec, endSec]` within [samples].
     */
    fun analyzeSegment(
        samples: FloatArray,
        sampleRate: Int,
        startSec: Float,
        endSec: Float,
        a4Frequency: Float = 440f,
        noteStyle: NoteNameStyle = NoteNameStyle.Scientific,
        spectrumBandCount: Int = 48
    ): SegmentAnalysisResult {
        val totalSamples = samples.size
        val durationSec = if (sampleRate > 0) totalSamples.toFloat() / sampleRate else 0f
        if (totalSamples == 0 || durationSec <= 0f) {
            return SegmentAnalysisResult(
                startSec = 0f,
                endSec = 0f,
                rmsDb = -80f,
                peakDb = -80f,
                dominantFrequencyHz = 0f,
                noteName = "--",
                cents = 0f,
                spectrumBins = FloatArray(spectrumBandCount)
            )
        }

        val safeStart = startSec.coerceIn(0f, durationSec)
        val safeEnd = endSec.coerceIn(safeStart, durationSec)
        val startIdx = (safeStart * sampleRate).toInt().coerceIn(0, totalSamples - 1)
        val endIdx = (safeEnd * sampleRate).toInt().coerceIn(startIdx + 1, totalSamples)
        val segmentLen = endIdx - startIdx

        var sumSquares = 0.0
        var peakAmp = 0f
        for (i in startIdx until endIdx) {
            val s = samples[i]
            sumSquares += s * s
            val a = abs(s)
            if (a > peakAmp) peakAmp = a
        }
        val rms = sqrt((sumSquares / segmentLen).toFloat())
        val rmsDb = (20f * log10(rms.coerceAtLeast(1e-4f))).coerceIn(-80f, 0f)
        val peakDb = (20f * log10(peakAmp.coerceAtLeast(1e-4f))).coerceIn(-80f, 0f)

        val fftSize = 2048
        val maxFrames = 24
        val frameCount = if (segmentLen <= fftSize) {
            1
        } else {
            ((segmentLen - fftSize) / (fftSize / 2) + 1).coerceIn(1, maxFrames)
        }
        val step = if (frameCount <= 1) 0 else (segmentLen - fftSize) / (frameCount - 1)

        val pitchDetector = PitchDetector(sampleRate, fftSize)
        val pitchSamples = mutableListOf<Float>()
        val halfSize = fftSize / 2
        val avgMag = FloatArray(halfSize)
        val realBuf = FloatArray(fftSize)
        val imagBuf = FloatArray(fftSize)
        val pitchBuf = FloatArray(fftSize)

        for (frame in 0 until frameCount) {
            val offset = startIdx + frame * step
            val copyLen = (endIdx - offset).coerceAtMost(fftSize)
            realBuf.fill(0f)
            imagBuf.fill(0f)
            pitchBuf.fill(0f)
            samples.copyInto(realBuf, 0, offset, offset + copyLen)
            samples.copyInto(pitchBuf, 0, offset, offset + copyLen)

            var frameSumSq = 0f
            for (k in 0 until copyLen) frameSumSq += pitchBuf[k] * pitchBuf[k]
            val frameRms = sqrt(frameSumSq / copyLen.coerceAtLeast(1))
            if (frameRms > 0.005f) {
                val freq = pitchDetector.detectPitchYIN(pitchBuf)
                if (freq in 27.5f..4200f) {
                    pitchSamples.add(freq)
                }
            }

            performFFT(realBuf, imagBuf, WindowType.HANNING)
            for (b in 0 until halfSize) {
                val mag = sqrt(realBuf[b] * realBuf[b] + imagBuf[b] * imagBuf[b]) / fftSize
                avgMag[b] += mag
            }
        }

        val invFrames = 1f / frameCount
        for (b in 0 until halfSize) avgMag[b] *= invFrames

        val minFreq = 40f
        val maxFreq = (sampleRate / 2f).coerceAtLeast(1000f)
        val binResolution = sampleRate.toFloat() / fftSize
        val bands = FloatArray(spectrumBandCount)
        val ratio = (maxFreq / minFreq).toDouble()

        for (band in 0 until spectrumBandCount) {
            val fLow = minFreq * ratio.pow(band.toDouble() / spectrumBandCount).toFloat()
            val fHigh = minFreq * ratio.pow((band + 1).toDouble() / spectrumBandCount).toFloat()
            val bLow = (fLow / binResolution).toInt().coerceIn(1, halfSize - 1)
            val bHigh = max(bLow, (fHigh / binResolution).toInt().coerceIn(1, halfSize - 1))
            var maxBandMag = 0f
            for (b in bLow..bHigh) {
                if (avgMag[b] > maxBandMag) maxBandMag = avgMag[b]
            }
            val db = 20f * log10(maxBandMag.coerceAtLeast(1e-5f))
            bands[band] = ((db + 80f) / 80f).coerceIn(0f, 1f)
        }

        val dominantHz = if (pitchSamples.isNotEmpty()) {
            pitchSamples.sort()
            pitchSamples[pitchSamples.size / 2]
        } else {
            0f
        }

        val noteData = if (dominantHz > 20f) {
            NoteNameFormatter.getNoteData(dominantHz, a4Frequency, noteStyle)
        } else {
            null
        }

        return SegmentAnalysisResult(
            startSec = safeStart,
            endSec = safeEnd,
            rmsDb = rmsDb,
            peakDb = peakDb,
            dominantFrequencyHz = dominantHz,
            noteName = noteData?.name ?: "--",
            cents = noteData?.cent ?: 0f,
            spectrumBins = bands
        )
    }

    /**
     * Detects the instantaneous dominant melody pitch and formatted [NoteData] around [timeSec].
     * Returns a placeholder [NoteData] with `name = "--"` and `frequency = 0f` when unvoiced or silent.
     */
    fun detectPitchAtTime(
        samples: FloatArray,
        sampleRate: Int,
        timeSec: Float,
        a4Frequency: Float = 440f,
        noteStyle: NoteNameStyle = NoteNameStyle.Scientific,
        windowSize: Int = 2048
    ): NoteData {
        if (samples.isEmpty() || sampleRate <= 0) {
            return NoteData(name = "--", cent = 0f, frequency = 0f, a4 = a4Frequency, style = noteStyle)
        }
        val fftSize = normalizePowerOfTwo(windowSize)
        val centerIdx = (timeSec.coerceAtLeast(0f) * sampleRate).toInt().coerceIn(0, samples.lastIndex)
        val startIdx = (centerIdx - fftSize / 2).coerceIn(0, (samples.size - fftSize).coerceAtLeast(0))
        val copyLen = (samples.size - startIdx).coerceAtMost(fftSize)

        val buf = FloatArray(fftSize)
        samples.copyInto(buf, 0, startIdx, startIdx + copyLen)

        var sumSq = 0f
        for (i in 0 until copyLen) sumSq += buf[i] * buf[i]
        val rms = sqrt(sumSq / copyLen.coerceAtLeast(1))
        if (rms < 0.005f) {
            return NoteData(name = "--", cent = 0f, frequency = 0f, a4 = a4Frequency, style = noteStyle)
        }

        val detector = PitchDetector(sampleRate, fftSize)
        val freq = detector.detectPitchYIN(buf)
        if (freq !in 27.5f..4200f) {
            return NoteData(name = "--", cent = 0f, frequency = 0f, a4 = a4Frequency, style = noteStyle)
        }
        return NoteNameFormatter.getNoteData(freq, a4Frequency, noteStyle)
    }

    /**
     * Extracts the dominant pitch directly from an already-computed 88-key FFT spectrogram matrix
     * at [timeSec], using parabolic interpolation across adjacent piano-key bins for cent refinement.
     */
    fun detectPitchFromSpectrogram(
        spectrogramColumns: List<FloatArray>,
        durationSec: Float,
        timeSec: Float,
        a4Frequency: Float = 440f,
        noteStyle: NoteNameStyle = NoteNameStyle.Scientific,
        minEnergyThreshold: Float = 0.25f
    ): NoteData {
        if (spectrogramColumns.isEmpty() || durationSec <= 0f) {
            return NoteData(name = "--", cent = 0f, frequency = 0f, a4 = a4Frequency, style = noteStyle)
        }
        val fraction = (timeSec / durationSec).coerceIn(0f, 1f)
        val colIdx = (fraction * spectrogramColumns.size).toInt().coerceIn(0, spectrogramColumns.lastIndex)
        val slice = spectrogramColumns[colIdx]
        if (slice.isEmpty()) {
            return NoteData(name = "--", cent = 0f, frequency = 0f, a4 = a4Frequency, style = noteStyle)
        }

        var peakIdx = -1
        var peakVal = minEnergyThreshold
        val keyCount = minOf(88, slice.size)
        for (i in 0 until keyCount) {
            val v = slice[i]
            if (v > peakVal) {
                peakVal = v
                peakIdx = i
            }
        }
        if (peakIdx < 0) {
            return NoteData(name = "--", cent = 0f, frequency = 0f, a4 = a4Frequency, style = noteStyle)
        }

        // Parabolic interpolation across neighboring semitone bins for sub-semitone precision
        val refinedOffset = if (peakIdx in 1 until (keyCount - 1)) {
            val alpha = slice[peakIdx - 1]
            val beta = slice[peakIdx]
            val gamma = slice[peakIdx + 1]
            val denom = alpha - 2f * beta + gamma
            if (abs(denom) > 1e-5f) {
                (0.5f * (alpha - gamma) / denom).coerceIn(-0.45f, 0.45f)
            } else {
                0f
            }
        } else {
            0f
        }

        val pianoKeyNumber = (peakIdx + 1) + refinedOffset // 1..88 (A4 = 49)
        val freq = a4Frequency * 2f.pow((pianoKeyNumber - 49f) / 12f)
        return NoteNameFormatter.getNoteData(freq, a4Frequency, noteStyle)
    }

    /**
     * Extracts the dominant pitch at [timeSec] from a viewport-scoped [PianoSpectrogramWindow].
     */
    fun detectPitchFromSpectrogram(
        window: PianoSpectrogramWindow,
        timeSec: Float,
        a4Frequency: Float = 440f,
        noteStyle: NoteNameStyle = NoteNameStyle.Scientific,
        minEnergyThreshold: Float = 0.25f
    ): NoteData {
        val span = (window.endSec - window.startSec).coerceAtLeast(0f)
        if (window.columns.isEmpty() || span <= 0f) {
            return NoteData(name = "--", cent = 0f, frequency = 0f, a4 = a4Frequency, style = noteStyle)
        }
        return detectPitchFromSpectrogram(
            spectrogramColumns = window.columns,
            durationSec = span,
            timeSec = (timeSec - window.startSec).coerceIn(0f, span),
            a4Frequency = a4Frequency,
            noteStyle = noteStyle,
            minEnergyThreshold = minEnergyThreshold
        )
    }

    private fun normalizePowerOfTwo(size: Int): Int {
        val clamped = size.coerceIn(256, 32768)
        var pow2 = 256
        while (pow2 < clamped && pow2 < 32768) {
            pow2 = pow2 shl 1
        }
        return pow2
    }
}

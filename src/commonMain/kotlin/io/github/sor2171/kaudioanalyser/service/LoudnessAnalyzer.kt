package io.github.sor2171.kaudioanalyser.service

import io.github.sor2171.kaudioanalyser.entity.FileLoudnessReport
import io.github.sor2171.kaudioanalyser.entity.LoudnessSnapshot
import io.github.sor2171.kaudioanalyser.entity.LoudnessTimelinePoint
import kotlin.math.ceil

/**
 * Pure-DSP offline loudness analyzer for multi-channel or mono PCM buffers.
 *
 * Reuses [RealtimeLoudnessMeter] under the hood so streaming and offline measurements
 * produce identical ITU-R BS.1770-4 / EBU R128 / ATSC A/85, True Peak, and IEC 61672-1
 * A/C/Z-weighted results.
 */
object LoudnessAnalyzer {

    fun analyze(
        samples: FloatArray,
        sampleRate: Int,
        startSec: Float = 0f,
        endSec: Float = if (sampleRate > 0) samples.size.toFloat() / sampleRate else 0f,
        maxTimelinePoints: Int = 600
    ): FileLoudnessReport {
        return analyze(
            channels = arrayOf(samples),
            sampleRate = sampleRate,
            startSec = startSec,
            endSec = endSec,
            maxTimelinePoints = maxTimelinePoints
        )
    }

    fun analyze(
        channels: Array<FloatArray>,
        sampleRate: Int,
        startSec: Float = 0f,
        endSec: Float = if (sampleRate > 0 && channels.isNotEmpty()) {
            (channels.minOfOrNull { it.size } ?: 0).toFloat() / sampleRate
        } else {
            0f
        },
        maxTimelinePoints: Int = 600
    ): FileLoudnessReport {
        val totalFrames = channels.minOfOrNull { it.size } ?: 0
        if (channels.isEmpty() || totalFrames == 0 || sampleRate <= 0) {
            return FileLoudnessReport(
                startSec = 0f,
                endSec = 0f,
                summary = LoudnessSnapshot.Empty,
                timeline = emptyList()
            )
        }

        val durationSec = totalFrames.toFloat() / sampleRate
        val safeStart = startSec.coerceIn(0f, durationSec)
        val safeEnd = endSec.coerceIn(safeStart, durationSec)
        val startIdx = (safeStart * sampleRate).toInt().coerceIn(0, totalFrames - 1)
        val endIdx = (safeEnd * sampleRate).toInt().coerceIn(startIdx + 1, totalFrames)
        val segmentLen = endIdx - startIdx

        val meter = RealtimeLoudnessMeter(sampleRate = sampleRate, channelCount = channels.size)
        val chunkFrames = (sampleRate / 10).coerceAtLeast(256)
        val rawTimeline = ArrayList<LoudnessTimelinePoint>((segmentLen / chunkFrames) + 2)

        var offset = startIdx
        while (offset < endIdx) {
            val len = minOf(chunkFrames, endIdx - offset)
            meter.processBlock(
                channels = channels,
                startIndex = offset,
                length = len,
                onBlockCompleted = { point ->
                    rawTimeline.add(point.copy(timeSec = safeStart + point.timeSec))
                }
            )
            offset += len
        }

        val rawSummary = meter.currentSnapshot()
        // For offline summaries, report overall Leq as the primary RMS readout so very short
        // or quiet trailing frames do not distort the file/segment summary.
        val offlineRms = rawSummary.zWeightedLeqDb
        val offlineCrest = if (
            offlineRms > LoudnessSnapshot.SILENCE_DB + 1f &&
            rawSummary.maxSamplePeakDb > LoudnessSnapshot.SILENCE_DB + 1f
        ) {
            (rawSummary.maxSamplePeakDb - offlineRms).coerceAtLeast(0f)
        } else {
            0f
        }
        val summary = rawSummary.copy(
            rmsDb = offlineRms,
            samplePeakDb = rawSummary.maxSamplePeakDb,
            truePeakDbTp = rawSummary.maxTruePeakDbTp,
            aWeightedRmsDb = rawSummary.aWeightedLeqDb,
            cWeightedRmsDb = rawSummary.cWeightedLeqDb,
            cWeightedPeakDb = rawSummary.cWeightedMaxPeakDb,
            crestFactorDb = offlineCrest
        )

        val timeline = downsampleTimeline(rawTimeline, maxTimelinePoints)
        return FileLoudnessReport(
            startSec = safeStart,
            endSec = safeEnd,
            summary = summary,
            timeline = timeline
        )
    }

    private fun downsampleTimeline(
        points: List<LoudnessTimelinePoint>,
        maxPoints: Int
    ): List<LoudnessTimelinePoint> {
        if (maxPoints <= 0 || points.size <= maxPoints) return points
        val bucketSize = ceil(points.size.toDouble() / maxPoints).toInt().coerceAtLeast(1)
        val out = ArrayList<LoudnessTimelinePoint>((points.size / bucketSize) + 1)

        var idx = 0
        while (idx < points.size) {
            val end = minOf(idx + bucketSize, points.size)
            val midTime = points[(idx + end - 1) / 2].timeSec

            var maxM = LoudnessSnapshot.SILENCE_DB
            var maxS = LoudnessSnapshot.SILENCE_DB
            var maxPeak = LoudnessSnapshot.SILENCE_DB
            var rmsSum = 0.0
            var rmsCount = 0
            var aSum = 0.0
            var aCount = 0
            var cSum = 0.0
            var cCount = 0

            for (i in idx until end) {
                val p = points[i]
                if (p.momentaryLufs > maxM) maxM = p.momentaryLufs
                if (p.shortTermLufs > maxS) maxS = p.shortTermLufs
                if (p.peakDb > maxPeak) maxPeak = p.peakDb
                if (p.rmsDb > LoudnessSnapshot.SILENCE_DB + 1f) {
                    rmsSum += p.rmsDb
                    rmsCount++
                }
                if (p.aWeightedDb > LoudnessSnapshot.SILENCE_DB + 1f) {
                    aSum += p.aWeightedDb
                    aCount++
                }
                if (p.cWeightedDb > LoudnessSnapshot.SILENCE_DB + 1f) {
                    cSum += p.cWeightedDb
                    cCount++
                }
            }

            out.add(
                LoudnessTimelinePoint(
                    timeSec = midTime,
                    momentaryLufs = maxM,
                    shortTermLufs = maxS,
                    rmsDb = if (rmsCount > 0) (rmsSum / rmsCount).toFloat() else LoudnessSnapshot.SILENCE_DB,
                    peakDb = maxPeak,
                    aWeightedDb = if (aCount > 0) (aSum / aCount).toFloat() else LoudnessSnapshot.SILENCE_DB,
                    cWeightedDb = if (cCount > 0) (cSum / cCount).toFloat() else LoudnessSnapshot.SILENCE_DB
                )
            )
            idx = end
        }
        return out
    }
}

package io.github.sor2171.kaudioanalyser.service

import io.github.sor2171.kaudioanalyser.entity.LoudnessSnapshot
import io.github.sor2171.kaudioanalyser.entity.LoudnessTimelinePoint
import io.github.sor2171.kaudioanalyser.utils.FrequencyWeightingFilter
import io.github.sor2171.kaudioanalyser.utils.KWeightingFilter
import io.github.sor2171.kaudioanalyser.utils.TruePeakDetector
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/**
 * Streaming ITU-R BS.1770-4 / EBU R128 / ATSC A/85 loudness meter with IEC 61672-1
 * A/C/Z-weighted level statistics and 4x oversampled True Peak detection.
 *
 * Uses 100 ms base gating blocks (75% overlap for 400 ms Momentary, 30-block ring for
 * 3 s Short-term) and 0.1 LU resolution histograms for O(1)-memory real-time Integrated
 * loudness and Loudness Range (LRA) computation.
 */
class RealtimeLoudnessMeter(
    val sampleRate: Int,
    val channelCount: Int = 1
) {
    private val safeSampleRate = sampleRate.coerceAtLeast(8000)
    private val safeChannels = channelCount.coerceAtLeast(1)
    private val blockSize = (safeSampleRate / 10).coerceAtLeast(1) // 100 ms base block

    private val channelWeights = buildChannelWeights(safeChannels)
    private val kFilters = Array(safeChannels) { KWeightingFilter(safeSampleRate) }
    private val aFilters = Array(safeChannels) { FrequencyWeightingFilter.createA(safeSampleRate) }
    private val cFilters = Array(safeChannels) { FrequencyWeightingFilter.createC(safeSampleRate) }
    private val truePeakDetector = TruePeakDetector(safeChannels)

    // Current partial 100 ms block accumulators
    private var blockFrameCount = 0
    private val blockKSumSq = DoubleArray(safeChannels)
    private var blockZSumSq = 0.0
    private var blockASumSq = 0.0
    private var blockCSumSq = 0.0
    private var blockSamplePeak = 0f
    private var blockCPeak = 0f
    private var blockTruePeak = 0f

    // Sliding block energy ring buffers (100 ms per slot)
    private val momentaryRing = DoubleArray(MOMENTARY_BLOCKS)
    private var momentaryWriteIdx = 0
    private var completedBlocks = 0

    private val shortTermRing = DoubleArray(SHORT_TERM_BLOCKS)
    private var shortTermWriteIdx = 0

    // 0.1 LU resolution histograms over [-70.0, +10.0] LUFS (O(1) memory)
    private val integratedCounts = LongArray(HIST_BINS)
    private val integratedEnergySums = DoubleArray(HIST_BINS)
    private val lraCounts = LongArray(HIST_BINS)
    private val lraEnergySums = DoubleArray(HIST_BINS)

    // Cumulative totals for Leq (A/C/Z) and elapsed duration
    private var totalFrames = 0L
    private var cumZSumSq = 0.0
    private var cumASumSq = 0.0
    private var cumCSumSq = 0.0
    private var lastActiveChannels = safeChannels

    // Latest display values & peak holds
    private var currentMomentaryLufs = LoudnessSnapshot.SILENCE_DB
    private var currentShortTermLufs = LoudnessSnapshot.SILENCE_DB
    private var currentIntegratedLufs = LoudnessSnapshot.SILENCE_DB
    private var currentLraLu = 0f
    private var maxMomentaryLufs = LoudnessSnapshot.SILENCE_DB
    private var maxShortTermLufs = LoudnessSnapshot.SILENCE_DB

    private var currentRmsDb = LoudnessSnapshot.SILENCE_DB
    private var currentSamplePeakDb = LoudnessSnapshot.SILENCE_DB
    private var maxSamplePeakDb = LoudnessSnapshot.SILENCE_DB
    private var currentTruePeakDbTp = LoudnessSnapshot.SILENCE_DB
    private var maxTruePeakDbTp = LoudnessSnapshot.SILENCE_DB

    private var currentARmsDb = LoudnessSnapshot.SILENCE_DB
    private var maxARmsDb = LoudnessSnapshot.SILENCE_DB
    private var currentCRmsDb = LoudnessSnapshot.SILENCE_DB
    private var currentCPeakDb = LoudnessSnapshot.SILENCE_DB
    private var maxCPeakDb = LoudnessSnapshot.SILENCE_DB

    fun processBlock(
        monoSamples: FloatArray,
        startIndex: Int = 0,
        length: Int = monoSamples.size - startIndex,
        onBlockCompleted: ((LoudnessTimelinePoint) -> Unit)? = null
    ): LoudnessSnapshot {
        val wrapper = arrayOf(monoSamples)
        return processBlock(wrapper, startIndex, length, onBlockCompleted)
    }

    fun processBlock(
        channels: Array<FloatArray>,
        startIndex: Int = 0,
        length: Int = (channels.firstOrNull()?.size ?: 0) - startIndex,
        onBlockCompleted: ((LoudnessTimelinePoint) -> Unit)? = null
    ): LoudnessSnapshot {
        if (channels.isEmpty() || length <= 0) return currentSnapshot()

        val activeChannels = minOf(safeChannels, channels.size)
        lastActiveChannels = activeChannels

        var minLen = length
        for (ch in 0 until activeChannels) {
            val avail = (channels[ch].size - startIndex).coerceAtLeast(0)
            if (avail < minLen) minLen = avail
        }
        if (minLen <= 0) return currentSnapshot()

        val endIdx = startIndex + minLen

        // Track chunk-level instant metrics so sub-100 ms UI updates stay responsive
        var chunkZSumSq = 0.0
        var chunkASumSq = 0.0
        var chunkCSumSq = 0.0
        var chunkSamplePeak = 0f
        var chunkCPeak = 0f
        var chunkTruePeak = 0f

        for (i in startIndex until endIdx) {
            for (ch in 0 until activeChannels) {
                val x = channels[ch][i]
                val xd = x.toDouble()

                val kVal = kFilters[ch].processSample(xd)
                blockKSumSq[ch] += kVal * kVal

                val aVal = aFilters[ch].processSample(xd)
                val aSq = aVal * aVal
                blockASumSq += aSq
                chunkASumSq += aSq
                cumASumSq += aSq

                val cVal = cFilters[ch].processSample(xd)
                val cSq = cVal * cVal
                blockCSumSq += cSq
                chunkCSumSq += cSq
                cumCSumSq += cSq
                val cAbs = abs(cVal).toFloat()
                if (cAbs > blockCPeak) blockCPeak = cAbs
                if (cAbs > chunkCPeak) chunkCPeak = cAbs

                val zSq = xd * xd
                blockZSumSq += zSq
                chunkZSumSq += zSq
                cumZSumSq += zSq

                val sAbs = abs(x)
                if (sAbs > blockSamplePeak) blockSamplePeak = sAbs
                if (sAbs > chunkSamplePeak) chunkSamplePeak = sAbs

                val tp = truePeakDetector.processSample(ch, x)
                if (tp > blockTruePeak) blockTruePeak = tp
                if (tp > chunkTruePeak) chunkTruePeak = tp
            }

            totalFrames++
            blockFrameCount++

            if (blockFrameCount >= blockSize) {
                finalizeBlock(activeChannels, onBlockCompleted)
            }
        }

        // Update instantaneous chunk metrics for responsive UI meters
        val chunkDenom = (minLen.toLong() * activeChannels).toDouble()
        val chunkRmsDb = meanSquareToDb(chunkZSumSq / chunkDenom)
        val chunkARmsDb = meanSquareToDb(chunkASumSq / chunkDenom)
        val chunkCRmsDb = meanSquareToDb(chunkCSumSq / chunkDenom)
        val chunkSamplePeakDb = linearToDb(chunkSamplePeak.toDouble())
        val chunkCPeakDb = linearToDb(chunkCPeak.toDouble())
        val chunkTruePeakDb = linearToDb(chunkTruePeak.toDouble())

        currentRmsDb = chunkRmsDb
        currentARmsDb = chunkARmsDb
        currentCRmsDb = chunkCRmsDb
        currentSamplePeakDb = chunkSamplePeakDb
        currentCPeakDb = chunkCPeakDb
        currentTruePeakDbTp = chunkTruePeakDb

        if (chunkSamplePeakDb > maxSamplePeakDb) maxSamplePeakDb = chunkSamplePeakDb
        if (chunkTruePeakDb > maxTruePeakDbTp) maxTruePeakDbTp = chunkTruePeakDb
        if (chunkCPeakDb > maxCPeakDb) maxCPeakDb = chunkCPeakDb

        return currentSnapshot()
    }

    private fun finalizeBlock(
        activeChannels: Int,
        onBlockCompleted: ((LoudnessTimelinePoint) -> Unit)?
    ) {
        val frames = blockFrameCount.coerceAtLeast(1)
        var weightedKEnergy = 0.0
        for (ch in 0 until activeChannels) {
            weightedKEnergy += channelWeights[ch] * (blockKSumSq[ch] / frames)
            blockKSumSq[ch] = 0.0
        }

        val denom = frames.toDouble() * activeChannels
        val bRmsDb = meanSquareToDb(blockZSumSq / denom)
        val bARmsDb = meanSquareToDb(blockASumSq / denom)
        val bCRmsDb = meanSquareToDb(blockCSumSq / denom)
        val bPeakDb = linearToDb(blockSamplePeak.toDouble())
        val bCPeakDb = linearToDb(blockCPeak.toDouble())
        val bTruePeakDb = linearToDb(blockTruePeak.toDouble())

        currentRmsDb = bRmsDb
        currentARmsDb = bARmsDb
        currentCRmsDb = bCRmsDb
        currentSamplePeakDb = bPeakDb
        currentCPeakDb = bCPeakDb
        currentTruePeakDbTp = bTruePeakDb

        if (bARmsDb > maxARmsDb) maxARmsDb = bARmsDb
        if (bPeakDb > maxSamplePeakDb) maxSamplePeakDb = bPeakDb
        if (bTruePeakDb > maxTruePeakDbTp) maxTruePeakDbTp = bTruePeakDb
        if (bCPeakDb > maxCPeakDb) maxCPeakDb = bCPeakDb

        // Reset block accumulators
        blockFrameCount = 0
        blockZSumSq = 0.0
        blockASumSq = 0.0
        blockCSumSq = 0.0
        blockSamplePeak = 0f
        blockCPeak = 0f
        blockTruePeak = 0f

        completedBlocks++

        // Push into 400 ms Momentary ring
        momentaryRing[momentaryWriteIdx] = weightedKEnergy
        momentaryWriteIdx = (momentaryWriteIdx + 1) % MOMENTARY_BLOCKS

        if (completedBlocks >= MOMENTARY_BLOCKS) {
            var mSum = 0.0
            for (k in 0 until MOMENTARY_BLOCKS) mSum += momentaryRing[k]
            val mEnergy = mSum / MOMENTARY_BLOCKS
            val mLufs = energyToLufs(mEnergy)
            currentMomentaryLufs = mLufs
            if (mLufs > maxMomentaryLufs) maxMomentaryLufs = mLufs

            if (mLufs > ABS_GATE_LUFS) {
                val bin = lufsToBin(mLufs)
                integratedCounts[bin]++
                integratedEnergySums[bin] += mEnergy
                recomputeIntegrated()
            }
        }

        // Push into 3 s Short-term ring
        shortTermRing[shortTermWriteIdx] = weightedKEnergy
        shortTermWriteIdx = (shortTermWriteIdx + 1) % SHORT_TERM_BLOCKS

        if (completedBlocks >= SHORT_TERM_BLOCKS) {
            var sSum = 0.0
            for (k in 0 until SHORT_TERM_BLOCKS) sSum += shortTermRing[k]
            val sEnergy = sSum / SHORT_TERM_BLOCKS
            val sLufs = energyToLufs(sEnergy)
            currentShortTermLufs = sLufs
            if (sLufs > maxShortTermLufs) maxShortTermLufs = sLufs

            if (sLufs > ABS_GATE_LUFS) {
                val bin = lufsToBin(sLufs)
                lraCounts[bin]++
                lraEnergySums[bin] += sEnergy
                recomputeLra()
            }
        }

        if (onBlockCompleted != null) {
            onBlockCompleted(
                LoudnessTimelinePoint(
                    timeSec = totalFrames.toFloat() / safeSampleRate,
                    momentaryLufs = currentMomentaryLufs,
                    shortTermLufs = currentShortTermLufs,
                    rmsDb = bRmsDb,
                    peakDb = bPeakDb,
                    aWeightedDb = bARmsDb,
                    cWeightedDb = bCRmsDb
                )
            )
        }
    }

    private fun recomputeIntegrated() {
        var totalCount = 0L
        var totalEnergy = 0.0
        for (i in 0 until HIST_BINS) {
            val c = integratedCounts[i]
            if (c > 0L) {
                totalCount += c
                totalEnergy += integratedEnergySums[i]
            }
        }
        if (totalCount == 0L || totalEnergy <= 0.0) {
            currentIntegratedLufs = LoudnessSnapshot.SILENCE_DB
            return
        }

        val ungatedLufs = energyToLufs(totalEnergy / totalCount)
        val relThreshold = ungatedLufs - 10.0

        var gatedCount = 0L
        var gatedEnergy = 0.0
        for (i in 0 until HIST_BINS) {
            val c = integratedCounts[i]
            if (c > 0L) {
                val binCenter = binCenterLufs(i)
                if (binCenter >= relThreshold) {
                    gatedCount += c
                    gatedEnergy += integratedEnergySums[i]
                }
            }
        }
        currentIntegratedLufs = if (gatedCount > 0L && gatedEnergy > 0.0) {
            energyToLufs(gatedEnergy / gatedCount)
        } else {
            ungatedLufs
        }
    }

    private fun recomputeLra() {
        var totalCount = 0L
        var totalEnergy = 0.0
        for (i in 0 until HIST_BINS) {
            val c = lraCounts[i]
            if (c > 0L) {
                totalCount += c
                totalEnergy += lraEnergySums[i]
            }
        }
        if (totalCount < 2L || totalEnergy <= 0.0) {
            currentLraLu = 0f
            return
        }

        val ungatedShortLufs = energyToLufs(totalEnergy / totalCount)
        val relThreshold = ungatedShortLufs - 20.0
        val startBin = lufsToBin(relThreshold.toFloat())

        var gatedCount = 0L
        for (i in startBin until HIST_BINS) {
            gatedCount += lraCounts[i]
        }
        if (gatedCount < 2L) {
            currentLraLu = 0f
            return
        }

        val p10 = histogramPercentile(lraCounts, startBin, gatedCount, 0.10)
        val p95 = histogramPercentile(lraCounts, startBin, gatedCount, 0.95)
        currentLraLu = (p95 - p10).coerceAtLeast(0.0).toFloat()
    }

    private fun histogramPercentile(
        counts: LongArray,
        startBin: Int,
        totalCount: Long,
        fraction: Double
    ): Double {
        val target = fraction * totalCount
        var cumulative = 0L
        for (i in startBin until HIST_BINS) {
            val c = counts[i]
            if (c == 0L) continue
            val next = cumulative + c
            if (next >= target) {
                val inside = ((target - cumulative) / c.toDouble()).coerceIn(0.0, 1.0)
                return HIST_MIN_LUFS + (i + inside) * HIST_STEP_LU
            }
            cumulative = next
        }
        return HIST_MAX_LUFS
    }

    fun currentSnapshot(): LoudnessSnapshot {
        val totalDenom = (totalFrames * lastActiveChannels).toDouble()
        val zLeq = if (totalFrames > 0L) meanSquareToDb(cumZSumSq / totalDenom) else LoudnessSnapshot.SILENCE_DB
        val aLeq = if (totalFrames > 0L) meanSquareToDb(cumASumSq / totalDenom) else LoudnessSnapshot.SILENCE_DB
        val cLeq = if (totalFrames > 0L) meanSquareToDb(cumCSumSq / totalDenom) else LoudnessSnapshot.SILENCE_DB

        val crestDb = if (currentRmsDb > LoudnessSnapshot.SILENCE_DB + 1f && currentSamplePeakDb > LoudnessSnapshot.SILENCE_DB + 1f) {
            (currentSamplePeakDb - currentRmsDb).coerceAtLeast(0f)
        } else {
            0f
        }

        val plrLu = if (currentIntegratedLufs > ABS_GATE_LUFS && maxTruePeakDbTp > LoudnessSnapshot.SILENCE_DB + 1f) {
            (maxTruePeakDbTp - currentIntegratedLufs).coerceAtLeast(0f)
        } else {
            0f
        }

        return LoudnessSnapshot(
            momentaryLufs = currentMomentaryLufs,
            shortTermLufs = currentShortTermLufs,
            integratedLufs = currentIntegratedLufs,
            loudnessRangeLu = currentLraLu,
            maxMomentaryLufs = maxMomentaryLufs,
            maxShortTermLufs = maxShortTermLufs,
            rmsDb = currentRmsDb,
            samplePeakDb = currentSamplePeakDb,
            maxSamplePeakDb = maxSamplePeakDb,
            truePeakDbTp = currentTruePeakDbTp,
            maxTruePeakDbTp = maxTruePeakDbTp,
            crestFactorDb = crestDb,
            plrLu = plrLu,
            aWeightedRmsDb = currentARmsDb,
            aWeightedLeqDb = aLeq,
            aWeightedMaxDb = maxARmsDb,
            cWeightedRmsDb = currentCRmsDb,
            cWeightedLeqDb = cLeq,
            cWeightedPeakDb = currentCPeakDb,
            cWeightedMaxPeakDb = maxCPeakDb,
            zWeightedLeqDb = zLeq,
            elapsedSec = totalFrames.toFloat() / safeSampleRate
        )
    }

    fun reset() {
        for (ch in 0 until safeChannels) {
            kFilters[ch].reset()
            aFilters[ch].reset()
            cFilters[ch].reset()
        }
        truePeakDetector.reset()

        blockFrameCount = 0
        blockKSumSq.fill(0.0)
        blockZSumSq = 0.0
        blockASumSq = 0.0
        blockCSumSq = 0.0
        blockSamplePeak = 0f
        blockCPeak = 0f
        blockTruePeak = 0f

        momentaryRing.fill(0.0)
        momentaryWriteIdx = 0
        shortTermRing.fill(0.0)
        shortTermWriteIdx = 0
        completedBlocks = 0

        integratedCounts.fill(0L)
        integratedEnergySums.fill(0.0)
        lraCounts.fill(0L)
        lraEnergySums.fill(0.0)

        totalFrames = 0L
        cumZSumSq = 0.0
        cumASumSq = 0.0
        cumCSumSq = 0.0

        currentMomentaryLufs = LoudnessSnapshot.SILENCE_DB
        currentShortTermLufs = LoudnessSnapshot.SILENCE_DB
        currentIntegratedLufs = LoudnessSnapshot.SILENCE_DB
        currentLraLu = 0f
        maxMomentaryLufs = LoudnessSnapshot.SILENCE_DB
        maxShortTermLufs = LoudnessSnapshot.SILENCE_DB

        currentRmsDb = LoudnessSnapshot.SILENCE_DB
        currentSamplePeakDb = LoudnessSnapshot.SILENCE_DB
        maxSamplePeakDb = LoudnessSnapshot.SILENCE_DB
        currentTruePeakDbTp = LoudnessSnapshot.SILENCE_DB
        maxTruePeakDbTp = LoudnessSnapshot.SILENCE_DB

        currentARmsDb = LoudnessSnapshot.SILENCE_DB
        maxARmsDb = LoudnessSnapshot.SILENCE_DB
        currentCRmsDb = LoudnessSnapshot.SILENCE_DB
        currentCPeakDb = LoudnessSnapshot.SILENCE_DB
        maxCPeakDb = LoudnessSnapshot.SILENCE_DB
    }

    companion object {
        private const val MOMENTARY_BLOCKS = 4   // 4 * 100 ms = 400 ms
        private const val SHORT_TERM_BLOCKS = 30 // 30 * 100 ms = 3.0 s
        private const val ABS_GATE_LUFS = -70.0
        private const val LUFS_OFFSET = -0.691

        private const val HIST_MIN_LUFS = -70.0
        private const val HIST_MAX_LUFS = 10.0
        private const val HIST_STEP_LU = 0.1
        private const val HIST_BINS = 800

        private fun buildChannelWeights(channels: Int): DoubleArray = when (channels) {
            1 -> doubleArrayOf(1.0)
            2 -> doubleArrayOf(1.0, 1.0)
            3 -> doubleArrayOf(1.0, 1.0, 1.0)
            4 -> doubleArrayOf(1.0, 1.0, 1.41, 1.41)
            5 -> doubleArrayOf(1.0, 1.0, 1.0, 1.41, 1.41)
            6 -> doubleArrayOf(1.0, 1.0, 1.0, 0.0, 1.41, 1.41)
            else -> DoubleArray(channels) { idx ->
                when (idx) {
                    3 -> 0.0
                    4, 5 -> 1.41
                    else -> 1.0
                }
            }
        }

        private fun lufsToBin(lufs: Float): Int {
            return ((lufs - HIST_MIN_LUFS) / HIST_STEP_LU).toInt().coerceIn(0, HIST_BINS - 1)
        }

        private fun binCenterLufs(bin: Int): Double {
            return HIST_MIN_LUFS + (bin + 0.5) * HIST_STEP_LU
        }

        fun linearToDb(linear: Double): Float {
            if (linear <= 1e-6) return LoudnessSnapshot.SILENCE_DB
            return (20.0 * log10(linear)).toFloat().coerceAtLeast(LoudnessSnapshot.SILENCE_DB)
        }

        fun meanSquareToDb(meanSquare: Double): Float {
            if (meanSquare <= 1e-12) return LoudnessSnapshot.SILENCE_DB
            return (10.0 * log10(meanSquare)).toFloat().coerceAtLeast(LoudnessSnapshot.SILENCE_DB)
        }

        fun energyToLufs(weightedMeanSquare: Double): Float {
            if (weightedMeanSquare <= 1e-12) return LoudnessSnapshot.SILENCE_DB
            return (LUFS_OFFSET + 10.0 * log10(weightedMeanSquare))
                .toFloat()
                .coerceAtLeast(LoudnessSnapshot.SILENCE_DB)
        }

        /** Converts a dB/LUFS value to linear energy power ratio (used for averaging). */
        internal fun lufsToEnergy(lufs: Float): Double {
            if (lufs <= LoudnessSnapshot.SILENCE_DB + 1f) return 0.0
            return 10.0.pow((lufs - LUFS_OFFSET) / 10.0)
        }
    }
}

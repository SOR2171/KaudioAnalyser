package io.github.sor2171.kaudioanalyser

import io.github.sor2171.kaudioanalyser.entity.LoudnessSnapshot
import io.github.sor2171.kaudioanalyser.service.LoudnessAnalyzer
import io.github.sor2171.kaudioanalyser.service.RealtimeLoudnessMeter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

class LoudnessAnalyzerTest {

    private fun generateSine(
        sampleRate: Int,
        durationSec: Double,
        freqHz: Double,
        amplitude: Double,
        phaseRad: Double = 0.0
    ): FloatArray {
        val count = (sampleRate * durationSec).toInt()
        val omega = 2.0 * PI * freqHz / sampleRate
        return FloatArray(count) { n ->
            (amplitude * sin(omega * n + phaseRad)).toFloat()
        }
    }

    @Test
    fun testSine1kHzMonoAndStereoReferenceLevels() {
        val sr = 48000
        val amp = 0.5 // -6.02 dBFS peak, -9.03 dBFS RMS
        val mono = generateSine(sr, 4.0, 1000.0, amp)

        val monoReport = LoudnessAnalyzer.analyze(mono, sr)
        val ms = monoReport.summary
        assertTrue(abs(ms.rmsDb - (-9.03f)) < 0.15f, "Mono RMS expected -9.03, got ${ms.rmsDb}")
        assertTrue(abs(ms.maxSamplePeakDb - (-6.02f)) < 0.1f, "Mono Peak expected -6.02, got ${ms.maxSamplePeakDb}")
        assertTrue(abs(ms.maxTruePeakDbTp - (-6.02f)) < 0.15f, "Mono True Peak expected -6.02, got ${ms.maxTruePeakDbTp}")
        assertTrue(abs(ms.integratedLufs - (-9.03f)) < 0.2f, "Mono LUFS expected -9.03, got ${ms.integratedLufs}")
        assertTrue(abs(ms.aWeightedLeqDb - (-9.03f)) < 0.2f, "A-weighted 1kHz expected -9.03, got ${ms.aWeightedLeqDb}")
        assertTrue(abs(ms.cWeightedLeqDb - (-9.03f)) < 0.2f, "C-weighted 1kHz expected -9.03, got ${ms.cWeightedLeqDb}")
        assertTrue(abs(ms.zWeightedLeqDb - (-9.03f)) < 0.15f, "Z-weighted 1kHz expected -9.03, got ${ms.zWeightedLeqDb}")
        assertTrue(abs(ms.crestFactorDb - 3.01f) < 0.15f, "Crest expected 3.01, got ${ms.crestFactorDb}")

        // Dual-mono stereo sums power across L and R (+3.01 LU)
        val stereo = arrayOf(mono.copyOf(), mono.copyOf())
        val stereoReport = LoudnessAnalyzer.analyze(stereo, sr)
        val ss = stereoReport.summary
        assertTrue(abs(ss.integratedLufs - (-6.02f)) < 0.2f, "Stereo LUFS expected -6.02, got ${ss.integratedLufs}")
        assertTrue(abs(ss.rmsDb - (-9.03f)) < 0.15f, "Stereo avg RMS expected -9.03, got ${ss.rmsDb}")
    }

    @Test
    fun testIec61672AAndCWeightingAt100Hz() {
        val sr = 48000
        val sine100 = generateSine(sr, 3.0, 100.0, 0.5)
        val report = LoudnessAnalyzer.analyze(sine100, sr)
        val s = report.summary

        val aRel = s.aWeightedLeqDb - s.zWeightedLeqDb
        val cRel = s.cWeightedLeqDb - s.zWeightedLeqDb
        // IEC 61672-1 table: at 100 Hz, A = -19.1 dB, C = -0.3 dB
        assertTrue(abs(aRel - (-19.1f)) < 0.5f, "A-weighting @100Hz expected -19.1 dB, got $aRel dB")
        assertTrue(abs(cRel - (-0.3f)) < 0.4f, "C-weighting @100Hz expected -0.3 dB, got $cRel dB")
    }

    @Test
    fun testMultiSampleRateConsistency() {
        val rates = listOf(48000, 44100, 22050, 16000)
        for (sr in rates) {
            val sine = generateSine(sr, 3.5, 1000.0, 0.5)
            val report = LoudnessAnalyzer.analyze(sine, sr)
            val i = report.summary.integratedLufs
            assertTrue(abs(i - (-9.03f)) < 0.2f, "Sample rate $sr Hz LUFS expected -9.03, got $i")
        }
    }

    @Test
    fun testInterSampleTruePeakDetection() {
        val sr = 48000
        // fs/4 sine shifted by pi/4: discrete samples are +/- 0.7071 (-3.01 dBFS), true peak is 1.0 (0.0 dBTP)
        val signal = generateSine(sr, 0.5, sr / 4.0, 1.0, phaseRad = PI / 4.0)
        val report = LoudnessAnalyzer.analyze(signal, sr)
        val s = report.summary

        assertTrue(abs(s.maxSamplePeakDb - (-3.01f)) < 0.05f, "Expected sample peak -3.01, got ${s.maxSamplePeakDb}")
        assertTrue(s.maxTruePeakDbTp > -0.25f, "Expected true peak near 0.0 dBTP, got ${s.maxTruePeakDbTp}")
    }

    @Test
    fun testGatingAndLoudnessRange() {
        val sr = 48000
        val silence = FloatArray(sr * 4)
        val quiet = generateSine(sr, 4.0, 1000.0, 0.0631) // ~-24 dBFS peak / -27 dBFS RMS
        val loud = generateSine(sr, 4.0, 1000.0, 0.2512)  // ~-12 dBFS peak / -15 dBFS RMS
        val combined = silence + quiet + loud

        val report = LoudnessAnalyzer.analyze(combined, sr)
        val s = report.summary

        assertTrue(s.integratedLufs > -22f, "Silence & relative gating should exclude quiet sections: ${s.integratedLufs}")
        assertTrue(s.integratedLufs < -14f, "Integrated should stay below peak segment: ${s.integratedLufs}")
        assertTrue(s.loudnessRangeLu > 6f, "Expected significant LRA across 12 dB jump, got ${s.loudnessRangeLu}")
        assertTrue(report.timeline.isNotEmpty(), "Timeline should contain points")
    }

    @Test
    fun testStreamingMatchesOfflineAcrossChunkSizes() {
        val sr = 48000
        val left = generateSine(sr, 4.0, 440.0, 0.4) + generateSine(sr, 4.0, 880.0, 0.2)
        val right = generateSine(sr, 4.0, 440.0, 0.35) + generateSine(sr, 4.0, 880.0, 0.18)
        val stereo = arrayOf(left, right)

        val offline = LoudnessAnalyzer.analyze(stereo, sr, maxTimelinePoints = 2000).summary

        val chunkSizes = listOf(333, 1024, 4096)
        for (chunk in chunkSizes) {
            val meter = RealtimeLoudnessMeter(sr, 2)
            var idx = 0
            while (idx < left.size) {
                val len = minOf(chunk, left.size - idx)
                meter.processBlock(stereo, startIndex = idx, length = len)
                idx += len
            }
            val live = meter.currentSnapshot()
            assertTrue(abs(live.integratedLufs - offline.integratedLufs) < 0.05f, "Integrated mismatch for chunk $chunk")
            assertTrue(abs(live.loudnessRangeLu - offline.loudnessRangeLu) < 0.05f, "LRA mismatch for chunk $chunk")
            assertTrue(abs(live.maxTruePeakDbTp - offline.maxTruePeakDbTp) < 0.05f, "TP mismatch for chunk $chunk")
            assertTrue(abs(live.aWeightedLeqDb - offline.aWeightedLeqDb) < 0.05f, "LAeq mismatch for chunk $chunk")
            assertTrue(abs(live.cWeightedLeqDb - offline.cWeightedLeqDb) < 0.05f, "LCeq mismatch for chunk $chunk")
            assertTrue(live.integratedLufs > LoudnessSnapshot.SILENCE_DB + 1f)
        }
    }
}

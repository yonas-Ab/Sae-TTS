package com.example

import com.example.benchmark.BenchmarkPresets
import com.example.data.ModelManifest
import com.example.data.TtsModelId
import com.example.phoneme.PhonemeAnalyzer
import com.example.phoneme.VrmViseme
import com.example.tts.EmotionReferenceEntry
import com.example.tts.GptSovitsManifestParser
import com.example.tts.TtsSynthesisOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

class ExampleUnitTest {

    @Test
    fun realTimeFactorCalculationIsAccurate() {
        val output = TtsSynthesisOutput(
            samples = FloatArray(24000),
            sampleRate = 24000,
            synthesisTimeMs = 500L,
            timeToFirstAudioMs = 500L,
            audioDurationMs = 1000L,
            speakerId = 0,
            speakerName = "Bella",
        )
        assertEquals(0.5, output.realTimeFactor, 0.0001)
    }

    @Test
    fun allManifestModelsHaveValidHttpsArchiveUrlsAndSpeakers() {
        assertEquals(4, ModelManifest.allModels.size)
        ModelManifest.allModels.forEach { spec ->
            assertTrue(
                spec.archiveUrl.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/") ||
                    spec.archiveUrl.startsWith("https://huggingface.co/MekaHime/MekaHime_Amika"),
            )
            assertTrue(spec.defaultSpeakers.isNotEmpty())
            assertFalse(spec.isStreamingSupported)
            if (spec.id == TtsModelId.MEKAHIME_AMIKA) {
                assertTrue(spec.supportsEmotionConditioning)
            } else {
                assertFalse(spec.supportsEmotionConditioning)
            }
        }
    }

    @Test
    fun emotionRoutingParsesTagAndFallsBackToNeutral1() {
        val manifest = mapOf(
            "neutral1" to EmotionReferenceEntry("neutral1", "references/neutral1.wav", "你好呀", "zh"),
            "happy2" to EmotionReferenceEntry("happy2", "references/happy2.wav", "太棒了！", "zh"),
        )

        val happy = GptSovitsManifestParser.parseEmotionAndText("【happy2】Hello Amika!", null, manifest)
        assertEquals("happy2", happy.emotionTag)
        assertEquals("Hello Amika!", happy.cleanText)
        assertFalse(happy.fellBackToNeutral)
        assertEquals("太棒了！", happy.reference?.promptText)

        val unknown = GptSovitsManifestParser.parseEmotionAndText("【nonexistent_tag】Good morning.", null, manifest)
        assertEquals("neutral1", unknown.emotionTag)
        assertEquals("Good morning.", unknown.cleanText)
        assertTrue(unknown.fellBackToNeutral)

        val noTag = GptSovitsManifestParser.parseEmotionAndText("Plain sentence without tag", null, manifest)
        assertEquals("neutral1", noTag.emotionTag)
        assertEquals("Plain sentence without tag", noTag.cleanText)
        assertTrue(noTag.fellBackToNeutral)
    }

    @Test
    fun wavNormalizationPadsShortClipsAndTrimsLongClipsTo3To10sWindow() {
        val tmpDir = Files.createTempDirectory("sae_wav_test").toFile()
        try {
            val shortWav = File(tmpDir, "short.wav")
            val longWav = File(tmpDir, "long.wav")
            val shortNorm = File(tmpDir, "short_norm.wav")
            val longNorm = File(tmpDir, "long_norm.wav")

            writeSilenceWav(shortWav, sampleRate = 16000, durationSec = 1.5)
            writeSilenceWav(longWav, sampleRate = 16000, durationSec = 12.0)

            assertTrue(GptSovitsManifestParser.normalizeReferenceWavTo3To10s(shortWav, shortNorm))
            assertTrue(GptSovitsManifestParser.normalizeReferenceWavTo3To10s(longWav, longNorm))

            val shortDur = GptSovitsManifestParser.inspectWavDurationSeconds(shortNorm)
            val longDur = GptSovitsManifestParser.inspectWavDurationSeconds(longNorm)
            assertNotNull(shortDur)
            assertNotNull(longDur)
            assertTrue("Expected >= 3.0s, got $shortDur", shortDur!! in 3.0..10.0)
            assertTrue("Expected <= 10.0s, got $longDur", longDur!! in 3.0..10.0)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun phonemeAnalyzerReportsNoModelTimestampsAndMapsVrmVisemes() {
        val analyzer = PhonemeAnalyzer()
        val report = analyzer.analyzeText("Hello Sae", sharedLexiconFile = null, tokensFile = null)
        assertFalse(report.supportsRealModelTimestamps)
        assertEquals(2, report.wordTokens.size)
        assertTrue(analyzer.mapIpaToVrmVisemes("ɑi").containsAll(listOf(VrmViseme.AA, VrmViseme.IH)))
    }

    @Test
    fun presetsCoverAllRequiredCategories() {
        assertEquals(6, BenchmarkPresets.speechTestSentences.size)
        assertEquals(3, BenchmarkPresets.comparisonPresets.size)
    }

    private fun writeSilenceWav(file: File, sampleRate: Int, durationSec: Double) {
        val numFrames = (sampleRate * durationSec).toInt()
        val dataSize = numFrames * 2
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { dos ->
            dos.writeBytes("RIFF")
            writeIntLE(dos, 36 + dataSize)
            dos.writeBytes("WAVE")
            dos.writeBytes("fmt ")
            writeIntLE(dos, 16)
            writeShortLE(dos, 1)
            writeShortLE(dos, 1)
            writeIntLE(dos, sampleRate)
            writeIntLE(dos, sampleRate * 2)
            writeShortLE(dos, 2)
            writeShortLE(dos, 16)
            dos.writeBytes("data")
            writeIntLE(dos, dataSize)
            dos.write(ByteArray(dataSize))
        }
    }

    private fun writeIntLE(dos: DataOutputStream, value: Int) {
        dos.write(value and 0xFF)
        dos.write((value ushr 8) and 0xFF)
        dos.write((value ushr 16) and 0xFF)
        dos.write((value ushr 24) and 0xFF)
    }

    private fun writeShortLE(dos: DataOutputStream, value: Int) {
        dos.write(value and 0xFF)
        dos.write((value ushr 8) and 0xFF)
    }
}

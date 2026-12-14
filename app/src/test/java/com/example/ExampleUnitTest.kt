package com.example

import com.example.audio.WavAndAudioChunkProcessor
import com.example.benchmark.BenchmarkPresets
import com.example.data.ModelManifest
import com.example.data.TtsModelId
import com.example.phoneme.PhonemeAnalyzer
import com.example.phoneme.VrmViseme
import com.example.server.LocalTtsHttpServer
import com.example.server.NoReadyModelException
import com.example.server.SynthesizedAudioResult
import com.example.server.TtsServerBackend
import com.example.tts.EmotionReferenceEntry
import com.example.tts.GptSovitsManifestParser
import com.example.tts.TtsSynthesisOutput
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sin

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

    @Test
    fun gptSovitsOfflineFrontendTokenizesEnJaZhWithoutNetwork() {
        val symbolToId = mapOf(
            "UNK" to 0L,
            "," to 1L,
            "." to 2L,
            "HH" to 10L,
            "EH1" to 11L,
            "L" to 12L,
            "AO1" to 13L,
            "k" to 20L,
            "o" to 21L,
            "N" to 22L,
            "n" to 23L,
            "i" to 24L,
            "ch" to 25L,
            "a" to 26L,
            "ni3" to 30L,
            "h" to 31L,
            "ao3" to 32L,
        )
        val frontend = com.example.tts.GptSovitsTextFrontend(
            symbolToId = symbolToId,
            enLexicon = mapOf("hello" to listOf("HH", "EH1", "L", "AO1")),
            zhCharPinyin = mapOf("你" to listOf("n", "i3"), "好" to listOf("h", "ao3")),
        )
        val enOut = frontend.encode("Hello.", "en")
        assertEquals(listOf(10L, 11L, 12L, 13L, 2L), enOut.phonemeIds.toList())

        val jaOut = frontend.encode("こんにちは", "ja")
        assertTrue(jaOut.symbols.containsAll(listOf("k", "o", "N", "n", "i", "ch", "a")))

        val zhOut = frontend.encode("你好。", "zh")
        assertTrue(zhOut.symbols.containsAll(listOf("n", "i3", "h", "ao3", ".")))
    }

    @Test
    fun gptSovitsOnnxBundleDetectsMissingAndReadyFilesOffline() {
        val tmpDir = Files.createTempDirectory("sae_onnx_bundle_test").toFile()
        try {
            val missingBundle = com.example.tts.GptSovitsTtsEngine.inspectOnnxBundle(tmpDir)
            assertFalse(missingBundle.isReady)
            assertEquals(6, missingBundle.missingFiles.size)

            val onnxDir = File(tmpDir, "onnx").apply { mkdirs() }
            listOf(
                "cnhubert.onnx",
                "t2s_encoder.onnx",
                "t2s_first_stage_decoder.onnx",
                "t2s_stage_decoder.onnx",
                "vits.onnx",
                "symbols.json",
            ).forEach { File(onnxDir, it).writeText("dummy") }

            val readyBundle = com.example.tts.GptSovitsTtsEngine.inspectOnnxBundle(tmpDir)
            assertTrue(readyBundle.isReady)
            assertTrue(readyBundle.missingFiles.isEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun wavChunkProcessorSplitsTrimsPitchShiftsAndWritesValidRiffHeader() {
        val chunks = WavAndAudioChunkProcessor.splitTextIntoFastSpeechChunks(
            "【happy2】Hello Sae, welcome back today! Let's stream fast audio chunks smoothly.",
            targetMaxWords = 5,
        )
        assertTrue("Expected >= 3 short chunks, got ${chunks.size}", chunks.size >= 3)
        assertTrue(chunks.all { it.startsWith("【happy2】") })

        val sampleRate = 24000
        // 0.25s silence + 0.5s 440Hz tone + 0.25s silence
        val total = sampleRate
        val raw = FloatArray(total) { idx ->
            if (idx in (sampleRate / 4) until (3 * sampleRate / 4)) {
                (0.4 * sin(2.0 * Math.PI * 440.0 * idx / sampleRate)).toFloat()
            } else {
                0.0f
            }
        }
        val trimmed = WavAndAudioChunkProcessor.trimDeadSilence(raw, sampleRate)
        assertTrue("Expected silence trimmed (< 15000 samples), got ${trimmed.size}", trimmed.size in 11500..14500)

        val shifted = WavAndAudioChunkProcessor.pitchShiftPreservingDuration(trimmed, sampleRate, 1.1f)
        assertEquals(trimmed.size, shifted.size)

        val wavBytes = WavAndAudioChunkProcessor.encodePcm16WavBytes(shifted, sampleRate)
        assertValidPcm16RiffWav(wavBytes, expectedSampleRate = sampleRate)
    }

    @Test
    fun localHttpServerHealthRespondsFastAndStreamsNdjsonWavChunks() {
        val synthCalls = AtomicInteger(0)
        val backend = object : TtsServerBackend {
            override suspend fun synthesizeChunk(
                text: String,
                voice: String,
                rate: Float,
                pitch: Float,
            ): SynthesizedAudioResult {
                val callIndex = synthCalls.incrementAndGet()
                // Hold briefly to confirm concurrent /health stays non-blocking
                Thread.sleep(60L)
                val sr = 24000
                val samples = FloatArray(sr / 2) { i ->
                    if (i in 1200 until (sr / 2 - 1200)) {
                        (0.35 * sin(2.0 * Math.PI * (330.0 + callIndex * 40) * i / sr)).toFloat()
                    } else {
                        0f
                    }
                }
                return SynthesizedAudioResult(
                    samples = samples,
                    sampleRate = sr,
                    modelLabel = "TestModel ($voice)",
                    speakerLabel = voice,
                )
            }

            override fun currentVoiceSummary(): String = "TestModel"
        }

        val server = LocalTtsHttpServer(
            bindHost = LocalTtsHttpServer.DEFAULT_HOST,
            port = 0, // Ephemeral free port for test isolation
            backend = backend,
        )
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.boundPort}"
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()

            // 1. GET /health
            val healthStart = System.nanoTime()
            client.newCall(Request.Builder().url("$baseUrl/health").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body?.string().orEmpty()
                val obj = Json.parseToJsonElement(body) as JsonObject
                assertEquals("ok", obj["status"]?.jsonPrimitive?.content)
            }
            val healthMs = (System.nanoTime() - healthStart) / 1_000_000L
            assertTrue("GET /health took ${healthMs}ms (>1000ms)", healthMs < 1000L)

            // 2. POST /tts with optional defaults omitted (stream defaults to true, voice="sae", rate=1.0, pitch=1.1)
            val streamReqBody = """{"text":"First phrase plays quickly. Second phrase follows seamlessly, and third finishes."}"""
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            client.newCall(Request.Builder().url("$baseUrl/tts").post(streamReqBody).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                assertTrue("Expected application/x-ndjson, got $contentType", contentType.startsWith("application/x-ndjson"))

                val lines = BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8))
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .toList()
                assertTrue("Expected >= 2 NDJSON chunks, got ${lines.size}", lines.size >= 2)

                lines.forEachIndexed { idx, line ->
                    val json = Json.parseToJsonElement(line) as JsonObject
                    assertEquals("audio/wav", json["mime_type"]?.jsonPrimitive?.content)
                    if (idx == 0) {
                        assertNotNull(json["text"])
                    } else {
                        assertFalse("Follow-up chunk should omit unchanged 'text'", json.containsKey("text"))
                    }
                    val b64 = json["audio_base64"]!!.jsonPrimitive.content
                    val wavBytes = Base64.getDecoder().decode(b64)
                    assertValidPcm16RiffWav(wavBytes, expectedSampleRate = 24000)
                }
            }

            // 3. POST /tts single-clip fallback (stream = false)
            val singleReqBody = """{"text":"Single clip fallback test.","stream":false,"voice":"sae","rate":1.0,"pitch":1.0}"""
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            client.newCall(Request.Builder().url("$baseUrl/tts").post(singleReqBody).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                assertTrue("Expected audio/wav, got $contentType", contentType.startsWith("audio/wav"))
                val wavBytes = resp.body!!.bytes()
                assertValidPcm16RiffWav(wavBytes, expectedSampleRate = 24000)
            }

            // 4. POST /tts blank text -> HTTP 400 JSON error (never HTTP 200)
            val badReqBody = """{"text":"   "}""".toRequestBody("application/json; charset=utf-8".toMediaType())
            client.newCall(Request.Builder().url("$baseUrl/tts").post(badReqBody).build()).execute().use { resp ->
                assertEquals(400, resp.code)
                val body = resp.body?.string().orEmpty()
                assertTrue(body.contains("error"))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun localHttpServerReturns503WhenNoModelReady() {
        val server = LocalTtsHttpServer(
            bindHost = LocalTtsHttpServer.DEFAULT_HOST,
            port = 0,
            backend = object : TtsServerBackend {
                override suspend fun synthesizeChunk(
                    text: String,
                    voice: String,
                    rate: Float,
                    pitch: Float,
                ): SynthesizedAudioResult {
                    throw NoReadyModelException("No model installed")
                }

                override fun currentVoiceSummary(): String = "None"
            },
        )
        server.start()
        try {
            val client = OkHttpClient()
            val req = Request.Builder()
                .url("http://127.0.0.1:${server.boundPort}/tts")
                .post("""{"text":"Hello"}""".toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                assertEquals(503, resp.code)
                val body = resp.body?.string().orEmpty()
                assertTrue(body.contains("No model installed"))
            }
        } finally {
            server.stop()
        }
    }

    private fun assertValidPcm16RiffWav(wavBytes: ByteArray, expectedSampleRate: Int) {
        assertTrue("WAV shorter than 44-byte RIFF header: ${wavBytes.size}", wavBytes.size > 44)
        assertEquals("RIFF", String(wavBytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wavBytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wavBytes, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wavBytes, 36, 4, Charsets.US_ASCII))
        val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        val riffChunkSize = bb.getInt(4)
        val audioFormat = bb.getShort(20).toInt()
        val channels = bb.getShort(22).toInt()
        val sampleRate = bb.getInt(24)
        val bitsPerSample = bb.getShort(34).toInt()
        val dataSize = bb.getInt(40)
        assertEquals(wavBytes.size - 8, riffChunkSize)
        assertEquals(1, audioFormat)
        assertEquals(1, channels)
        assertEquals(expectedSampleRate, sampleRate)
        assertEquals(16, bitsPerSample)
        assertEquals(wavBytes.size - 44, dataSize)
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

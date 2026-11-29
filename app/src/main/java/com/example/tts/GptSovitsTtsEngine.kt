package com.example.tts

import com.example.data.ModelManifest
import com.example.data.SpeakerProfile
import com.example.data.TtsModelSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * GPT-SoVITS v2ProPlus inference engine interface for MekaHime_Amika (.ckpt + .pth).
 *
 * Loads local model manifest, weights verification, and `references/emotions.json` emotion routing
 * from `.Sae-tts/models/mekahime-amika/`, then dispatches synthesis requests across EN/JA/ZH
 * using Chinese reference transcripts via the local/LAN GPT-SoVITS bridge (`scripts/gpt_sovits_bridge_server.py`).
 */
class GptSovitsTtsEngine : TtsEngine {

    override val modelSpec: TtsModelSpec = ModelManifest.mekahimeAmika
    override val isStreaming: Boolean = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var activeModelDir: File? = null

    @Volatile
    private var activeCall: Call? = null

    private var characterManifest: ParsedCharacterManifest? = null
    private var emotionsManifest: Map<String, EmotionReferenceEntry> = emptyMap()
    private var normalizedClipCount: Int = 0
    private var lastSampleRate: Int = 32000

    override suspend fun initialize(
        modelDir: File,
        sharedLexiconFile: File?,
        numThreads: Int,
    ): TtsInitMetrics = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val ckpt = File(modelDir, "MekaHime_Amika.ckpt")
        val pth = File(modelDir, "MekaHime_Amika.pth")
        val charJson = File(modelDir, "character.json")
        val emotionsJson = File(modelDir, "references/emotions.json")

        require(ckpt.exists() && ckpt.length() > 0L) {
            "Missing MekaHime_Amika.ckpt in ${modelDir.absolutePath}"
        }
        require(pth.exists() && pth.length() > 0L) {
            "Missing MekaHime_Amika.pth in ${modelDir.absolutePath}"
        }
        require(emotionsJson.exists() && emotionsJson.length() > 0L) {
            "Missing references/emotions.json in ${modelDir.absolutePath}"
        }

        characterManifest = GptSovitsManifestParser.parseCharacterJson(charJson)
        emotionsManifest = GptSovitsManifestParser.parseEmotionsJson(emotionsJson)
        require(emotionsManifest.isNotEmpty()) {
            "Parsed 0 emotion mappings from ${emotionsJson.absolutePath}"
        }

        // Ensure reference clips outside 3–10s have padded/trimmed copies ready
        normalizedClipCount = GptSovitsManifestParser.prepareNormalizedReferences(modelDir)
        activeModelDir = modelDir
        initialized = true

        val initMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val charName = characterManifest?.name ?: "MekaHime Amika"
        val info = buildString {
            append("GPT-SoVITS v2ProPlus ($charName) • ")
            append("${emotionsManifest.size} emotions loaded")
            if (normalizedClipCount > 0) append(" • $normalizedClipCount refs normalized (3–10s)")
            append(" • EN/JA/ZH bridge")
        }

        TtsInitMetrics(
            initDurationMs = initMs,
            sampleRate = lastSampleRate,
            numSpeakers = 1,
            backendInfo = info,
        )
    }

    override suspend fun synthesize(
        text: String,
        speakerId: Int,
        speed: Float,
        extraParams: Map<String, String>,
    ): TtsSynthesisOutput = withContext(Dispatchers.IO) {
        check(initialized && activeModelDir != null) {
            "MekaHime Amika GPT-SoVITS manifest is not initialized."
        }
        val endpointUrl = (extraParams["endpoint_url"] ?: "http://127.0.0.1:9880").trim().trimEnd('/')
        require(endpointUrl.startsWith("http://") || endpointUrl.startsWith("https://")) {
            "Invalid GPT-SoVITS bridge URL: '$endpointUrl'. Configure it in Settings."
        }
        val textLang = (extraParams["text_lang"] ?: "en").let {
            if (it in listOf("en", "ja", "zh")) it else "en"
        }
        val explicitEmotion = extraParams["emotion_tag"]
        val route = GptSovitsManifestParser.parseEmotionAndText(
            rawText = text,
            explicitEmotion = explicitEmotion,
            manifest = emotionsManifest,
        )
        require(route.cleanText.isNotBlank()) {
            "Synthesis text cannot be empty after removing the 【emotion】 tag."
        }

        val reqJson = JSONObject().apply {
            // Send the original 【tag】text or explicit tag cleanly so bridge routes identically
            put("text", "【${route.emotionTag}】${route.cleanText}")
            put("text_lang", textLang)
            put("emotion_tag", route.emotionTag)
            put("speed", speed.toDouble())
        }

        val request = Request.Builder()
            .url("$endpointUrl/synthesize")
            .post(reqJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val t0 = System.nanoTime()
        val call = client.newCall(request)
        activeCall = call

        val wavBytes: ByteArray
        val resolvedFromServer: String?
        val serverRssBefore: Double?
        val serverRssAfter: Double?

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(240).orEmpty()
                    throw IOException("GPT-SoVITS bridge HTTP ${response.code}: $errBody")
                }
                wavBytes = response.body?.bytes()
                    ?: throw IOException("Empty audio response from GPT-SoVITS bridge.")
                resolvedFromServer = response.header("X-Emotion-Resolved")?.takeIf { it.isNotBlank() }
                serverRssBefore = response.header("X-Server-Rss-Before-Mb")?.toDoubleOrNull()
                serverRssAfter = response.header("X-Server-Rss-After-Mb")?.toDoubleOrNull()
            }
        } catch (e: IOException) {
            throw IOException(
                "Could not reach GPT-SoVITS bridge at $endpointUrl (${e.message}). " +
                    "PyTorch .ckpt/.pth weights require running scripts/gpt_sovits_bridge_server.py " +
                    "(e.g. via LAN IP or `adb reverse tcp:9880 tcp:9880`).",
                e,
            )
        } finally {
            activeCall = null
        }

        val synthMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val decoded = decodePcm16WavBytes(wavBytes)
        lastSampleRate = decoded.first
        val samples = decoded.second
        val audioDurationMs = ((samples.size.toDouble() / decoded.first.toDouble()) * 1000.0).toLong()

        val speakerLabel = characterManifest?.name ?: "MekaHime Amika"
        val finalTag = resolvedFromServer ?: route.emotionTag

        TtsSynthesisOutput(
            samples = samples,
            sampleRate = decoded.first,
            synthesisTimeMs = synthMs,
            timeToFirstAudioMs = synthMs,
            audioDurationMs = audioDurationMs,
            speakerId = 0,
            speakerName = "$speakerLabel (【$finalTag】 • ${textLang.uppercase()})",
            isStreamingOutput = false,
            resolvedEmotionTag = finalTag,
            serverRssBeforeMb = serverRssBefore,
            serverRssAfterMb = serverRssAfter,
        )
    }

    override fun stop() {
        activeCall?.cancel()
    }

    override fun release() {
        activeCall?.cancel()
        activeCall = null
        initialized = false
        activeModelDir = null
        emotionsManifest = emptyMap()
        characterManifest = null
    }

    override fun getSampleRate(): Int = lastSampleRate

    override fun getAvailableSpeakers(): List<SpeakerProfile> {
        val count = emotionsManifest.size.takeIf { it > 0 } ?: 69
        val name = characterManifest?.name ?: "MekaHime Amika"
        return listOf(
            SpeakerProfile(0, name, "GPT-SoVITS v2ProPlus • $count emotions • EN/JA/ZH"),
        )
    }

    override fun isInitialized(): Boolean = initialized

    private fun decodePcm16WavBytes(bytes: ByteArray): Pair<Int, FloatArray> {
        require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") {
            "GPT-SoVITS bridge did not return a valid RIFF/WAVE payload."
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 32000
        var channels = 1
        var bitsPerSample = 16
        var dataOffset = -1
        var dataLength = 0

        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4)
            val chunkSize = bb.getInt(offset + 4)
            val payloadStart = offset + 8
            if (chunkId == "fmt " && payloadStart + 16 <= bytes.size) {
                channels = (bb.getShort(payloadStart + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                sampleRate = bb.getInt(payloadStart + 4).coerceAtLeast(8000)
                bitsPerSample = bb.getShort(payloadStart + 14).toInt() and 0xFFFF
            } else if (chunkId == "data") {
                dataOffset = payloadStart
                dataLength = chunkSize.coerceAtMost(bytes.size - payloadStart).coerceAtLeast(0)
                break
            }
            offset = payloadStart + chunkSize + (chunkSize and 1)
        }

        require(dataOffset > 0 && dataLength > 0) { "Missing PCM data chunk in bridge WAV response." }
        require(bitsPerSample == 16) { "Expected 16-bit PCM WAV from bridge ($bitsPerSample-bit found)." }

        val frameCount = dataLength / (2 * channels)
        val out = FloatArray(frameCount)
        var readPos = dataOffset
        for (i in 0 until frameCount) {
            val low = bytes[readPos].toInt() and 0xFF
            val high = bytes[readPos + 1].toInt()
            val sample16 = (high shl 8) or low
            out[i] = sample16 / 32768.0f
            readPos += 2 * channels
        }
        return sampleRate to out
    }
}

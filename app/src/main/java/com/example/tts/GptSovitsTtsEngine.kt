package com.example.tts

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.example.data.ModelManifest
import com.example.data.SpeakerProfile
import com.example.data.TtsModelSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

data class GptSovitsOnnxBundle(
    val onnxDir: File,
    val cnhubertFile: File?,
    val t2sEncoderFile: File?,
    val t2sFirstStageDecoderFile: File?,
    val t2sStageDecoderFile: File?,
    val vitsFile: File?,
    val svEmbFile: File?,
    val symbolsFile: File?,
) {
    val missingFiles: List<String>
        get() = buildList {
            if (cnhubertFile == null) add("onnx/cnhubert.onnx")
            if (t2sEncoderFile == null) add("onnx/t2s_encoder.onnx")
            if (t2sFirstStageDecoderFile == null) add("onnx/t2s_first_stage_decoder.onnx")
            if (t2sStageDecoderFile == null) add("onnx/t2s_stage_decoder.onnx")
            if (vitsFile == null) add("onnx/vits.onnx")
            if (symbolsFile == null) add("onnx/symbols.json")
        }

    val isReady: Boolean
        get() = missingFiles.isEmpty()
}

/**
 * 100% Offline ONNX Runtime inference engine for GPT-SoVITS v2 / v2ProPlus (MekaHime_Amika).
 *
 * Uses zero internet or local HTTP bridge calls. Loads exported `.onnx` graphs from
 * `.Sae-tts/models/mekahime-amika/onnx/`, routes `【emotion】` tags via `references/emotions.json`
 * (defaulting to `neutral1`), normalizes reference WAV clips to 3–10s, and synthesizes EN/JA/ZH speech
 * locally on CPU via `com.microsoft.onnxruntime:onnxruntime-android`.
 */
class GptSovitsTtsEngine : TtsEngine {

    override val modelSpec: TtsModelSpec = ModelManifest.mekahimeAmika
    override val isStreaming: Boolean = false

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var stopRequested: Boolean = false

    @Volatile
    private var activeModelDir: File? = null

    private var characterManifest: ParsedCharacterManifest? = null
    private var emotionsManifest: Map<String, EmotionReferenceEntry> = emptyMap()
    private var textFrontend: GptSovitsTextFrontend? = null
    private var normalizedClipCount: Int = 0
    private var lastSampleRate: Int = 32000

    private var ortEnv: OrtEnvironment? = null
    private var cnhubertSession: OrtSession? = null
    private var t2sEncoderSession: OrtSession? = null
    private var t2sFirstStageSession: OrtSession? = null
    private var t2sStageSession: OrtSession? = null
    private var vitsSession: OrtSession? = null
    private var svEmbSession: OrtSession? = null

    override suspend fun initialize(
        modelDir: File,
        sharedLexiconFile: File?,
        numThreads: Int,
    ): TtsInitMetrics = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        stopRequested = false

        val charJson = File(modelDir, "character.json")
        val emotionsJson = File(modelDir, "references/emotions.json")
        require(emotionsJson.exists() && emotionsJson.length() > 0L) {
            "Missing references/emotions.json in ${modelDir.absolutePath}"
        }

        characterManifest = GptSovitsManifestParser.parseCharacterJson(charJson)
        emotionsManifest = GptSovitsManifestParser.parseEmotionsJson(emotionsJson)
        require(emotionsManifest.isNotEmpty()) {
            "Parsed 0 emotion mappings from ${emotionsJson.absolutePath}"
        }

        val bundle = inspectOnnxBundle(modelDir)
        if (!bundle.isReady) {
            val missingTxt = bundle.missingFiles.joinToString(", ")
            throw IllegalStateException(
                "Offline ONNX runtime files missing in ${bundle.onnxDir.absolutePath} ($missingTxt). " +
                    "Raw PyTorch .ckpt/.pth checkpoints from Hugging Face cannot execute directly on Android without converting them once to .onnx " +
                    "(run scripts/export_mekahime_amika_onnx.py and place the onnx/ folder inside .Sae-tts/models/mekahime-amika/).",
            )
        }

        normalizedClipCount = GptSovitsManifestParser.prepareNormalizedReferences(modelDir)

        val env = OrtEnvironment.getEnvironment()
        ortEnv = env
        val threads = numThreads.coerceIn(1, 4)

        try {
            cnhubertSession = openSession(env, bundle.cnhubertFile!!, threads)
            t2sEncoderSession = openSession(env, bundle.t2sEncoderFile!!, threads)
            t2sFirstStageSession = openSession(env, bundle.t2sFirstStageDecoderFile!!, threads)
            t2sStageSession = openSession(env, bundle.t2sStageDecoderFile!!, threads)
            vitsSession = openSession(env, bundle.vitsFile!!, threads)
            svEmbSession = bundle.svEmbFile?.let { openSession(env, it, threads) }
            textFrontend = GptSovitsTextFrontend.loadFromDirectory(bundle.onnxDir, sharedLexiconFile)
        } catch (t: Throwable) {
            release()
            throw t
        }

        activeModelDir = modelDir
        initialized = true

        val initMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val charName = characterManifest?.name ?: "MekaHime Amika"
        val info = buildString {
            append("Offline ORT GPT-SoVITS ($charName) • ")
            append("${emotionsManifest.size} emotions")
            if (normalizedClipCount > 0) append(" • $normalizedClipCount refs normalized (3–10s)")
            append(" • ${threads}T CPU")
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
        val modelDir = activeModelDir
        val env = ortEnv
        val hubert = cnhubertSession
        val t2sEnc = t2sEncoderSession
        val t2sFs = t2sFirstStageSession
        val t2sStage = t2sStageSession
        val vits = vitsSession
        val frontend = textFrontend

        check(
            initialized &&
                modelDir != null &&
                env != null &&
                hubert != null &&
                t2sEnc != null &&
                t2sFs != null &&
                t2sStage != null &&
                vits != null &&
                frontend != null,
        ) {
            "MekaHime Amika offline ONNX engine is not initialized."
        }

        stopRequested = false
        val t0 = System.nanoTime()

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

        val refEntry = route.reference
            ?: throw IllegalStateException("No reference audio mapping found for emotion '${route.emotionTag}'.")
        val refWavFile = resolveReferenceWavFile(modelDir, refEntry.refWavPath)
        val decodedRef = decodeWavToMonoFloat(refWavFile)

        val wav16k = resampleLinear(decodedRef.samples, decodedRef.sampleRate, 16000)
        val wav32k = resampleLinear(decodedRef.samples, decodedRef.sampleRate, 32000)

        val promptText = refEntry.promptText.ifBlank { "你好。" }
        val promptLang = refEntry.promptLang.ifBlank { "zh" }
        val encodedRef = frontend.encode(promptText, promptLang)
        val encodedTarget = frontend.encode(route.cleanText, textLang)

        // 1. Extract SSL features via cnhubert.onnx (16 kHz)
        val sslOutput = runCnHubert(env, hubert, wav16k)
        // 2. Optional v2ProPlus speaker verification embedding (sv_emb / eres2net)
        val svEmbOutput = svEmbSession?.let { runSvEmb(env, it, wav16k) }

        val predSemantic: LongArray
        try {
            // 3. T2S Encoder
            val encoderRes = runT2sEncoder(
                env = env,
                session = t2sEnc,
                refSeq = encodedRef.phonemeIds,
                textSeq = encodedTarget.phonemeIds,
                sslTensor = sslOutput.first,
            )
            try {
                // 4. First-stage + Stage autoregressive decoder loop
                predSemantic = runT2sAutoregressive(
                    env = env,
                    firstStage = t2sFs,
                    stage = t2sStage,
                    encoderResult = encoderRes,
                )
            } finally {
                encoderRes.close()
            }
        } finally {
            sslOutput.second.close()
        }

        // 5. VITS waveform synthesis at 32 kHz
        val audioSamples = try {
            runVitsDecoder(
                env = env,
                vits = vits,
                textSeq = encodedTarget.phonemeIds,
                predSemantic = predSemantic,
                refAudio32k = wav32k,
                svEmbTensor = svEmbOutput?.first,
                speed = speed.coerceIn(0.6f, 1.5f),
            )
        } finally {
            svEmbOutput?.second?.close()
        }

        val synthMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        lastSampleRate = 32000
        val durationMs = ((audioSamples.size.toDouble() / 32000.0) * 1000.0).toLong()
        val speakerLabel = characterManifest?.name ?: "MekaHime Amika"

        TtsSynthesisOutput(
            samples = audioSamples,
            sampleRate = 32000,
            synthesisTimeMs = synthMs,
            timeToFirstAudioMs = synthMs,
            audioDurationMs = durationMs,
            speakerId = 0,
            speakerName = "$speakerLabel (【${route.emotionTag}】 • ${textLang.uppercase()})",
            isStreamingOutput = false,
            resolvedEmotionTag = route.emotionTag,
        )
    }

    override fun stop() {
        stopRequested = true
    }

    override fun release() {
        stopRequested = true
        initialized = false
        activeModelDir = null
        characterManifest = null
        emotionsManifest = emptyMap()
        textFrontend = null
        runCatching { cnhubertSession?.close() }
        runCatching { t2sEncoderSession?.close() }
        runCatching { t2sFirstStageSession?.close() }
        runCatching { t2sStageSession?.close() }
        runCatching { vitsSession?.close() }
        runCatching { svEmbSession?.close() }
        cnhubertSession = null
        t2sEncoderSession = null
        t2sFirstStageSession = null
        t2sStageSession = null
        vitsSession = null
        svEmbSession = null
        ortEnv = null
    }

    override fun getSampleRate(): Int = lastSampleRate

    override fun getAvailableSpeakers(): List<SpeakerProfile> {
        val count = emotionsManifest.size.takeIf { it > 0 } ?: 69
        val name = characterManifest?.name ?: "MekaHime Amika"
        return listOf(
            SpeakerProfile(0, name, "Offline ONNX GPT-SoVITS • $count emotions • EN/JA/ZH"),
        )
    }

    override fun isInitialized(): Boolean = initialized

    private fun openSession(env: OrtEnvironment, file: File, threads: Int): OrtSession {
        val opts = OrtSession.SessionOptions()
        return try {
            opts.setIntraOpNumThreads(threads)
            opts.setInterOpNumThreads(1)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            env.createSession(file.absolutePath, opts)
        } finally {
            opts.close()
        }
    }

    private fun runCnHubert(
        env: OrtEnvironment,
        session: OrtSession,
        wav16k: FloatArray,
    ): Pair<OnnxTensor, OrtSession.Result> {
        val inputName = session.inputNames.first()
        val shape = (session.inputInfo[inputName]?.info as? TensorInfo)?.shape
        val tensorShape = if (shape != null && shape.size == 1) {
            longArrayOf(wav16k.size.toLong())
        } else {
            longArrayOf(1L, wav16k.size.toLong())
        }
        val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(wav16k), tensorShape)
        return try {
            val result = session.run(mapOf(inputName to inputTensor))
            val outTensor = result[0] as OnnxTensor
            outTensor to result
        } finally {
            inputTensor.close()
        }
    }

    private fun runSvEmb(
        env: OrtEnvironment,
        session: OrtSession,
        wav16k: FloatArray,
    ): Pair<OnnxTensor, OrtSession.Result> {
        val inputName = session.inputNames.first()
        val shape = (session.inputInfo[inputName]?.info as? TensorInfo)?.shape
        val tensorShape = if (shape != null && shape.size == 1) {
            longArrayOf(wav16k.size.toLong())
        } else {
            longArrayOf(1L, wav16k.size.toLong())
        }
        val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(wav16k), tensorShape)
        return try {
            val result = session.run(mapOf(inputName to inputTensor))
            val outTensor = result[0] as OnnxTensor
            outTensor to result
        } finally {
            inputTensor.close()
        }
    }

    private fun runT2sEncoder(
        env: OrtEnvironment,
        session: OrtSession,
        refSeq: LongArray,
        textSeq: LongArray,
        sslTensor: OnnxTensor,
    ): OrtSession.Result {
        val createdTensors = mutableListOf<OnnxTensor>()
        try {
            val inputs = linkedMapOf<String, OnnxTensor>()
            for ((name, nodeInfo) in session.inputInfo) {
                val tInfo = nodeInfo.info as? TensorInfo
                val lower = name.lowercase(Locale.ROOT)
                when {
                    lower.contains("ssl") -> inputs[name] = sslTensor
                    lower.contains("ref_seq") || lower == "ref_phonemes" -> {
                        val t = createSeqTensor(env, refSeq, tInfo)
                        createdTensors += t
                        inputs[name] = t
                    }
                    lower.contains("text_seq") || lower == "text_phonemes" -> {
                        val t = createSeqTensor(env, textSeq, tInfo)
                        createdTensors += t
                        inputs[name] = t
                    }
                    lower.contains("ref_bert") -> {
                        val t = createZeroBertTensor(env, refSeq.size, tInfo)
                        createdTensors += t
                        inputs[name] = t
                    }
                    lower.contains("text_bert") || lower.contains("bert") -> {
                        val t = createZeroBertTensor(env, textSeq.size, tInfo)
                        createdTensors += t
                        inputs[name] = t
                    }
                }
            }
            return session.run(inputs)
        } finally {
            createdTensors.forEach { runCatching { it.close() } }
        }
    }

    private fun runT2sAutoregressive(
        env: OrtEnvironment,
        firstStage: OrtSession,
        stage: OrtSession,
        encoderResult: OrtSession.Result,
    ): LongArray {
        val fsInputs = linkedMapOf<String, OnnxTensor>()
        val encOutNames = firstStage.inputNames.toList()
        for ((idx, inputName) in encOutNames.withIndex()) {
            val matching = findTensorInResult(encoderResult, inputName, idx)
            if (matching != null) {
                fsInputs[inputName] = matching
            }
        }

        val generatedTokens = ArrayList<Long>(256)
        var currentResult: OrtSession.Result = firstStage.run(fsInputs)
        val stageInputNames = stage.inputNames.toList()
        val stageOutputNames = stage.outputNames.toList()

        try {
            val eosToken = 1024L
            val maxSteps = 1000
            val idxTensorRef = mutableListOf<OnnxTensor>()

            for (step in 0 until maxSteps) {
                if (stopRequested) break

                val logitsTensor = findTensorInResult(currentResult, "logits", -1)
                val yTensor = findTensorInResult(currentResult, "y", 0)

                val nextToken: Long? = if (logitsTensor != null) {
                    sampleTopKFromLogits(logitsTensor, topK = 15, temperature = 1.0f)
                } else if (yTensor != null) {
                    val buf = yTensor.longBuffer
                    if (buf.capacity() > 0) buf.get(buf.capacity() - 1) else null
                } else {
                    null
                }

                if (nextToken != null) {
                    if (nextToken == eosToken || (step >= 12 && generatedTokens.size >= 3 && generatedTokens.takeLast(3).all { it == nextToken })) {
                        break
                    }
                    generatedTokens.add(nextToken)
                }

                val nextInputs = linkedMapOf<String, OnnxTensor>()
                for ((inIdx, inName) in stageInputNames.withIndex()) {
                    val lower = inName.lowercase(Locale.ROOT)
                    if (lower == "idx") {
                        val idxT = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(step.toLong())), longArrayOf(1))
                        idxTensorRef += idxT
                        nextInputs[inName] = idxT
                    } else if (lower == "iy" && nextToken != null && logitsTensor != null) {
                        val iyT = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(nextToken)), longArrayOf(1, 1))
                        idxTensorRef += iyT
                        nextInputs[inName] = iyT
                    } else {
                        val mapped = findStageFeedTensor(currentResult, encoderResult, inName, inIdx, stageOutputNames)
                        if (mapped != null) {
                            nextInputs[inName] = mapped
                        }
                    }
                }

                val nextResult = stage.run(nextInputs)
                idxTensorRef.forEach { runCatching { it.close() } }
                idxTensorRef.clear()

                // Close previous step result safely after stage.run consumed its tensors
                currentResult.close()
                currentResult = nextResult

                if (logitsTensor == null) {
                    // Check if stage decoder stopped via y_len or EOS appended directly into output `y`
                    val updatedY = findTensorInResult(currentResult, "y", 0)
                    if (updatedY != null) {
                        val buf = updatedY.longBuffer
                        if (buf.capacity() > 0) {
                            val last = buf.get(buf.capacity() - 1)
                            if (last == eosToken) break
                            if (generatedTokens.isEmpty() || generatedTokens.last() != last) {
                                generatedTokens.add(last)
                            }
                        }
                    }
                }
            }

            if (generatedTokens.isEmpty()) {
                val finalY = findTensorInResult(currentResult, "y", 0)
                if (finalY != null) {
                    val buf = finalY.longBuffer
                    for (i in 0 until buf.capacity()) {
                        val v = buf.get(i)
                        if (v != eosToken && v >= 0L) generatedTokens.add(v)
                    }
                }
            }
        } finally {
            runCatching { currentResult.close() }
        }

        return generatedTokens.filter { it in 0L..1023L }.toLongArray().let {
            if (it.isEmpty()) longArrayOf(0L) else it
        }
    }

    private fun runVitsDecoder(
        env: OrtEnvironment,
        vits: OrtSession,
        textSeq: LongArray,
        predSemantic: LongArray,
        refAudio32k: FloatArray,
        svEmbTensor: OnnxTensor?,
        speed: Float,
    ): FloatArray {
        val created = mutableListOf<OnnxTensor>()
        try {
            val inputs = linkedMapOf<String, OnnxTensor>()
            for ((name, nodeInfo) in vits.inputInfo) {
                val tInfo = nodeInfo.info as? TensorInfo
                val lower = name.lowercase(Locale.ROOT)
                when {
                    lower.contains("text") -> {
                        val t = createSeqTensor(env, textSeq, tInfo)
                        created += t
                        inputs[name] = t
                    }
                    lower.contains("semantic") -> {
                        val shape = if (tInfo != null && tInfo.shape.size == 2) {
                            longArrayOf(1L, predSemantic.size.toLong())
                        } else {
                            longArrayOf(1L, 1L, predSemantic.size.toLong())
                        }
                        val t = OnnxTensor.createTensor(env, LongBuffer.wrap(predSemantic), shape)
                        created += t
                        inputs[name] = t
                    }
                    lower.contains("ref_audio") || lower.contains("audio") -> {
                        val shape = if (tInfo != null && tInfo.shape.size == 1) {
                            longArrayOf(refAudio32k.size.toLong())
                        } else {
                            longArrayOf(1L, refAudio32k.size.toLong())
                        }
                        val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(refAudio32k), shape)
                        created += t
                        inputs[name] = t
                    }
                    lower.contains("sv_emb") && svEmbTensor != null -> {
                        inputs[name] = svEmbTensor
                    }
                    lower.contains("speed") -> {
                        val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(speed)), longArrayOf(1))
                        created += t
                        inputs[name] = t
                    }
                    lower.contains("noise") -> {
                        val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(0.5f)), longArrayOf(1))
                        created += t
                        inputs[name] = t
                    }
                }
            }

            vits.run(inputs).use { result ->
                val outTensor = result[0] as OnnxTensor
                val buf = outTensor.floatBuffer
                val raw = FloatArray(buf.remaining())
                buf.get(raw)
                // Clamp PCM waveform safely to [-1, 1]
                for (i in raw.indices) {
                    val s = raw[i]
                    raw[i] = if (s.isFinite()) s.coerceIn(-1.0f, 1.0f) else 0.0f
                }
                return raw
            }
        } finally {
            created.forEach { runCatching { it.close() } }
        }
    }

    private fun createSeqTensor(env: OrtEnvironment, seq: LongArray, tInfo: TensorInfo?): OnnxTensor {
        val rank = tInfo?.shape?.size ?: 2
        val shape = if (rank == 1) longArrayOf(seq.size.toLong()) else longArrayOf(1L, seq.size.toLong())
        return if (tInfo?.type == OnnxJavaType.INT32) {
            val ints = IntArray(seq.size) { seq[it].toInt() }
            OnnxTensor.createTensor(env, java.nio.IntBuffer.wrap(ints), shape)
        } else {
            OnnxTensor.createTensor(env, LongBuffer.wrap(seq), shape)
        }
    }

    private fun createZeroBertTensor(env: OrtEnvironment, seqLen: Int, tInfo: TensorInfo?): OnnxTensor {
        val shape = tInfo?.shape
        val dims = if (shape != null && shape.size == 3) {
            val hidden = if (shape[1] > 0) shape[1] else 1024L
            if (shape[2] == 1024L) longArrayOf(1L, seqLen.toLong(), 1024L) else longArrayOf(1L, hidden, seqLen.toLong())
        } else {
            longArrayOf(1024L, seqLen.toLong())
        }
        val total = dims.fold(1L) { acc, d -> acc * d }.toInt()
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(total)), dims)
    }

    private fun findTensorInResult(result: OrtSession.Result, name: String, fallbackIdx: Int): OnnxTensor? {
        val opt = result.get(name)
        if (opt.isPresent) return opt.get() as? OnnxTensor
        return if (fallbackIdx in 0 until result.size()) result[fallbackIdx] as? OnnxTensor else null
    }

    private fun findStageFeedTensor(
        currentResult: OrtSession.Result,
        encoderResult: OrtSession.Result,
        inputName: String,
        inputIndex: Int,
        stageOutputNames: List<String>,
    ): OnnxTensor? {
        currentResult.get(inputName).let { if (it.isPresent) return it.get() as? OnnxTensor }
        // Handle common out_ / present_ naming prefixes from ONNX KV-cache exports
        val altNames = listOf(
            "out_$inputName",
            "present_$inputName",
            inputName.removePrefix("in_"),
            inputName.replace("past_", "present_"),
        )
        for (alt in altNames) {
            currentResult.get(alt).let { if (it.isPresent) return it.get() as? OnnxTensor }
        }
        encoderResult.get(inputName).let { if (it.isPresent) return it.get() as? OnnxTensor }
        if (inputIndex in stageOutputNames.indices) {
            return currentResult[inputIndex] as? OnnxTensor
        }
        return null
    }

    private fun sampleTopKFromLogits(logitsTensor: OnnxTensor, topK: Int, temperature: Float): Long {
        val buf = logitsTensor.floatBuffer
        val vocabSize = buf.remaining()
        if (vocabSize <= 0) return 1024L
        val logits = FloatArray(vocabSize)
        buf.get(logits)

        val k = topK.coerceIn(1, vocabSize)
        val topIndices = IntArray(k) { -1 }
        val topVals = FloatArray(k) { Float.NEGATIVE_INFINITY }

        for (i in 0 until vocabSize) {
            val v = logits[i] / max(0.05f, temperature)
            if (v > topVals[k - 1]) {
                var pos = k - 1
                while (pos > 0 && v > topVals[pos - 1]) {
                    topVals[pos] = topVals[pos - 1]
                    topIndices[pos] = topIndices[pos - 1]
                    pos--
                }
                topVals[pos] = v
                topIndices[pos] = i
            }
        }

        val maxLogit = topVals[0]
        var sumExp = 0.0
        val probs = DoubleArray(k)
        for (i in 0 until k) {
            if (topIndices[i] >= 0) {
                val e = exp((topVals[i] - maxLogit).toDouble())
                probs[i] = e
                sumExp += e
            }
        }
        if (sumExp <= 0.0) return topIndices[0].coerceAtLeast(0).toLong()

        var r = Random.nextDouble() * sumExp
        for (i in 0 until k) {
            r -= probs[i]
            if (r <= 0.0 && topIndices[i] >= 0) {
                return topIndices[i].toLong()
            }
        }
        return topIndices[0].coerceAtLeast(0).toLong()
    }

    private fun resolveReferenceWavFile(modelDir: File, relOrName: String): File {
        val fileName = File(relOrName).name
        val normalized = File(modelDir, "references_3_10s/$fileName")
        if (normalized.exists() && normalized.length() > 44L) return normalized
        val direct = File(modelDir, relOrName)
        if (direct.exists() && direct.length() > 44L) return direct
        val inRefs = File(modelDir, "references/$fileName")
        if (inRefs.exists() && inRefs.length() > 44L) return inRefs
        throw IllegalStateException("Reference WAV clip missing: $relOrName")
    }

    private data class DecodedAudio(val sampleRate: Int, val samples: FloatArray)

    private fun decodeWavToMonoFloat(wavFile: File): DecodedAudio {
        val bytes = BufferedInputStream(FileInputStream(wavFile)).use { it.readBytes() }
        require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") {
            "Invalid WAV file: ${wavFile.name}"
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 32000
        var channels = 1
        var bitsPerSample = 16
        var audioFormat = 1
        var dataOffset = -1
        var dataSize = 0

        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4)
            val size = bb.getInt(offset + 4)
            val payload = offset + 8
            if (id == "fmt " && payload + 16 <= bytes.size) {
                audioFormat = bb.getShort(payload).toInt() and 0xFFFF
                channels = (bb.getShort(payload + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                sampleRate = bb.getInt(payload + 4).coerceAtLeast(8000)
                bitsPerSample = (bb.getShort(payload + 14).toInt() and 0xFFFF).coerceAtLeast(8)
            } else if (id == "data") {
                dataOffset = payload
                dataSize = size.coerceAtMost(bytes.size - payload).coerceAtLeast(0)
                break
            }
            offset = payload + size + (size and 1)
        }

        require(dataOffset > 0 && dataSize > 0) { "Missing data chunk in ${wavFile.name}" }
        val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(1)
        val frameCount = dataSize / (bytesPerSample * channels)
        val mono = FloatArray(frameCount)
        val dataBb = ByteBuffer.wrap(bytes, dataOffset, dataSize).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until frameCount) {
            var sum = 0.0f
            for (ch in 0 until channels) {
                val sample = when {
                    audioFormat == 3 && bitsPerSample == 32 -> dataBb.float.coerceIn(-1f, 1f)
                    bitsPerSample == 16 -> dataBb.short / 32768.0f
                    bitsPerSample == 24 -> {
                        val b0 = dataBb.get().toInt() and 0xFF
                        val b1 = dataBb.get().toInt() and 0xFF
                        val b2 = dataBb.get().toInt()
                        ((b2 shl 16) or (b1 shl 8) or b0) / 8388608.0f
                    }
                    bitsPerSample == 32 -> dataBb.int / 2147483648.0f
                    else -> ((dataBb.get().toInt() and 0xFF) - 128) / 128.0f
                }
                sum += sample
            }
            mono[i] = (sum / channels.toFloat()).coerceIn(-1f, 1f)
        }
        return DecodedAudio(sampleRate, mono)
    }

    private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (srcRate == dstRate || input.isEmpty()) return input
        val outLen = ((input.size.toLong() * dstRate.toLong()) / srcRate.toLong()).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = min(idx0 + 1, input.lastIndex)
            val frac = (srcPos - idx0).toFloat()
            out[i] = input[idx0] * (1.0f - frac) + input[idx1] * frac
        }
        return out
    }

    companion object {
        fun inspectOnnxBundle(modelDir: File): GptSovitsOnnxBundle {
            val onnxDir = File(modelDir, "onnx")
            fun findFirst(vararg names: String): File? {
                for (name in names) {
                    val f = File(onnxDir, name)
                    if (f.exists() && f.isFile && f.length() > 0L) return f
                }
                return null
            }

            return GptSovitsOnnxBundle(
                onnxDir = onnxDir,
                cnhubertFile = findFirst("cnhubert.onnx", "ssl_encoder.onnx", "cnhubert_fp32.onnx"),
                t2sEncoderFile = findFirst("t2s_encoder.onnx", "t2s_encoder_fp32.onnx"),
                t2sFirstStageDecoderFile = findFirst(
                    "t2s_first_stage_decoder.onnx",
                    "t2s_fs_decoder.onnx",
                    "t2s_first_stage_decoder_fp32.onnx",
                ),
                t2sStageDecoderFile = findFirst(
                    "t2s_stage_decoder.onnx",
                    "t2s_s_decoder.onnx",
                    "t2s_stage_decoder_fp32.onnx",
                ),
                vitsFile = findFirst("vits.onnx", "sovits_vits.onnx", "vits_fp32.onnx", "sovits.onnx"),
                svEmbFile = findFirst("sv_emb.onnx", "eres2net.onnx", "speaker_encoder.onnx"),
                symbolsFile = findFirst("symbols.json", "tokens.txt"),
            )
        }
    }
}

package com.example.data

import android.content.Context
import com.example.server.LocalTtsHttpServer
import com.example.server.NoReadyModelException
import com.example.server.SynthesizedAudioResult
import com.example.server.TtsServerBackend
import com.example.tts.TtsEngineManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

data class LocalServerStatus(
    val isRunning: Boolean = false,
    val bindHost: String = LocalTtsHttpServer.DEFAULT_HOST,
    val port: Int = LocalTtsHttpServer.DEFAULT_PORT,
    val activeVoiceLabel: String = "Auto (waiting for model)",
    val totalRequests: Long = 0L,
    val totalChunksStreamed: Long = 0L,
    val lastLatencyMs: Long? = null,
    val lastError: String? = null,
) {
    val displayEndpoint: String
        get() = if (bindHost == LocalTtsHttpServer.ALL_INTERFACES_HOST) {
            "http://127.0.0.1:$port (All interfaces 0.0.0.0:$port)"
        } else {
            "http://$bindHost:$port"
        }
}

/**
 * Process-wide runtime container sharing the single [TtsEngineManager], [ModelRepository],
 * [SettingsStore], and [LocalTtsHttpServer] across the UI and [com.example.server.LocalTtsServerService]
 * so single-model RAM residency and mutex serialization are guaranteed on 4 GB devices.
 */
class AppRuntimeContainer private constructor(appContext: Context) {

    val applicationContext: Context = appContext.applicationContext
    val modelRepository = ModelRepository(applicationContext)
    val settingsStore = SettingsStore(applicationContext)
    val engineManager = TtsEngineManager(modelRepository)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serverLifecycleMutex = Mutex()

    private val _serverStatus = MutableStateFlow(LocalServerStatus())
    val serverStatus: StateFlow<LocalServerStatus> = _serverStatus.asStateFlow()

    @Volatile
    private var httpServer: LocalTtsHttpServer? = null

    private val serverBackend = object : TtsServerBackend {
        override suspend fun synthesizeChunk(
            text: String,
            voice: String,
            rate: Float,
            pitch: Float,
        ): SynthesizedAudioResult {
            val settings = settingsStore.settingsFlow.first()
            val (targetModelId, targetSpeakerId) = resolveTargetModelAndSpeaker(voice, settings)

            val extraParams = buildMap {
                put("numSteps", settings.supertonicSteps.toString())
                put("lang", settings.gptSovitsTextLang)
            }

            val result = engineManager.synthesize(
                modelId = targetModelId,
                text = text,
                speakerId = targetSpeakerId,
                speed = rate,
                numThreads = settings.threadCount,
                extraParams = extraParams,
            )

            val (loadedInfo, synthOutput) = result.getOrElse { err ->
                throw err
            }
            val modelDisplay = "${ModelManifest.byId(loadedInfo.modelId).displayName} • ${synthOutput.speakerName}"
            return SynthesizedAudioResult(
                samples = synthOutput.samples,
                sampleRate = synthOutput.sampleRate,
                modelLabel = modelDisplay,
                speakerLabel = synthOutput.speakerName,
            )
        }

        override fun currentVoiceSummary(): String {
            val loadedId = engineManager.getCurrentLoadedModelId()
            return if (loadedId != null) {
                ModelManifest.byId(loadedId).displayName
            } else {
                "Auto"
            }
        }
    }

    suspend fun startHttpServer(bindAllOverride: Boolean? = null): Result<LocalServerStatus> =
        serverLifecycleMutex.withLock {
            val settings = settingsStore.settingsFlow.first()
            val bindAll = bindAllOverride ?: settings.serverBindAllInterfaces
            val targetHost = if (bindAll) {
                LocalTtsHttpServer.ALL_INTERFACES_HOST
            } else {
                LocalTtsHttpServer.DEFAULT_HOST
            }

            val existing = httpServer
            if (existing != null && existing.isRunning && existing.bindHost == targetHost) {
                val updated = _serverStatus.value.copy(
                    isRunning = true,
                    bindHost = targetHost,
                    port = existing.boundPort,
                    activeVoiceLabel = resolvePreviewVoiceLabel(settings),
                    lastError = null,
                )
                _serverStatus.value = updated
                return@withLock Result.success(updated)
            }

            existing?.stop()
            httpServer = null

            return@withLock try {
                val created = LocalTtsHttpServer(
                    bindHost = targetHost,
                    port = LocalTtsHttpServer.DEFAULT_PORT,
                    backend = serverBackend,
                    onRequestCompleted = { telemetry ->
                        _serverStatus.update { cur ->
                            cur.copy(
                                isRunning = true,
                                activeVoiceLabel = telemetry.modelLabel,
                                totalRequests = cur.totalRequests + 1L,
                                totalChunksStreamed = cur.totalChunksStreamed + telemetry.chunksSent.toLong(),
                                lastLatencyMs = telemetry.totalElapsedMs,
                                lastError = null,
                            )
                        }
                    },
                    onRequestFailed = { msg ->
                        _serverStatus.update { cur ->
                            cur.copy(lastError = msg)
                        }
                    },
                )
                created.start()
                httpServer = created
                val status = _serverStatus.value.copy(
                    isRunning = true,
                    bindHost = targetHost,
                    port = created.boundPort,
                    activeVoiceLabel = resolvePreviewVoiceLabel(settings),
                    lastError = null,
                )
                _serverStatus.value = status
                Result.success(status)
            } catch (t: Throwable) {
                val err = t.message ?: "Failed to bind port ${LocalTtsHttpServer.DEFAULT_PORT}"
                _serverStatus.update { cur ->
                    cur.copy(isRunning = false, lastError = err)
                }
                Result.failure(t)
            }
        }

    suspend fun stopHttpServer() = serverLifecycleMutex.withLock {
        runCatching { httpServer?.stop() }
        httpServer = null
        _serverStatus.update { cur ->
            cur.copy(isRunning = false)
        }
    }

    fun refreshServerVoicePreview() {
        scope.launch {
            val settings = settingsStore.settingsFlow.first()
            _serverStatus.update { cur ->
                cur.copy(activeVoiceLabel = resolvePreviewVoiceLabel(settings))
            }
        }
    }

    private fun resolvePreviewVoiceLabel(settings: EngineSettings): String {
        val loaded = engineManager.getCurrentLoadedModelId()
        val ready = modelRepository.inspectAllModels().filterValues { it.isRuntimeReady }
        val resolved = when {
            settings.serverModelOverride != "AUTO" -> {
                runCatching { TtsModelId.valueOf(settings.serverModelOverride) }.getOrNull()
                    ?.takeIf { ready.containsKey(it) }
            }
            loaded != null && ready.containsKey(loaded) -> loaded
            else -> PRIORITY_ORDER.firstOrNull { ready.containsKey(it) }
        }
        return if (resolved != null) {
            val spec = ModelManifest.byId(resolved)
            val spk = spec.defaultSpeakers.firstOrNull { it.id == settings.serverSpeakerId }?.name
                ?: spec.defaultSpeakers.firstOrNull()?.name
                ?: "Default"
            "${spec.displayName} • $spk"
        } else {
            "No offline TTS model installed yet"
        }
    }

    private fun resolveTargetModelAndSpeaker(
        voiceHint: String,
        settings: EngineSettings,
    ): Pair<TtsModelId, Int> {
        val readyStatuses = modelRepository.inspectAllModels()
            .filterValues { it.isRuntimeReady }
        if (readyStatuses.isEmpty()) {
            throw NoReadyModelException(
                "No offline TTS model is installed or runtime-ready in .Sae-tts/models. Open the app's Models tab to download Kitten Nano, Kokoro, or Supertonic-3.",
            )
        }

        val normalizedVoice = voiceHint.trim().lowercase(Locale.US)
        val isGenericSaeVoice = normalizedVoice.isEmpty() ||
            normalizedVoice == "sae" ||
            normalizedVoice == "default" ||
            normalizedVoice == "auto"

        if (!isGenericSaeVoice) {
            // 1. Exact speaker profile match on any ready model (e.g. "af_bella", "F2", "Bella")
            for (modelId in PRIORITY_ORDER) {
                val status = readyStatuses[modelId] ?: continue
                val matchedSpeaker = status.spec.defaultSpeakers.firstOrNull { spk ->
                    val lowerName = spk.name.lowercase(Locale.US)
                    lowerName == normalizedVoice ||
                        lowerName.substringBefore(' ').trim() == normalizedVoice
                }
                if (matchedSpeaker != null) {
                    return modelId to matchedSpeaker.id
                }
            }

            // 2. Explicit model family keyword in `voice`
            val keywordModel = when {
                "amika" in normalizedVoice || "mekahime" in normalizedVoice -> TtsModelId.MEKAHIME_AMIKA
                "supertonic" in normalizedVoice -> TtsModelId.SUPERTONIC_3_INT8
                "kokoro" in normalizedVoice -> TtsModelId.KOKORO_EN_V019
                "kitten" in normalizedVoice -> TtsModelId.KITTEN_NANO_V08
                else -> null
            }
            if (keywordModel != null && readyStatuses.containsKey(keywordModel)) {
                return keywordModel to settings.serverSpeakerId
            }
        }

        // 3. Respect explicit Settings override when installed & ready
        val overrideId = if (settings.serverModelOverride != "AUTO") {
            runCatching { TtsModelId.valueOf(settings.serverModelOverride) }.getOrNull()
        } else {
            null
        }
        val selectedModel = when {
            overrideId != null && readyStatuses.containsKey(overrideId) -> overrideId
            engineManager.getCurrentLoadedModelId()?.let { readyStatuses.containsKey(it) } == true ->
                engineManager.getCurrentLoadedModelId()!!
            else -> PRIORITY_ORDER.first { readyStatuses.containsKey(it) }
        }

        val parsedSpeakerId = voiceHint.trim().toIntOrNull()
            ?: settings.serverSpeakerId
        val maxSpeakerIdx = (readyStatuses[selectedModel]?.spec?.defaultSpeakers?.size ?: 1) - 1
        val clampedSpeakerId = parsedSpeakerId.coerceIn(0, maxSpeakerIdx.coerceAtLeast(0))

        return selectedModel to clampedSpeakerId
    }

    companion object {
        private val PRIORITY_ORDER = listOf(
            TtsModelId.SUPERTONIC_3_INT8,
            TtsModelId.KOKORO_EN_V019,
            TtsModelId.KITTEN_NANO_V08,
            TtsModelId.MEKAHIME_AMIKA,
        )

        @Volatile
        private var INSTANCE: AppRuntimeContainer? = null

        fun get(context: Context): AppRuntimeContainer {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: AppRuntimeContainer(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

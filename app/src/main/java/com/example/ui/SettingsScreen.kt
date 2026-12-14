package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.FaceRetouchingNatural
import androidx.compose.material.icons.filled.Http
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material.icons.filled.Hub
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.EngineSettings
import com.example.data.LocalServerStatus
import com.example.data.TtsModelId
import com.example.phoneme.PhonemeInvestigationReport
import com.example.ui.components.StatusPill
import com.example.ui.components.formatBytesHuman
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: EngineSettings,
    serverStatus: LocalServerStatus,
    availableStorageBytes: Long,
    audioCacheBytes: Long,
    lexiconStatus: String?,
    phonemeInputText: String,
    phonemeReport: PhonemeInvestigationReport,
    onThreadCountChange: (Int) -> Unit,
    onSupertonicStepsChange: (Int) -> Unit,
    onThemeToggle: (Boolean) -> Unit,
    onGptSovitsLangChange: (String) -> Unit,
    onServerAutoStartToggle: (Boolean) -> Unit,
    onServerBindAllToggle: (Boolean) -> Unit,
    onServerModelOverrideChange: (String) -> Unit,
    onServerSpeakerIdChange: (Int) -> Unit,
    onStartServer: () -> Unit,
    onStopServer: () -> Unit,
    onClearAudioCache: () -> Unit,
    onDownloadSharedLexicon: () -> Unit,
    onPhonemeTextChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.Http, contentDescription = "HTTP TTS Server settings", modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Local HTTP Streaming Server (:1212)", style = MaterialTheme.typography.titleMedium)
                        }
                        StatusPill(
                            text = if (serverStatus.isRunning) "LIVE" else "OFF",
                            containerColor = if (serverStatus.isRunning) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (serverStatus.isRunning) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }

                    Text(
                        text = "Endpoint: ${serverStatus.displayEndpoint} • GET /health & POST /tts (application/x-ndjson WAV chunks or audio/wav fallback).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-Start Server on App Launch", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "Starts foreground service on http://127.0.0.1:1212 automatically",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.serverAutoStart,
                            onCheckedChange = onServerAutoStartToggle,
                            modifier = Modifier.testTag("server_autostart_switch"),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Expose on All Interfaces (0.0.0.0:1212)", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "Off = local device only (127.0.0.1); On = accessible on local LAN",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.serverBindAllInterfaces,
                            onCheckedChange = onServerBindAllToggle,
                            modifier = Modifier.testTag("server_bind_all_switch"),
                        )
                    }

                    Text(
                        text = "Default Server Model (for generic \"sae\" / default voice):",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val modelChoices = listOf(
                        "AUTO" to "Auto",
                        TtsModelId.SUPERTONIC_3_INT8.name to "Supertonic",
                        TtsModelId.KOKORO_EN_V019.name to "Kokoro",
                        TtsModelId.KITTEN_NANO_V08.name to "Kitten",
                        TtsModelId.MEKAHIME_AMIKA.name to "Amika",
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        modelChoices.forEach { (key, label) ->
                            FilterChip(
                                selected = settings.serverModelOverride == key,
                                onClick = { onServerModelOverrideChange(key) },
                                label = { Text(label) },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("server_model_chip_$key"),
                            )
                        }
                    }

                    Text(
                        text = "Default Server Speaker ID: #${settings.serverSpeakerId}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(0, 1, 2, 3, 4).forEach { spkId ->
                            FilterChip(
                                selected = settings.serverSpeakerId == spkId,
                                onClick = { onServerSpeakerIdChange(spkId) },
                                label = { Text("#$spkId") },
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("server_speaker_chip_$spkId"),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onStartServer,
                            enabled = !serverStatus.isRunning,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_start_server_button"),
                        ) {
                            Text("Start :1212")
                        }
                        OutlinedButton(
                            onClick = onStopServer,
                            enabled = serverStatus.isRunning,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_stop_server_button"),
                        ) {
                            Text("Stop Server")
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Tune, contentDescription = "Inference settings", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Engine & Runtime Settings", style = MaterialTheme.typography.titleMedium)
                    }

                    Text(
                        text = "CPU Inference Threads: ${settings.threadCount} (default 2 for Unisoc T606)",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(1, 2, 3, 4).forEach { count ->
                            FilterChip(
                                selected = settings.threadCount == count,
                                onClick = { onThreadCountChange(count) },
                                label = { Text("${count}T") },
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("thread_chip_$count"),
                            )
                        }
                    }

                    Text(
                        text = "Supertonic-3 Flow-Matching Steps: ${settings.supertonicSteps}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = settings.supertonicSteps.toFloat(),
                        onValueChange = { onSupertonicStepsChange(it.roundToInt()) },
                        valueRange = 2f..10f,
                        steps = 7,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("supertonic_steps_slider"),
                    )
                    Text(
                        text = "Lower steps (2–4) run faster on Unisoc T606; higher steps (6–10) refine clarity.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Dark Telemetry Theme", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "High-contrast slate lab palette",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.preferDarkTheme,
                            onCheckedChange = onThemeToggle,
                            modifier = Modifier.testTag("dark_theme_switch"),
                        )
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Hub, contentDescription = "Offline GPT-SoVITS ONNX", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("MekaHime Amika (Offline ONNX)", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        text = "Runs 100% offline on-device via ONNX Runtime using exported graphs in .Sae-tts/models/mekahime-amika/onnx/ (convert raw .ckpt/.pth once via scripts/export_mekahime_amika_onnx.py).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Default Synthesis Language:",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf("en" to "EN", "ja" to "JA", "zh" to "ZH").forEach { (code, shortLabel) ->
                            FilterChip(
                                selected = settings.gptSovitsTextLang == code,
                                onClick = { onGptSovitsLangChange(code) },
                                label = { Text(shortLabel) },
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("settings_amika_lang_$code"),
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Storage & Optional Lexicon", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Free app storage: ${formatBytesHuman(availableStorageBytes)} • Saved WAV outputs: ${formatBytesHuman(audioCacheBytes)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (lexiconStatus != null) {
                        Text(
                            text = "Lexicon status: $lexiconStatus",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onDownloadSharedLexicon,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("download_lexicon_button"),
                        ) {
                            Icon(Icons.Filled.CloudDownload, contentDescription = "Download lexicon", modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Lexicon EN-US")
                        }
                        Button(
                            onClick = onClearAudioCache,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("clear_wav_cache_button"),
                        ) {
                            Icon(Icons.Filled.CleaningServices, contentDescription = "Clear WAV cache", modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Clear WAVs")
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.FaceRetouchingNatural, contentDescription = "Phoneme & VRM Lab", modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Phoneme & VRM Lip-Sync Lab", style = MaterialTheme.typography.titleMedium)
                        }
                        StatusPill(
                            text = if (phonemeReport.supportsRealModelTimestamps) "TIMESTAMPS YES" else "NO MODEL TIMESTAMPS",
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }

                    Text(
                        text = phonemeReport.capabilitySummary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = phonemeReport.lipSyncRecommendation,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "Loaded lexicon entries: ${phonemeReport.lexiconEntriesLoaded} • tokens.txt entries: ${phonemeReport.tokensTxtCount}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    OutlinedTextField(
                        value = phonemeInputText,
                        onValueChange = onPhonemeTextChange,
                        label = { Text("Preview text-level G2P -> VRM visemes (heuristic/lexicon, untimed)") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("phoneme_preview_input"),
                    )

                    phonemeReport.wordTokens.take(12).forEach { token ->
                        Text(
                            text = "${token.word}  ->  /${token.ipaPreview}/  ->  [${token.vrmSequence.joinToString(", ") { it.blendshapeKey }}] (${token.source})",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(12.dp)) }
    }
}

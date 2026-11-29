package com.example.tts

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

data class EmotionReferenceEntry(
    val tag: String,
    val refWavPath: String,
    val promptText: String,
    val promptLang: String = "zh",
)

data class ParsedCharacterManifest(
    val name: String,
    val description: String,
    val defaultLang: String,
    val rawJson: String,
)

data class ResolvedEmotionRoute(
    val emotionTag: String,
    val cleanText: String,
    val reference: EmotionReferenceEntry?,
    val fellBackToNeutral: Boolean,
)

object GptSovitsManifestParser {

    private val LEADING_EMOTION_TAG_REGEX = Regex("^\\s*【([^】]+)】\\s*(.*)$", setOf(RegexOption.DOT_MATCHES_ALL))
    private val BRACKET_EMOTION_TAG_REGEX = Regex("^\\s*\\[([a-zA-Z0-9_\\-]+)]\\s*(.*)$", setOf(RegexOption.DOT_MATCHES_ALL))

    /**
     * Common MekaHime_Amika emotion tags shown in UI helper before full `emotions.json` is downloaded.
     */
    val fallbackEmotionTags: List<String> = listOf(
        "neutral1",
        "happy1", "happy2", "happy3", "happy4",
        "sad1", "sad2", "sad3", "sad4",
        "shy1", "shy2", "shy3",
        "whisper1", "whisper2", "whisper3",
        "angry1", "surprised1", "excited1",
    )

    fun parseCharacterJson(file: File): ParsedCharacterManifest? {
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            val obj = JSONObject(raw)
            val name = obj.optString("name").ifBlank {
                obj.optString("character_name").ifBlank { "MekaHime Amika" }
            }
            val desc = obj.optString("description").ifBlank {
                obj.optString("bio").ifBlank { "GPT-SoVITS v2ProPlus voice model" }
            }
            val defaultLang = obj.optString("language").ifBlank {
                obj.optString("default_lang").ifBlank { "zh" }
            }
            ParsedCharacterManifest(
                name = name,
                description = desc,
                defaultLang = defaultLang,
                rawJson = raw,
            )
        }.getOrNull()
    }

    fun parseEmotionsJson(file: File): Map<String, EmotionReferenceEntry> {
        if (!file.exists() || !file.isFile) return emptyMap()
        return runCatching {
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return emptyMap()
            val out = linkedMapOf<String, EmotionReferenceEntry>()
            if (raw.startsWith("{")) {
                val obj = JSONObject(raw)
                val keys = obj.keys().asSequence().toList()
                    .sortedWith(compareBy<String>({ it != "neutral1" }, { it }))
                for (key in keys) {
                    val value = obj.opt(key)
                    val entry = parseEntryObject(key, value)
                    if (entry != null) {
                        out[key] = entry
                    }
                }
            } else if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val tag = item.optString("emotion").ifBlank { item.optString("tag") }
                    if (tag.isNotBlank()) {
                        parseEntryObject(tag, item)?.let { out[tag] = it }
                    }
                }
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun parseEntryObject(tag: String, value: Any?): EmotionReferenceEntry? {
        return when (value) {
            is JSONObject -> {
                val wav = firstNonBlank(
                    value.optString("ref_wav"),
                    value.optString("wav"),
                    value.optString("audio"),
                    value.optString("audio_path"),
                    value.optString("path"),
                    value.optString("file"),
                )
                val promptText = firstNonBlank(
                    value.optString("prompt_text"),
                    value.optString("text"),
                    value.optString("transcript"),
                    value.optString("ref_text"),
                )
                val lang = firstNonBlank(
                    value.optString("prompt_lang"),
                    value.optString("lang"),
                    value.optString("language"),
                ).ifBlank { "zh" }
                EmotionReferenceEntry(
                    tag = tag,
                    refWavPath = wav,
                    promptText = promptText,
                    promptLang = lang,
                )
            }
            is String -> EmotionReferenceEntry(
                tag = tag,
                refWavPath = value,
                promptText = "",
                promptLang = "zh",
            )
            else -> null
        }
    }

    private fun firstNonBlank(vararg values: String): String {
        return values.firstOrNull { it.isNotBlank() }?.trim() ?: ""
    }

    /**
     * Parses inline tags like `【happy2】Hello!` or an explicit selected emotion tag,
     * falling back to `neutral1` if missing or unknown.
     */
    fun parseEmotionAndText(
        rawText: String,
        explicitEmotion: String?,
        manifest: Map<String, EmotionReferenceEntry>,
    ): ResolvedEmotionRoute {
        var cleanText = rawText.trim()
        var candidateTag = explicitEmotion?.trim().orEmpty()

        val cjkMatch = LEADING_EMOTION_TAG_REGEX.matchEntire(cleanText)
        val asciiMatch = if (cjkMatch == null) BRACKET_EMOTION_TAG_REGEX.matchEntire(cleanText) else null
        if (cjkMatch != null) {
            val inlineTag = cjkMatch.groupValues[1].trim()
            cleanText = cjkMatch.groupValues[2].trim()
            if (inlineTag.isNotEmpty()) {
                candidateTag = inlineTag
            }
        } else if (asciiMatch != null) {
            val inlineTag = asciiMatch.groupValues[1].trim()
            cleanText = asciiMatch.groupValues[2].trim()
            if (inlineTag.isNotEmpty()) {
                candidateTag = inlineTag
            }
        }

        val fallbackKey = when {
            manifest.containsKey("neutral1") -> "neutral1"
            manifest.isNotEmpty() -> manifest.keys.first()
            else -> "neutral1"
        }

        val resolvedTag: String
        val fellBack: Boolean
        if (manifest.isEmpty()) {
            if (candidateTag.isNotEmpty() && candidateTag in fallbackEmotionTags) {
                resolvedTag = candidateTag
                fellBack = false
            } else {
                resolvedTag = "neutral1"
                fellBack = candidateTag.isEmpty() || candidateTag !in fallbackEmotionTags
            }
        } else if (candidateTag.isNotEmpty() && manifest.containsKey(candidateTag)) {
            resolvedTag = candidateTag
            fellBack = false
        } else {
            resolvedTag = fallbackKey
            fellBack = true
        }

        return ResolvedEmotionRoute(
            emotionTag = resolvedTag,
            cleanText = cleanText,
            reference = manifest[resolvedTag],
            fellBackToNeutral = fellBack,
        )
    }

    /**
     * Applies or replaces a leading `【tag】` prefix on user input text without duplicating tags.
     */
    fun applyEmotionTagToInput(rawText: String, emotionTag: String): String {
        val cleanTag = emotionTag.trim().removePrefix("【").removeSuffix("】")
        if (cleanTag.isEmpty()) return rawText
        val stripped = LEADING_EMOTION_TAG_REGEX.matchEntire(rawText.trim())?.groupValues?.getOrNull(2)?.trim()
            ?: BRACKET_EMOTION_TAG_REGEX.matchEntire(rawText.trim())?.groupValues?.getOrNull(2)?.trim()
            ?: rawText.trimStart()
        return if (stripped.isEmpty()) "【$cleanTag】" else "【$cleanTag】$stripped"
    }

    fun inspectWavDurationSeconds(wavFile: File): Double? {
        if (!wavFile.exists() || wavFile.length() <= 44L) return null
        return runCatching {
            val bytes = BufferedInputStream(FileInputStream(wavFile)).use { it.readBytes() }
            if (bytes.size < 44) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") return null
            var offset = 12
            var sampleRate = 32000
            var channels = 1
            var bitsPerSample = 16
            var dataBytes = 0
            while (offset + 8 <= bytes.size) {
                val chunkId = String(bytes, offset, 4)
                val chunkSize = bb.getInt(offset + 4)
                val payload = offset + 8
                if (chunkId == "fmt " && payload + 16 <= bytes.size) {
                    channels = (bb.getShort(payload + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                    sampleRate = bb.getInt(payload + 4).coerceAtLeast(8000)
                    bitsPerSample = (bb.getShort(payload + 14).toInt() and 0xFFFF).coerceAtLeast(8)
                } else if (chunkId == "data") {
                    dataBytes = chunkSize.coerceAtMost(bytes.size - payload).coerceAtLeast(0)
                    break
                }
                offset = payload + chunkSize + (chunkSize and 1)
            }
            val bytesPerSec = sampleRate * channels * (bitsPerSample / 8).coerceAtLeast(1)
            if (bytesPerSec <= 0) null else dataBytes.toDouble() / bytesPerSec.toDouble()
        }.getOrNull()
    }

    /**
     * Prepares 3–10 second normalized WAV copies in `references_3_10s/`
     * (leaving the `references/` WAV files untouched) for GPT-SoVITS reference clips outside 3–10s.
     */
    fun prepareNormalizedReferences(modelDir: File): Int {
        val refsDir = File(modelDir, "references")
        if (!refsDir.exists() || !refsDir.isDirectory) return 0
        val normDir = File(modelDir, "references_3_10s").apply { mkdirs() }
        var adjustedCount = 0
        refsDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("wav", ignoreCase = true) }
            ?.forEach { src ->
                val dst = File(normDir, src.name)
                if (!dst.exists() || dst.length() <= 44L) {
                    val didAdjust = runCatching {
                        normalizeReferenceWavTo3To10s(src, dst)
                    }.getOrDefault(false)
                    if (didAdjust) adjustedCount++
                }
            }
        return adjustedCount
    }

    /**
     * Pads PCM16 WAV clips shorter than 3.0s to 3.2s with silence, or trims clips > 10.0s to 9.8s
     * with a 40ms fade-out. Returns true if duration was adjusted, false if copied unmodified.
     */
    fun normalizeReferenceWavTo3To10s(sourceWav: File, targetWav: File): Boolean {
        val bytes = BufferedInputStream(FileInputStream(sourceWav)).use { it.readBytes() }
        require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") {
            "Invalid WAV file: ${sourceWav.name}"
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 32000
        var channels = 1
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4)
            val size = bb.getInt(offset + 4)
            val payload = offset + 8
            if (id == "fmt " && payload + 16 <= bytes.size) {
                channels = (bb.getShort(payload + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                sampleRate = bb.getInt(payload + 4).coerceAtLeast(8000)
                bitsPerSample = (bb.getShort(payload + 14).toInt() and 0xFFFF).coerceAtLeast(16)
            } else if (id == "data") {
                dataOffset = payload
                dataSize = size.coerceAtMost(bytes.size - payload).coerceAtLeast(0)
                break
            }
            offset = payload + size + (size and 1)
        }

        if (dataOffset < 0 || bitsPerSample != 16) {
            targetWav.parentFile?.mkdirs()
            sourceWav.copyTo(targetWav, overwrite = true)
            return false
        }

        val frameBytes = 2 * channels
        val totalFrames = dataSize / frameBytes
        val durationSec = totalFrames.toDouble() / sampleRate.toDouble()
        targetWav.parentFile?.mkdirs()

        if (durationSec in 3.0..10.0) {
            sourceWav.copyTo(targetWav, overwrite = true)
            return false
        }

        val outBytes: ByteArray = if (durationSec < 3.0) {
            val targetFrames = (sampleRate * 3.2).roundToInt()
            val padFrames = (targetFrames - totalFrames).coerceAtLeast(0)
            val padBytes = padFrames * frameBytes
            val combined = ByteArray(dataSize + padBytes)
            System.arraycopy(bytes, dataOffset, combined, 0, dataSize)
            combined
        } else {
            val maxFrames = (sampleRate * 9.8).roundToInt()
            val keptFrames = min(totalFrames, maxFrames)
            val keptBytes = keptFrames * frameBytes
            val trimmed = bytes.copyOfRange(dataOffset, dataOffset + keptBytes)
            // Apply 40ms fade-out at end to avoid click
            val fadeFrames = min((sampleRate * 0.04).roundToInt(), keptFrames)
            val startFade = (keptFrames - fadeFrames).coerceAtLeast(0)
            val outBb = ByteBuffer.wrap(trimmed).order(ByteOrder.LITTLE_ENDIAN)
            for (f in startFade until keptFrames) {
                val factor = 1.0f - ((f - startFade).toFloat() / fadeFrames.coerceAtLeast(1).toFloat())
                for (ch in 0 until channels) {
                    val pos = (f * channels + ch) * 2
                    val s = outBb.getShort(pos)
                    outBb.putShort(pos, (s * factor).roundToInt().coerceIn(-32768, 32767).toShort())
                }
            }
            trimmed
        }

        val byteRate = sampleRate * frameBytes
        DataOutputStream(BufferedOutputStream(FileOutputStream(targetWav))).use { dos ->
            dos.writeBytes("RIFF")
            dos.writeIntLE(36 + outBytes.size)
            dos.writeBytes("WAVE")
            dos.writeBytes("fmt ")
            dos.writeIntLE(16)
            dos.writeShortLE(1)
            dos.writeShortLE(channels)
            dos.writeIntLE(sampleRate)
            dos.writeIntLE(byteRate)
            dos.writeShortLE(frameBytes)
            dos.writeShortLE(16)
            dos.writeBytes("data")
            dos.writeIntLE(outBytes.size)
            dos.write(outBytes)
        }
        return true
    }

    private fun DataOutputStream.writeIntLE(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 24) and 0xFF)
    }

    private fun DataOutputStream.writeShortLE(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }
}

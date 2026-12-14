package com.example.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin DSP, chunking, silence trimming, pitch shifting, and RIFF PCM16 WAV encoding
 * utilities for fast HTTP NDJSON streaming and standalone WAV delivery.
 */
object WavAndAudioChunkProcessor {

    private val LEADING_EMOTION_REGEX = Regex("^\\s*(【[^】]+】)\\s*(.*)$", setOf(RegexOption.DOT_MATCHES_ALL))
    private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?。！？\\n])\\s+")
    private val CLAUSE_SPLIT_REGEX = Regex("(?<=[,;:\\—\\-，、；：])\\s+")
    private val CLAUSE_BREAK_WORDS = setOf(
        "and", "but", "or", "so", "because", "while", "when", "if", "that", "which", "then",
    )

    /**
     * Splits input text into short ~0.5–1.5s spoken chunks (roughly 3–6 words per phrase)
     * while preserving any leading `【emotion】` tag prefix for emotion-capable models.
     */
    fun splitTextIntoFastSpeechChunks(rawText: String, targetMaxWords: Int = 6): List<String> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return emptyList()

        val emotionMatch = LEADING_EMOTION_REGEX.matchEntire(trimmed)
        val emotionPrefix = emotionMatch?.groupValues?.getOrNull(1)?.trim()
        val body = emotionMatch?.groupValues?.getOrNull(2)?.trim() ?: trimmed
        if (body.isEmpty()) return listOf(trimmed)

        val chunks = mutableListOf<String>()
        val sentences = body.split(SENTENCE_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }

        for (sentence in sentences) {
            val clauses = sentence.split(CLAUSE_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
            for (clause in clauses) {
                val words = clause.split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (words.size <= targetMaxWords && clause.length <= 46) {
                    chunks += clause
                } else if (words.size <= 1) {
                    // CJK or unspaced text: split by ~18 chars on punctuation/bounds
                    chunks += splitLongUnspacedText(clause, maxChars = 18)
                } else {
                    var start = 0
                    while (start < words.size) {
                        val remaining = words.size - start
                        if (remaining <= targetMaxWords) {
                            chunks += words.subList(start, words.size).joinToString(" ")
                            break
                        }
                        var cut = (start + targetMaxWords).coerceAtMost(words.size)
                        // Prefer splitting just before a conjunction in the second half of the window
                        for (idx in (start + 3) until cut) {
                            val clean = words[idx].lowercase().trim(',', ';', ':')
                            if (clean in CLAUSE_BREAK_WORDS) {
                                cut = idx
                                break
                            }
                        }
                        chunks += words.subList(start, cut).joinToString(" ")
                        start = cut
                    }
                }
            }
        }

        val finalChunks = chunks.filter { it.isNotBlank() }
        if (finalChunks.isEmpty()) return listOf(trimmed)
        return if (emotionPrefix != null) {
            finalChunks.map { "$emotionPrefix$it" }
        } else {
            finalChunks
        }
    }

    private fun splitLongUnspacedText(text: String, maxChars: Int): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val out = mutableListOf<String>()
        var idx = 0
        while (idx < text.length) {
            val end = min(idx + maxChars, text.length)
            out += text.substring(idx, end)
            idx = end
        }
        return out
    }

    /**
     * Trims leading and trailing dead silence while leaving a 12 ms lead-in / 18 ms lead-out
     * with a 5 ms micro-fade to avoid clicks when consecutive chunks play back-to-back.
     */
    fun trimDeadSilence(
        samples: FloatArray,
        sampleRate: Int,
        amplitudeThreshold: Float = 0.0045f,
    ): FloatArray {
        if (samples.isEmpty()) return samples
        val minKeepSamples = (sampleRate * 0.08f).roundToInt().coerceAtLeast(1)
        if (samples.size <= minKeepSamples) return samples

        var firstActive = -1
        for (i in samples.indices) {
            if (abs(samples[i]) >= amplitudeThreshold) {
                firstActive = i
                break
            }
        }
        if (firstActive < 0) {
            // Entirely quiet buffer: keep a tiny valid slice rather than empty audio
            return samples.copyOf(min(samples.size, minKeepSamples))
        }

        var lastActive = samples.lastIndex
        for (i in samples.lastIndex downTo firstActive) {
            if (abs(samples[i]) >= amplitudeThreshold) {
                lastActive = i
                break
            }
        }

        val leadPad = (sampleRate * 0.012f).roundToInt()
        val tailPad = (sampleRate * 0.018f).roundToInt()
        val start = (firstActive - leadPad).coerceAtLeast(0)
        val endExclusive = (lastActive + 1 + tailPad).coerceAtMost(samples.size)

        if (endExclusive - start <= minKeepSamples) {
            return samples.copyOfRange(start, min(samples.size, start + minKeepSamples))
        }

        val trimmed = samples.copyOfRange(start, endExclusive)
        val fadeSamples = (sampleRate * 0.005f).roundToInt().coerceIn(1, max(1, trimmed.size / 4))
        for (i in 0 until fadeSamples) {
            val gain = i.toFloat() / fadeSamples.toFloat()
            trimmed[i] *= gain
            val tailIdx = trimmed.lastIndex - i
            trimmed[tailIdx] *= gain
        }
        return trimmed
    }

    /**
     * Lightweight SOLA time-scale + resample pitch shifter preserving audio duration.
     * Supports pitchFactor in [0.5, 2.0]. Passes through untouched near 1.0f.
     */
    fun pitchShiftPreservingDuration(
        samples: FloatArray,
        sampleRate: Int,
        pitchFactor: Float,
    ): FloatArray {
        val safePitch = pitchFactor.coerceIn(0.5f, 2.0f)
        if (samples.size < 256 || abs(safePitch - 1.0f) < 0.02f) {
            return samples
        }

        // Step 1: Time-stretch by safePitch using cross-correlated SOLA overlap-add
        val stretched = timeStretchSola(samples, sampleRate, stretchFactor = safePitch)
        // Step 2: Resample by 1 / safePitch back to original duration (shifts pitch by safePitch)
        val targetLen = samples.size.coerceAtLeast(1)
        val resampled = FloatArray(targetLen)
        val step = (stretched.size - 1).toDouble() / max(1, targetLen - 1).toDouble()
        for (i in 0 until targetLen) {
            val srcPos = i * step
            val idx0 = srcPos.toInt().coerceIn(0, stretched.lastIndex)
            val idx1 = min(idx0 + 1, stretched.lastIndex)
            val frac = (srcPos - idx0).toFloat()
            val v = stretched[idx0] * (1.0f - frac) + stretched[idx1] * frac
            resampled[i] = if (v.isFinite()) v.coerceIn(-1.0f, 1.0f) else 0.0f
        }
        return resampled
    }

    private fun timeStretchSola(
        input: FloatArray,
        sampleRate: Int,
        stretchFactor: Float,
    ): FloatArray {
        val frameSize = (sampleRate * 0.036f).roundToInt().coerceIn(256, 2048)
        if (input.size <= frameSize) return input

        val hopOut = (frameSize / 4).coerceAtLeast(64)
        val hopIn = (hopOut / stretchFactor).roundToInt().coerceAtLeast(16)
        val maxSearch = (frameSize / 6).coerceAtLeast(16)

        val estOutLen = ((input.size * stretchFactor).roundToInt() + frameSize).coerceAtLeast(frameSize)
        val out = FloatArray(estOutLen)
        val winSum = FloatArray(estOutLen)

        // Hann-like cosine window
        val window = FloatArray(frameSize) { i ->
            (0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * i / (frameSize - 1))).toFloat()
        }

        var inPos = 0
        var outPos = 0
        val overlap = frameSize - hopOut

        // Copy first frame directly
        for (i in 0 until frameSize) {
            val w = window[i]
            out[i] = input[i] * w
            winSum[i] = w
        }
        inPos += hopIn
        outPos += hopOut

        while (inPos + frameSize + maxSearch < input.size && outPos + frameSize < estOutLen) {
            // Find small offset maximizing correlation in overlap zone to keep vocal pitch phase aligned
            var bestOffset = 0
            var bestScore = Float.NEGATIVE_INFINITY
            val checkStep = 2 // subsample correlation by 2x for speed on ARM64
            for (delta in -maxSearch..maxSearch step 2) {
                val candStart = inPos + delta
                if (candStart < 0 || candStart + frameSize >= input.size) continue
                var dot = 0f
                var energy = 1e-6f
                var k = 0
                while (k < overlap) {
                    val a = out[outPos + k]
                    val b = input[candStart + k]
                    dot += a * b
                    energy += b * b
                    k += checkStep
                }
                val score = dot / kotlin.math.sqrt(energy)
                if (score > bestScore) {
                    bestScore = score
                    bestOffset = delta
                }
            }

            val alignedIn = (inPos + bestOffset).coerceIn(0, input.size - frameSize)
            for (i in 0 until frameSize) {
                val w = window[i]
                out[outPos + i] += input[alignedIn + i] * w
                winSum[outPos + i] += w
            }
            inPos += hopIn
            outPos += hopOut
        }

        val usedLen = (outPos + overlap).coerceIn(1, estOutLen)
        val result = FloatArray(usedLen)
        for (i in 0 until usedLen) {
            val norm = winSum[i]
            result[i] = if (norm > 1e-4f) (out[i] / norm).coerceIn(-1.0f, 1.0f) else out[i].coerceIn(-1.0f, 1.0f)
        }
        return result
    }

    /**
     * Encodes mono [-1, 1] float samples into a complete standalone 16-bit PCM WAV byte array
     * with a standard 44-byte RIFF/WAVE header matching the payload byte length.
     */
    fun encodePcm16WavBytes(samples: FloatArray, sampleRate: Int): ByteArray {
        val safeRate = sampleRate.coerceAtLeast(8000)
        val dataSize = samples.size * 2
        val totalSize = 44 + dataSize
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

        // RIFF header (12 bytes)
        buf.put('R'.code.toByte())
        buf.put('I'.code.toByte())
        buf.put('F'.code.toByte())
        buf.put('F'.code.toByte())
        buf.putInt(36 + dataSize)
        buf.put('W'.code.toByte())
        buf.put('A'.code.toByte())
        buf.put('V'.code.toByte())
        buf.put('E'.code.toByte())

        // fmt sub-chunk (24 bytes)
        buf.put('f'.code.toByte())
        buf.put('m'.code.toByte())
        buf.put('t'.code.toByte())
        buf.put(' '.code.toByte())
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1.toShort()) // AudioFormat = 1 (PCM)
        buf.putShort(1.toShort()) // NumChannels = 1 (Mono)
        buf.putInt(safeRate) // SampleRate
        buf.putInt(safeRate * 2) // ByteRate
        buf.putShort(2.toShort()) // BlockAlign
        buf.putShort(16.toShort()) // BitsPerSample

        // data sub-chunk (8 bytes + dataSize)
        buf.put('d'.code.toByte())
        buf.put('a'.code.toByte())
        buf.put('t'.code.toByte())
        buf.put('a'.code.toByte())
        buf.putInt(dataSize)

        for (s in samples) {
            val clamped = if (s.isFinite()) s.coerceIn(-1.0f, 1.0f) else 0.0f
            val pcm16 = (clamped * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
            buf.putShort(pcm16)
        }
        return buf.array()
    }

    fun encodeWavBase64(wavBytes: ByteArray): String {
        return Base64.getEncoder().encodeToString(wavBytes)
    }
}

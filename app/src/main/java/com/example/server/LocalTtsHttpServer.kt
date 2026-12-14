package com.example.server

import com.example.audio.WavAndAudioChunkProcessor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class SynthesizedAudioResult(
    val samples: FloatArray,
    val sampleRate: Int,
    val modelLabel: String,
    val speakerLabel: String,
)

class NoReadyModelException(message: String) : IllegalStateException(message)

interface TtsServerBackend {
    suspend fun synthesizeChunk(
        text: String,
        voice: String,
        rate: Float,
        pitch: Float,
    ): SynthesizedAudioResult

    fun currentVoiceSummary(): String
}

data class HttpRequestTelemetry(
    val modelLabel: String,
    val chunksSent: Int,
    val totalElapsedMs: Long,
)

/**
 * Lightweight, dependency-free HTTP/1.1 streaming TTS server bound to `127.0.0.1:1212`
 * (or `0.0.0.0:1212` when LAN exposure is enabled).
 *
 * Contract:
 * - `GET /health` -> HTTP 200 `{"status": "ok"}` immediately without touching synthesis lock.
 * - `POST /tts` -> JSON `{text, voice="sae", rate=1.0, pitch=1.1, stream=true}`
 *   - `stream == true`: HTTP 200 `Content-Type: application/x-ndjson` flushing one complete
 *     44-byte RIFF WAV base64 NDJSON object per short phrase (~0.5–1.5s) as it finishes.
 *   - `stream == false`: HTTP 200 `Content-Type: audio/wav` with complete standalone WAV bytes.
 */
class LocalTtsHttpServer(
    val bindHost: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT,
    private val backend: TtsServerBackend,
    private val onRequestCompleted: ((HttpRequestTelemetry) -> Unit)? = null,
    private val onRequestFailed: ((String) -> Unit)? = null,
) {
    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val ALL_INTERFACES_HOST = "0.0.0.0"
        const val DEFAULT_PORT = 1212
        private const val MAX_REQUEST_BODY_BYTES = 1_048_576
        private const val HEADER_READ_TIMEOUT_MS = 15_000
    }

    private val running = AtomicBoolean(false)
    private val synthesisMutex = Mutex()
    private val activeConnections = AtomicLong(0L)
    private val jsonCodec = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    val isRunning: Boolean
        get() = running.get()

    val boundPort: Int
        get() = serverSocket?.localPort ?: port

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(bindHost), port), 32)
            serverSocket = socket
            val pool = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "LocalTtsHttpWorker").apply { isDaemon = true }
            }
            workerPool = pool

            val acceptor = Thread({
                while (running.get() && !socket.isClosed) {
                    try {
                        val client = socket.accept()
                        pool.execute { handleClientSocket(client) }
                    } catch (_: SocketException) {
                        break
                    } catch (t: Throwable) {
                        if (running.get()) {
                            onRequestFailed?.invoke("Server accept error: ${t.message}")
                        }
                    }
                }
            }, "LocalTtsHttpAcceptor").apply {
                isDaemon = true
            }
            acceptThread = acceptor
            acceptor.start()
        } catch (t: Throwable) {
            running.set(false)
            runCatching { socket.close() }
            serverSocket = null
            throw t
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { acceptThread?.interrupt() }
        acceptThread = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
    }

    private fun handleClientSocket(socket: Socket) {
        activeConnections.incrementAndGet()
        try {
            socket.soTimeout = HEADER_READ_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            if (requestLine.isBlank()) return

            val parts = requestLine.trim().split(Regex("\\s+"))
            if (parts.size < 2) {
                writeJsonError(output, 400, "Bad Request", "Malformed HTTP request line")
                return
            }

            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')
            val httpVersion = parts.getOrNull(2)?.uppercase(Locale.US) ?: "HTTP/1.1"

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.US)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            when {
                method == "OPTIONS" -> {
                    writeOptionsNoContent(output)
                }

                method == "GET" && path == "/health" -> {
                    writeJsonResponse(output, 200, "OK", """{"status":"ok"}""")
                }

                method == "POST" && path == "/tts" -> {
                    val bodyBytes = readRequestBody(input, headers)
                    if (bodyBytes == null) {
                        writeJsonError(output, 413, "Payload Too Large", "Request body exceeds 1 MB limit")
                        return
                    }
                    handleTtsPost(bodyBytes, httpVersion, output)
                }

                path == "/health" || path == "/tts" -> {
                    writeJsonError(output, 405, "Method Not Allowed", "Method $method not allowed for $path")
                }

                else -> {
                    writeJsonError(output, 404, "Not Found", "Unknown endpoint: $path")
                }
            }
        } catch (e: IllegalRequestBodyException) {
            runCatching {
                writeJsonError(socket.getOutputStream(), 400, "Bad Request", e.message ?: "Invalid request body")
            }
        } catch (_: SocketException) {
            // Client disconnected prematurely
        } catch (t: Throwable) {
            val msg = t.message ?: "Internal server error"
            onRequestFailed?.invoke(msg)
            runCatching {
                writeJsonError(socket.getOutputStream(), 500, "Internal Server Error", msg)
            }
        } finally {
            activeConnections.decrementAndGet()
            runCatching { socket.close() }
        }
    }

    private fun handleTtsPost(bodyBytes: ByteArray, httpVersion: String, output: OutputStream) {
        val rawBody = bodyBytes.toString(Charsets.UTF_8).trim()
        if (rawBody.isEmpty()) {
            writeJsonError(output, 400, "Bad Request", "JSON body is required")
            return
        }

        val jsonObj = try {
            jsonCodec.parseToJsonElement(rawBody) as? JsonObject
        } catch (_: Throwable) {
            null
        }
        if (jsonObj == null) {
            writeJsonError(output, 400, "Bad Request", "Invalid JSON payload")
            return
        }

        val text = (jsonObj["text"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) {
            writeJsonError(output, 400, "Bad Request", "Field 'text' is required and cannot be blank")
            return
        }

        val voice = (jsonObj["voice"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.ifBlank { "sae" }
            ?: "sae"

        val rate = (jsonObj["rate"] as? JsonPrimitive)
            ?.doubleOrNull
            ?.toFloat()
            ?.let { if (it.isFinite()) it.coerceIn(0.5f, 2.0f) else 1.0f }
            ?: 1.0f

        val pitch = (jsonObj["pitch"] as? JsonPrimitive)
            ?.doubleOrNull
            ?.toFloat()
            ?.let { if (it.isFinite()) it.coerceIn(0.5f, 2.0f) else 1.1f }
            ?: 1.1f

        val stream = (jsonObj["stream"] as? JsonPrimitive)
            ?.booleanOrNull
            ?: true

        val reqStartNs = System.nanoTime()

        runBlocking {
            synthesisMutex.withLock {
                if (stream) {
                    streamNdjsonChunks(
                        text = text,
                        voice = voice,
                        rate = rate,
                        pitch = pitch,
                        httpVersion = httpVersion,
                        output = output,
                        reqStartNs = reqStartNs,
                    )
                } else {
                    sendSingleWavClip(
                        text = text,
                        voice = voice,
                        rate = rate,
                        pitch = pitch,
                        output = output,
                        reqStartNs = reqStartNs,
                    )
                }
            }
        }
    }

    private suspend fun streamNdjsonChunks(
        text: String,
        voice: String,
        rate: Float,
        pitch: Float,
        httpVersion: String,
        output: OutputStream,
        reqStartNs: Long,
    ) {
        val chunks = WavAndAudioChunkProcessor.splitTextIntoFastSpeechChunks(
            rawText = text,
            targetMaxWords = 6,
        ).ifEmpty { listOf(text) }

        // Synthesize and encode chunk 0 BEFORE committing HTTP 200 headers so any error
        // cleanly returns HTTP 4xx/5xx JSON rather than HTTP 200 with an empty body.
        val firstChunkText = chunks[0]
        val firstPrepared = try {
            prepareChunkWavBase64(firstChunkText, voice, rate, pitch)
        } catch (e: NoReadyModelException) {
            onRequestFailed?.invoke(e.message ?: "No ready model")
            writeJsonError(output, 503, "Service Unavailable", e.message ?: "No TTS model installed")
            return
        } catch (e: IllegalArgumentException) {
            onRequestFailed?.invoke(e.message ?: "Invalid synthesis argument")
            writeJsonError(output, 400, "Bad Request", e.message ?: "Invalid request parameters")
            return
        } catch (t: Throwable) {
            val msg = t.message ?: "TTS synthesis failed"
            onRequestFailed?.invoke(msg)
            writeJsonError(output, 500, "Internal Server Error", msg)
            return
        }

        val useHttpChunked = httpVersion != "HTTP/1.0"
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/x-ndjson; charset=utf-8\r\n")
            append("Cache-Control: no-cache, no-store\r\n")
            append("X-Accel-Buffering: no\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            if (useHttpChunked) {
                append("Transfer-Encoding: chunked\r\n")
            }
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))

        var chunksSent = 0
        var lastModelLabel = firstPrepared.modelLabel

        fun buildNdjsonLine(base64Wav: String, chunkText: String?): ByteArray {
            val obj = buildJsonObject {
                put("audio_base64", base64Wav)
                put("mime_type", "audio/wav")
                if (chunkText != null) {
                    put("text", chunkText)
                }
            }
            return (obj.toString() + "\n").toByteArray(Charsets.UTF_8)
        }

        writeChunkedOrRawLine(output, buildNdjsonLine(firstPrepared.base64Wav, text), useHttpChunked)
        chunksSent++

        for (idx in 1 until chunks.size) {
            if (!running.get()) break
            val nextPrepared = try {
                prepareChunkWavBase64(chunks[idx], voice, rate, pitch)
            } catch (t: Throwable) {
                onRequestFailed?.invoke("Chunk $idx failed: ${t.message}")
                break
            }
            lastModelLabel = nextPrepared.modelLabel
            writeChunkedOrRawLine(output, buildNdjsonLine(nextPrepared.base64Wav, null), useHttpChunked)
            chunksSent++
        }

        if (useHttpChunked) {
            output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        }
        output.flush()

        val elapsedMs = ((System.nanoTime() - reqStartNs) / 1_000_000L).coerceAtLeast(1L)
        onRequestCompleted?.invoke(
            HttpRequestTelemetry(
                modelLabel = lastModelLabel,
                chunksSent = chunksSent,
                totalElapsedMs = elapsedMs,
            ),
        )
    }

    private suspend fun sendSingleWavClip(
        text: String,
        voice: String,
        rate: Float,
        pitch: Float,
        output: OutputStream,
        reqStartNs: Long,
    ) {
        val segments = if (text.length > 140) {
            WavAndAudioChunkProcessor.splitTextIntoFastSpeechChunks(text, targetMaxWords = 14)
                .ifEmpty { listOf(text) }
        } else {
            listOf(text)
        }

        val mergedSamplesList = mutableListOf<FloatArray>()
        var targetSampleRate = 24000
        var lastModelLabel = backend.currentVoiceSummary()

        try {
            for (seg in segments) {
                val raw = backend.synthesizeChunk(seg, voice, rate, pitch)
                targetSampleRate = raw.sampleRate.coerceAtLeast(8000)
                lastModelLabel = raw.modelLabel
                val trimmed = WavAndAudioChunkProcessor.trimDeadSilence(raw.samples, targetSampleRate)
                val pitched = WavAndAudioChunkProcessor.pitchShiftPreservingDuration(
                    samples = trimmed,
                    sampleRate = targetSampleRate,
                    pitchFactor = pitch,
                )
                mergedSamplesList += pitched
            }
        } catch (e: NoReadyModelException) {
            onRequestFailed?.invoke(e.message ?: "No ready model")
            writeJsonError(output, 503, "Service Unavailable", e.message ?: "No TTS model installed")
            return
        } catch (e: IllegalArgumentException) {
            onRequestFailed?.invoke(e.message ?: "Invalid synthesis argument")
            writeJsonError(output, 400, "Bad Request", e.message ?: "Invalid request parameters")
            return
        } catch (t: Throwable) {
            val msg = t.message ?: "TTS synthesis failed"
            onRequestFailed?.invoke(msg)
            writeJsonError(output, 500, "Internal Server Error", msg)
            return
        }

        val totalSamples = mergedSamplesList.sumOf { it.size }.coerceAtLeast(1)
        val combined = FloatArray(totalSamples)
        var offset = 0
        for (arr in mergedSamplesList) {
            arr.copyInto(combined, destinationOffset = offset)
            offset += arr.size
        }

        val wavBytes = WavAndAudioChunkProcessor.encodePcm16WavBytes(combined, targetSampleRate)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: audio/wav\r\n")
            append("Content-Length: ${wavBytes.size}\r\n")
            append("Cache-Control: no-cache, no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(wavBytes)
        output.flush()

        val elapsedMs = ((System.nanoTime() - reqStartNs) / 1_000_000L).coerceAtLeast(1L)
        onRequestCompleted?.invoke(
            HttpRequestTelemetry(
                modelLabel = lastModelLabel,
                chunksSent = 1,
                totalElapsedMs = elapsedMs,
            ),
        )
    }

    private data class PreparedChunk(
        val base64Wav: String,
        val modelLabel: String,
    )

    private suspend fun prepareChunkWavBase64(
        chunkText: String,
        voice: String,
        rate: Float,
        pitch: Float,
    ): PreparedChunk {
        val raw = backend.synthesizeChunk(chunkText, voice, rate, pitch)
        val sr = raw.sampleRate.coerceAtLeast(8000)
        val trimmed = WavAndAudioChunkProcessor.trimDeadSilence(raw.samples, sr)
        val pitched = WavAndAudioChunkProcessor.pitchShiftPreservingDuration(
            samples = trimmed,
            sampleRate = sr,
            pitchFactor = pitch,
        )
        val wavBytes = WavAndAudioChunkProcessor.encodePcm16WavBytes(pitched, sr)
        val b64 = WavAndAudioChunkProcessor.encodeWavBase64(wavBytes)
        return PreparedChunk(base64Wav = b64, modelLabel = raw.modelLabel)
    }

    private fun writeChunkedOrRawLine(output: OutputStream, lineBytes: ByteArray, chunked: Boolean) {
        if (chunked) {
            val sizeHeader = "${lineBytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII)
            output.write(sizeHeader)
            output.write(lineBytes)
            output.write("\r\n".toByteArray(Charsets.US_ASCII))
        } else {
            output.write(lineBytes)
        }
        output.flush()
    }

    private fun writeOptionsNoContent(output: OutputStream) {
        val response = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            append("Allow: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun writeJsonError(output: OutputStream, statusCode: Int, statusText: String, message: String) {
        val obj = buildJsonObject {
            put("error", message)
        }
        writeJsonResponse(output, statusCode, statusText, obj.toString())
    }

    private fun writeJsonResponse(output: OutputStream, statusCode: Int, statusText: String, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString("ISO_8859_1")
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                buf.write(b)
                if (buf.size() > 16_384) {
                    throw IllegalRequestBodyException("HTTP header line too long")
                }
            }
        }
        return buf.toString("ISO_8859_1")
    }

    private class IllegalRequestBodyException(message: String) : Exception(message)

    private fun readRequestBody(input: InputStream, headers: Map<String, String>): ByteArray? {
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
        if ("chunked" in transferEncoding) {
            return readChunkedRequestBody(input)
        }
        val contentLengthStr = headers["content-length"] ?: return ByteArray(0)
        val contentLength = contentLengthStr.toIntOrNull()
            ?: throw IllegalRequestBodyException("Invalid Content-Length header")
        if (contentLength < 0) {
            throw IllegalRequestBodyException("Negative Content-Length")
        }
        if (contentLength > MAX_REQUEST_BODY_BYTES) return null
        if (contentLength == 0) return ByteArray(0)
        val out = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val n = input.read(out, readTotal, contentLength - readTotal)
            if (n < 0) throw EOFException("Unexpected EOF reading request body")
            readTotal += n
        }
        return out
    }

    private fun readChunkedRequestBody(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: throw EOFException("Unexpected EOF in chunked body")
            val hex = sizeLine.substringBefore(';').trim()
            val chunkSize = hex.toIntOrNull(16)
                ?: throw IllegalRequestBodyException("Invalid chunk size: $hex")
            if (chunkSize == 0) {
                // Consume trailing headers up to blank line
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (out.size() + chunkSize > MAX_REQUEST_BODY_BYTES) return null
            val chunkBuf = ByteArray(chunkSize)
            var readTotal = 0
            while (readTotal < chunkSize) {
                val n = input.read(chunkBuf, readTotal, chunkSize - readTotal)
                if (n < 0) throw EOFException("Unexpected EOF inside chunk")
                readTotal += n
            }
            out.write(chunkBuf)
            readAsciiLine(input) // consume CRLF after chunk
        }
        return out.toByteArray()
    }
}

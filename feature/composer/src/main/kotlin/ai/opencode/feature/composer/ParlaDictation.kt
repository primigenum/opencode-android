package ai.opencode.feature.composer

import ai.opencode.core.log.AppLog
import ai.opencode.server.TransportSecurity
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString.Companion.toByteString

private const val WAV_HEADER_BYTES = 44

/** Below this the framing overhead of gzip costs more than the pauses it saves. */
private const val MIN_GZIP_BYTES = 1024

/** [samples] as little-endian 16-bit PCM bytes. */
internal fun pcm16LittleEndian(samples: ShortArray): ByteArray {
    val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    bytes.asShortBuffer().put(samples)
    return bytes.array()
}

/** A RIFF/WAVE file holding [pcm] as 16-bit mono samples: the platform's own header, then the audio. */
internal fun encodePcm16MonoWav(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray {
    val header = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".encodeToByteArray())
    header.putInt(36 + pcm.size)
    header.put("WAVE".encodeToByteArray())
    header.put("fmt ".encodeToByteArray())
    header.putInt(16)
    header.putShort(1.toShort())
    header.putShort(1.toShort())
    header.putInt(sampleRate)
    header.putInt(sampleRate * 2)
    header.putShort(2.toShort())
    header.putShort(16.toShort())
    header.put("data".encodeToByteArray())
    header.putInt(pcm.size)
    return header.array() + pcm
}

/** The language Parla transcribes in: the device's Spanish or Italian, and autodetect otherwise. */
internal fun dictationLanguage(locale: Locale = Locale.getDefault()): String = when {
    locale.language.startsWith("es") -> "es"
    locale.language.startsWith("it") -> "it"
    else -> "auto"
}

/**
 * Parla's `POST /api/stt`: one WAV uploaded as multipart, the transcript back. Plain HTTP is only
 * accepted to a private network, like every other request the app makes. Dictations large enough to
 * benefit go gzipped, which the server already inflates.
 */
internal class ParlaSttClient(
    baseURL: String,
    val language: String = dictationLanguage(),
    private val httpClient: OkHttpClient = parlaHTTPClient,
) {
    private val base: HttpUrl = TransportSecurity.dictationBaseURL(baseURL)
        ?: throw DictationError.InvalidServerURL()
    private val url: HttpUrl = base.newBuilder()
        .addPathSegment("api")
        .addPathSegment("stt")
        .build()

    /** The partial-transcript WebSocket, on the same base and prefix as the upload. */
    val partialsURL: HttpUrl = base.newBuilder()
        .addPathSegment("ws")
        .addPathSegment("dictation")
        .build()

    /**
     * [wav]'s transcript, or null when the server heard no speech. [onCall] hands the request out
     * so a cancel can stop it.
     */
    suspend fun transcribe(wav: ByteArray, onCall: (Call) -> Unit = {}): String? {
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "audio.wav", wav.toRequestBody(WAV_MEDIA_TYPE))
            .apply { if (language.isNotEmpty()) addFormDataPart("language", language) }
            .build()
        val gzipped = wav.size >= MIN_GZIP_BYTES
        val request = Request.Builder()
            .url(url)
            .apply { if (gzipped) header("Content-Encoding", "gzip") }
            .post(if (gzipped) multipart.gzipped() else multipart)
            .build()
        val started = SystemClock.elapsedRealtime()
        return suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            onCall(call)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    val failure = transportFailure(e)
                    if (!call.isCanceled()) {
                        AppLog.voice.error(
                            "dictation_upload status=0 ms=${SystemClock.elapsedRealtime() - started} kind=error error=${failure.javaClass.simpleName}",
                        )
                    }
                    continuation.resumeWithException(failure)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!continuation.isActive) return
                    val status = response.code
                    val result = runCatching { read(response) }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    result.fold(
                        onSuccess = { text ->
                            AppLog.voice.info(
                                "dictation_upload status=$status ms=$elapsed kind=${if (text == null) "no_speech" else "ok"} chars=${text?.length ?: 0}",
                            )
                        },
                        onFailure = { error ->
                            val detail = (error as? DictationError.ServerError)?.code
                                ?: (error as? DictationError.Recognizer)?.code
                                ?: error.javaClass.simpleName
                            AppLog.voice.error(
                                "dictation_upload status=$status ms=$elapsed kind=error error=$detail",
                            )
                        },
                    )
                    continuation.resumeWith(result)
                }
            })
        }
    }

    private fun read(response: Response): String? = try {
        response.use {
            when {
                response.code == HTTP_NO_SPEECH -> null
                response.code == HTTP_GATEWAY_TIMEOUT -> throw DictationError.Timeout()
                !response.isSuccessful -> throw DictationError.ServerError(response.code)
                else -> {
                    val body = response.body.string()
                    if (body.isBlank()) throw DictationError.ServerError(response.code)
                    sttJson.decodeFromString<SttResponse>(body).text.trim().ifEmpty { null }
                }
            }
        }
    } catch (error: IOException) {
        throw transportFailure(error)
    } catch (_: SerializationException) {
        throw DictationError.ServerError(response.code)
    }

    private fun transportFailure(error: IOException): DictationError =
        if (error is SocketTimeoutException || error is InterruptedIOException) DictationError.Timeout()
        else DictationError.ServerUnreachable()

    private companion object {
        const val HTTP_NO_SPEECH = 422
        const val HTTP_GATEWAY_TIMEOUT = 504
        val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
    }
}

/** The body's bytes deflated, still labelled with its own content type and boundary. */
private fun RequestBody.gzipped(): RequestBody {
    val raw = Buffer().also { writeTo(it) }
    val compressed = ByteArrayOutputStream()
    GZIPOutputStream(compressed).use { it.write(raw.readByteArray()) }
    return compressed.toByteArray().toRequestBody(contentType())
}

/**
 * One press transcribed by Parla once it ends: partial transcripts stream over `WS /ws/dictation`
 * while the microphone's audio waits in memory (up to two minutes), and the final upload emits
 * the authoritative transcript once.
 */
internal class ParlaDictationModel private constructor(
    recording: ParlaRecording,
) : DictationModel(
    start = { input, format -> recording.start(input, format) },
    finish = { recording.finish() },
    cancel = { recording.cancel() },
    finishTimeout = PARLA_FINISH_TIMEOUT,
) {
    constructor(client: ParlaSttClient) : this(ParlaRecording(client))

    private class ParlaRecording(private val client: ParlaSttClient) {
        private val lock = Any()
        private val pcm = ByteArrayOutputStream()
        private val finished = CompletableDeferred<ByteArray>()
        private val results = Channel<DictationResult>(Channel.BUFFERED)
        private val partials = ParlaPartials(client.partialsURL, client.language, results)
        private val vad = DictationVad()
        private var closed = false

        /** The upload in flight, so a cancel stops it. */
        @Volatile
        private var upload: Call? = null

        private val sink = object : DictationInputSink {
            override fun yield(samples: ShortArray) {
                append(samples)
            }

            override fun finish() {
                complete()
            }
        }

        suspend fun start(input: DictationInput, format: DictationAudioFormat): ReceiveChannel<DictationResult> {
            if (!input.isDiscarded) partials.start()
            input.connect(BufferConverter(format, TARGET), sink)
            if (input.isDiscarded) partials.cancel()
            return results
        }

        suspend fun finish() {
            val audio = finished.await()
            partials.stop()
            val streamed = partials.latestText
            if (audio.isEmpty()) {
                results.close(DictationNoSpeech())
                return
            }
            AppLog.voice.info("dictation_audio audio_ms=${audio.size / 32} bytes=${audio.size + WAV_HEADER_BYTES}")
            try {
                val text = client.transcribe(encodePcm16MonoWav(audio)) { call -> upload = call }
                val resolved = text ?: streamed.takeIf { it.isNotBlank() }
                if (resolved != null) {
                    results.send(DictationResult(resolved, isFinal = true, cumulative = true))
                    results.close()
                } else {
                    results.close(DictationNoSpeech())
                }
            } catch (cancellation: CancellationException) {
                results.close(cancellation)
                throw cancellation
            } catch (error: Throwable) {
                if (streamed.isNotBlank()) {
                    runCatching { results.send(DictationResult(streamed, isFinal = true, cumulative = true)) }
                    results.close()
                } else {
                    results.close(error)
                }
            } finally {
                upload = null
            }
        }

        suspend fun cancel() {
            upload?.cancel()
            discard()
            partials.cancel()
            results.close()
        }

        /** Keeps little-endian 16-bit samples up to [MAX_BYTES], dropping the rest. */
        private fun append(samples: ShortArray) {
            synchronized(lock) {
                if (closed) return
                val count = minOf(samples.size, (MAX_BYTES - pcm.size()) / 2)
                if (count <= 0) return
                val kept = if (count == samples.size) samples else samples.copyOf(count)
                pcm.write(pcm16LittleEndian(kept))
                val output = vad.accept(kept)
                for (part in output.audio) partials.send(pcm16LittleEndian(part))
                if (output.endpoint) partials.endpoint()
            }
        }

        private fun complete() {
            synchronized(lock) {
                if (closed) return
                closed = true
                finished.complete(pcm.toByteArray())
            }
        }

        private fun discard() {
            synchronized(lock) {
                if (closed) return
                closed = true
                pcm.reset()
                finished.complete(ByteArray(0))
            }
        }

        private companion object {
            val TARGET = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            const val MAX_BYTES = 3_840_000
        }
    }
}

@Serializable
private data class PartialText(val type: String, val text: String = "", val seq: Int = 0)

@Serializable
private data class SttResponse(val text: String)

private val sttJson = Json { ignoreUnknownKeys = true }

/** Parla's 10 s STT deadline plus 5 s of slack; finish waits for the same budget. */
internal val PARLA_FINISH_TIMEOUT: Duration = 15.seconds

private const val PARLA_TIMEOUT_MILLIS = 15_000L
private const val PARLA_CONNECT_TIMEOUT_MILLIS = 5_000L

internal val parlaHTTPClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(PARLA_CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .readTimeout(PARLA_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .callTimeout(PARLA_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        // Dictation audio never follows a redirect to another host.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
}

/** WebSockets outlive the upload's 15 s budget; the handshake still uses the shared connect timeout. */
internal val parlaPartialsHTTPClient: OkHttpClient by lazy {
    parlaHTTPClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()
}

/** Raw PCM sent before the socket opens waits up to about two seconds of audio. */
private const val PARTIALS_MAX_PENDING_BYTES = 128 * 1024

/**
 * Parla's `WS /ws/dictation`: raw PCM16 frames in, cumulative partial transcripts out. Every
 * failure is silent; the final upload still decides the transcript.
 */
internal class ParlaPartials(
    url: HttpUrl,
    language: String,
    private val results: Channel<DictationResult>,
    private val httpClient: OkHttpClient = parlaPartialsHTTPClient,
) {
    private val request = Request.Builder().url(url).build()
    private val startFrame = """{"type":"start","language":${JsonPrimitive(language)}}"""
    private val lock = Any()
    private val pending = ArrayList<PendingFrame>()
    private var pendingBytes = 0
    private var socket: WebSocket? = null
    private var open = false
    private var stopped = false
    private var unavailable = false
    private var lastSeq = 0
    private var transcript = ""

    private sealed interface PendingFrame {
        class Audio(val bytes: ByteArray) : PendingFrame
        data object Endpoint : PendingFrame
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                if (stopped || unavailable) {
                    runCatching { webSocket.cancel() }
                    return
                }
                socket = webSocket
                open = true
                if (!send(webSocket, startFrame)) {
                    markUnavailableLocked(webSocket)
                    return
                }
                for (frame in pending) {
                    val sent = when (frame) {
                        is PendingFrame.Audio -> send(webSocket, frame.bytes)
                        PendingFrame.Endpoint -> send(webSocket, ENDPOINT_FRAME)
                    }
                    if (!sent) {
                        markUnavailableLocked(webSocket)
                        return
                    }
                }
                pending.clear()
                pendingBytes = 0
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = runCatching { sttJson.decodeFromString<PartialText>(text) }.getOrNull() ?: return
            val isFinal = when (frame.type) {
                "partial" -> false
                "final" -> true
                else -> return
            }
            val partial = frame.text.trim()
            if (partial.isEmpty()) return
            synchronized(lock) {
                if (stopped || unavailable || !open || frame.seq <= lastSeq) return
                lastSeq = frame.seq
                transcript = partial
                results.trySend(DictationResult(partial, isFinal = isFinal, cumulative = true))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
            markUnavailable()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            markUnavailable()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            markUnavailable()
        }
    }

    fun start() {
        synchronized(lock) {
            if (stopped || unavailable || socket != null) return
        }
        val webSocket = try {
            httpClient.newWebSocket(request, listener)
        } catch (_: Throwable) {
            markUnavailable()
            return
        }
        synchronized(lock) {
            if (stopped || unavailable) {
                runCatching { webSocket.cancel() }
            } else if (socket == null) {
                socket = webSocket
            }
        }
    }

    /** One converted PCM16 LE chunk of the recording; queued until the socket opens. */
    fun send(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            if (stopped || unavailable) return
            val webSocket = socket
            if (open && webSocket != null) {
                if (!send(webSocket, bytes)) markUnavailableLocked(webSocket)
            } else if (pendingBytes + bytes.size <= PARTIALS_MAX_PENDING_BYTES) {
                pending += PendingFrame.Audio(bytes)
                pendingBytes += bytes.size
            }
        }
    }

    /** Silence after speech: asks the server to commit the current segment. */
    fun endpoint() {
        synchronized(lock) {
            if (stopped || unavailable) return
            val webSocket = socket
            if (open && webSocket != null) {
                if (!send(webSocket, ENDPOINT_FRAME)) markUnavailableLocked(webSocket)
            } else if (pendingBytes + ENDPOINT_FRAME.length <= PARTIALS_MAX_PENDING_BYTES) {
                pending += PendingFrame.Endpoint
                pendingBytes += ENDPOINT_FRAME.length
            }
        }
    }

    /** The latest cumulative transcript streamed so far, partial or final. */
    val latestText: String
        get() = synchronized(lock) { transcript }

    /** The press ended: no more partials, and the server stops transcribing this socket. */
    fun stop() {
        val webSocket: WebSocket?
        val wasOpen: Boolean
        synchronized(lock) {
            if (stopped) return
            stopped = true
            wasOpen = open
            open = false
            pending.clear()
            pendingBytes = 0
            webSocket = socket
            socket = null
        }
        if (webSocket == null) return
        if (wasOpen) {
            runCatching { webSocket.send(STOP_FRAME) }
            runCatching { webSocket.close(1000, null) }
        } else {
            runCatching { webSocket.cancel() }
        }
    }

    /** The press was discarded: close without asking the server to finalize, and emit nothing more. */
    fun cancel() {
        val webSocket: WebSocket?
        synchronized(lock) {
            if (stopped) return
            stopped = true
            open = false
            pending.clear()
            pendingBytes = 0
            webSocket = socket
            socket = null
        }
        if (webSocket != null) runCatching { webSocket.cancel() }
    }

    private fun markUnavailableLocked(webSocket: WebSocket) {
        unavailable = true
        open = false
        pending.clear()
        pendingBytes = 0
        if (socket === webSocket) socket = null
        runCatching { webSocket.cancel() }
    }

    private fun markUnavailable() {
        synchronized(lock) {
            unavailable = true
            open = false
            pending.clear()
            pendingBytes = 0
            socket = null
        }
    }

    private fun send(webSocket: WebSocket, text: String): Boolean =
        runCatching { webSocket.send(text) }.getOrDefault(false)

    private fun send(webSocket: WebSocket, bytes: ByteArray): Boolean =
        runCatching { webSocket.send(bytes.toByteString()) }.getOrDefault(false)

    private companion object {
        const val STOP_FRAME = """{"type":"stop"}"""
        const val ENDPOINT_FRAME = """{"type":"endpoint"}"""
    }
}

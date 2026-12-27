package ai.opencode.feature.composer

import ai.opencode.core.log.AppLog
import ai.opencode.server.TransportSecurity
import android.os.SystemClock
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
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

/** A RIFF/WAVE header declaring [pcmBytes] of 16-bit mono samples at [sampleRate]. */
internal fun wavHeader(pcmBytes: Int, sampleRate: Int = 16_000): ByteArray {
    val header = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".encodeToByteArray())
    header.putInt(36 + pcmBytes)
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
    header.putInt(pcmBytes)
    return header.array()
}

/** A RIFF/WAVE file holding [pcm] as 16-bit mono samples: the platform's own header, then the audio. */
internal fun encodePcm16MonoWav(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray =
    wavHeader(pcm.size, sampleRate) + pcm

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
 * while the microphone's audio is written to a private WAV in the cache directory (up to 60
 * minutes). Finish asks the socket to commit the tail and waits briefly for its final frame; if
 * the socket degraded or the final never arrives, the WAV is uploaded in 25 s segments instead so
 * no audio is lost and RAM stays bounded.
 */
internal class ParlaDictationModel private constructor(
    private val recording: ParlaRecording,
) : DictationModel(
    start = { input, format -> recording.start(input, format) },
    finish = { recording.finish() },
    cancel = { recording.cancel() },
    finishTimeout = PARLA_FINISH_TIMEOUT,
) {
    /**
     * [cacheDir] hosts the temp WAV and is swept of `dictation-*.wav` orphans on creation.
     * [maxBytes] caps the recording (60 minutes of PCM by default); [segmentBytes] is the PCM
     * uploaded per `/api/stt` request when the socket can't confirm the tail.
     */
    constructor(
        client: ParlaSttClient,
        cacheDir: File,
        flushTimeout: Duration = PARLA_FLUSH_TIMEOUT,
        maxBytes: Long = PARLA_MAX_PCM_BYTES,
        segmentBytes: Int = PARLA_STT_SEGMENT_BYTES,
        openOutput: (File) -> OutputStream = { file ->
            BufferedOutputStream(FileOutputStream(file), PARLA_FILE_BUFFER_BYTES)
        },
    ) : this(ParlaRecording(client, cacheDir, flushTimeout, maxBytes, segmentBytes, openOutput))

    /** The segmented fallback's deadline scales with the audio recorded so far. */
    override fun finishBudget(): Duration = parlaFinishBudget(recording.recordedBytes)

    internal companion object {
        /** Test hook: temp WAV paths still owned by live recordings. */
        fun activeRecordingPaths(): Set<String> = ParlaRecording.activePaths()
    }

    private class ParlaRecording(
        private val client: ParlaSttClient,
        private val cacheDir: File,
        private val flushTimeout: Duration,
        private val maxBytes: Long,
        private val segmentBytes: Int,
        private val openOutput: (File) -> OutputStream,
    ) {
        private val lock = Any()
        private val finished = CompletableDeferred<Long>()
        private val results = Channel<DictationResult>(Channel.BUFFERED)
        private val partials = ParlaPartials(client.partialsURL, client.language, results)
        private val vad = DictationVad()
        private var closed = false
        private var finalized = false
        private var limitReached = false
        private var output: OutputStream? = null
        private var file: File? = null
        private var written = 0L
        private var accepted = 0L
        private var ioError: Throwable? = null

        /** The fallback upload has the WAV open: cleanup waits for the reader to close it. */
        private var reading = false

        /** PCM bytes captured so far; the finish budget scales with them before the press ends. */
        val recordedBytes: Long
            get() = synchronized(lock) { accepted }

        /** The upload in flight, so a cancel stops it. */
        @Volatile
        private var upload: Call? = null

        /** Cancelled while finish was flushing or uploading: nothing else is delivered or sent. */
        @Volatile
        private var cancelled = false

        init {
            sweepOrphans(cacheDir)
        }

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
            try {
                val bytes = finished.await()
                if (bytes <= 0L) {
                    partials.stop()
                    results.close(DictationNoSpeech())
                    return
                }
                AppLog.voice.info("dictation_audio audio_ms=${bytes / 32} bytes=${bytes + WAV_HEADER_BYTES}")
                // A socket that dropped or discarded audio at any point can't carry the tail: upload.
                val degraded = partials.degraded
                val confirmed = if (degraded) {
                    false
                } else {
                    try {
                        partials.flushAndAwaitFinal(flushTimeout)
                    } catch (cancellation: CancellationException) {
                        partials.stop()
                        results.close(cancellation)
                        throw cancellation
                    }
                }
                partials.stop()
                val streamed = partials.latestText
                if (cancelled) {
                    results.close()
                    return
                }
                if (confirmed && streamed.isNotBlank()) {
                    // The final frame already reached the results while flushing; no upload needed.
                    results.close()
                    return
                }
                try {
                    val text = transcribeRecording()
                    if (cancelled) {
                        results.close()
                        return
                    }
                    when {
                        text != null -> {
                            emitFinal(text)
                            results.close()
                        }
                        streamed.isNotBlank() -> {
                            // The fallback heard nothing better: keep what already streamed.
                            emitFinal(streamed)
                            results.close()
                        }
                        else -> {
                            val failure: Throwable = synchronized(lock) {
                                if (ioError != null) DictationError.CaptureFailed() else DictationNoSpeech()
                            }
                            results.close(failure)
                        }
                    }
                } catch (cancellation: CancellationException) {
                    results.close(cancellation)
                    throw cancellation
                } catch (error: Throwable) {
                    if (cancelled) {
                        results.close()
                        return
                    }
                    if (streamed.isNotBlank()) {
                        // The fallback failed: the streamed words still stand, no error surfaces.
                        emitFinal(streamed)
                        results.close()
                    } else {
                        results.close(error)
                    }
                } finally {
                    upload = null
                }
            } finally {
                releaseFile()
            }
        }

        private suspend fun emitFinal(text: String) {
            try {
                results.send(DictationResult(text, isFinal = true, cumulative = true))
            } catch (_: ClosedSendChannelException) {
                // Cancelled meanwhile; nobody is reading.
            }
        }

        suspend fun cancel() {
            cancelled = true
            upload?.cancel()
            discard()
            partials.cancel()
            results.close()
        }

        /** Writes little-endian 16-bit samples to the temp WAV up to [maxBytes], then stops cleanly. */
        private fun append(samples: ShortArray) {
            synchronized(lock) {
                if (closed || cancelled || limitReached) return
                val room = ((maxBytes - accepted) / 2).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                if (room <= 0) {
                    stopAtLimitLocked(endpointSent = false)
                    return
                }
                val count = minOf(samples.size, room)
                if (count <= 0) return
                val kept = if (count == samples.size) samples else samples.copyOf(count)
                val bytes = pcm16LittleEndian(kept)
                accepted += bytes.size
                writeLocked(bytes)
                partials.send(bytes)
                val endpointed = vad.accept(kept)
                if (endpointed) partials.endpoint()
                if (accepted >= maxBytes) stopAtLimitLocked(endpointSent = endpointed)
            }
        }

        /**
         * The recording cap: keeps everything recorded so far, finalizes its WAV, asks the server
         * to commit the tail and stops feeding audio; the press then ends with the full recording.
         */
        private fun stopAtLimitLocked(endpointSent: Boolean) {
            if (limitReached || closed || cancelled) return
            limitReached = true
            finalizeFileLocked()
            if (!endpointSent) partials.endpoint()
            AppLog.voice.notice("dictation_limit_reached audio_ms=${accepted / 32} bytes=$accepted")
        }

        private fun writeLocked(bytes: ByteArray) {
            val stream = ensureFileLocked() ?: return
            try {
                stream.write(bytes)
                written += bytes.size
            } catch (error: IOException) {
                failIoLocked(error)
            }
        }

        /** Opens the temp WAV on the first audio written and reserves its header. */
        private fun ensureFileLocked(): OutputStream? {
            output?.let { return it }
            if (ioError != null) return null
            return try {
                if (!cacheDir.exists() && !cacheDir.mkdirs()) throw IOException("cache dir unavailable")
                val created = File(cacheDir, FILE_PREFIX + UUID.randomUUID() + FILE_SUFFIX)
                // Register before the file exists so a concurrent sweep can't take it for an orphan.
                synchronized(activeFiles) { activeFiles += created.absolutePath }
                val stream = try {
                    openOutput(created)
                } catch (error: IOException) {
                    synchronized(activeFiles) { activeFiles -= created.absolutePath }
                    throw error
                }
                file = created
                output = stream
                stream.write(wavHeader(0))
                stream
            } catch (error: IOException) {
                failIoLocked(error)
                null
            }
        }

        /** Flushes and closes the WAV, then writes its real sizes into the RIFF header. */
        private fun finalizeFileLocked() {
            if (finalized) return
            finalized = true
            val stream = output ?: return
            output = null
            val target = file ?: return
            try {
                stream.flush()
                stream.close()
                val bytes = written.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                RandomAccessFile(target, "rw").use { wav ->
                    wav.seek(0)
                    wav.write(wavHeader(bytes))
                }
            } catch (error: IOException) {
                failIoLocked(error)
            }
        }

        private fun failIoLocked(error: Throwable) {
            if (ioError == null) {
                ioError = error
                AppLog.voice.notice("dictation_recording_failed error=${error.javaClass.simpleName}")
            }
            cleanupFileLocked()
        }

        private fun cleanupFileLocked() {
            runCatching { output?.close() }
            output = null
            // The fallback upload is still reading the WAV: its release does the deletion.
            if (reading) return
            val target = file ?: return
            file = null
            synchronized(activeFiles) {
                activeFiles -= target.absolutePath
                runCatching { target.delete() }
            }
        }

        /** Closes and deletes the temp WAV once the press is over or failed. */
        private fun releaseFile() {
            synchronized(lock) { cleanupFileLocked() }
        }

        private fun complete() {
            synchronized(lock) {
                if (closed) return
                closed = true
                finalizeFileLocked()
                finished.complete(accepted)
            }
        }

        private fun discard() {
            synchronized(lock) {
                // A cancel may follow the input's finish (LiveDictation discards the input first):
                // the recording was finalized for finish, but nothing will read it now.
                closed = true
                cleanupFileLocked()
                finished.complete(0L)
            }
        }

        /**
         * Uploads the recording to `/api/stt` one [segmentBytes] PCM chunk at a time so a long
         * dictation never builds its whole WAV in memory. Each chunk retries once; a chunk that
         * keeps failing aborts the upload so the caller keeps the whole streamed transcript.
         */
        private suspend fun transcribeRecording(): String? {
            val wav: RandomAccessFile
            val total: Long
            try {
                synchronized(lock) {
                    val target = file
                    if (cancelled || ioError != null || !finalized || target == null || written <= 0L) return null
                    // Open under the lock and mark it busy so a concurrent cancel defers the delete.
                    wav = RandomAccessFile(target, "r")
                    total = written
                    reading = true
                }
            } catch (_: IOException) {
                throw DictationError.CaptureFailed()
            }
            val parts = mutableListOf<String>()
            val chunk = ByteArray(segmentBytes)
            try {
                wav.use { handle ->
                    var offset = 0L
                    while (offset < total) {
                        if (cancelled) return null
                        val length = minOf(segmentBytes.toLong(), total - offset).toInt()
                        handle.seek(WAV_HEADER_BYTES.toLong() + offset)
                        handle.readFully(chunk, 0, length)
                        val pcm = if (length == segmentBytes) chunk else chunk.copyOf(length)
                        transcribeSegment(encodePcm16MonoWav(pcm))?.let { parts += it }
                        offset += length
                    }
                }
            } catch (_: IOException) {
                throw DictationError.CaptureFailed()
            } finally {
                synchronized(lock) {
                    reading = false
                    cleanupFileLocked()
                }
            }
            return parts.joinToString(" ").ifEmpty { null }
        }

        private suspend fun transcribeSegment(wav: ByteArray): String? {
            var attempt = 0
            while (true) {
                attempt += 1
                if (cancelled) return null
                try {
                    val text = client.transcribe(wav) { call ->
                        upload = call
                        if (cancelled) call.cancel()
                    }
                    upload = null
                    return text?.trim()?.ifEmpty { null }
                } catch (cancellation: CancellationException) {
                    upload = null
                    throw cancellation
                } catch (error: Throwable) {
                    upload = null
                    if (cancelled || attempt >= PARLA_STT_ATTEMPTS) throw error
                }
            }
        }

        companion object {
            val TARGET = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            const val FILE_PREFIX = "dictation-"
            const val FILE_SUFFIX = ".wav"
            const val PARLA_STT_ATTEMPTS = 2

            /**
             * Files owned by a live recording; a new model's sweep leaves them alone. Both the
             * sweep's check+delete and the recording's register/cleanup run under this monitor,
             * and a path is registered before its file is created, so a live file is never swept.
             */
            val activeFiles: MutableSet<String> = Collections.synchronizedSet(HashSet())

            fun activePaths(): Set<String> = synchronized(activeFiles) { activeFiles.toSet() }

            fun sweepOrphans(dir: File) {
                for (entry in dir.listFiles() ?: return) {
                    if (!entry.isFile) continue
                    if (!entry.name.startsWith(FILE_PREFIX) || !entry.name.endsWith(FILE_SUFFIX)) continue
                    synchronized(activeFiles) {
                        if (entry.absolutePath !in activeFiles) runCatching { entry.delete() }
                    }
                }
            }
        }
    }
}

/**
 * 60 minutes of 16 kHz mono 16-bit PCM (60 * 60 * 16_000 * 2 = 115_200_000 bytes, 32 B per ms):
 * the longest dictation kept. Reaching it finalizes the WAV and commits the tail like a Stop.
 */
internal const val PARLA_MAX_PCM_BYTES: Long = 60L * 60 * 16_000 * 2

/** 25 s of PCM per `/api/stt` fallback upload: a ~800 KB WAV per request. */
internal const val PARLA_STT_SEGMENT_BYTES: Int = 25 * 16_000 * 2

/** Size of the buffered writer over the recording's temp WAV. */
private const val PARLA_FILE_BUFFER_BYTES = 64 * 1024

@Serializable
private data class PartialText(val type: String, val text: String = "", val seq: Int = 0)

@Serializable
private data class SttResponse(val text: String)

private val sttJson = Json { ignoreUnknownKeys = true }

/** Parla's 10 s per-request STT deadline plus 5 s of slack: the HTTP timeout and base finish budget. */
internal val PARLA_FINISH_TIMEOUT: Duration = 15.seconds

/**
 * How long finish waits for the partial socket's final frame after asking it to commit the tail.
 * The server's per-attempt deadline is 8 s after the matching server change, plus a margin for
 * the frame to travel; the WAV fallback then gets its scaled budget in [parlaFinishBudget].
 */
internal val PARLA_FLUSH_TIMEOUT: Duration = 10.seconds

/** Each started minute of recorded audio adds this much to the finish budget. */
private val PARLA_FINISH_BUDGET_PER_MINUTE: Duration = 10.seconds

/** Ceiling for the scaled finish budget: a hung upload can't hold the press forever. */
private val PARLA_FINISH_BUDGET_CAP: Duration = 15.minutes

private const val PARLA_PCM_BYTES_PER_MINUTE = 60L * 16_000 * 2

/**
 * How long finish may take for a recording of [audioBytes]: the 15 s base budget plus 10 s for
 * every started minute of audio, so the segmented fallback of a long dictation fits while each
 * HTTP request keeps its own 15 s timeout. Empty audio gets the base budget; the total is capped.
 */
internal fun parlaFinishBudget(audioBytes: Long): Duration {
    if (audioBytes <= 0L) return PARLA_FINISH_TIMEOUT
    val remainder = audioBytes % PARLA_PCM_BYTES_PER_MINUTE
    val minutes = audioBytes / PARLA_PCM_BYTES_PER_MINUTE + if (remainder == 0L) 0L else 1L
    val scaledSeconds = minutes * PARLA_FINISH_BUDGET_PER_MINUTE.inWholeSeconds
    if (scaledSeconds >= PARLA_FINISH_BUDGET_CAP.inWholeSeconds) return PARLA_FINISH_BUDGET_CAP
    return PARLA_FINISH_TIMEOUT + PARLA_FINISH_BUDGET_PER_MINUTE * minutes.toInt()
}

private val PARLA_TIMEOUT_MILLIS = PARLA_FINISH_TIMEOUT.inWholeMilliseconds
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
 * failure is silent; the final upload covers presses that stream no text.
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
    private var audioSinceEndpoint = false
    private var expectingFinal = false
    private var lostAudio = false
    private var finalWaiter: CompletableDeferred<Boolean>? = null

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
                // Deliver before waking flush so the final is already queued when finish closes.
                results.trySend(DictationResult(partial, isFinal = isFinal, cumulative = true))
                if (isFinal) {
                    expectingFinal = false
                    finalWaiter?.let { waiter ->
                        finalWaiter = null
                        waiter.complete(true)
                    }
                }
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
                if (send(webSocket, bytes)) {
                    audioSinceEndpoint = true
                } else {
                    markUnavailableLocked(webSocket)
                }
            } else if (pendingBytes + bytes.size <= PARTIALS_MAX_PENDING_BYTES) {
                pending += PendingFrame.Audio(bytes)
                pendingBytes += bytes.size
                audioSinceEndpoint = true
            } else {
                // The socket took too long to open: it no longer holds the whole recording.
                lostAudio = true
            }
        }
    }

    /** Silence after speech: asks the server to commit the current segment. */
    fun endpoint() {
        synchronized(lock) {
            if (stopped || unavailable) return
            val hadAudio = audioSinceEndpoint
            val webSocket = socket
            if (open && webSocket != null) {
                if (!send(webSocket, ENDPOINT_FRAME)) {
                    markUnavailableLocked(webSocket)
                    return
                }
            } else if (pendingBytes + ENDPOINT_FRAME.length <= PARTIALS_MAX_PENDING_BYTES) {
                pending += PendingFrame.Endpoint
                pendingBytes += ENDPOINT_FRAME.length
            } else {
                lostAudio = true
                return
            }
            if (hadAudio) {
                audioSinceEndpoint = false
                expectingFinal = true
            }
        }
    }

    /** The socket dropped, failed or discarded queued audio: the streamed text may be incomplete. */
    val degraded: Boolean
        get() = synchronized(lock) { unavailable || lostAudio }

    /**
     * Asks the server to commit whatever audio is still pending and waits up to [timeout] for a
     * final frame with a new `seq`. Returns true when the streamed transcript is confirmed complete
     * (a final arrived, or there was nothing new to commit); false when the caller should fall
     * back to uploading the full WAV.
     */
    suspend fun flushAndAwaitFinal(timeout: Duration): Boolean {
        val waiter = CompletableDeferred<Boolean>()
        synchronized(lock) {
            if (stopped || unavailable || lostAudio) return false
            if (!expectingFinal && !audioSinceEndpoint) return true
            finalWaiter = waiter
            val webSocket = socket
            if (audioSinceEndpoint) {
                if (open && webSocket != null) {
                    if (!send(webSocket, ENDPOINT_FRAME)) {
                        markUnavailableLocked(webSocket)
                        return false
                    }
                } else if (pendingBytes + ENDPOINT_FRAME.length <= PARTIALS_MAX_PENDING_BYTES) {
                    pending += PendingFrame.Endpoint
                    pendingBytes += ENDPOINT_FRAME.length
                } else {
                    lostAudio = true
                    clearWaiterLocked(false)
                    return false
                }
                audioSinceEndpoint = false
                expectingFinal = true
            }
        }
        val confirmed = withTimeoutOrNull(timeout) { waiter.await() } ?: false
        synchronized(lock) {
            if (finalWaiter === waiter) finalWaiter = null
        }
        return confirmed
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
            clearWaiterLocked(false)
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
            clearWaiterLocked(false)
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
        clearWaiterLocked(false)
        runCatching { webSocket.cancel() }
    }

    private fun markUnavailable() {
        synchronized(lock) {
            unavailable = true
            open = false
            pending.clear()
            pendingBytes = 0
            socket = null
            clearWaiterLocked(false)
        }
    }

    private fun clearWaiterLocked(confirmed: Boolean) {
        val waiter = finalWaiter ?: return
        finalWaiter = null
        waiter.complete(confirmed)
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

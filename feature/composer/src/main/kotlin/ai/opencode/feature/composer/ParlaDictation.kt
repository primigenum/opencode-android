package ai.opencode.feature.composer

import ai.opencode.core.log.AppLog
import ai.opencode.server.TransportSecurity
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer

private const val WAV_HEADER_BYTES = 44

/** Below this the framing overhead of gzip costs more than the pauses it saves. */
private const val MIN_GZIP_BYTES = 1024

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
    private val language: String = dictationLanguage(),
    private val httpClient: OkHttpClient = parlaHTTPClient,
) {
    private val url: HttpUrl = (baseURL.trim().trimEnd('/') + "/api/stt")
        .toHttpUrlOrNull()
        ?.takeIf { it.isHttps || TransportSecurity.allowsInsecureHTTP(it.host) }
        ?: throw DictationError.AudioFormatUnavailable()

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
                    if (!call.isCanceled()) {
                        AppLog.voice.error(
                            "dictation_upload status=0 ms=${SystemClock.elapsedRealtime() - started} kind=error error=${e.javaClass.simpleName}",
                        )
                    }
                    continuation.resumeWithException(DictationError.AudioFormatUnavailable())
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
                            val code = (error as? DictationError.Recognizer)?.code
                            AppLog.voice.error(
                                "dictation_upload status=$status ms=$elapsed kind=error error=${code ?: error.javaClass.simpleName}",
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
                !response.isSuccessful -> throw DictationError.Recognizer(response.code)
                else -> sttJson.decodeFromString<SttResponse>(response.body.string()).text.trim().ifEmpty { null }
            }
        }
    } catch (_: IOException) {
        throw DictationError.AudioFormatUnavailable()
    } catch (_: SerializationException) {
        throw DictationError.Recognizer(response.code)
    }

    private companion object {
        const val HTTP_NO_SPEECH = 422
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
 * One press transcribed by Parla once it ends: the microphone's audio waits in memory (up to two
 * minutes) and the final upload emits the transcript once.
 */
internal class ParlaDictationModel private constructor(
    recording: ParlaRecording,
) : DictationModel(
    start = { input, format -> recording.start(input, format) },
    finish = { recording.finish() },
    cancel = { recording.cancel() },
    finishTimeout = 60.seconds,
) {
    constructor(client: ParlaSttClient) : this(ParlaRecording(client))

    private class ParlaRecording(private val client: ParlaSttClient) {
        private val lock = Any()
        private val pcm = ByteArrayOutputStream()
        private val finished = CompletableDeferred<ByteArray>()
        private val results = Channel<DictationResult>(Channel.BUFFERED)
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
            input.connect(BufferConverter(format, TARGET), sink)
            return results
        }

        suspend fun finish() {
            val audio = finished.await()
            if (audio.isEmpty()) {
                results.close()
                return
            }
            AppLog.voice.info("dictation_audio audio_ms=${audio.size / 32} bytes=${audio.size + WAV_HEADER_BYTES}")
            try {
                val text = client.transcribe(encodePcm16MonoWav(audio)) { call -> upload = call }
                if (text != null) results.send(DictationResult(text, isFinal = true))
                results.close()
            } catch (cancellation: CancellationException) {
                results.close(cancellation)
                throw cancellation
            } catch (error: Throwable) {
                results.close(error)
            } finally {
                upload = null
            }
        }

        suspend fun cancel() {
            upload?.cancel()
            discard()
            results.close()
        }

        /** Keeps little-endian 16-bit samples up to [MAX_BYTES], dropping the rest. */
        private fun append(samples: ShortArray) {
            synchronized(lock) {
                if (closed) return
                val count = minOf(samples.size, (MAX_BYTES - pcm.size()) / 2)
                if (count <= 0) return
                val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                bytes.asShortBuffer().put(samples, 0, count)
                pcm.write(bytes.array())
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
private data class SttResponse(val text: String)

private val sttJson = Json { ignoreUnknownKeys = true }

private val parlaHTTPClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
}

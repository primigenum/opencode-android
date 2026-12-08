package ai.opencode.feature.composer

import ai.opencode.core.testing.TestIsolationRule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

/**
 * The Parla half of dictation: the WAV a press uploads, how the server's answers become the
 * transcript, and the warmed model following the configured server.
 */
class ParlaDictationTests {
    @get:Rule
    val isolation = TestIsolationRule()

    @Test
    fun dictationLanguageFollowsTheDeviceSpanishOrItalian() {
        assertEquals("es", dictationLanguage(Locale.forLanguageTag("es-MX")))
        assertEquals("it", dictationLanguage(Locale.forLanguageTag("it-IT")))
        assertEquals("auto", dictationLanguage(Locale.forLanguageTag("en-US")))
        assertEquals("es", dictationLanguage(Locale.forLanguageTag("es")))
    }

    @Test
    fun wavHeaderEncodes16kHzMonoPcm16() {
        val pcm = ByteArray(640) { it.toByte() }
        val wav = encodePcm16MonoWav(pcm)
        assertEquals(44 + pcm.size, wav.size)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + pcm.size, header.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(16, header.getInt(16))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(16_000, header.getInt(24))
        assertEquals(32_000, header.getInt(28))
        assertEquals(2, header.getShort(32).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(pcm.size, header.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun parlaModelUploadsWavAndEmitsFinalTextOnFinish() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"text":"hola mundo","engine":"whisper-server","ms":120,"durationS":1.0,"language":"auto"}"""),
        )
        server.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client)
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600) { it.toShort() }, format))
            input.end()
            model.finish()

            assertEquals(DictationResult("hola mundo", isFinal = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)

            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals("/api/stt", request.path)
            assertTrue(request.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
            assertEquals("gzip", request.getHeader("Content-Encoding"))
            val uploaded = request.body.readByteArray()
            assertEquals(uploaded.size.toString(), request.getHeader("Content-Length"))
            val body = gunzip(uploaded)
            val text = body.toString(Charsets.ISO_8859_1)
            assertTrue(text.contains("name=\"file\"; filename=\"audio.wav\""))
            assertTrue(text.contains("audio/wav"))
            assertTrue(text.contains("name=\"language\""))
            assertTrue(text.contains("\r\n\r\nauto\r\n"))
            val riff = text.indexOf("RIFF")
            assertTrue("the upload carries a WAV", riff >= 0)
            val wav = encodePcm16MonoWav(pcm(1_600) { it.toShort() })
            assertArrayEquals(wav, body.copyOfRange(riff, riff + wav.size))
        } finally {
            server.close()
        }
    }

    @Test
    fun parlaClientSendsAShortUploadUncompressed() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"text":"uno","engine":"whisper-server","ms":5,"durationS":0.2,"language":"auto"}"""),
        )
        server.start()
        try {
            val client = ParlaSttClient(baseURL = server.url("/").toString(), language = "auto")
            val wav = encodePcm16MonoWav(ByteArray(256) { it.toByte() })
            assertEquals("uno", client.transcribe(wav))

            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertNull(request.getHeader("Content-Encoding"))
            val body = request.body.readByteArray()
            val riff = body.toString(Charsets.ISO_8859_1).indexOf("RIFF")
            assertTrue("the upload carries a WAV", riff >= 0)
            assertArrayEquals(wav, body.copyOfRange(riff, riff + wav.size))
        } finally {
            server.close()
        }
    }

    @Test
    fun parlaModelTreats422NoSpeechAsSilence() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":{"code":"NO_SPEECH"}}"""))
        server.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client)
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600), format))
            input.end()
            model.finish()

            val end = stream.receiveCatching()
            assertTrue(end.isClosed)
            assertNull(end.exceptionOrNull())
            assertEquals(1, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun parlaModelCancelDiscardsTheBufferWithoutUploading() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client)
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600), format))
            model.cancel()
            model.finish()

            assertEquals(0, server.requestCount)
            assertTrue(stream.receiveCatching().isClosed)
        } finally {
            server.close()
        }
    }

    @Test
    fun parlaClientRejectsCleartextHTTPToAPublicHost() {
        try {
            ParlaSttClient(baseURL = "http://example.com/parla")
            fail("A public host over cleartext must be refused")
        } catch (_: DictationError.AudioFormatUnavailable) {
        }
        ParlaSttClient(baseURL = "http://100.64.0.1:8096")
        ParlaSttClient(baseURL = "https://fedora.tail53af1a.ts.net/parla")
    }

    @Test
    fun liveDictationInvalidatesTheWarmedModelWhenTheServerURLChanges() = runBlocking {
        val loads = AtomicInteger()
        val started = mutableListOf<Int>()
        val urls = MutableStateFlow("")
        val dictation = LiveDictation(engine(loads, started), serverURLs = urls)
        delay(100)
        dictation.prepare()
        assertEquals(1, loads.get())

        urls.value = "http://100.64.0.1:8096"
        var attempts = 0
        while (loads.get() < 2 && attempts++ < 500) {
            dictation.prepare()
            delay(2)
        }
        assertEquals(2, loads.get())

        val press = dictation.begin()
        dictation.start(press)
        attempts = 0
        while (synchronized(started) { started.isEmpty() } && attempts++ < 500) delay(2)
        assertEquals(listOf(2), synchronized(started) { started.toList() })
        dictation.cancel(press)
    }

    private fun pcm(samples: Int, sample: (Int) -> Short): ByteArray {
        val bytes = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asShortBuffer().put(ShortArray(samples, sample))
        return bytes.array()
    }

    private fun gunzip(bytes: ByteArray): ByteArray =
        GZIPInputStream(bytes.inputStream()).use { it.readBytes() }

    private fun engine(loads: AtomicInteger, started: MutableList<Int>) = DictationEngine(
        isPermissionGranted = { true },
        requestPermission = { true },
        claimSession = { 1 },
        sessionOwner = { 1 },
        startCapture = { _, _ -> DictationCapture(DictationAudioFormat(sampleRate = 16_000, channelCount = 1)) {} },
        releaseSession = { _, _ -> },
        loadModel = {
            val id = loads.incrementAndGet()
            val results = Channel<DictationResult>(Channel.UNLIMITED)
            DictationModel(
                start = { _, _ ->
                    synchronized(started) { started += id }
                    results
                },
                finish = { results.close() },
                cancel = { results.close() },
            )
        },
    )
}

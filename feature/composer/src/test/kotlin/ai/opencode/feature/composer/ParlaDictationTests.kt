package ai.opencode.feature.composer

import ai.opencode.core.testing.TestIsolationRule
import android.media.AudioRecord
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Parla half of dictation: the WAV a press uploads, how the server's answers become the
 * transcript, and the warmed model following the configured server.
 */
class ParlaDictationTests {
    @get:Rule
    val isolation = TestIsolationRule()

    @get:Rule
    val temp = TemporaryFolder()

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
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.enqueueJson("""{"text":"hola mundo","engine":"whisper-server","ms":120,"durationS":1.0,"language":"auto"}""")
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client, dir)
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600) { it.toShort() }, format))
            input.end()
            model.finish()

            assertEquals(DictationResult("hola mundo", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)

            val request = router.server.takeRequestTo("/api/stt")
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
            assertTrue("the temp WAV is deleted after finish", wavs(dir).isEmpty())
        } finally {
            router.server.close()
        }
    }

    /**
     * A press stopped while its capture thread still waits for the mic: the only
     * (partial) block is released during the stop and must reach the uploaded WAV
     * before LiveDictation ends the input, never closing as DictationNoSpeech.
     */
    @Test
    fun aTailBlockArrivingDuringStopIsUploadedAndNotDroppedByInputEnd() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.enqueueJson(
            """{"text":"cola completa","engine":"whisper-server","ms":120,"durationS":1.0,"language":"auto"}""",
        )
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val dir = cacheDir()
            val tail = ShortArray(800) { 4_000.toShort() }
            val recorder = TailRecorder(tail)
            val connected = CountDownLatch(1)
            val stopWaiting = CountDownLatch(1)
            val model = ParlaDictationModel(
                ParlaSttClient(baseURL = router.server.url("/").toString(), language = "auto"),
                dir,
            )
            val engine = DictationEngine(
                isPermissionGranted = { true },
                requestPermission = { true },
                claimSession = { 1 },
                sessionOwner = { 1 },
                startCapture = { input, _ ->
                    val running = LiveCapture.Running(recorder, onStop = {}, removeObservers = { stopWaiting.countDown() })
                    running.startReading(
                        frames = 1024,
                        format = format,
                        input = input,
                        onDead = {},
                        onFailed = {},
                    )
                    DictationCapture(format = format, stop = running::stop)
                },
                releaseSession = { _, _ -> },
                loadModel = {
                    object : DictationModel(
                        start = { input, fmt -> model.start(input, fmt).also { connected.countDown() } },
                        finish = { model.finish() },
                        cancel = { model.cancel() },
                        finishTimeout = model.finishTimeout,
                    ) {
                        override fun finishBudget(): Duration = model.finishBudget()
                    }
                },
            )
            val dictation = LiveDictation(engine)
            val press = dictation.begin()
            val stream = dictation.start(press)
            assertTrue("capture never blocked in its first read", recorder.inRead.await(5, TimeUnit.SECONDS))
            assertTrue("the model never connected the input", connected.await(5, TimeUnit.SECONDS))
            val stopping = launch(Dispatchers.Default) { dictation.stop(press) }
            assertTrue("stop never reached the drain wait", stopWaiting.await(5, TimeUnit.SECONDS))
            recorder.releaseRead.countDown()
            stopping.join()
            assertEquals("cola completa", stream.receive())
            assertTrue(stream.receiveCatching().isClosed)

            val request = router.server.takeRequestTo("/api/stt")
            assertWav(wavFrom(request), pcm(tail.size) { tail[it] })
            assertTrue("the temp WAV is deleted after finish", wavs(dir).isEmpty())
        } finally {
            router.server.close()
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
    fun parlaModelClosesWithNoSpeechOn422() = runBlocking {
        val router = PartialServer()
        router.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":{"code":"NO_SPEECH"}}"""))
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600), format))
            input.end()
            model.finish()

            val end = stream.receiveCatching()
            assertTrue(end.exceptionOrNull() is DictationNoSpeech)
            assertEquals(listOf("/api/stt"), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelClosesWithNoSpeechOnEmptyText() = runBlocking {
        val (failure, paths) = uploadNoSpeech("""{"text":""}""")
        assertTrue("empty text is no speech", failure is DictationNoSpeech)
        assertEquals(listOf("/api/stt"), paths)
    }

    @Test
    fun parlaModelClosesWithNoSpeechOnBlankText() = runBlocking {
        val (failure, paths) = uploadNoSpeech("""{"text":"   "}""")
        assertTrue("blank text is no speech", failure is DictationNoSpeech)
        assertEquals(listOf("/api/stt"), paths)
    }

    @Test
    fun parlaModelClosesWithNoSpeechOnEmptyCapture() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            input.end()
            model.finish()
            assertTrue("empty capture is no speech", stream.receiveCatching().exceptionOrNull() is DictationNoSpeech)
            assertEquals("empty capture never uploads", emptyList<String>(), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaClientUsesTheDictationBudget() {
        val model = ParlaDictationModel(
            ParlaSttClient(baseURL = "https://fedora.tail53af1a.ts.net/parla"),
            cacheDir(),
        )
        assertEquals(PARLA_FINISH_TIMEOUT, model.finishTimeout)
        assertEquals(PARLA_FINISH_TIMEOUT, model.finishBudget())
        assertEquals(15.seconds, PARLA_FINISH_TIMEOUT)
        assertEquals(10.seconds, PARLA_FLUSH_TIMEOUT)
        assertEquals(15_000, parlaHTTPClient.readTimeoutMillis)
        assertEquals(15_000, parlaHTTPClient.callTimeoutMillis)
        assertEquals(5_000, parlaHTTPClient.connectTimeoutMillis)
        assertTrue(!parlaHTTPClient.followRedirects)
        assertTrue(!parlaHTTPClient.followSslRedirects)
        assertEquals(0, parlaPartialsHTTPClient.readTimeoutMillis)
        assertEquals(0, parlaPartialsHTTPClient.callTimeoutMillis)
        assertEquals(5_000, parlaPartialsHTTPClient.connectTimeoutMillis)
        assertTrue(!parlaPartialsHTTPClient.followRedirects)
    }

    @Test
    fun parlaModelCancelDiscardsTheBufferWithoutUploadingOrStoppingTheSocket() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client, dir)
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600), format))
            assertNotNull("the partial socket opened", socket.opened.poll(5, TimeUnit.SECONDS))
            assertEquals("recording writes a temp WAV", 1, wavs(dir).size)
            model.cancel()
            model.finish()

            assertEquals(emptyList<String>(), router.apiPaths.toList())
            val end = stream.receiveCatching()
            assertTrue(end.isClosed)
            assertNull(end.exceptionOrNull())
            assertTrue("cancel deletes the temp WAV", wavs(dir).isEmpty())
            assertTrue("cancel must close the socket", socket.closed.await(5, TimeUnit.SECONDS))
            val messages = drain(socket)
            assertTrue("cancel must not ask the server to finalize", messages.none { it == """{"type":"stop"}""" })
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelCancelAfterInputDiscardDeletesTheTempWavAndRememberedPath() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client, dir)
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600), format))
            assertNotNull("the partial socket opened", socket.opened.poll(5, TimeUnit.SECONDS))
            val live = wavs(dir).single()
            assertTrue("the live WAV is registered", live.absolutePath in ParlaDictationModel.activeRecordingPaths())

            // LiveDictation.discard() calls input.discard() before model.cancel(): the sink finishes
            // first, then the cancel must still throw the already finalized WAV away.
            input.discard()
            assertTrue("input.discard() finalizes the WAV for a finish", live.exists())
            model.cancel()

            assertTrue("cancel deletes the WAV even after the input finished", wavs(dir).isEmpty())
            assertTrue("nothing is left in the cache dir", dir.listFiles().orEmpty().isEmpty())
            assertFalse(
                "the cancelled WAV is not kept as an active recording",
                live.absolutePath in ParlaDictationModel.activeRecordingPaths(),
            )
            val end = stream.receiveCatching()
            assertTrue(end.isClosed)
            assertNull(end.exceptionOrNull())
            assertTrue("cancel must close the socket", socket.closed.await(5, TimeUnit.SECONDS))
            assertTrue("cancel must not ask the server to finalize", drain(socket).none { it == """{"type":"stop"}""" })
            assertEquals(emptyList<String>(), router.apiPaths.toList())

            // The sweep still collects real orphans once the cancelled path is no longer remembered.
            val orphan = File(dir, "dictation-orphan.wav").apply { writeBytes(ByteArray(44)) }
            ParlaDictationModel(client, dir)
            assertFalse("a new model sweeps real orphans", orphan.exists())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaPartialsURLFollowsTheDictationBase() {
        assertEquals(
            "http://100.64.0.1:8096/ws/dictation",
            ParlaSttClient(baseURL = "http://100.64.0.1:8096").partialsURL.toString(),
        )
        assertEquals(
            "https://fedora.tail53af1a.ts.net/parla/ws/dictation",
            ParlaSttClient(baseURL = "https://fedora.tail53af1a.ts.net/parla/").partialsURL.toString(),
        )
        assertEquals("es", ParlaSttClient(baseURL = "http://100.64.0.1:8096", language = "es").language)
    }

    @Test
    fun parlaPartialsStreamPcmAndTheLastPartialIsTheFinalTranscript() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"hola, mundo final."}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            val samples = speech(80)
            input.append(DictationBuffer(samples, format))
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
            val frame = socket.awaitMessage() as ByteString
            assertArrayEquals(pcm(samples.size) { samples[it] }, frame.toByteArray())

            ws.send("""{"type":"started","language":"es"}""")
            ws.send("""{"type":"partial","text":"hola","seq":1,"ms":12}""")
            assertEquals(DictationResult("hola", isFinal = false, cumulative = true), stream.receive())
            ws.send("""{"type":"partial","text":"hola, mundo","seq":2,"ms":20}""")
            assertEquals(DictationResult("hola, mundo", isFinal = false, cumulative = true), stream.receive())

            input.end()
            socket.endpointFinal = "hola, mundo"
            model.finish()
            assertEquals(DictationResult("hola, mundo", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            assertEquals("""{"type":"stop"}""", socket.awaitMessage())
            assertTrue(socket.closed.await(5, TimeUnit.SECONDS))
            assertEquals(emptyList<String>(), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaPartialsUseTheSameBasePrefixAsTheUpload() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"ciao"}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/parla").toString(), language = "it")
            // No final is answered: the flush wait is shortened so the WAV fallback runs promptly.
            val model = ParlaDictationModel(client, cacheDir(), flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"it"}""", socket.awaitMessage())
            input.append(DictationBuffer(speech(160), format))
            val frame = socket.awaitMessage() as ByteString
            assertEquals(320, frame.toByteArray().size)
            input.end()
            model.finish()

            assertEquals(DictationResult("ciao", isFinal = true, cumulative = true), stream.receive())
            assertEquals(listOf("/parla/ws/dictation"), router.wsPaths.toList())
            assertEquals(listOf("/parla/api/stt"), router.apiPaths.toList())
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            assertEquals("""{"type":"stop"}""", socket.awaitMessage())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaPartialsQueueAudioSentBeforeTheSocketOpens() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.start()
        try {
            val results = Channel<DictationResult>(Channel.BUFFERED)
            val partials = ParlaPartials(router.server.url("/ws/dictation"), "auto", results)
            val queued = byteArrayOf(1, 2, 3, 4)
            partials.send(queued)
            partials.start()
            socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"auto"}""", socket.awaitMessage())
            val frame = socket.awaitMessage() as ByteString
            assertArrayEquals(queued, frame.toByteArray())
            partials.stop()
            results.close()
            assertTrue("stop must close the socket", socket.closed.await(5, TimeUnit.SECONDS))
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaPartialsIgnoreInvalidEmptyAndStaleFrames() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.start()
        try {
            val results = Channel<DictationResult>(Channel.BUFFERED)
            val partials = ParlaPartials(router.server.url("/ws/dictation"), "auto", results)
            partials.start()
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"auto"}""", socket.awaitMessage())

            ws.send("""{"type":"started","language":"auto"}""")
            ws.send("""{"type":"error","code":"BAD","message":"x"}""")
            ws.send("""{"type":"partial","text":"   ","seq":1,"ms":1}""")
            ws.send("""{"type":"partial","text":"","seq":1,"ms":1}""")
            ws.send("not json")
            ws.send("""{"type":"partial","text":"viejo","seq":0,"ms":1}""")
            assertNull(withTimeoutOrNull(200) { results.receive() })

            ws.send("""{"type":"partial","text":"hola","seq":1,"ms":1}""")
            assertEquals(DictationResult("hola", isFinal = false, cumulative = true), results.receive())
            ws.send("""{"type":"partial","text":"repetido","seq":1,"ms":1}""")
            assertNull(withTimeoutOrNull(200) { results.receive() })
            ws.send("""{"type":"partial","text":"hola mundo","seq":2,"ms":1}""")
            assertEquals(DictationResult("hola mundo", isFinal = false, cumulative = true), results.receive())

            partials.cancel()
            results.close()
            assertTrue("cancel must close the socket", socket.closed.await(5, TimeUnit.SECONDS))
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelKeepsFinalUploadWhenThePartialsSocketFails() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.enqueueJson("""{"text":"solo final"}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600), format))
            input.end()
            model.finish()

            assertEquals(DictationResult("solo final", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals(listOf("/api/stt"), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun dictationVadEndpointsAfterSpeechAndHangoverThenStaysQuiet() {
        val vad = DictationVad(hangoverMs = 200)
        val silent = silence(800)
        val voice = speech(800)
        repeat(6) { assertFalse(vad.accept(silent)) }
        assertFalse("speech onset doesn't close the segment", vad.accept(voice))
        assertTrue(DictationVad.rms(voice) >= DictationVad.SPEECH_RMS)
        assertTrue(DictationVad.rms(silent) < DictationVad.SPEECH_RMS)
        repeat(3) { assertFalse(vad.accept(silent)) }
        assertTrue(vad.accept(silent))
        repeat(4) { assertFalse(vad.accept(silent)) }
        assertFalse(vad.accept(voice))
        repeat(3) { assertFalse(vad.accept(silent)) }
        assertTrue(vad.accept(silent))
    }

    @Test
    fun dictationVadRecognisesQuietSpeechNearMinus45Dbfs() {
        val voice = quietSpeech(800)
        val rms = DictationVad.rms(voice)
        assertTrue("quiet voice RMS $rms", rms in 0.005..0.006)
        assertTrue(rms >= DictationVad.SPEECH_RMS)
        val vad = DictationVad(hangoverMs = 200)
        assertFalse(vad.accept(voice))
        repeat(3) { assertFalse(vad.accept(silence(800))) }
        assertTrue(vad.accept(silence(800)))
    }

    @Test
    fun parlaModelStreamsEveryChunkAndEndpointsOnSilence() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"hola"}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())

            val silent = silence(1_600)
            input.append(DictationBuffer(silent, format))
            assertArrayEquals(pcm(silent.size) { silent[it] }, (socket.awaitMessage() as ByteString).toByteArray())

            val voice = speech(1_600)
            input.append(DictationBuffer(voice, format))
            assertArrayEquals(pcm(voice.size) { voice[it] }, (socket.awaitMessage() as ByteString).toByteArray())

            val pause = silence(11_200)
            input.append(DictationBuffer(pause, format))
            assertArrayEquals(pcm(pause.size) { pause[it] }, (socket.awaitMessage() as ByteString).toByteArray())
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            input.append(DictationBuffer(pause, format))
            assertArrayEquals(pcm(pause.size) { pause[it] }, (socket.awaitMessage() as ByteString).toByteArray())
            assertNull("no endpoint without new speech", socket.messages.poll(200, TimeUnit.MILLISECONDS))

            input.end()
            socket.endpointFinal = "hola"
            model.finish()
            assertEquals(DictationResult("hola", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            assertEquals("""{"type":"stop"}""", socket.awaitMessage())
            assertTrue(socket.closed.await(5, TimeUnit.SECONDS))
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelStreamsQuietVoicePastThreeSecondsAndEndpointsOnSilence() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())

            val voice = quietSpeech(1_600)
            val voicePcm = pcm(voice.size) { voice[it] }
            var streamedBytes = 0
            repeat(40) { index ->
                input.append(DictationBuffer(voice, format))
                val frame = (socket.awaitMessage() as ByteString).toByteArray()
                assertArrayEquals("chunk $index", voicePcm, frame)
                streamedBytes += frame.size
                if (index == 29) assertEquals(3 * 16_000 * 2, streamedBytes)
                if (index == 9) ws.send("""{"type":"partial","text":"hola","seq":1,"ms":10}""")
                if (index == 34) ws.send("""{"type":"partial","text":"hola, mundo","seq":2,"ms":20}""")
            }
            assertEquals(4 * 16_000 * 2, streamedBytes)
            assertEquals(DictationResult("hola", isFinal = false, cumulative = true), stream.receive())
            assertEquals(DictationResult("hola, mundo", isFinal = false, cumulative = true), stream.receive())

            val silence = silence(1_600)
            repeat(7) {
                input.append(DictationBuffer(silence, format))
                assertArrayEquals(ByteArray(1_600 * 2), (socket.awaitMessage() as ByteString).toByteArray())
            }
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            input.append(DictationBuffer(silence, format))
            assertArrayEquals(ByteArray(1_600 * 2), (socket.awaitMessage() as ByteString).toByteArray())

            input.end()
            socket.endpointFinal = "hola, mundo"
            model.finish()
            assertEquals(DictationResult("hola, mundo", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            assertEquals("""{"type":"stop"}""", socket.awaitMessage())
            assertTrue(socket.closed.await(5, TimeUnit.SECONDS))
            assertEquals(emptyList<String>(), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelAcceptsFinalFramesAndContinuesAccumulatedAfterEndpoint() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"no debería subirse"}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())

            ws.send("""{"type":"partial","text":"hola","seq":1,"ms":10}""")
            assertEquals(DictationResult("hola", isFinal = false, cumulative = true), stream.receive())
            ws.send("""{"type":"final","text":"hola, mundo.","seq":2,"ms":20}""")
            assertEquals(DictationResult("hola, mundo.", isFinal = true, cumulative = true), stream.receive())
            ws.send("""{"type":"partial","text":"hola, mundo. y sigo","seq":3,"ms":30}""")
            assertEquals(DictationResult("hola, mundo. y sigo", isFinal = false, cumulative = true), stream.receive())
            ws.send("""{"type":"final","text":"viejo","seq":2,"ms":30}""")
            ws.send("""{"type":"partial","text":"viejo","seq":1,"ms":30}""")
            ws.send("""{"type":"final","text":"   ","seq":4,"ms":30}""")

            input.append(DictationBuffer(speech(1_600), format))
            input.end()
            socket.endpointFinal = "hola, mundo. y sigo"
            model.finish()
            assertEquals(DictationResult("hola, mundo. y sigo", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals(emptyList<String>(), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelKeepsStreamedTranscriptWithoutUploadingEvenWhenTheUploadWouldFail() = runBlocking {
        val failures = listOf(
            "server" to MockResponse().setResponseCode(500).setBody("{}"),
            "no_speech" to MockResponse().setResponseCode(422).setBody("""{"error":{"code":"NO_SPEECH"}}"""),
            "timeout" to MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE),
        )
        for ((name, failure) in failures) {
            val socket = RecordingSocketListener()
            val router = PartialServer(socket)
            router.enqueue(failure)
            router.start()
            try {
                val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
                val httpClient = if (name == "timeout") {
                    OkHttpClient.Builder()
                        .connectTimeout(1, TimeUnit.SECONDS)
                        .readTimeout(100, TimeUnit.MILLISECONDS)
                        .callTimeout(250, TimeUnit.MILLISECONDS)
                        .build()
                } else {
                    parlaHTTPClient
                }
                val client = ParlaSttClient(
                    baseURL = router.server.url("/").toString(),
                    language = "es",
                    httpClient = httpClient,
                )
                val model = ParlaDictationModel(client, cacheDir())
                val input = DictationInput()
                val stream = model.start(input, format)
                val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("$name: partial socket never opened")
                assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
                ws.send("""{"type":"partial","text":"hola mundo","seq":1,"ms":10}""")
                assertEquals(DictationResult("hola mundo", isFinal = false, cumulative = true), stream.receive())
                ws.send("""{"type":"final","text":"hola mundo entero","seq":2,"ms":20}""")
                assertEquals(DictationResult("hola mundo entero", isFinal = true, cumulative = true), stream.receive())

                input.append(DictationBuffer(speech(1_600), format))
                input.end()
                socket.endpointFinal = "hola mundo entero"
                model.finish()
                assertEquals(name, DictationResult("hola mundo entero", isFinal = true, cumulative = true), stream.receive())
                val end = stream.receiveCatching()
                assertTrue("$name: the stream ends cleanly", end.isClosed)
                assertNull("$name: no error after streamed words", end.exceptionOrNull())
                assertEquals("$name: no upload", emptyList<String>(), router.apiPaths.toList())
            } finally {
                router.server.close()
            }
        }
    }

    @Test
    fun parlaModelKeepsUploadFailureWithoutStreamedText() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            // No final is answered: the flush wait is shortened so the upload failure surfaces promptly.
            val model = ParlaDictationModel(client, dir, flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
            input.append(DictationBuffer(speech(1_600), format))
            input.end()
            model.finish()
            val failure = stream.receiveCatching().exceptionOrNull()
            assertTrue("$failure", failure is DictationError.ServerError && failure.code == 500)
            // One retry after the server error, and still no streamed words to keep.
            assertEquals(listOf("/api/stt", "/api/stt"), router.apiPaths.toList())
            assertTrue("a failed upload leaves no temp WAV behind", wavs(dir).isEmpty())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelUploadsSegmentedWavsWhenThePartialsSocketDropsMidLongDictation() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"primera parte"}""")
        router.enqueueJson("""{"text":"segunda parte"}""")
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            // Even if the close races finish, the short flush wait bounds the path to the fallback.
            val model = ParlaDictationModel(client, dir, flushTimeout = 300.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())

            val chunk = speech(16_000)
            val chunkPcm = pcm(chunk.size) { chunk[it] }
            val chunks = 32
            val recorded = ByteArray(chunks * chunkPcm.size)
            // A long press: 32 s of speech, streamed through the socket until it drops at 12 s.
            repeat(12) { index ->
                input.append(DictationBuffer(chunk, format))
                val frame = (socket.awaitMessage() as ByteString).toByteArray()
                assertArrayEquals("streamed chunk $index", chunkPcm, frame)
                System.arraycopy(frame, 0, recorded, index * chunkPcm.size, frame.size)
            }
            ws.send("""{"type":"partial","text":"primera parte","seq":1,"ms":10}""")
            assertEquals(DictationResult("primera parte", isFinal = false, cumulative = true), stream.receive())

            ws.close(1001, "drop")
            assertTrue("server side of the socket closes", socket.closed.await(5, TimeUnit.SECONDS))
            repeat(chunks - 12) { index ->
                input.append(DictationBuffer(chunk, format))
                System.arraycopy(chunkPcm, 0, recorded, (12 + index) * chunkPcm.size, chunkPcm.size)
            }
            input.end()
            model.finish()

            assertEquals(
                "the whole recording transcribes through /api/stt in 25 s segments",
                DictationResult("primera parte segunda parte", isFinal = true, cumulative = true),
                stream.receive(),
            )
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals(listOf("/api/stt", "/api/stt"), router.apiPaths.toList())
            val first = wavFrom(router.server.takeRequestTo("/api/stt"))
            val second = wavFrom(router.server.takeRequestTo("/api/stt"))
            assertEquals(44 + 800_000, first.size)
            assertEquals(44 + 224_000, second.size)
            assertWav(first, recorded.copyOfRange(0, 800_000))
            assertWav(second, recorded.copyOfRange(800_000, recorded.size))
            assertEquals(32 * 16_000 * 2, recorded.size)
            assertTrue("the temp WAV is deleted after finish", wavs(dir).isEmpty())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelUsesNewFinalAfterEndpointWithoutUploadingWav() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"no debería subirse"}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
            val voice = speech(1_600)
            input.append(DictationBuffer(voice, format))
            assertArrayEquals(pcm(voice.size) { voice[it] }, (socket.awaitMessage() as ByteString).toByteArray())
            ws.send("""{"type":"partial","text":"hola","seq":1,"ms":10}""")
            assertEquals(DictationResult("hola", isFinal = false, cumulative = true), stream.receive())

            // Empty and stale/duplicate finals are ignored before the endpoint's own final arrives.
            socket.onEndpoint = { webSocket ->
                socket.sendFinal(webSocket, "   ", seq = 4)
                socket.sendFinal(webSocket, "viejo", seq = 1)
            }
            socket.endpointFinal = "hola, mundo"
            input.end()
            model.finish()

            assertEquals(DictationResult("hola, mundo", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            assertEquals("""{"type":"stop"}""", socket.awaitMessage())
            assertTrue(socket.closed.await(5, TimeUnit.SECONDS))
            assertEquals(emptyList<String>(), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelUploadsSegmentedWavWhenTheEndpointFinalTimesOut() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"hola completo"}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir(), flushTimeout = 250.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
            val voice = speech(1_600)
            input.append(DictationBuffer(voice, format))
            assertArrayEquals(pcm(voice.size) { voice[it] }, (socket.awaitMessage() as ByteString).toByteArray())
            ws.send("""{"type":"partial","text":"hola","seq":1,"ms":10}""")
            assertEquals(DictationResult("hola", isFinal = false, cumulative = true), stream.receive())

            val startedAt = System.nanoTime()
            input.end()
            model.finish()
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("finish must not hang without a final frame: ${elapsedMs}ms", elapsedMs < 3_000)

            // The upload's text replaces the recording; it is never appended to the streamed words.
            assertEquals(DictationResult("hola completo", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            assertEquals("""{"type":"stop"}""", socket.awaitMessage())
            assertEquals(listOf("/api/stt"), router.apiPaths.toList())
            val request = router.server.takeRequestTo("/api/stt")
            val body = gunzip(request.body.readByteArray())
            val text = body.toString(Charsets.ISO_8859_1)
            val riff = text.indexOf("RIFF")
            assertTrue("the upload carries a WAV", riff >= 0)
            val wav = encodePcm16MonoWav(pcm(voice.size) { voice[it] })
            assertArrayEquals(wav, body.copyOfRange(riff, riff + wav.size))
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelFallsBackToStreamedTextWhenTheFallbackUploadFails() = runBlocking {
        val failures = listOf(
            Triple("server", MockResponse().setResponseCode(500).setBody("{}"), 2),
            Triple("no_speech", MockResponse().setResponseCode(422).setBody("""{"error":{"code":"NO_SPEECH"}}"""), 1),
            Triple("timeout", MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE), 2),
        )
        for ((name, failure, attempts) in failures) {
            val socket = RecordingSocketListener()
            val router = PartialServer(socket)
            router.enqueue(failure)
            router.start()
            try {
                val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
                val httpClient = if (name == "timeout") {
                    OkHttpClient.Builder()
                        .connectTimeout(1, TimeUnit.SECONDS)
                        .readTimeout(100, TimeUnit.MILLISECONDS)
                        .callTimeout(250, TimeUnit.MILLISECONDS)
                        .build()
                } else {
                    parlaHTTPClient
                }
                val client = ParlaSttClient(
                    baseURL = router.server.url("/").toString(),
                    language = "es",
                    httpClient = httpClient,
                )
                val model = ParlaDictationModel(client, cacheDir(), flushTimeout = 200.milliseconds)
                val input = DictationInput()
                val stream = model.start(input, format)
                val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("$name: partial socket never opened")
                assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
                ws.send("""{"type":"partial","text":"hola","seq":1,"ms":10}""")
                assertEquals(DictationResult("hola", isFinal = false, cumulative = true), stream.receive())
                input.append(DictationBuffer(speech(1_600), format))
                input.end()
                model.finish()

                assertEquals(name, DictationResult("hola", isFinal = true, cumulative = true), stream.receive())
                val end = stream.receiveCatching()
                assertTrue("$name: the stream ends cleanly", end.isClosed)
                assertNull("$name: no error hides the streamed words", end.exceptionOrNull())
                // A server error or timeout retries once; a 422 no-speech is a final answer.
                assertEquals("$name: the fallback upload was attempted", List(attempts) { "/api/stt" }, router.apiPaths.toList())
            } finally {
                router.server.close()
            }
        }
    }

    @Test
    fun parlaModelCancelDuringTheFinalFlushUploadsNothing() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"no debería subirse"}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir(), flushTimeout = 5.seconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
            input.append(DictationBuffer(speech(1_600), format))
            socket.awaitMessage()

            input.end()
            val finishing = launch(Dispatchers.Default) { model.finish() }
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            model.cancel()
            finishing.join()

            assertTrue(stream.receiveCatching().isClosed)
            assertEquals("cancel must not upload the WAV", emptyList<String>(), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaFinishBudgetScalesWithTheAudioLength() {
        assertEquals(15.seconds, parlaFinishBudget(0))
        assertEquals(15.seconds, parlaFinishBudget(-1))
        assertEquals(25.seconds, parlaFinishBudget(1))
        assertEquals(25.seconds, parlaFinishBudget(32L * 16_000 * 2))
        assertEquals(25.seconds, parlaFinishBudget(60L * 16_000 * 2))
        assertEquals(35.seconds, parlaFinishBudget(60L * 16_000 * 2 + 2))
        assertEquals(615.seconds, parlaFinishBudget(PARLA_MAX_PCM_BYTES))
        assertEquals(15.minutes, parlaFinishBudget(Long.MAX_VALUE))
        assertEquals("60 minutes of 16 kHz mono PCM16", 115_200_000L, PARLA_MAX_PCM_BYTES)
        assertEquals("25 s of PCM per STT segment", 800_000, PARLA_STT_SEGMENT_BYTES)
    }

    @Test
    fun parlaModelScalesItsFinishBudgetWithTheRecordedAudio() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir(), flushTimeout = 200.milliseconds)
            assertEquals(15.seconds, model.finishBudget())
            val input = DictationInput()
            model.start(input, format)
            val chunk = speech(16_000)
            repeat(32) { input.append(DictationBuffer(chunk, format)) }
            assertEquals(25.seconds, model.finishBudget())
            model.cancel()
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelWritesTheRecordingToATempWavAndDeletesItOnFinish() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, dir)
            val input = DictationInput()
            val stream = model.start(input, format)
            socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())

            val voice = speech(16_000)
            val voicePcm = pcm(voice.size) { voice[it] }
            repeat(4) {
                input.append(DictationBuffer(voice, format))
                socket.awaitMessage()
            }
            val files = wavs(dir)
            assertEquals("one temp WAV while recording", 1, files.size)
            val partial = files.single().length()
            assertTrue(
                "buffered blocks reach the file without waiting for the end: $partial",
                partial >= 44L + 2 * voicePcm.size && partial < 44L + 4 * voicePcm.size,
            )

            socket.endpointFinal = "hola"
            input.end()
            model.finish()
            assertEquals(DictationResult("hola", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals(emptyList<String>(), router.apiPaths.toList())
            assertTrue("the temp WAV is deleted after finish", wavs(dir).isEmpty())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelStopsAtTheInjectedCapKeepingTheRecordingFinalized() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val cap = 3L * 16_000 * 2
            val model = ParlaDictationModel(client, dir, maxBytes = cap)
            val input = DictationInput()
            val stream = model.start(input, format)
            socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
            socket.endpointFinal = "hasta el tope"

            val chunk = speech(16_000)
            val chunkPcm = pcm(chunk.size) { chunk[it] }
            repeat(3) { index ->
                input.append(DictationBuffer(chunk, format))
                assertArrayEquals("chunk $index", chunkPcm, (socket.awaitMessage() as ByteString).toByteArray())
            }
            // Reaching the cap commits the tail and finalizes the WAV: no silent truncation.
            assertEquals("""{"type":"endpoint"}""", socket.awaitMessage())
            assertEquals(DictationResult("hasta el tope", isFinal = true, cumulative = true), stream.receive())
            val file = wavs(dir).single()
            assertEquals(44L + cap, file.length())
            assertWav(file.readBytes(), chunkPcm + chunkPcm + chunkPcm)

            // Audio past the cap reaches neither the socket nor the WAV.
            input.append(DictationBuffer(chunk, format))
            assertNull("no audio past the cap reaches the socket", socket.messages.poll(200, TimeUnit.MILLISECONDS))
            assertEquals("the WAV stays at the cap", 44L + cap, file.length())

            input.end()
            model.finish()
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals("the confirmed final needs no upload", emptyList<String>(), router.apiPaths.toList())
            assertTrue("the temp WAV is deleted after finish", wavs(dir).isEmpty())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelKeepsRecordingPastTwoMinutesAndUploadsItSegmented() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        val segmentBytes = listOf(800_000, 800_000, 800_000, 800_000, 800_000, 160_000)
        repeat(segmentBytes.size) { router.enqueueJson("""{"text":"parte ${it + 1}"}""") }
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, dir, flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            val chunk = speech(16_000)
            val chunkPcm = pcm(chunk.size) { chunk[it] }
            // 130 s of speech: past the old 120 s cap, written in blocks and never held whole in RAM.
            repeat(130) { input.append(DictationBuffer(chunk, format)) }
            input.end()
            model.finish()

            val expected = (1..segmentBytes.size).joinToString(" ") { "parte $it" }
            assertEquals(DictationResult(expected, isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals(List(segmentBytes.size) { "/api/stt" }, router.apiPaths.toList())
            for ((index, size) in segmentBytes.withIndex()) {
                val wav = wavFrom(router.server.takeRequestTo("/api/stt"))
                assertEquals("segment $index", 44 + size, wav.size)
                for (offset in 0 until size step chunkPcm.size) {
                    assertArrayEquals(
                        "segment $index sample block at $offset",
                        chunkPcm,
                        wav.copyOfRange(44 + offset, 44 + offset + chunkPcm.size),
                    )
                }
            }
            assertTrue("the temp WAV is deleted after finish", wavs(dir).isEmpty())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelRetriesAFailedSegmentOnce() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        router.enqueueJson("""{"text":"uno"}""")
        router.enqueueJson("""{"text":"dos"}""")
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir(), flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            val chunk = speech(16_000)
            repeat(32) { input.append(DictationBuffer(chunk, format)) }
            input.end()
            model.finish()

            assertEquals(DictationResult("uno dos", isFinal = true, cumulative = true), stream.receive())
            assertTrue(stream.receiveCatching().isClosed)
            assertEquals(listOf("/api/stt", "/api/stt", "/api/stt"), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelKeepsTheStreamedTextWhenASegmentFailsAfterRetry() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.enqueueJson("""{"text":"uno"}""")
        router.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        router.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, cacheDir(), flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
            ws.send("""{"type":"partial","text":"streamed","seq":1,"ms":10}""")
            assertEquals(DictationResult("streamed", isFinal = false, cumulative = true), stream.receive())
            val chunk = speech(16_000)
            repeat(32) { input.append(DictationBuffer(chunk, format)) }
            input.end()
            model.finish()

            // The first segment's words are dropped: a partial join would be inconsistent.
            assertEquals(DictationResult("streamed", isFinal = true, cumulative = true), stream.receive())
            val end = stream.receiveCatching()
            assertTrue(end.isClosed)
            assertNull(end.exceptionOrNull())
            assertEquals(listOf("/api/stt", "/api/stt", "/api/stt"), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelCancelDuringTheSegmentedFallbackUploadsNothingElse() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, dir, flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            val chunk = speech(16_000)
            repeat(32) { input.append(DictationBuffer(chunk, format)) }
            input.end()
            val finishing = launch(Dispatchers.Default) { model.finish() }
            router.server.takeRequestTo("/api/stt")
            model.cancel()
            finishing.join()

            val end = stream.receiveCatching()
            assertTrue(end.isClosed)
            assertNull(end.exceptionOrNull())
            assertEquals("no retry or next segment after cancel", listOf("/api/stt"), router.apiPaths.toList())
            assertTrue("the temp WAV is deleted on cancel", wavs(dir).isEmpty())
        } finally {
            router.server.close()
        }
    }

    /**
     * A delivery job still uploading keeps its WAV through another model's orphan sweep; once
     * cancelled the WAV goes, and a WAV whose process died is cleaned by the next start.
     */
    @Test
    fun parlaModelSweepKeepsTheTempWavOfAJobBeingFinalizedAndSweepsALostOne() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, dir, flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(speech(1_600), format))
            input.end()
            val finishing = launch(Dispatchers.Default) { model.finish() }
            router.server.takeRequestTo("/api/stt")
            val live = wavs(dir).single()
            assertTrue(live.absolutePath in ParlaDictationModel.activeRecordingPaths())

            ParlaDictationModel(client, dir)
            assertTrue("the live job's WAV survives another model's sweep", live.exists())

            model.cancel()
            finishing.join()
            assertTrue("cancelling closes the stream without error", stream.receiveCatching().isClosed)
            assertFalse("cancel deletes the job's WAV", live.exists())

            val lost = File(dir, "dictation-lost-job.wav").apply { writeBytes(ByteArray(44)) }
            ParlaDictationModel(client, dir)
            assertFalse("the next start sweeps a lost job's WAV", lost.exists())
            assertTrue(wavs(dir).isEmpty())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelSweepsOrphanedRecordingsButKeepsLiveOnes() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val orphan = File(dir, "dictation-orphan.wav").apply { writeBytes(ByteArray(44)) }
            val other = File(dir, "other.wav").apply { writeBytes(ByteArray(8)) }
            val model = ParlaDictationModel(client, dir, flushTimeout = 200.milliseconds)
            assertFalse("orphaned dictation WAVs are swept on creation", orphan.exists())
            assertTrue("unrelated files stay", other.exists())

            val input = DictationInput()
            model.start(input, format)
            input.append(DictationBuffer(speech(1_600), format))
            val live = wavs(dir).single()
            // A second model in the same cache dir must not sweep a live recording's WAV.
            ParlaDictationModel(client, dir)
            assertTrue("the live recording's WAV survives another model", live.exists())
            model.cancel()
            assertFalse("cancel deletes the live recording", live.exists())
            assertTrue("unrelated files stay", other.exists())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelRegistersTheTempWavBeforeCreatingItSoASweepSkipsIt() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.enqueueJson("""{"text":"hola","engine":"whisper-server","ms":50,"durationS":0.1,"language":"es"}""")
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            var survived: Boolean? = null
            val model = ParlaDictationModel(
                client,
                dir,
                flushTimeout = 200.milliseconds,
                openOutput = { target ->
                    val stream = FileOutputStream(target)
                    // A second model sweeps the same cache dir right as this file is being opened.
                    ParlaDictationModel(client, dir)
                    survived = target.exists()
                    BufferedOutputStream(stream, 64 * 1024)
                },
            )
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(speech(1_600), format))
            val live = wavs(dir).single()
            assertEquals("a sweep during the open must keep the new recording", true, survived)
            assertTrue("the live WAV survives the sweep", live.exists())
            assertTrue(live.absolutePath in ParlaDictationModel.activeRecordingPaths())
            input.end()
            model.finish()

            assertEquals(DictationResult("hola", isFinal = true, cumulative = true), stream.receive())
            assertTrue("finish deletes the temp WAV", wavs(dir).isEmpty())
            assertFalse(live.absolutePath in ParlaDictationModel.activeRecordingPaths())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelFailsCleanlyWhenTheCacheDirectoryIsUnusable() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.start()
        try {
            val notADirectory = temp.newFile("cache-file")
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, notADirectory, flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(speech(1_600), format))
            input.end()
            model.finish()

            val failure = stream.receiveCatching().exceptionOrNull()
            assertTrue("a recording that can't be saved fails explicitly: $failure", failure is DictationError.CaptureFailed)
            assertEquals("no upload without a recording", emptyList<String>(), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelKeepsTheStreamedTextWhenTheRecordingCannotBeSaved() = runBlocking {
        val socket = RecordingSocketListener()
        val router = PartialServer(socket)
        router.start()
        try {
            val notADirectory = temp.newFile("cache-file")
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(client, notADirectory, flushTimeout = 200.milliseconds)
            val input = DictationInput()
            val stream = model.start(input, format)
            val ws = socket.opened.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("partial socket never opened")
            assertEquals("""{"type":"start","language":"es"}""", socket.awaitMessage())
            ws.send("""{"type":"partial","text":"hola","seq":1,"ms":10}""")
            assertEquals(DictationResult("hola", isFinal = false, cumulative = true), stream.receive())
            input.append(DictationBuffer(speech(1_600), format))
            input.end()
            model.finish()

            assertEquals(DictationResult("hola", isFinal = true, cumulative = true), stream.receive())
            val end = stream.receiveCatching()
            assertTrue(end.isClosed)
            assertNull(end.exceptionOrNull())
            assertEquals(emptyList<String>(), router.apiPaths.toList())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaModelHandlesADiskWriteFailureWithoutCrashing() = runBlocking {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.start()
        try {
            val dir = cacheDir()
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "es")
            val model = ParlaDictationModel(
                client,
                dir,
                flushTimeout = 200.milliseconds,
                openOutput = { target ->
                    object : FileOutputStream(target) {
                        private var writes = 0
                        override fun write(buffer: ByteArray) {
                            // The header lands; the first PCM block hits a full disk.
                            if (++writes > 1) throw IOException("No space left on device")
                            super.write(buffer)
                        }
                    }
                },
            )
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(speech(1_600), format))
            input.end()
            model.finish()

            val failure = stream.receiveCatching().exceptionOrNull()
            assertTrue("a full disk fails explicitly: $failure", failure is DictationError.CaptureFailed)
            assertEquals(emptyList<String>(), router.apiPaths.toList())
            assertTrue("the failed recording is deleted", dir.listFiles().orEmpty().isEmpty())
        } finally {
            router.server.close()
        }
    }

    @Test
    fun parlaClientRejectsInvalidServerURLs() {
        val invalid = listOf(
            "",
            "   ",
            "not a url",
            "ftp://100.64.0.1:8096",
            "http://example.com/parla",
            "http://user:pass@100.64.0.1:8096",
            "http://100.64.0.1:8096?token=1",
            "http://100.64.0.1:8096/#section",
            "http://100.64.0.1:99999",
        )
        for (url in invalid) {
            try {
                ParlaSttClient(baseURL = url)
                fail("Expected InvalidServerURL for $url")
            } catch (_: DictationError.InvalidServerURL) {
            }
        }
        ParlaSttClient(baseURL = "http://100.64.0.1:8096")
        ParlaSttClient(baseURL = "https://fedora.tail53af1a.ts.net/parla")
        ParlaSttClient(baseURL = "  http://100.64.0.1:8096/  ")
    }

    @Test
    fun parlaClientDoesNotFollowRedirectsToAnotherServer() = runBlocking {
        val second = MockWebServer()
        second.start()
        val first = MockWebServer()
        first.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", second.url("/api/stt").toString()),
        )
        first.start()
        try {
            val client = ParlaSttClient(baseURL = first.url("/").toString(), language = "auto")
            val failure = failureOf { client.transcribe(encodePcm16MonoWav(ByteArray(256))) }
            assertTrue(failure is DictationError.ServerError)
            assertEquals(302, (failure as DictationError.ServerError).code)
            assertEquals(1, first.requestCount)
            assertEquals("redirect target must stay untouched", 0, second.requestCount)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun parlaClientMapsNetworkAndTimeoutFailures() = runBlocking {
        val closed = MockWebServer()
        closed.start()
        val url = closed.url("/").toString()
        closed.shutdown()
        val unreachable = failureOf { ParlaSttClient(baseURL = url, language = "auto").transcribe(encodePcm16MonoWav(ByteArray(256))) }
        assertTrue("connection refused is network: $unreachable", unreachable is DictationError.ServerUnreachable)

        val slow = MockWebServer()
        slow.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        slow.start()
        try {
            val shortClient = OkHttpClient.Builder()
                .connectTimeout(50, TimeUnit.MILLISECONDS)
                .readTimeout(50, TimeUnit.MILLISECONDS)
                .callTimeout(200, TimeUnit.MILLISECONDS)
                .build()
            val client = ParlaSttClient(baseURL = slow.url("/").toString(), language = "auto", httpClient = shortClient)
            val timedOut = failureOf { client.transcribe(encodePcm16MonoWav(ByteArray(256))) }
            assertTrue("timeout maps to Timeout: $timedOut", timedOut is DictationError.Timeout)
        } finally {
            slow.close()
        }

        val body = MockWebServer()
        body.enqueue(
            MockResponse().setHeader("Content-Type", "application/json").setBody("""{"text":"hola"}""")
                .setBodyDelay(300, TimeUnit.MILLISECONDS),
        )
        body.start()
        try {
            val shortClient = OkHttpClient.Builder()
                .readTimeout(50, TimeUnit.MILLISECONDS)
                .callTimeout(2_000, TimeUnit.MILLISECONDS)
                .build()
            val client = ParlaSttClient(baseURL = body.url("/").toString(), language = "auto", httpClient = shortClient)
            val timedOut = failureOf { client.transcribe(encodePcm16MonoWav(ByteArray(256))) }
            assertTrue("body read timeout maps to Timeout: $timedOut", timedOut is DictationError.Timeout)
        } finally {
            body.close()
        }
    }

    @Test
    fun parlaClientMapsHTTPAndBodyFailures() = runBlocking {
        data class Case(val response: MockResponse, val check: (Throwable?) -> Unit)
        val server = MockWebServer()
        val cases = listOf(
            Case(MockResponse().setResponseCode(500).setBody("{}")) { assertTrue(it is DictationError.ServerError && it.code == 500) },
            Case(MockResponse().setResponseCode(504).setBody("{}")) { assertTrue(it is DictationError.Timeout) },
            Case(MockResponse().setResponseCode(200).setBody("")) { assertTrue(it is DictationError.ServerError && it.code == 200) },
            Case(MockResponse().setResponseCode(200).setBody("not json")) { assertTrue(it is DictationError.ServerError && it.code == 200) },
            Case(MockResponse().setResponseCode(200).setBody("{}")) { assertTrue(it is DictationError.ServerError && it.code == 200) },
            Case(MockResponse().setResponseCode(200).setBody("""{"engine":"x"}""")) { assertTrue(it is DictationError.ServerError && it.code == 200) },
            Case(MockResponse().setResponseCode(200).setBody("""{"text":42}""")) { assertTrue(it is DictationError.ServerError && it.code == 200) },
        )
        cases.forEach { server.enqueue(it.response) }
        server.start()
        try {
            val client = ParlaSttClient(baseURL = server.url("/").toString(), language = "auto")
            for (case in cases) {
                val failure = failureOf { client.transcribe(encodePcm16MonoWav(ByteArray(256))) }
                case.check(failure)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun liveDictationInvalidatesTheWarmedModelWhenTheServerURLChanges() = runTest {
        val loads = AtomicInteger()
        val started = mutableListOf<Int>()
        val urls = MutableStateFlow("")
        val dictation = LiveDictation(engine(loads, started), StandardTestDispatcher(testScheduler), serverURLs = urls)
        // Let the URL collector read the initial value before the first prepare.
        runCurrent()
        dictation.prepare()
        assertEquals("preparing loads the current server's model once", 1, loads.get())

        urls.value = "http://100.64.0.1:8096"
        runCurrent()
        dictation.prepare()
        assertEquals("a changed server URL invalidates the warm model and loads the new one", 2, loads.get())

        val press = dictation.begin()
        dictation.start(press)
        advanceUntilIdle()
        assertEquals(listOf(2), synchronized(started) { started.toList() })
        dictation.cancel(press)
    }

    private suspend fun uploadNoSpeech(responseBody: String): Pair<Throwable?, List<String>> {
        val router = PartialServer(wsResponse = MockResponse().setResponseCode(500))
        router.enqueueJson(responseBody)
        router.start()
        try {
            val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
            val client = ParlaSttClient(baseURL = router.server.url("/").toString(), language = "auto")
            val model = ParlaDictationModel(client, cacheDir())
            val input = DictationInput()
            val stream = model.start(input, format)
            input.append(DictationBuffer(ShortArray(1_600), format))
            input.end()
            model.finish()
            return stream.receiveCatching().exceptionOrNull() to router.apiPaths.toList()
        } finally {
            router.server.close()
        }
    }

    private fun cacheDir(): File = temp.newFolder()

    private fun wavs(dir: File): List<File> =
        dir.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("dictation-") && it.name.endsWith(".wav") }

    private fun wavFrom(request: RecordedRequest): ByteArray {
        val body = gunzip(request.body.readByteArray())
        val riff = body.toString(Charsets.ISO_8859_1).indexOf("RIFF")
        assertTrue("the upload carries a WAV", riff >= 0)
        val pcmBytes = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(riff + 40)
        return body.copyOfRange(riff, riff + 44 + pcmBytes)
    }

    private fun assertWav(wav: ByteArray, expectedPcm: ByteArray) {
        assertEquals(44 + expectedPcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + expectedPcm.size, header.getInt(4))
        assertEquals(16_000, header.getInt(24))
        assertEquals(expectedPcm.size, header.getInt(40))
        assertArrayEquals(expectedPcm, wav.copyOfRange(44, wav.size))
    }

    private fun drain(socket: RecordingSocketListener): List<String> {
        val drained = mutableListOf<String>()
        while (true) {
            val message = socket.messages.poll() ?: return drained
            drained += message.toString()
        }
    }

    private fun MockWebServer.takeRequestTo(path: String): RecordedRequest {
        while (true) {
            val request = takeRequest(5, TimeUnit.SECONDS) ?: throw AssertionError("missing $path request")
            if (request.path == path) return request
        }
    }

    /** Answers the client's close frame so MockWebServer's connection queue goes idle before close. */
    private object ClosingSocketListener : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
    }

    /** A fake recorder blocked in its first read until the stop releases the clip's only block. */
    private class TailRecorder(private val tail: ShortArray) : CaptureRecorder {
        val inRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        @Volatile private var stopped = false
        private val delivered = AtomicBoolean(false)

        override fun read(buffer: ShortArray, offsetInSamples: Int, sizeInSamples: Int, readMode: Int): Int {
            if (readMode == AudioRecord.READ_NON_BLOCKING) return 0
            inRead.countDown()
            releaseRead.await(5, TimeUnit.SECONDS)
            // Stopping the recorder before the reader drains would discard the tail.
            if (stopped || !delivered.compareAndSet(false, true)) return 0
            tail.copyInto(buffer, offsetInSamples)
            return tail.size
        }

        override fun stop() {
            stopped = true
            releaseRead.countDown()
        }

        override fun release() = Unit
    }

    private class PartialServer(
        private val socketListener: WebSocketListener = ClosingSocketListener,
        private val wsResponse: MockResponse? = null,
    ) : Dispatcher() {
        val server = MockWebServer()
        val apiPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val wsPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val responses = ArrayDeque<MockResponse>()

        fun enqueue(response: MockResponse) {
            synchronized(responses) { responses.addLast(response) }
        }

        fun enqueueJson(body: String) {
            enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(body))
        }

        fun start() {
            server.dispatcher = this
            server.start()
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            if (path.endsWith("/ws/dictation")) {
                wsPaths += path
                return wsResponse ?: MockResponse().withWebSocketUpgrade(socketListener)
            }
            apiPaths += path
            return synchronized(responses) { responses.removeFirstOrNull() } ?: MockResponse().setResponseCode(500)
        }
    }

    private class RecordingSocketListener : WebSocketListener() {
        val opened = LinkedBlockingQueue<WebSocket>()
        val messages = LinkedBlockingQueue<Any>()
        val closed = CountDownLatch(1)

        /** When set, an `endpoint` from the client is answered with a final frame carrying this text. */
        @Volatile
        var endpointFinal: String? = null

        /** Extra responses to an `endpoint` frame, run before [endpointFinal]. */
        @Volatile
        var onEndpoint: ((WebSocket) -> Unit)? = null

        private val nextFinalSeq = AtomicInteger(1000)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.add(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            messages.add(text)
            if (text == """{"type":"endpoint"}""") {
                onEndpoint?.invoke(webSocket)
                endpointFinal?.let { sendFinal(webSocket, it) }
            }
        }

        fun sendFinal(webSocket: WebSocket, text: String, seq: Int = nextFinalSeq.getAndIncrement()) {
            webSocket.send("""{"type":"final","text":${JsonPrimitive(text)},"seq":$seq,"ms":5}""")
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            messages.add(bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            closed.countDown()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            closed.countDown()
        }

        fun awaitMessage(): Any =
            messages.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no WebSocket message")
    }

    private suspend fun failureOf(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (error: Throwable) {
        error
    }

    private fun pcm(samples: Int, sample: (Int) -> Short): ByteArray {
        val bytes = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asShortBuffer().put(ShortArray(samples, sample))
        return bytes.array()
    }

    private fun speech(samples: Int): ShortArray =
        ShortArray(samples) { if (it % 2 == 0) 4_000 else -4_000 }

    private fun quietSpeech(samples: Int): ShortArray =
        ShortArray(samples) { if (it % 2 == 0) 184 else -184 }

    private fun silence(samples: Int): ShortArray = ShortArray(samples)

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

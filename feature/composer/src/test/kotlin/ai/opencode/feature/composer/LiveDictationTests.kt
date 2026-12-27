package ai.opencode.feature.composer

import ai.opencode.core.log.AppLog
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.TestStore
import android.speech.ModelDownloadListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Presses, stops and cancels against a fake microphone and model: each only
 * ever touches its own recording, and the shared audio session is released
 * only while dictation still owns it.
 */
class LiveDictationTests {
    /** Holds an async step until the test opens it. */
    class Gate(open: Boolean = false) {
        private val opened = CompletableDeferred<Unit>().apply { if (open) complete(Unit) }

        suspend fun await() = opened.await()

        fun open() {
            opened.complete(Unit)
        }
    }

    /** A list read and appended from any thread. */
    class Log<T> {
        private val items = mutableListOf<T>()
        val value: List<T> get() = synchronized(items) { items.toList() }
        fun append(item: T) = synchronized(items) { items += item }
    }

    class Fake(
        loads: Boolean = true, finishes: Boolean = true, permits: Boolean = true,
        private val isInstallFallback: Boolean = false,
        private val finishError: Throwable? = null,
        private val modelFinishTimeout: Duration = 10.seconds,
        private val modelFinishBudget: Duration? = null,
        private val engineFinishTimeout: () -> Duration = { 10.seconds },
        private val load: suspend (Boolean) -> Unit = {},
    ) {
        /** The shared session's owner: dictation's claims and a call's both bump it. */
        val owner = AtomicInteger(0)
        val claims = AtomicInteger(0)
        val releases = AtomicInteger(0)
        val releasedEnds = Log<DictationEnd>()

        /** Record permission already granted: the press skips the async ask. */
        val granted = AtomicBoolean(false)
        val loadsStarted = AtomicInteger(0)
        val captures = AtomicInteger(0)
        val micsStopped = AtomicInteger(0)
        val permissionsAsked = AtomicInteger(0)
        val finishesStarted = AtomicInteger(0)
        val started = Log<Int>()
        val finished = Log<Int>()

        /** What each capture hears from outside: fire `Interrupted` on it. */
        val events = Log<(DictationCaptureEvent) -> Unit>()
        val loadGate = Gate(open = loads)
        val finishGate = Gate(open = finishes)
        val permissionGate = Gate(open = permits)
        private val results = HashMap<Int, Channel<DictationResult>>()

        val engine: DictationEngine
            get() = DictationEngine(
                isPermissionGranted = { granted.get() },
                requestPermission = {
                    permissionsAsked.incrementAndGet()
                    permissionGate.await()
                    true
                },
                claimSession = {
                    claims.incrementAndGet()
                    owner.incrementAndGet()
                },
                sessionOwner = { owner.get() },
                startCapture = { _, onEvent ->
                    captures.incrementAndGet()
                    events.append(onEvent)
                    DictationCapture(format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)) {
                        micsStopped.incrementAndGet()
                    }
                },
                releaseSession = { end, owner ->
                    // A call or a newer press claimed the session since: theirs.
                    if (owner == this.owner.get()) {
                        releases.incrementAndGet()
                        releasedEnds.append(end)
                    }
                },
                loadModel = { install ->
                    val id = loadsStarted.incrementAndGet()
                    loadGate.await()
                    load(install)
                    model(id)
                },
                finishTimeout = engineFinishTimeout,
            )

        private fun model(id: Int): DictationModel {
            val start: suspend (DictationInput, DictationAudioFormat) -> ReceiveChannel<DictationResult> = { _, _ ->
                val channel = Channel<DictationResult>(Channel.UNLIMITED)
                synchronized(results) { results[id] = channel }
                started.append(id)
                channel
            }
            val finish: suspend () -> Unit = {
                finishesStarted.incrementAndGet()
                finishGate.await()
                finished.append(id)
                synchronized(results) { results[id] }?.close(finishError)
            }
            val cancel: suspend () -> Unit = { synchronized(results) { results[id] }?.close() }
            val budget = modelFinishBudget
            if (budget == null) {
                return DictationModel(
                    start = start,
                    finish = finish,
                    cancel = cancel,
                    isInstallFallback = isInstallFallback,
                    finishTimeout = modelFinishTimeout,
                )
            }
            return object : DictationModel(
                start = start,
                finish = finish,
                cancel = cancel,
                isInstallFallback = isInstallFallback,
                finishTimeout = modelFinishTimeout,
            ) {
                override fun finishBudget(): Duration = budget
            }
        }

        fun say(text: String, model: Int, isFinal: Boolean = true, cumulative: Boolean = false) {
            synchronized(results) { results[model] }?.trySend(DictationResult(text, isFinal, cumulative))
        }

        /** Mic on and not yet stopped. */
        val micIsOn: Boolean get() = captures.get() > micsStopped.get()
    }

    private val background = CoroutineScope(Dispatchers.Default)

    private suspend fun until(condition: () -> Boolean) {
        withTimeout(5.seconds) { while (!condition()) delay(1) }
    }

    /** A default-start coroutine cancelled before it is dispatched never would. */
    private fun adopt(dictation: LiveDictation, press: Int) =
        background.async(start = CoroutineStart.UNDISPATCHED) { dictation.start(press) }

    /** Passes through the actor's queue, so queued actor work has run. */
    private suspend fun settle(dictation: LiveDictation) {
        dictation.cancel(-1)
    }

    /** Whether a transcript stream has ended, read in the background. */
    private fun watch(stream: ReceiveChannel<String>, words: Log<String>? = null): AtomicBoolean {
        val ended = AtomicBoolean(false)
        background.launch {
            try {
                for (word in stream) words?.append(word)
            } catch (_: Throwable) {
            }
            ended.set(true)
        }
        return ended
    }

    /** A press as the reducer makes one: begun from the touch, then adopted. */
    private suspend fun press(dictation: LiveDictation): Pair<Int, ReceiveChannel<String>> {
        val press = dictation.begin()
        return press to dictation.start(press)
    }

    private suspend fun assertCancels(message: String = "", block: suspend () -> Unit) {
        try {
            block()
            fail("Expected a CancellationException. $message")
        } catch (_: CancellationException) {
        }
    }

    private fun assertDictationLog(since: Instant, level: String, code: String, transcript: String? = null) {
        val lines = AppLog.recentLines(since).filter { "dictation_error" in it }
        assertEquals("exactly one $code log expected: $lines", 1, lines.size)
        val line = lines.single()
        assertTrue("$level $code expected in $line", line.contains(" $level voice: $code"))
        assertFalse("URL leaked into $line", line.contains("://"))
        if (transcript != null) assertFalse("transcript leaked into $line", line.contains(transcript))
    }

    @Test fun aStoppedInstallTimesOutAndIgnoresLateDownloadCallbacks() = runTest {
        val listeners = mutableListOf<ModelDownloadListener>()
        var activeInstalls = 0
        val fake = Fake { install ->
            if (!install) throw DictationModelNotInstalled()
            activeInstalls++
            try { awaitModelDownload { listeners += it } } finally { activeInstalls-- }
        }
        val dictation = LiveDictation(fake.engine, StandardTestDispatcher(testScheduler))
        val (first, stream) = press(dictation)
        testScheduler.advanceTimeBy(30_000) // The ten seconds start at Stop, not at the mic press.
        assertEquals(1, activeInstalls)
        val stopping = launch { dictation.stop(first) }
        testScheduler.advanceTimeBy(9_999)
        assertFalse(stopping.isCompleted)
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        assertTrue(stopping.isCompleted)
        val timedOut = stream.receiveCatching().exceptionOrNull()
        assertTrue("the stopped install must time out as Timeout: $timedOut", timedOut is DictationError.Timeout)
        assertEquals("The dictation server took too long to respond.", timedOut?.message)
        assertEquals(0, activeInstalls)
        assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)

        val (second, nextStream) = press(dictation)
        testScheduler.runCurrent()
        assertEquals(2, listeners.size)
        listeners.first().onError(1)
        listeners.first().onSuccess()
        testScheduler.runCurrent()
        assertTrue(fake.started.value.isEmpty())
        assertEquals(1, activeInstalls)
        listeners.last().onSuccess()
        testScheduler.runCurrent()
        fake.say("next press", fake.started.value.single())
        dictation.stop(second)
        assertEquals("next press", nextStream.receive())
        assertTrue(nextStream.receiveCatching().isClosed)
    }

    @Test fun aFallbacksPartialWordsSurviveTheSharedStopDeadline() = runTest {
        lateinit var download: ModelDownloadListener
        val fake = Fake(finishes = false, isInstallFallback = true) { install ->
            if (install) awaitModelDownload { download = it }
        }
        val dictation = LiveDictation(fake.engine, StandardTestDispatcher(testScheduler))
        val (press, stream) = press(dictation)
        val stopping = launch { dictation.stop(press) }
        testScheduler.advanceTimeBy(9_000)
        download.onError(1)
        testScheduler.runCurrent()
        fake.say("buffered words", fake.started.value.single(), isFinal = false)
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertTrue("Finishing the fallback must not start a second ten-second wait", stopping.isCompleted)
        assertEquals("buffered words", stream.receive())
        val end = stream.receiveCatching()
        assertTrue(end.isClosed)
        assertEquals(null, end.exceptionOrNull())
    }

    @Test fun anEmptyFallbackReportsTheFailedInstall() = runTest {
        val dictation = LiveDictation(Fake(isInstallFallback = true).engine, StandardTestDispatcher(testScheduler))
        val (press, stream) = press(dictation)
        dictation.stop(press)
        assertEquals("Dictation isn’t available for your language yet.", stream.receiveCatching().exceptionOrNull()?.message)
    }

    /**
     * A stop still waiting on its model while a new press records finishes
     * its own model, never the newer one's, and leaves the newer stream open.
     */
    @Test fun aStopOnlyFinishesItsOwnRecording() = runBlocking {
        val fake = Fake(loads = false)
        val dictation = LiveDictation(fake.engine)
        val (firstPress, firstStream) = press(dictation)
        val first = watch(firstStream)
        until { fake.loadsStarted.get() == 1 }
        val stopping = background.launch { dictation.stop(firstPress) }
        // The stop has turned the first mic off and waits on its model.
        until { fake.micsStopped.get() == 1 }
        val (secondPress, secondStream) = press(dictation)
        val secondWords = Log<String>()
        val second = watch(secondStream, secondWords)
        until { fake.loadsStarted.get() == 2 }
        fake.loadGate.open()
        stopping.join()
        until { first.get() }
        assertTrue(first.get())
        assertEquals(1, fake.finished.value.size)
        until { fake.started.value.size == 2 }
        settle(dictation)
        assertFalse("the older stop ended the newer recording", second.get())
        fake.say("still recording", model = 2)
        until { secondWords.value.isNotEmpty() }
        assertEquals(listOf("still recording"), secondWords.value)
        dictation.stop(secondPress)
        until { second.get() }
        assertEquals(setOf(1, 2), fake.finished.value.toSet())
    }

    /** Finalizing takes a while; a call (or a press) that claims the audio session meanwhile keeps it. */
    @Test fun aFinishingStopLeavesANewerOwnersSession() = runBlocking {
        val fake = Fake(finishes = false)
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        watch(stream)
        until { fake.started.value.size == 1 }
        val stopping = background.launch { dictation.stop(press) }
        until { fake.finishesStarted.get() == 1 }
        fake.owner.incrementAndGet() // a voice call starts
        dictation.cancel(press) // the call's start stops dictation, which is already stopping
        fake.finishGate.open()
        stopping.join()
        assertEquals("the stop deactivated the call's session", 0, fake.releases.get())
    }

    @Test fun aStopReleasesTheSessionItOwns() = runBlocking {
        val fake = Fake()
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        watch(stream)
        until { fake.started.value.size == 1 }
        dictation.stop(press)
        assertEquals(1, fake.releases.get())
        dictation.cancel(press)
        assertEquals(1, fake.releases.get())
    }

    /**
     * The session is released with how each press ended: a stop is an insert
     * unless the reducer said send, and a cancel is a cancel.
     */
    @Test fun theSessionIsReleasedWithHowThePressEnded() = runBlocking {
        val fake = Fake()
        val dictation = LiveDictation(fake.engine)

        val (inserted, insertedStream) = press(dictation)
        watch(insertedStream)
        until { fake.started.value.size == 1 }
        dictation.stop(inserted)

        val (sent, sentStream) = press(dictation)
        watch(sentStream)
        until { fake.started.value.size == 2 }
        dictation.ends(sent, DictationEnd.Send)
        dictation.stop(sent)

        // Send after Stop, then the Live Activity's Stop: the last word wins.
        val (changed, changedStream) = press(dictation)
        watch(changedStream)
        until { fake.started.value.size == 3 }
        dictation.ends(changed, DictationEnd.Send)
        dictation.ends(changed, DictationEnd.Insert)
        dictation.stop(changed)

        val (cancelled, cancelledStream) = press(dictation)
        watch(cancelledStream)
        until { fake.captures.get() == 4 }
        dictation.cancel(cancelled)

        assertEquals(
            listOf(DictationEnd.Insert, DictationEnd.Send, DictationEnd.Insert, DictationEnd.Cancel),
            fake.releasedEnds.value,
        )
    }

    /** With record permission already granted, a press never asks. */
    @Test fun aGrantedPressSkipsThePermissionAsk() = runBlocking {
        val fake = Fake(permits = false)
        fake.granted.set(true)
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        watch(stream)
        assertEquals(1, fake.captures.get())
        assertEquals(0, fake.permissionsAsked.get())
        dictation.cancel(press)
    }

    /** Every press starts warm: ending one starts loading the next model. */
    @Test fun endingARecordingWarmsTheNextModel() = runBlocking {
        val fake = Fake()
        val dictation = LiveDictation(fake.engine)
        dictation.prepare()
        assertEquals(1, fake.loadsStarted.get())
        val (first, firstStream) = press(dictation)
        watch(firstStream)
        until { fake.started.value.size == 1 }
        assertEquals("the press took the warm model", 1, fake.loadsStarted.get())
        dictation.stop(first)
        until { fake.loadsStarted.get() == 2 }
        assertEquals(2, fake.loadsStarted.get())
        val (second, secondStream) = press(dictation)
        watch(secondStream)
        until { fake.started.value.size == 2 }
        assertEquals("the second press took the rewarmed model", 2, fake.loadsStarted.get())
        dictation.cancel(second)
    }

    /**
     * A press cancelled while its model loads doesn't start loading another; the one in flight goes
     * back to warm and the next press takes it.
     */
    @Test fun aPressCancelledWhileItsModelLoadsLoadsNoSecond() = runBlocking {
        val fake = Fake(loads = false)
        val dictation = LiveDictation(fake.engine)
        val (first, firstStream) = press(dictation)
        val cancelled = watch(firstStream)
        until { fake.loadsStarted.get() == 1 }
        dictation.cancel(first)
        until { cancelled.get() }
        assertEquals(1, fake.loadsStarted.get())
        fake.loadGate.open()
        settle(dictation)
        val (second, secondStream) = press(dictation)
        watch(secondStream)
        until { fake.started.value.size == 1 }
        assertEquals("The next press takes the model the cancelled one loaded", listOf(1), fake.started.value)
        assertEquals(1, fake.loadsStarted.get())
        dictation.cancel(second)
    }

    /** Pressing again while the cancelled press's load is still under way joins that load. */
    @Test fun aPressAfterACancelJoinsTheLoadStillUnderWay() = runBlocking {
        val fake = Fake(loads = false)
        val dictation = LiveDictation(fake.engine)
        val (first, firstStream) = press(dictation)
        watch(firstStream)
        until { fake.loadsStarted.get() == 1 }
        dictation.cancel(first)
        val (second, secondStream) = press(dictation)
        watch(secondStream)
        settle(dictation)
        assertEquals("The load is still held: no second one starts", 1, fake.loadsStarted.get())
        fake.loadGate.open()
        until { fake.started.value.size == 1 }
        assertEquals(listOf(1), fake.started.value)
        assertEquals(1, fake.loadsStarted.get())
        dictation.cancel(second)
    }

    /** A press while the session screen's prepare is still loading joins that load instead of starting another. */
    @Test fun aPressDuringPrepareJoinsItsLoad() = runBlocking {
        val fake = Fake(loads = false)
        val dictation = LiveDictation(fake.engine)
        val preparing = background.launch { dictation.prepare() }
        until { fake.loadsStarted.get() == 1 }
        val (press, transcript) = press(dictation)
        fake.loadGate.open()
        preparing.join()
        until { fake.started.value.size == 1 }
        assertEquals(1, fake.loadsStarted.get())
        fake.say("first words", model = 1)
        assertEquals("first words", transcript.receive())
        dictation.cancel(press)
    }

    /**
     * The touch starts the mic itself; the press's effect, which runs later,
     * adopts that recording rather than starting a second one.
     */
    @Test fun startAdoptsTheRecordingTheTouchBegan() = runBlocking {
        val fake = Fake(loads = false)
        val dictation = LiveDictation(fake.engine)
        val press = dictation.begin()
        until { fake.captures.get() == 1 }
        assertEquals("the mic is live before any start", 1, fake.captures.get())
        val transcript = dictation.start(press)
        assertEquals(1, fake.captures.get())
        fake.loadGate.open()
        until { fake.started.value.size == 1 }
        fake.say("first words", model = 1)
        assertEquals("first words", transcript.receive())
        dictation.cancel(press)
        assertFalse(fake.micIsOn)
    }

    /**
     * Stopped or cancelled before its recording even ran: the mic and the
     * session are never touched, and the press's start ends at once.
     */
    @Test fun endingAPressBeforeItRecordsNeverCaptures() = runBlocking {
        for (end in listOf("stop", "cancel")) {
            // Held at the prompt if it got that far, so the end lands first either way.
            val fake = Fake(permits = false)
            val dictation = LiveDictation(fake.engine)
            val press = dictation.begin()
            if (end == "stop") dictation.stop(press) else dictation.cancel(press)
            fake.permissionGate.open()
            settle(dictation)
            assertEquals("$end left the session claimed", 0, fake.claims.get())
            assertEquals("$end left the mic on", 0, fake.captures.get())
            assertCancels(end) { dictation.start(press) }
        }
    }

    /**
     * Ended while the permission prompt is up: once it's answered, nothing
     * starts. The press's start, already waiting on it, ends quietly.
     */
    @Test fun endingAPressDuringThePermissionPromptNeverCaptures() = runBlocking {
        for (end in listOf("stop", "cancel")) {
            val fake = Fake(permits = false)
            val dictation = LiveDictation(fake.engine)
            val press = dictation.begin()
            val adopting = adopt(dictation, press)
            until { fake.permissionsAsked.get() == 1 }
            if (end == "stop") dictation.stop(press) else dictation.cancel(press)
            fake.permissionGate.open()
            assertCancels(end) { adopting.await() }
            settle(dictation)
            assertEquals("$end during the prompt claimed the session", 0, fake.claims.get())
            assertEquals("$end during the prompt started the mic", 0, fake.captures.get())
        }
    }

    /** The previous press's cancel or stop arriving after a new press began only ever ends its own press. */
    @Test fun aLateEndForAnEarlierPressLeavesTheNewOneRecording() = runBlocking {
        for (end in listOf("stop", "cancel")) {
            val fake = Fake()
            val dictation = LiveDictation(fake.engine)
            val (first, firstStream) = press(dictation)
            watch(firstStream)
            val second = dictation.begin()
            if (end == "stop") dictation.stop(first) else dictation.cancel(first)
            val stream = dictation.start(second)
            val ended = watch(stream)
            settle(dictation)
            assertEquals(2, fake.captures.get())
            assertTrue("press 1's late $end stopped press 2's mic", fake.micIsOn)
            assertFalse(ended.get())
            dictation.cancel(second)
            assertFalse(fake.micIsOn)
        }
    }

    /**
     * A voice call that claims the session while a press waits to record
     * wins it: dictation never claims it, never starts the mic, and never
     * deactivates the call's session.
     */
    @Test fun aCallStartingDuringABeginKeepsTheSession() = runBlocking {
        val fake = Fake(permits = false)
        val dictation = LiveDictation(fake.engine)
        val press = dictation.begin()
        val adopting = adopt(dictation, press)
        until { fake.permissionsAsked.get() == 1 }
        fake.owner.incrementAndGet() // the call's start claims the session
        fake.permissionGate.open()
        assertCancels { adopting.await() }
        dictation.cancel(press)
        settle(dictation)
        assertEquals(0, fake.claims.get())
        assertEquals(0, fake.captures.get())
        assertEquals("dictation deactivated the call's session", 0, fake.releases.get())
    }

    /**
     * The press's effect cancelled (leaving the screen) as its recording got
     * going: the recording ends with it, and the mic never stays on.
     */
    @Test fun cancellingTheAdoptingStartCancelsTheRecording() = runBlocking {
        val fake = Fake(permits = false)
        val dictation = LiveDictation(fake.engine)
        val press = dictation.begin()
        val adopting = adopt(dictation, press)
        until { fake.permissionsAsked.get() == 1 }
        adopting.cancel()
        fake.permissionGate.open()
        adopting.join()
        settle(dictation)
        assertFalse("the mic outlived its cancelled press", fake.micIsOn)
    }

    @Test fun aHangingModelFinishTimesOutAsTimeout() = runTest {
        val fake = Fake(finishes = false)
        val dictation = LiveDictation(fake.engine, StandardTestDispatcher(testScheduler))
        val (press, stream) = press(dictation)
        testScheduler.runCurrent()
        assertEquals(listOf(1), fake.started.value)
        val stopping = launch { dictation.stop(press) }
        testScheduler.advanceTimeBy(9_999)
        assertFalse(stopping.isCompleted)
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        assertTrue(stopping.isCompleted)
        val failure = stream.receiveCatching().exceptionOrNull()
        assertTrue("a hanging finish must time out as Timeout: $failure", failure is DictationError.Timeout)
        assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
    }

    @Test fun aModelFinishBudgetOutlivesItsBaseFinishTimeout() = runTest {
        val fake = Fake(finishes = false, modelFinishTimeout = 1.seconds, modelFinishBudget = 25.seconds)
        val dictation = LiveDictation(fake.engine, StandardTestDispatcher(testScheduler))
        val (press, stream) = press(dictation)
        testScheduler.runCurrent()
        assertEquals(listOf(1), fake.started.value)
        val stopping = launch { dictation.stop(press) }
        testScheduler.advanceTimeBy(1_000)
        assertFalse("the base timeout must not cut the scaled budget", stopping.isCompleted)
        testScheduler.advanceTimeBy(23_999)
        assertFalse(stopping.isCompleted)
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        assertTrue(stopping.isCompleted)
        val failure = stream.receiveCatching().exceptionOrNull()
        assertTrue("a hanging finish must time out as Timeout: $failure", failure is DictationError.Timeout)
        assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
    }

    @Test fun stoppingBeforeAModelLoadsUsesTheEngineFinishTimeout() {
        for ((timeout, beforeDeadline) in listOf(15.seconds to 14_999L, 10.seconds to 9_999L)) {
            runTest {
                val fake = Fake(loads = false, engineFinishTimeout = { timeout })
                val dictation = LiveDictation(fake.engine, StandardTestDispatcher(testScheduler))
                val (press, stream) = press(dictation)
                testScheduler.runCurrent()
                assertEquals(1, fake.loadsStarted.get())
                val stopping = launch { dictation.stop(press) }
                testScheduler.advanceTimeBy(beforeDeadline)
                assertFalse("$timeout finished before its deadline", stopping.isCompleted)
                testScheduler.advanceTimeBy(1)
                testScheduler.runCurrent()
                assertTrue("$timeout did not finish at its deadline", stopping.isCompleted)
                val failure = stream.receiveCatching().exceptionOrNull()
                assertTrue("$timeout: $failure", failure is DictationError.Timeout)
                assertFalse("$timeout: $failure", failure is DictationError.LocaleUnsupported)
                assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
            }
        }
    }

    @Test fun theModelLessFinishDeadlineFollowsTheCurrentDictationServer() {
        val cases = listOf(
            Triple("", "https://parla.example/parla", 10.seconds to 15.seconds),
            Triple("https://parla.example/parla", "", 15.seconds to 10.seconds),
        )
        for ((initialURL, nextURL, deadlines) in cases) {
            val (initialDeadline, nextDeadline) = deadlines
            runTest {
                var serverURL = initialURL
                val timeout = dictationFinishTimeout { serverURL.trim().isNotEmpty() }
                val fake = Fake(loads = false, engineFinishTimeout = timeout)
                val dictation = LiveDictation(fake.engine, StandardTestDispatcher(testScheduler))
                val (press, stream) = press(dictation)
                testScheduler.runCurrent()
                assertEquals(1, fake.loadsStarted.get())
                assertEquals(initialDeadline, timeout())
                serverURL = nextURL
                assertEquals(nextDeadline, timeout())
                val stopping = launch { dictation.stop(press) }
                testScheduler.advanceTimeBy(nextDeadline.inWholeMilliseconds - 1)
                assertFalse("$initialURL -> $nextURL finished before its deadline", stopping.isCompleted)
                testScheduler.advanceTimeBy(1)
                testScheduler.runCurrent()
                assertTrue("$initialURL -> $nextURL did not finish at its deadline", stopping.isCompleted)
                val failure = stream.receiveCatching().exceptionOrNull()
                assertTrue("$initialURL -> $nextURL: $failure", failure is DictationError.Timeout)
                assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
            }
        }
    }

    @Test fun cumulativePartialsReplaceTheProvisionalAndFinalReplacesBoth() = runBlocking {
        val fake = Fake()
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        val model = fake.started.value.single()
        fake.say("hola", model = model, isFinal = false, cumulative = true)
        assertEquals("hola", stream.receive())
        fake.say("hola mundo", model = model, isFinal = false, cumulative = true)
        assertEquals("hola mundo", stream.receive())
        fake.say("hola, mundo final.", model = model, isFinal = true, cumulative = true)
        dictation.stop(press)
        assertEquals("hola, mundo final.", stream.receive())
        assertTrue(stream.receiveCatching().isClosed)
    }

    @Test fun aStreamedFinalConfirmsTheSegmentAndLaterPartialsContinueAccumulated() = runBlocking {
        val fake = Fake()
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        val model = fake.started.value.single()
        fake.say("hola", model = model, isFinal = false, cumulative = true)
        assertEquals("hola", stream.receive())
        fake.say("hola, mundo.", model = model, isFinal = true, cumulative = true)
        assertEquals("hola, mundo.", stream.receive())
        fake.say("hola, mundo. y sigo", model = model, isFinal = false, cumulative = true)
        assertEquals("hola, mundo. y sigo", stream.receive())
        fake.say("hola, mundo. y sigo aqui.", model = model, isFinal = true, cumulative = true)
        dictation.stop(press)
        assertEquals("hola, mundo. y sigo aqui.", stream.receive())
        assertTrue(stream.receiveCatching().isClosed)
    }

    @Test fun dictationFeatureStoresCorrectionTranscriptSeparateFromTheDraft() = runTest {
        val store = TestStore(
            DictationFeature.State(phase = DictationFeature.Phase.Recording, isCorrection = true),
            DictationFeature,
            this,
        )
        store.send(DictationFeature.Action.Updated("hola")) { it.copy(correctionTranscript = "hola") }
        store.send(DictationFeature.Action.Updated("hola mundo")) { it.copy(correctionTranscript = "hola mundo") }
        assertNull(store.state.error)
        store.finish()
    }

    @Test fun tailPartialsStillAppendToTheirFinalizedText() = runBlocking {
        val fake = Fake()
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        val model = fake.started.value.single()
        fake.say("hola", model = model, isFinal = true)
        assertEquals("hola", stream.receive())
        fake.say(" mundo", model = model, isFinal = false)
        assertEquals("hola mundo", stream.receive())
        fake.say(".", model = model, isFinal = true)
        dictation.stop(press)
        assertEquals("hola.", stream.receive())
        assertTrue(stream.receiveCatching().isClosed)
    }

    @Test fun cancellingAfterACumulativePartialEmitsNothingMore() = runBlocking {
        val fake = Fake()
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        fake.say("hola", model = fake.started.value.single(), isFinal = false, cumulative = true)
        assertEquals("hola", stream.receive())
        dictation.cancel(press)
        val end = stream.receiveCatching()
        assertTrue(end.isClosed)
        assertNull(end.exceptionOrNull())
        assertEquals(listOf(DictationEnd.Cancel), fake.releasedEnds.value)
    }

    @Test fun noSpeechWithoutWordsEndsQuietlyWithoutFailingTheSession() = runBlocking {
        for (isInstallFallback in listOf(false, true)) {
            val fake = Fake(isInstallFallback = isInstallFallback, finishError = DictationNoSpeech())
            val dictation = LiveDictation(fake.engine)
            val (press, stream) = press(dictation)
            until { fake.started.value.isNotEmpty() }
            dictation.stop(press)
            val failure = stream.receiveCatching().exceptionOrNull()
            assertTrue("fallback=$isInstallFallback: $failure", failure is DictationNoSpeech)
            assertFalse("fallback=$isInstallFallback: $failure", failure is DictationError.LocaleUnsupported)
            assertEquals(listOf(DictationEnd.Insert), fake.releasedEnds.value)
        }
    }

    @Test fun noSpeechAfterWordsKeepsTheWordsAndEndsNormally() = runBlocking {
        val fake = Fake(finishError = DictationNoSpeech())
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        fake.say("hola", model = fake.started.value.single())
        assertEquals("hola", stream.receive())
        val since = Instant.now()
        dictation.stop(press)
        val end = stream.receiveCatching()
        assertTrue(end.isClosed)
        assertNull(end.exceptionOrNull())
        assertEquals(listOf(DictationEnd.Insert), fake.releasedEnds.value)
        assertDictationLog(since, "notice", "dictation_error kind=no_speech", transcript = "hola")
    }

    @Test fun aRealFailureWithoutWordsIsReportedAndFailsTheEnd() = runBlocking {
        val fake = Fake(finishError = DictationError.ServerError(500))
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        val since = Instant.now()
        dictation.stop(press)
        val failure = stream.receiveCatching().exceptionOrNull()
        assertTrue("$failure", failure is DictationError.ServerError && failure.code == 500)
        assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
        val lines = AppLog.recentLines(since).filter { "dictation_error" in it }
        assertTrue("wordless failures propagate to the reducer for its single log: $lines", lines.isEmpty())
    }

    @Test fun aRealFailureAfterWordsKeepsTheWordsAndFailsTheEnd() = runBlocking {
        val fake = Fake(finishError = DictationError.ServerError(500))
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        fake.say("hola", model = fake.started.value.single())
        assertEquals("hola", stream.receive())
        val since = Instant.now()
        dictation.stop(press)
        val end = stream.receiveCatching()
        assertTrue(end.isClosed)
        assertNull(end.exceptionOrNull())
        assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
        assertDictationLog(since, "error", "dictation_error kind=server_http code=500", transcript = "hola")
    }

    @Test fun aRecognizerFailureAfterWordsLogsTheStableCode() = runBlocking {
        val fake = Fake(finishError = DictationError.Recognizer(7))
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        fake.say("hola", model = fake.started.value.single())
        assertEquals("hola", stream.receive())
        val since = Instant.now()
        dictation.stop(press)
        val end = stream.receiveCatching()
        assertTrue(end.isClosed)
        assertNull(end.exceptionOrNull())
        assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
        assertDictationLog(since, "error", "dictation_error kind=recognizer code=7", transcript = "hola")
    }

    @Test fun aFinishTimeoutAfterWordsLogsTheTimeoutAndKeepsTheWords() = runTest {
        val fake = Fake(finishes = false)
        val dictation = LiveDictation(fake.engine, StandardTestDispatcher(testScheduler))
        val (press, stream) = press(dictation)
        testScheduler.runCurrent()
        fake.say("hola", model = fake.started.value.single())
        testScheduler.runCurrent()
        assertEquals("hola", stream.receive())
        val since = Instant.now()
        val stopping = launch { dictation.stop(press) }
        testScheduler.advanceTimeBy(9_999)
        assertFalse(stopping.isCompleted)
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        assertTrue(stopping.isCompleted)
        val end = stream.receiveCatching()
        assertTrue(end.isClosed)
        assertNull(end.exceptionOrNull())
        assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
        assertDictationLog(since, "error", "dictation_error kind=timeout", transcript = "hola")
    }

    @Test fun cancelAndDiscardNeverProduceANoSpeechNotice() = runBlocking {
        val cancelledFake = Fake(finishError = DictationNoSpeech())
        val cancelledDictation = LiveDictation(cancelledFake.engine)
        val (cancelledPress, cancelledStream) = press(cancelledDictation)
        until { cancelledFake.started.value.isNotEmpty() }
        cancelledDictation.cancel(cancelledPress)
        val cancelled = cancelledStream.receiveCatching()
        assertTrue(cancelled.isClosed)
        assertNull(cancelled.exceptionOrNull())
        assertEquals(listOf(DictationEnd.Cancel), cancelledFake.releasedEnds.value)

        val discardedFake = Fake(finishes = false, finishError = DictationNoSpeech())
        val discardedDictation = LiveDictation(discardedFake.engine)
        val (discardedPress, discardedStream) = press(discardedDictation)
        until { discardedFake.started.value.isNotEmpty() }
        val stopping = background.launch { discardedDictation.stop(discardedPress) }
        until { discardedFake.micsStopped.get() == 1 }
        discardedDictation.cancel(discardedPress)
        discardedFake.finishGate.open()
        stopping.join()
        val discarded = discardedStream.receiveCatching()
        assertTrue(discarded.isClosed)
        assertNull(discarded.exceptionOrNull())
        assertEquals(listOf(DictationEnd.Cancel), discardedFake.releasedEnds.value)
    }

    @Test fun aCaptureFailureEndsTheRecordingAsFailed() = runBlocking {
        val fake = Fake()
        val dictation = LiveDictation(fake.engine)
        val (press, stream) = press(dictation)
        until { fake.started.value.isNotEmpty() }
        val since = Instant.now()
        fake.events.value.single().invoke(DictationCaptureEvent.Failed)
        val failure = stream.receiveCatching().exceptionOrNull()
        assertTrue("a capture failure must surface: $failure", failure is DictationError.CaptureFailed)
        until { fake.releasedEnds.value.isNotEmpty() }
        assertEquals(listOf(DictationEnd.Failed), fake.releasedEnds.value)
        assertTrue("the mic must be stopped", fake.micsStopped.get() >= 1)
        val wordlessLines = AppLog.recentLines(since).filter { "dictation_error" in it }
        assertTrue("wordless capture failures propagate for the reducer to log: $wordlessLines", wordlessLines.isEmpty())

        val worded = Fake()
        val wordedDictation = LiveDictation(worded.engine)
        val (wordedPress, wordedStream) = press(wordedDictation)
        until { worded.started.value.isNotEmpty() }
        worded.say("hola", model = worded.started.value.single())
        assertEquals("hola", wordedStream.receive())
        val wordedSince = Instant.now()
        worded.events.value.single().invoke(DictationCaptureEvent.Failed)
        val end = wordedStream.receiveCatching()
        assertTrue(end.isClosed)
        assertNull(end.exceptionOrNull())
        until { worded.releasedEnds.value.isNotEmpty() }
        assertEquals(listOf(DictationEnd.Failed), worded.releasedEnds.value)
        assertDictationLog(wordedSince, "error", "dictation_error kind=capture", transcript = "hola")
    }

    private fun startReducer(dictation: DictationClient) =
        Reducer<DictationFeature.State, DictationFeature.Action> { state, action ->
            when (action) {
                DictationFeature.Action.MicTapped -> DictationFeature.start(state, draft = "", dictation = dictation)
                DictationFeature.Action.MicPressCancelled -> DictationFeature.stop(state, endedAt = null, dictation = dictation)
                else -> DictationFeature.reduce(state, action)
            }
        }

    @Test fun dictationFeatureMapsNoSpeechToAQuietNoticeAndRealErrorsToErrors() = runTest {
        val noSpeech = DictationClient(begin = { 1 }, start = { throw DictationNoSpeech() })
        val noSpeechStore = TestStore(DictationFeature.State(), startReducer(noSpeech), this)
        val noSpeechSince = Instant.now()
        noSpeechStore.send(DictationFeature.Action.MicTapped) {
            it.copy(phase = DictationFeature.Phase.Preparing, press = 1, origin = DictationFeature.Origin(sessionID = null))
        }
        noSpeechStore.receive(
            DictationFeature.Action.Stopped(errorMessage = null, recording = 0, notice = DictationFeature.Notice.NoSpeech),
        ) {
            it.copy(notice = DictationFeature.Notice.NoSpeech)
        }
        noSpeechStore.finish()
        assertEquals(DictationFeature.Notice.NoSpeech, noSpeechStore.state.notice)
        assertNull(noSpeechStore.state.error)
        assertDictationLog(noSpeechSince, "notice", "dictation_error kind=no_speech")

        val serverError = DictationClient(begin = { 2 }, start = { throw DictationError.ServerError(500) })
        val errorStore = TestStore(DictationFeature.State(), startReducer(serverError), this)
        val errorSince = Instant.now()
        errorStore.send(DictationFeature.Action.MicTapped) {
            it.copy(phase = DictationFeature.Phase.Preparing, press = 2, origin = DictationFeature.Origin(sessionID = null))
        }
        errorStore.receive(
            DictationFeature.Action.Stopped(errorMessage = "The dictation server responded with an error (500).", recording = 0),
        ) { it }
        errorStore.finish()
        assertNull(errorStore.state.notice)
        assertDictationLog(errorSince, "error", "dictation_error kind=server_http code=500")
    }

    @Test fun dictationFeatureCancellationBranchesSendNoNotice() = runTest {
        val yielded = DictationClient(begin = { 3 }, start = { throw CancellationException("yielded") })
        val yieldedStore = TestStore(DictationFeature.State(), startReducer(yielded), this)
        yieldedStore.send(DictationFeature.Action.MicTapped) {
            it.copy(phase = DictationFeature.Phase.Preparing, press = 3, origin = DictationFeature.Origin(sessionID = null))
        }
        yieldedStore.receive(DictationFeature.Action.Stopped(errorMessage = null, recording = 0)) { it }
        yieldedStore.finish()
        assertNull(yieldedStore.state.notice)
        assertNull(yieldedStore.state.error)

        var cancelledPress: Int? = null
        val gate = CompletableDeferred<Unit>()
        val hanging = DictationClient(
            begin = { 4 },
            start = { gate.await(); Channel<String>() },
            cancel = { press -> cancelledPress = press },
        )
        val cancelledStore = TestStore(DictationFeature.State(), startReducer(hanging), this)
        cancelledStore.send(DictationFeature.Action.MicTapped) {
            it.copy(phase = DictationFeature.Phase.Preparing, press = 4, origin = DictationFeature.Origin(sessionID = null))
        }
        cancelledStore.send(DictationFeature.Action.MicPressCancelled) {
            it.copy(phase = DictationFeature.Phase.Idle, origin = null)
        }
        cancelledStore.finish()
        assertEquals(4, cancelledPress)
        assertNull(cancelledStore.state.notice)
        assertNull(cancelledStore.state.error)
    }

    @Test fun dictationFeatureNoticeActionsAreScopedToTheirRecording() = runTest {
        val store = TestStore(
            DictationFeature.State(
                error = "old error",
                notice = DictationFeature.Notice.NoSpeech,
                recording = 5,
            ),
            DictationFeature,
            this,
        )
        store.send(DictationFeature.Action.NoticeExpired(recording = 4)) { it }
        store.send(DictationFeature.Action.NoticeExpired(recording = 5)) { it.copy(notice = null) }
        store.send(
            DictationFeature.Action.Stopped(errorMessage = null, recording = 5, notice = DictationFeature.Notice.NoSpeech),
        ) {
            it.copy(notice = DictationFeature.Notice.NoSpeech)
        }
        store.send(DictationFeature.Action.Stopped(errorMessage = null, recording = 4, notice = null)) { it }
        store.send(DictationFeature.Action.Stopped(errorMessage = null, recording = 5, notice = null)) {
            it.copy(notice = null)
        }
        store.send(
            DictationFeature.Action.Stopped(errorMessage = null, recording = 5, notice = DictationFeature.Notice.NoSpeech),
        ) {
            it.copy(notice = DictationFeature.Notice.NoSpeech)
        }
        store.send(DictationFeature.Action.ErrorDismissed) { it.copy(error = null, notice = null) }
        store.finish()
    }

    @Test fun systemRecognizerErrorsMapToNoSpeechCancellationAndFailures() {
        assertTrue(recognitionError(android.speech.SpeechRecognizer.ERROR_NO_MATCH, cancelled = false) is DictationNoSpeech)
        assertTrue(recognitionError(android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT, cancelled = false) is DictationNoSpeech)
        assertNull(recognitionError(android.speech.SpeechRecognizer.ERROR_CLIENT, cancelled = true))
        val unexpectedClient = recognitionError(android.speech.SpeechRecognizer.ERROR_CLIENT, cancelled = false)
        assertTrue(
            "$unexpectedClient",
            unexpectedClient is DictationError.Recognizer && unexpectedClient.code == android.speech.SpeechRecognizer.ERROR_CLIENT,
        )
        assertTrue(recognitionError(android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, cancelled = false) is DictationError.MicrophoneDenied)
        assertTrue(recognitionError(android.speech.SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, cancelled = false) is DictationError.LocaleUnsupported)
        assertTrue(recognitionError(android.speech.SpeechRecognizer.ERROR_NETWORK, cancelled = false) is DictationError.Recognizer)
        val noSpeech: Any = DictationNoSpeech()
        assertFalse(noSpeech is DictationError)
    }

    @Test fun dictationErrorLogUsesStableContentFreeCodes() {
        assertEquals("dictation_error kind=no_speech", dictationErrorLog(DictationNoSpeech()))
        assertEquals("dictation_error kind=invalid_url", dictationErrorLog(DictationError.InvalidServerURL()))
        assertEquals("dictation_error kind=network", dictationErrorLog(DictationError.ServerUnreachable()))
        assertEquals("dictation_error kind=timeout", dictationErrorLog(DictationError.Timeout()))
        assertEquals("dictation_error kind=server_http code=502", dictationErrorLog(DictationError.ServerError(502)))
        assertEquals("dictation_error kind=capture", dictationErrorLog(DictationError.CaptureFailed()))
        assertEquals("dictation_error kind=capture", dictationErrorLog(DictationError.AudioFormatUnavailable()))
        assertEquals("dictation_error kind=locale", dictationErrorLog(DictationError.LocaleUnsupported()))
        assertEquals("dictation_error kind=permission", dictationErrorLog(DictationError.MicrophoneDenied()))
        assertEquals("dictation_error kind=recognizer code=7", dictationErrorLog(DictationError.Recognizer(7)))
        assertEquals("dictation_error kind=unknown", dictationErrorLog(IllegalStateException("x")))
        assertNull(dictationErrorLog(CancellationException("cancelled")))
        assertEquals("The dictation server URL isn’t valid. Check it in Settings.", DictationError.InvalidServerURL().errorDescription)
        assertEquals("Couldn’t reach the dictation server.", DictationError.ServerUnreachable().errorDescription)
        assertEquals("The dictation server responded with an error (502).", DictationError.ServerError(502).errorDescription)
        assertEquals("The dictation server took too long to respond.", DictationError.Timeout().errorDescription)
        assertEquals("Couldn’t capture audio for dictation.", DictationError.CaptureFailed().errorDescription)
    }
}

package ai.opencode.feature.session

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.feature.composer.BufferConverter
import ai.opencode.feature.composer.ComposerPersistence
import ai.opencode.feature.composer.CorrectionCommand
import ai.opencode.feature.composer.CorrectionParser
import ai.opencode.feature.composer.ComposerPersistenceStorage
import ai.opencode.feature.composer.DictationAudioFormat
import ai.opencode.feature.composer.DictationBuffer
import ai.opencode.feature.composer.DictationCapture
import ai.opencode.feature.composer.DictationClient
import ai.opencode.feature.composer.DictationEngine
import ai.opencode.feature.composer.DictationError
import ai.opencode.feature.composer.DictationFeature
import ai.opencode.feature.composer.DictationInput
import ai.opencode.feature.composer.DictationInputSink
import ai.opencode.feature.composer.DictationModel
import ai.opencode.feature.composer.DictationResult
import ai.opencode.feature.composer.DraftState
import ai.opencode.feature.composer.LiveDictation
import ai.opencode.feature.composer.PendingPrompt
import ai.opencode.feature.composer.PromptOutbox
import ai.opencode.feature.composer.SharedDraftTarget
import ai.opencode.feature.composer.TextSpan
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.session.SessionTestSupport.HapticsRecorder
import ai.opencode.feature.session.SessionTestSupport.Harness
import ai.opencode.feature.session.SessionTestSupport.LockIsolated
import ai.opencode.feature.session.SessionTestSupport.append
import ai.opencode.feature.session.SessionTestSupport.distantPast
import ai.opencode.feature.session.SessionTestSupport.increment
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.session.SessionTestSupport.settle
import ai.opencode.feature.session.SessionTestSupport.testServer
import ai.opencode.feature.session.SessionTestSupport.testSession
import ai.opencode.feature.voice.VoiceFeature
import ai.opencode.feature.voice.VoiceServerChoice
import ai.opencode.feature.voice.VoiceSharedKeys
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSessionFamily
import ai.opencode.server.model.OpenCodeTranscriptItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Parameterized tests loop over their arguments. `PressMic` drives the real `LiveDictation` against
 * a fake microphone and model.
 */
class SessionFeatureTestsDictation {
    private val sentID = FailedSendsSupport.sentID

    private fun DependencyValues.Builder.sendClient(session: ai.opencode.server.model.OpenCodeSession, expectedText: String) {
        this[UuidClient] = UuidClient.incrementing()
        this[OpenCodeClient] = this[OpenCodeClient].copy(
            sendPrompt = { _, _, text, _, _, _, _ -> assertEquals(expectedText, text) },
            waitForIdle = { _, _ -> },
            getSession = { _, _ -> session },
            transcript = { _, _, _ -> emptyList() },
            familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList()) },
            pendingInputs = { _, _ -> emptyList() },
        )
    }

    private fun State.withHoldText(text: String): State = withDictationHold(dictationHold?.copy(text = text))

    @Test fun dictationSendWaitsForFinalTranscript() = sessionTest { h ->
        val session = testSession(directory = "/tmp/demo")
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState(session = session)) {
            this[DictationClient] = DictationClient(
                start = { feed },
                stop = {
                    feed.trySend("Send all final words")
                    feed.close()
                },
            )
            sendClient(session, "Send all final words")
        }
        store.exhaustive = false

        store.send(Action.micTapped) { it.withDictationPhase(DictationFeature.Phase.Preparing) }
        store.send(Action.dictationSendTapped) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = OpenCodeDelivery.Steer)) }
        store.receive(Action.dictationUpdated("Send all final words")) {
            it.withDraft("Send all final words").copy(draftFromDictation = true)
        }
        store.receive(Action.dictationStopped(errorMessage = null)) { it.withDictationPhase(DictationFeature.Phase.Idle) }
        store.receive(Action.DeferredSendReady(OpenCodeDelivery.Steer)) {
            it.copy(
                optimisticPromptIDs = setOf(sentID),
                items = listOf(OpenCodeTranscriptItem.UserText(id = sentID, text = "Send all final words")),
            ).withDraft("")
        }
    }

    @Test fun heldMicKeepsWordsOffTheDraftAndSendsOnRelease() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val outbox = PromptOutbox()
        val store = h.store(h.makeState()) {
            this[PromptOutbox] = outbox
            this[DictationClient] = DictationClient(
                start = { feed },
                stop = {
                    feed.trySend("Rename the tab bar")
                    feed.close()
                },
            )
            sendClient(testSession(), "Rename the tab bar")
        }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = ""))
        }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        feed.trySend("Rename the")
        // Recording: the words stay off the draft and the dictation bar shows them live.
        store.receive(Action.dictationUpdated("Rename the")) { it.withHoldText("Rename the") }
        assertEquals("", store.state.draft)
        assertEquals("Rename the", store.state.dictationBarTranscript)
        store.send(Action.micPressReleased) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = OpenCodeDelivery.Steer)) }
        store.receive(Action.dictationUpdated("Rename the tab bar")) { it.withHoldText("Rename the tab bar") }
        assertEquals("Rename the tab bar", store.state.dictationBarTranscript)
        store.receive(Action.dictationStopped(errorMessage = null)) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationHold(null)
                .withDraft("Rename the tab bar").copy(draftFromDictation = true)
        }
        assertEquals("Rename the tab bar", store.state.dictationBarTranscript)
        store.receive(Action.DeferredSendReady(OpenCodeDelivery.Steer)) {
            it.copy(
                optimisticPromptIDs = setOf(sentID),
                items = listOf(OpenCodeTranscriptItem.UserText(id = sentID, text = "Rename the tab bar")),
            ).withDraft("")
        }
        assertEquals("", store.state.dictationBarTranscript)
        val pending = outbox.capturedPrompt(testServer.persistenceID, store.state.session!!.id)
        assertEquals("Rename the tab bar", pending.text)
        assertTrue("A message sent from the hold was dictated", pending.dictated)
    }

    @Test fun aHoldWithNoWordsNeverMarksTheTypedDraft() = sessionTest { h ->
        val session = testSession(directory = "/tmp/demo")
        val feed = Channel<String>(Channel.UNLIMITED)
        val outbox = PromptOutbox()
        val store = h.store(h.makeState(session = session, draft = "Typed")) {
            this[PromptOutbox] = outbox
            this[DictationClient] = DictationClient(start = { feed }, stop = { feed.close() })
            sendClient(session, "Typed")
        }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = "Typed"))
        }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        store.send(Action.micPressReleased) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = OpenCodeDelivery.Steer)) }
        store.receive(Action.dictationStopped(errorMessage = null))
        assertFalse("A hold without words doesn't mark the typed draft", store.state.draftFromDictation)

        store.receive(Action.DeferredSendReady(OpenCodeDelivery.Steer))
        val pending = outbox.capturedPrompt(testServer.persistenceID, session.id)
        assertEquals("Typed", pending.text)
        assertFalse(pending.dictated)
        store.finish()
    }

    @Test fun aWordlessSendingStoppedAfterARetapSendsUnmarked() = sendingStoppedAfterARetap("Typed", dictated = false)

    @Test fun aSendingStoppedAfterARetapCarriesItsNewWordsAsDictated() = sendingStoppedAfterARetap("Typed Hola", dictated = true)

    /** A `Sending` (a hold let go to send while the next recording runs) stops and goes out through the composer. */
    private fun sendingStoppedAfterARetap(draft: String, dictated: Boolean) = sessionTest { h ->
        val session = testSession()
        val outbox = PromptOutbox()
        val state = h.makeState(session = session).withSendingDictation(
            DictationFeature.Sending(
                recording = 0,
                draft = DraftState(text = draft),
                delivery = OpenCodeDelivery.Steer,
                base = "Typed ",
                sessionID = session.id,
            ),
        ).withDictationRecording(1)
        val store = h.store(state) {
            this[PromptOutbox] = outbox
            sendClient(session, draft)
        }
        store.exhaustive = false

        store.send(Action.Dictation(DictationFeature.Action.Stopped(errorMessage = null, recording = 0)))

        val pending = outbox.capturedPrompt(testServer.persistenceID, session.id)
        assertEquals(draft, pending.text)
        assertEquals(dictated, pending.dictated)
        store.finish()
    }

    /** Holds an async step until the test opens it. */
    internal class Gate(open: Boolean = false) {
        private val opened = CompletableDeferred<Unit>().apply { if (open) complete(Unit) }
        suspend fun await() = opened.await()
        fun open() {
            opened.complete(Unit)
        }
    }

    /**
     * A microphone and a speech model that load on cue: the mic hears from
     * the moment capture starts; the model gets whatever it heard on connect.
     */
    internal class PressMic(permits: Boolean = true) {
        val format = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
        private val analyzerFormat = DictationAudioFormat(sampleRate = 16_000, channelCount = 1)
        val input = LockIsolated<DictationInput?>(null)
        val claims = LockIsolated(0)
        val captures = LockIsolated(0)
        val micsStopped = LockIsolated(0)
        val modelsStarted = LockIsolated(0)

        /** Stops and cancels that have reached the dictation actor. */
        val ended = LockIsolated(0)

        /** Model loads that completed, whether or not a recording started one. */
        val modelsLoaded = LockIsolated(0)

        /** What reached the model, one value per buffer. */
        val heard = LockIsolated(listOf<Short>())
        val modelLoaded = Gate()
        val permitted = Gate(open = permits)
        private val background = CoroutineScope(Dispatchers.Default)

        val micIsOn: Boolean get() = captures.value > micsStopped.value

        private val live: LiveDictation by lazy {
            val owner = LockIsolated(0)
            LiveDictation(
                DictationEngine(
                    requestPermission = {
                        permitted.await()
                        true
                    },
                    claimSession = {
                        claims.increment()
                        owner.increment()
                    },
                    sessionOwner = { owner.value },
                    startCapture = { input, _ ->
                        captures.increment()
                        this.input.setValue(input)
                        DictationCapture(format = format) { micsStopped.increment() }
                    },
                    releaseSession = { _, _ -> },
                    loadModel = {
                        modelLoaded.await()
                        modelsLoaded.increment()
                        DictationModel(
                            start = { input, format ->
                                modelsStarted.increment()
                                val audio = Channel<ShortArray>(Channel.UNLIMITED)
                                input.connect(
                                    BufferConverter(format, analyzerFormat),
                                    object : DictationInputSink {
                                        override fun yield(samples: ShortArray) {
                                            audio.trySend(samples)
                                        }

                                        override fun finish() {
                                            audio.close()
                                        }
                                    },
                                )
                                val results = Channel<DictationResult>(Channel.UNLIMITED)
                                background.launch {
                                    for (samples in audio) {
                                        if (samples.isEmpty()) continue
                                        heard.append(samples.last())
                                    }
                                    results.close()
                                }
                                results
                            },
                            finish = {},
                            cancel = {},
                        )
                    },
                ),
            )
        }

        val client: DictationClient by lazy {
            DictationClient(
                prepare = { live.prepare() },
                begin = { live.begin() },
                start = { live.start(it) },
                stop = {
                    live.stop(it)
                    ended.increment()
                },
                cancel = {
                    live.cancel(it)
                    ended.increment()
                },
            )
        }

        /** Runs a no-op through the actor, a barrier for work already queued on it. */
        suspend fun drain() {
            live.cancel(-1)
        }

        /** The mic hears a buffer whose samples are all `value`. */
        fun hear(value: Short) {
            input.value?.append(DictationBuffer(ShortArray(160) { value }, format))
        }

        suspend fun until(condition: () -> Boolean) = SessionTestSupport.eventuallyTrue(condition = condition)
    }

    /**
     * A hold records from touch-down: the press alone starts capture, before
     * any lift could tell a hold from a tap, and the model is not awaited.
     */
    @Test fun aHeldMicStartsCaptureOnTouchDown() = sessionTest { h ->
        val mic = PressMic()
        val store = h.store(h.makeState()) { this[DictationClient] = mic.client }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = ""))
        }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        assertNotNull("Capture started with the finger still down", mic.input.value)
        assertEquals("Capture never waits on the model", 0, mic.modelsStarted.value)
        assertEquals("Still a hold", false, store.state.dictationHold?.isLocked)

        store.send(Action.micPressCancelled)
        mic.until { mic.micsStopped.value == 1 }
        assertEquals("The mic stopped exactly once", 1, mic.micsStopped.value)
    }

    /**
     * Words spoken while the model loads are kept and reach it first, in
     * order, once it's ready; letting go then finalizes them.
     */
    @Test fun audioHeardBeforeTheModelIsReadyReachesIt() = sessionTest { h ->
        val mic = PressMic()
        val store = h.store(h.makeState()) {
            this[DictationClient] = mic.client
            this[OpenCodeClient] = this[OpenCodeClient].copy(sendPrompt = { _, _, _, _, _, _, _ -> })
        }
        store.exhaustive = false

        store.send(Action.micPressBegan)
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        mic.hear(1)
        mic.hear(2)
        assertEquals(0, mic.modelsStarted.value)
        mic.modelLoaded.open()
        mic.until { mic.heard.value.size == 2 }
        mic.hear(3)
        mic.until { mic.heard.value.size == 3 }
        assertEquals(listOf<Short>(1, 2, 3), mic.heard.value)

        store.send(Action.micPressReleased) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = OpenCodeDelivery.Steer)) }
        store.receive({ it is Action.Dictation && it.action is DictationFeature.Action.Stopped }, "dictationStopped")
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
        assertEquals(1, mic.micsStopped.value)
    }

    /**
     * Cancelling the press throws away what the mic heard before the model
     * was ready: nothing reaches it, and the mic stops at once.
     */
    @Test fun aCancelledPressDiscardsItsBufferedAudio() = sessionTest { h ->
        val mic = PressMic()
        val store = h.store(h.makeState(draft = "Check")) {
            this[DictationClient] = mic.client
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("A cancelled press must not send") },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan)
        store.receive(Action.dictationReady)
        mic.hear(1)
        mic.hear(2)
        store.send(Action.micPressCancelled) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationHold(null)
        }
        mic.until { mic.micsStopped.value == 1 }
        assertEquals(1, mic.micsStopped.value)
        assertEquals(true, mic.input.value?.isDiscarded)
        mic.modelLoaded.open()
        mic.until { mic.modelsLoaded.value == 1 }
        mic.drain()
        assertEquals("A discarded press never feeds the model", 0, mic.modelsStarted.value)
        assertTrue(mic.heard.value.isEmpty())
        assertEquals("Check", store.state.draft)
    }

    /**
     * A press cancelled, or stopped, before its recording reached the mic
     * (here held at the permission prompt) never turns it on afterwards.
     */
    @Test fun aPressEndedBeforeItRecordsNeverStartsTheMic() {
        for (end in listOf(Action.micPressCancelled, Action.dictationInsertTapped)) sessionTest { h ->
            val mic = PressMic(permits = false)
            val store = h.store(h.makeState()) { this[DictationClient] = mic.client }
            store.exhaustive = false

            store.send(Action.micPressBegan) { it.withDictationPhase(DictationFeature.Phase.Preparing) }
            store.send(end)
            // Wait until the end's effect has reached the dictation actor before the grant (a fixed
            // number of yields lost the race under load).
            mic.until { mic.ended.value > 0 }
            assertEquals("$end never reached the dictation actor", 1, mic.ended.value)
            mic.permitted.open()
            mic.drain()
            store.skipReceivedActions()
            assertEquals("$end left the session claimed", 0, mic.claims.value)
            assertEquals("$end turned the mic on afterwards", 0, mic.captures.value)
            assertEquals("$end left the bar waiting", DictationFeature.Phase.Idle, store.state.dictationPhase)
        }
    }

    /**
     * The previous press's cancel lands after the next press began: only
     * its own press ends, and the new one records.
     */
    @Test fun anEarlierPressesLateCancelLeavesTheNextPressRecording() = sessionTest { h ->
        val mic = PressMic(permits = false)
        val store = h.store(h.makeState()) { this[DictationClient] = mic.client }
        store.exhaustive = false

        store.send(Action.micPressBegan)
        val first = store.state.dictationPress
        store.send(Action.micPressCancelled)
        store.send(Action.micPressBegan)
        assertNotEquals(first, store.state.dictationPress)
        mic.permitted.open()
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        mic.until { mic.captures.value == 1 }
        mic.until { mic.ended.value >= 1 }
        mic.drain()
        assertEquals("Only the second press records", 1, mic.captures.value)
        assertTrue("The first press's cancel stopped the second's mic", mic.micIsOn)
        assertTrue(store.state.isDictating)

        store.send(Action.micPressCancelled)
        mic.until { !mic.micIsOn }
        assertFalse(mic.micIsOn)
    }

    /** A call owns the audio session while it lasts: the mic takes no press. */
    @Test fun aPressDuringACallNeverTakesTheMic() = sessionTest { h ->
        val mic = PressMic()
        var state = h.makeState()
        val call = h.state { VoiceFeature.State(state.server, state.session!!) }.withPhase(VoiceFeature.State.Phase.Live)
        state = state.copy(voice = call)
        val store = h.store(state) { this[DictationClient] = mic.client }

        store.send(Action.micPressBegan)
        store.send(Action.micTapped)
        store.finish()
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
        assertNull(store.state.dictationHold)
        assertEquals(0, mic.claims.value)
        assertEquals(0, mic.captures.value)
    }

    /**
     * The microphone permission prompt takes the touch, so the finger lifts
     * while setup is still waiting on Allow. Recording must carry on locked.
     */
    @Test fun releasingWhilePreparingLocksTheRecordingInsteadOfStopping() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val allow = CompletableDeferred<Unit>()
        val stops = LockIsolated(0)
        val store = h.store(h.makeState()) {
            this[DictationClient] = DictationClient(
                start = {
                    allow.await()
                    feed
                },
                stop = { stops.increment() },
            )
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("Letting go before the mic was ready must not send") },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = ""))
        }
        store.send(Action.micPressReleased) { it.withDictationHold(it.dictationHold?.copy(isLocked = true)) }
        assertEquals(DictationFeature.Phase.Preparing, store.state.dictationPhase)
        assertEquals("Setup must not be stopped", 0, stops.value)

        allow.complete(Unit)
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        assertEquals(true, store.state.dictationHold?.isLocked)
        feed.trySend("Rename the tab bar")
        store.receive(Action.dictationUpdated("Rename the tab bar")) { it.withHoldText("Rename the tab bar") }
        assertEquals("", store.state.draft)
        assertTrue(store.state.items.isEmpty())
        assertEquals(0, stops.value)
        feed.close()
        store.receive(Action.dictationStopped(errorMessage = null))
        assertEquals("Rename the tab bar", store.state.draft)
        assertTrue(store.state.items.isEmpty())
    }

    /**
     * Background audio keeps the mic on when the app leaves, and so does the recording: nothing
     * stops, nothing is sent, and the words keep coming. A held mic's touch that ends as the scene
     * goes inactive, as a lift or a cancel, locks the recording instead of sending it.
     */
    @Test fun leavingTheAppKeepsRecordingAndNeverSends() {
        for (touchEnd in listOf("tap", "lift", "cancel")) sessionTest { h ->
            val feed = Channel<String>(Channel.UNLIMITED)
            val stops = LockIsolated(0)
            // Not yet polling, so the return has no pending work to restart.
            val store = h.store(h.makeState(draft = "Check", hasRenderedFirstContentFrame = false)) {
                this[DictationClient] = DictationClient(
                    start = { feed },
                    stop = {
                        stops.increment()
                        feed.trySend("the failing test suite")
                        feed.close()
                    },
                )
                this[OpenCodeClient] = this[OpenCodeClient].copy(
                    sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("Leaving the app must not send a dictation") },
                )
            }
            store.exhaustive = false

            store.send(if (touchEnd == "tap") Action.micTapped else Action.micPressBegan)
            store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
            feed.trySend("the failing")
            store.receive(Action.dictationUpdated("the failing"))
            store.send(Action.SceneActiveChanged(false)) { it.copy(isSceneActive = false) }
            if (touchEnd == "lift") store.send(Action.micPressReleased)
            if (touchEnd == "cancel") store.send(Action.micPressInterrupted)
            if (touchEnd != "tap") assertEquals(touchEnd, true, store.state.dictationHold?.isLocked)
            store.send(Action.SceneEnteredBackground)
            assertEquals(touchEnd, DictationFeature.Phase.Recording, store.state.dictationPhase)
            assertEquals(touchEnd, 0, stops.value)
            // Still listening in the background.
            feed.trySend("the failing test")
            store.receive(Action.dictationUpdated("the failing test"))
            store.send(Action.SceneActiveChanged(true)) { it.copy(isSceneActive = true) }
            assertTrue(touchEnd, store.state.isDictating)
            val shown = store.state.dictationHold?.text ?: store.state.draft
            assertEquals(touchEnd, "Check the failing test", shown)
            store.send(Action.dictationInsertTapped)
            store.receive({ it is Action.Dictation && it.action is DictationFeature.Action.Stopped }, "dictationStopped")
            store.finish()
            assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
            assertEquals(touchEnd, "Check the failing test suite", store.state.draft)
            assertTrue(touchEnd, store.state.items.isEmpty())
        }
    }

    /**
     * A phone call, Siri, or a call taking the audio session ends the
     * recording from the client: the stream finishes while recording. The
     * words wait in the draft, unsent.
     */
    @Test fun anInterruptionKeepsTheWordsAsADraft() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState(draft = "Check")) {
            this[DictationClient] = DictationClient(start = { feed })
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("An interrupted recording must not send") },
            )
        }
        store.exhaustive = false
        store.send(Action.micPressBegan)
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        store.send(Action.micPressLocked) { it.withDictationHold(it.dictationHold?.copy(isLocked = true)) }
        feed.trySend("the failing test")
        store.receive(Action.dictationUpdated("the failing test"))
        feed.close()
        store.receive(Action.dictationStopped(errorMessage = null)) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationHold(null)
                .withDraft("Check the failing test").copy(draftFromDictation = true)
        }
        store.finish()
        assertTrue(store.state.items.isEmpty())
    }

    /**
     * The speech model can still be loading (or downloading) when a press
     * lands: the mic starts on the press anyway, the bar records, and the
     * words heard meanwhile arrive once the model catches up.
     */
    @Test fun aPressRecordsWhileTheModelIsStillPreparing() = sessionTest { h ->
        val project = OpenCodeProject(id = "p", name = "project", directory = "/project")
        val feed = Channel<String>(Channel.UNLIMITED)
        val modelReady = CompletableDeferred<Unit>()
        val preparing = LockIsolated(false)
        val store = h.store(h.state { State.draft(server = testServer, draftProject = project, projects = listOf(project)) }) {
            this[DictationClient] = DictationClient(
                prepare = {
                    preparing.setValue(true)
                    modelReady.await()
                    preparing.setValue(false)
                },
                start = { feed },
                stop = { feed.close() },
            )
            this[OpenCodeClient] = this[OpenCodeClient].copy(modelCatalog = { _, _ -> OpenCodeModelCatalog(models = emptyList(), defaultModel = null) })
        }
        store.exhaustive = false

        store.send(Action.Task)
        withTimeout(5.seconds) {
            while (!preparing.value) {
                settle(1)
                delay(1)
            }
        }
        assertTrue(preparing.value)
        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = ""))
        }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        assertTrue("The mic doesn't wait for the model", preparing.value)
        modelReady.complete(Unit)
        // The first words, heard before the model was ready, come with its first result.
        feed.trySend("first words")
        store.receive(Action.dictationUpdated("first words")) { it.withHoldText("first words") }
        store.send(Action.dictationInsertTapped) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = null)) }
        store.receive(Action.dictationStopped(errorMessage = null))
        assertEquals("first words", store.state.draft)
    }

    /**
     * A switch to a subagent or back to the main session leaves a running
     * recording with the session it started in: that session's composer keeps
     * its typed text and the recording (a held mic stays alive, locked when
     * released on the way out), the screen now on shows neither its bar nor
     * its words, and when the engine stops the words land in the first
     * session's draft without touching the one on screen.
     */
    @Test fun aFamilySwitchCarriesTheRecordingWithoutSending() {
        for (released in listOf(false, true)) aFamilySwitchCarriesTheRecordingWithoutSending(released)
    }

    private fun aFamilySwitchCarriesTheRecordingWithoutSending(released: Boolean) = sessionTest { h ->
        val root = testSession(id = "ses_root", title = "Root")
        val child = testSession(id = "ses_child", title = "Child", updatedAt = distantPast, parentID = root.id)
        val persistence = ComposerPersistence.inMemory()
        val withPersistence = h.values.update { this[ComposerPersistence] = persistence }
        val state = DependencyValues.withValues(withPersistence) {
            h.makeState(session = root, draft = "Root typed")
                .copy(familySessions = listOf(root, child))
                .settingFamilyDraft(child.id, DraftState(text = "Child typed"))
        }
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(state) {
            this[ComposerPersistence] = persistence
            this[DictationClient] = DictationClient(start = { feed }, stop = {})
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("A recording carried across a family switch must not send") },
                getSession = { _, id -> if (id == child.id) child else root },
                transcript = { _, _, _ -> emptyList() },
                runningShells = { _, _ -> emptyList() },
                familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList(), forms = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan)
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        feed.trySend("the failing")
        store.receive(Action.dictationUpdated("the failing"))
        if (released) {
            store.send(Action.micPressReleased) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = OpenCodeDelivery.Steer)) }
        }
        store.send(Action.FamilyPicked(child.id))
        assertEquals(child, store.state.session)
        assertEquals("Root typed", store.withDependencies { store.state.familyDrafts[root.id]?.text })
        // The child's composer and bar know nothing of the recording.
        assertEquals("Child typed", store.state.draft)
        assertFalse(store.state.isDictating)
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
        assertNull(store.state.dictationHold)
        // The recording carries on for the root.
        assertEquals(true, store.state.dictation.hold?.isLocked)
        assertEquals("Root typed the failing", store.state.dictation.hold?.text)
        if (released) {
            assertEquals(DictationFeature.Phase.Finishing(send = null), store.state.dictation.phase)
        } else {
            assertEquals(DictationFeature.Phase.Recording, store.state.dictation.phase)
            store.send(Action.micPressReleased)
            assertEquals("lifting after the switch sends nothing", DictationFeature.Phase.Recording, store.state.dictation.phase)
            store.send(Action.dictationInsertTapped)
            assertEquals(DictationFeature.Phase.Finishing(send = null), store.state.dictation.phase)
        }
        feed.trySend("the failing test")
        feed.close()
        store.receive({ it is Action.Dictation && it.action is DictationFeature.Action.Stopped }, "dictationStopped")
        assertEquals(DictationFeature.Phase.Idle, store.state.dictation.phase)
        assertNull(store.state.dictation.hold)
        assertEquals("released=$released", "Child typed", store.state.draft)
        store.receive(
            { action ->
                val delegate = (action as? Action.Delegate)?.delegate as? SessionFeature.Delegate.KeepDraft
                delegate?.target == SharedDraftTarget.Session(root.id) && delegate.draft.text == "the failing test"
            },
            "the root's draft keeps the words",
        )
        h.skipInFlightEffects()
    }

    /**
     * A message let go to send whose last words are still landing while the
     * next recording runs goes out only while the user is here to see it, in
     * the session it was sent in. Leaving the app, Stop on the Live Activity,
     * or a switch to a subagent leaves its words as a draft instead.
     */
    @Test fun aFinalizingMessageNeverSendsUnseen() {
        for (path in listOf("background", "activityStop", "familySwitch")) aFinalizingMessageNeverSendsUnseen(path)
    }

    private fun aFinalizingMessageNeverSendsUnseen(path: String) = sessionTest { h ->
        val root = testSession(id = "ses_root", title = "Root")
        val child = testSession(id = "ses_child", title = "Child", updatedAt = distantPast, parentID = root.id)
        val persistence = ComposerPersistence.inMemory()
        val state = h.makeState(session = root).copy(familySessions = listOf(root, child))
        val first = Channel<String>(Channel.UNLIMITED)
        val second = Channel<String>(Channel.UNLIMITED)
        val streams = LockIsolated(listOf<ReceiveChannel<String>>(first, second))
        val store = h.store(state) {
            this[ComposerPersistence] = persistence
            this[DictationClient] = DictationClient(start = { streams.withValue { it.drop(1) to it.first() } })
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("A finalizing message must not send unseen ($path)") },
                getSession = { _, id -> if (id == child.id) child else root },
                transcript = { _, _, _ -> emptyList() },
                runningShells = { _, _ -> emptyList() },
                familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList(), forms = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan)
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        first.trySend("first message")
        store.receive(Action.dictationUpdated("first message"))
        store.send(Action.micPressReleased) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = OpenCodeDelivery.Steer)) }
        store.send(Action.micPressBegan)
        store.receive(Action.dictationReady)
        assertEquals(root.id, store.state.sendingDictation?.sessionID)

        when (path) {
            "background" -> {
                store.send(Action.SceneActiveChanged(false))
                store.send(Action.SceneEnteredBackground)
            }
            "activityStop" -> store.send(Action.dictationStopRequested)
            else -> store.send(Action.FamilyPicked(child.id))
        }
        first.trySend("first message, all of it")
        first.close()
        store.receive(Action.dictationStopped(errorMessage = null, recording = 0))
        assertNull(path, store.state.sendingDictation)
        if (path == "familySwitch") {
            assertEquals(path, "first message, all of it", store.withDependencies { store.state.familyDrafts[root.id]?.text })
            assertEquals(path, "", store.state.draft)
        } else {
            assertEquals(path, "first message, all of it", store.state.draft)
        }
        h.skipInFlightEffects()
    }

    /**
     * A live call or recording carries the screen's identity to another
     * session, so the previous session's loops stop when this one's task
     * starts, and its family response, still in flight, is ignored.
     */
    @Test fun aCarriedScreenStopsThePreviousSessionsWork() = sessionTest { h ->
        val previous = testSession(id = "ses_previous", title = "Previous")
        val current = testSession(id = "ses_current", title = "Current")
        val state = h.makeState(session = current).copy(initialTranscriptRequestIsExternal = true, inheritsLiveWork = true)
        val familyCancelled = LockIsolated(false)
        val store = h.store(state) {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sessionFamily = { _, _ ->
                    try {
                        awaitCancellation()
                    } catch (cancelled: CancellationException) {
                        familyCancelled.setValue(true)
                        throw cancelled
                    }
                },
                runningShells = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false

        // Stands in for the previous session's refresh, still running under this identity.
        store.send(Action.FamilyRefreshRequested)
        store.send(Action.Task) { it.copy(inheritsLiveWork = false, familyRead = CoalescedRead()) }
        withTimeout(5.seconds) {
            while (!familyCancelled.value) {
                settle(1)
                delay(1)
            }
        }
        assertTrue(familyCancelled.value)

        store.send(Action.FamilyResponse(Result.success(OpenCodeSessionFamily(sessions = listOf(previous), activeSessionIDs = setOf(previous.id)))))
        assertEquals(listOf(current), store.state.familySessions)
        assertTrue(store.state.activeFamilySessionIDs.isEmpty())
        // Nothing of the previous session's is left running.
        store.finish()
    }

    /**
     * Try Again on a failed call takes the mic: the words heard so far wait
     * in the draft instead of being discarded.
     */
    @Test fun tryAgainOnACallCardKeepsTheWords() = sessionTest { h ->
        h.sharedStore.reference(VoiceSharedKeys.voiceServerChoice).set(VoiceServerChoice.Phone)
        val voice = h.state { VoiceFeature.State(testServer, testSession()) }.withPhase(VoiceFeature.State.Phase.Failed("Couldn’t connect"))
        val state = h.makeState(draft = "Check").copy(voice = voice)
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(state) {
            this[DictationClient] = DictationClient(start = { feed })
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("Starting a call must not send a recording") },
            )
        }
        store.exhaustive = false
        store.send(Action.micPressBegan)
        store.receive(Action.dictationReady)
        feed.trySend("the failing test")
        store.receive(Action.dictationUpdated("the failing test"))
        store.send(Action.voicePresented(VoiceFeature.Action.Start))
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
        assertEquals("Check the failing test", store.state.draft)
        h.skipInFlightEffects()
    }

    // region Dictation notice

    @Test fun aNoSpeechStopShowsANoticeWithoutAnErrorOrErrorHaptic() = sessionTest { h ->
        val clock = TestClock()
        val haptics = HapticsRecorder()
        val store = h.store(h.makeState().withDictationPhase(DictationFeature.Phase.Recording)) {
            this[Clock] = clock
            this[HapticsClient] = haptics.client
        }
        store.exhaustive = false

        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))

        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)
        assertNull(store.state.dictationError)
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
        assertFalse("A quiet notice never plays the error haptic", haptics.log.contains(Haptic.error))
        h.skipInFlightEffects()
    }

    @Test fun aHoldWithNoSpeechShowsTheQuietNotice() = sessionTest { h ->
        val clock = TestClock()
        val haptics = HapticsRecorder()
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState()) {
            this[Clock] = clock
            this[HapticsClient] = haptics.client
            this[DictationClient] = DictationClient(start = { feed })
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("No speech must not send") },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan)
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        store.send(Action.micPressReleased) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = OpenCodeDelivery.Steer)) }
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))

        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)
        assertNull(store.state.dictationError)
        assertNull(store.state.dictationHold)
        assertFalse("A no-speech hold never plays the error haptic", haptics.log.contains(Haptic.error))
        h.skipInFlightEffects()
    }

    @Test fun aNoSpeechNoticeAutoDismissesAfterFourSeconds() = sessionTest { h ->
        val clock = TestClock()
        val store = h.store(h.makeState().withDictationPhase(DictationFeature.Phase.Recording)) {
            this[Clock] = clock
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        clock.advance(3.seconds)
        assertEquals("The notice stays for the full quiet period", DictationFeature.Notice.NoSpeech, store.state.dictationNotice)
        clock.advance(1.seconds)
        store.receive(Action.Dictation(DictationFeature.Action.NoticeExpired(recording = 0)))
        assertNull(store.state.dictationNotice)
        store.finish()
    }

    @Test fun startingDictationClearsTheNotice() = sessionTest { h ->
        val clock = TestClock()
        val store = h.store(h.makeState().withDictationPhase(DictationFeature.Phase.Recording)) {
            this[Clock] = clock
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        store.send(Action.micTapped)

        assertNull(store.state.dictationNotice)
        assertNull(store.state.dictation.notice)
        assertEquals(DictationFeature.Phase.Preparing, store.state.dictationPhase)
        h.skipInFlightEffects()
    }

    @Test fun editingTheDraftClearsTheNotice() = sessionTest { h ->
        val clock = TestClock()
        val store = h.store(h.makeState().withDictationPhase(DictationFeature.Phase.Recording)) {
            this[Clock] = clock
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        store.send(Action.Binding(BindingAction.Draft("Typed")))

        assertNull(store.state.dictationNotice)
        assertEquals("Typed", store.state.draft)
        store.finish()
    }

    @Test fun dismissingTheNoticeClearsItAndCancelsTheTimer() = sessionTest { h ->
        val clock = TestClock()
        val store = h.store(h.makeState().withDictationPhase(DictationFeature.Phase.Recording)) {
            this[Clock] = clock
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        store.send(Action.Dictation(DictationFeature.Action.ErrorDismissed))

        assertNull(store.state.dictationNotice)
        assertNull(store.state.dictation.notice)
        store.finish()
    }

    @Test fun sendingClearsTheDictationNotice() = sessionTest { h ->
        val session = testSession()
        val outbox = PromptOutbox()
        val store = h.store(
            h.makeState(session = session, draft = "Hola").withDictationPhase(DictationFeature.Phase.Recording),
        ) {
            this[PromptOutbox] = outbox
            this[Clock] = TestClock()
            sendClient(session, "Hola")
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        store.send(Action.SendTapped)

        assertNull(store.state.dictationNotice)
        assertEquals("Hola", outbox.capturedPrompt(testServer.persistenceID, session.id).text)
        store.finish()
    }

    @Test fun switchingSessionsClearsTheDictationNotice() = sessionTest { h ->
        val root = testSession(id = "ses_root", title = "Root")
        val child = testSession(id = "ses_child", title = "Child", updatedAt = distantPast, parentID = root.id)
        val persistence = ComposerPersistence.inMemory()
        val state = h.makeState(session = root)
            .copy(familySessions = listOf(root, child))
            .withDictationPhase(DictationFeature.Phase.Recording)
        val store = h.store(state) {
            this[ComposerPersistence] = persistence
            this[Clock] = TestClock()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("A session switch must not send") },
                getSession = { _, id -> if (id == child.id) child else root },
                transcript = { _, _, _ -> emptyList() },
                runningShells = { _, _ -> emptyList() },
                familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList(), forms = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        store.send(Action.FamilyPicked(child.id))

        assertEquals(child, store.state.session)
        assertNull("A session switch drops the previous session's notice", store.state.dictationNotice)
        assertNull("It no longer lives in dictation state either", store.state.dictation.notice)
        h.skipInFlightEffects()
    }

    @Test fun aStaleNoticeExpiredNeverClearsANewerRecordingNotice() = sessionTest { h ->
        val store = h.store(
            h.makeState().withDictationPhase(DictationFeature.Phase.Recording).withDictationRecording(1),
        ) {
            this[Clock] = TestClock()
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, recording = 1, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        store.send(Action.Dictation(DictationFeature.Action.NoticeExpired(recording = 0)))
        assertEquals("An expired timer from an older recording leaves the notice", DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        store.send(Action.dictationStopped(errorMessage = null, recording = 0))
        assertEquals("A late stop from an older recording leaves the notice", DictationFeature.Notice.NoSpeech, store.state.dictationNotice)
        assertNull(store.state.dictationError)
        h.skipInFlightEffects()
    }

    @Test fun aLateSendingStoppedLeavesTheCurrentNoticeAndItsTimer() = sessionTest { h ->
        val session = testSession()
        val outbox = PromptOutbox()
        val clock = TestClock()
        val state = h.makeState(session = session)
            .withDictationPhase(DictationFeature.Phase.Recording)
            .withSendingDictation(
                DictationFeature.Sending(
                    recording = 0,
                    draft = DraftState(text = "First message"),
                    delivery = OpenCodeDelivery.Steer,
                    base = "",
                    sessionID = session.id,
                ),
            )
            .withDictationRecording(1)
        val store = h.store(state) {
            this[PromptOutbox] = outbox
            this[Clock] = clock
            sendClient(session, "First message")
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, recording = 1, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        // A was sent in an earlier recording; its late stop must not touch B's notice or timer.
        store.send(Action.Dictation(DictationFeature.Action.Stopped(errorMessage = null, recording = 0)))

        assertEquals("First message", outbox.capturedPrompt(testServer.persistenceID, session.id).text)
        assertNull(store.state.sendingDictation)
        assertEquals("B's notice survives A's late stop", DictationFeature.Notice.NoSpeech, store.state.dictationNotice)
        assertNull(store.state.dictationError)

        clock.advance(3.seconds)
        assertEquals("B's notice stays for the full quiet period", DictationFeature.Notice.NoSpeech, store.state.dictationNotice)
        clock.advance(1.seconds)
        store.receive(Action.Dictation(DictationFeature.Action.NoticeExpired(recording = 1)))
        assertNull("B's timer still expires the notice at four seconds", store.state.dictationNotice)
        store.finish()
    }

    @Test fun aLateSendingStoppedLeavesTheCurrentError() = sessionTest { h ->
        val session = testSession()
        val outbox = PromptOutbox()
        val haptics = HapticsRecorder()
        val state = h.makeState(session = session)
            .withDictationPhase(DictationFeature.Phase.Recording)
            .withSendingDictation(
                DictationFeature.Sending(
                    recording = 0,
                    draft = DraftState(text = "First message"),
                    delivery = OpenCodeDelivery.Steer,
                    base = "",
                    sessionID = session.id,
                ),
            )
            .withDictationRecording(1)
        val store = h.store(state) {
            this[PromptOutbox] = outbox
            this[Clock] = TestClock()
            this[HapticsClient] = haptics.client
            sendClient(session, "First message")
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = "Couldn’t reach the dictation server.", recording = 1))
        assertEquals("Couldn’t reach the dictation server.", store.state.dictationError)
        assertNull(store.state.dictationNotice)

        store.send(Action.Dictation(DictationFeature.Action.Stopped(errorMessage = null, recording = 0)))

        assertEquals("First message", outbox.capturedPrompt(testServer.persistenceID, session.id).text)
        assertNull(store.state.sendingDictation)
        assertEquals("B's error survives A's late stop", "Couldn’t reach the dictation server.", store.state.dictationError)
        assertNull(store.state.dictationNotice)
        assertEquals("Only B's error plays the error haptic", 1, haptics.log.count { it == Haptic.error })
        store.finish()
    }

    @Test fun startingANewNoticeCancelsTheEarlierNoticeTimer() = sessionTest { h ->
        val clock = TestClock()
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState().withDictationPhase(DictationFeature.Phase.Recording)) {
            this[Clock] = clock
            this[DictationClient] = DictationClient(start = { feed })
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        clock.advance(1.seconds)
        store.send(Action.Dictation(DictationFeature.Action.ErrorDismissed))
        assertNull(store.state.dictationNotice)
        store.send(Action.micTapped)
        store.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.dictationNotice)

        // The old timer was due 4 s after the first notice; the new one is due at 5 s.
        clock.advance(3.seconds)
        assertEquals("The earlier timer never dismisses a newer notice", DictationFeature.Notice.NoSpeech, store.state.dictationNotice)
        clock.advance(1.seconds)
        store.receive(Action.Dictation(DictationFeature.Action.NoticeExpired(recording = 0)))
        assertNull(store.state.dictationNotice)
        store.finish()
    }

    @Test fun aHiddenRecordingNeverShowsItsNoticeInAnotherSession() = sessionTest { h ->
        val root = testSession(id = "ses_root", title = "Root")
        val child = testSession(id = "ses_child", title = "Child", updatedAt = distantPast, parentID = root.id)
        val hidden = DictationFeature.State(
            phase = DictationFeature.Phase.Recording,
            notice = DictationFeature.Notice.NoSpeech,
            origin = DictationFeature.Origin(root.id),
        )
        val state = h.makeState(session = child).copy(dictation = hidden)
        assertFalse(state.dictationIsHere)
        assertNull("Another session's notice is never visible here", state.dictationNotice)
        val store = h.store(state) { this[Clock] = TestClock() }
        store.exhaustive = false

        store.send(Action.dictationStopped(errorMessage = null, recording = 0, notice = DictationFeature.Notice.NoSpeech))

        assertNull(store.state.dictation.notice)
        assertNull(store.state.dictationError)
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
        store.finish()
    }

    @Test fun aDictationErrorAndANoticeNeverCoexist() = sessionTest { h ->
        val haptics = HapticsRecorder()
        val store = h.store(h.makeState().withDictationPhase(DictationFeature.Phase.Recording)) {
            this[Clock] = TestClock()
            this[HapticsClient] = haptics.client
        }
        store.exhaustive = false
        store.send(Action.dictationStopped(errorMessage = "Couldn’t reach the dictation server."))
        assertEquals("Couldn’t reach the dictation server.", store.state.dictationError)
        assertNull(store.state.dictationNotice)
        assertTrue("An error still plays the error haptic", haptics.log.contains(Haptic.error))

        val state = store.state
        val both = state.copy(dictation = state.dictation.copy(error = "Boom", notice = DictationFeature.Notice.NoSpeech))
        assertNull("The error wins defensively in presentation", both.dictationNotice)

        val notice = both.withDictationNotice(DictationFeature.Notice.NoSpeech)
        assertNull("A notice clears the error", notice.dictationError)
        assertEquals(DictationFeature.Notice.NoSpeech, notice.dictationNotice)

        val error = notice.withDictationError("Boom")
        assertEquals("Boom", error.dictationError)
        assertNull("An error clears the notice", error.dictationNotice)
        assertNull(error.dictation.notice)
        store.finish()
    }

    // endregion

    // region Dictation origin

    /** Puts [words] in the draft the way a tap-to-dictate session does, without effects in the way. */
    private suspend fun TestStore<State, Action>.dictateIntoDraft(words: String) {
        send(Action.micTapped)
        send(Action.dictationUpdated(words))
        send(Action.dictationInsertTapped)
        send(Action.dictationStopped(errorMessage = null))
    }

    private fun PromptOutbox.capturedPrompt(serverKey: String, sessionID: String): PendingPrompt {
        val contents = contents(serverKey, sessionID)
        return (contents.unsent.map { it.pending } + contents.admitted).single()
    }

    @Test fun dictationMarksTheDraftAndTypingClaimsIt() = sessionTest { h ->
        val store = h.store(h.makeState()) {
            this[DictationClient] = DictationClient(start = { Channel<String>(Channel.UNLIMITED) })
        }
        store.exhaustive = false

        store.dictateIntoDraft("Hola")
        assertEquals("Hola", store.state.draft)
        assertTrue(store.state.draftFromDictation)

        store.send(Action.Binding(BindingAction.Draft("Hola!")))
        assertEquals("Hola!", store.state.draft)
        assertFalse(store.state.draftFromDictation)
        store.finish()
    }

    @Test fun clearingTheDraftClearsTheDictationMark() = sessionTest { h ->
        val store = h.store(h.makeState()) {
            this[DictationClient] = DictationClient(start = { Channel<String>(Channel.UNLIMITED) })
        }
        store.exhaustive = false

        store.dictateIntoDraft("Hola")
        assertTrue(store.state.draftFromDictation)
        store.send(Action.Binding(BindingAction.Draft("")))
        assertEquals("", store.state.draft)
        assertFalse(store.state.draftFromDictation)
        store.finish()
    }

    @Test fun typingUnderALiveRecordingKeepsTheDictationMark() = sessionTest { h ->
        val state = h.makeState(draft = "Check").copy(
            dictation = DictationFeature.State(phase = DictationFeature.Phase.Recording, base = "Check "),
        )
        val shown = h.state { state.showDictation("the failing test") }
        assertEquals("Check the failing test", shown.draft)
        assertTrue(shown.draftFromDictation)

        val rebased = h.state { shown.setTyped("Check now") }
        assertEquals("Check now the failing test", rebased.draft)
        assertTrue(rebased.draftFromDictation)

        val idle = h.state { shown.copy(dictation = DictationFeature.State()).setTyped("Check now") }
        assertFalse(idle.draftFromDictation)
    }

    @Test fun rebasingALiveRecordingKeepsTheProvisionalAndLaterPartialsReplaceIt() = sessionTest { h ->
        val state = h.makeState(draft = "Check").copy(
            dictation = DictationFeature.State(phase = DictationFeature.Phase.Recording, base = "Check "),
        )
        val partial = h.state { state.showDictation("hola") }
        assertEquals("Check hola", partial.draft)
        assertTrue(partial.draftFromDictation)

        val rebased = h.state { partial.setTyped("Check now") }
        assertEquals("Check now hola", rebased.draft)
        assertTrue(rebased.draftFromDictation)

        val replaced = h.state { rebased.showDictation("hola mundo") }
        assertEquals("Check now hola mundo", replaced.draft)
        assertTrue(replaced.draftFromDictation)

        val idle = h.state { replaced.copy(dictation = DictationFeature.State()).setTyped("Check now") }
        assertEquals("Check now", idle.draft)
        assertFalse(idle.draftFromDictation)
    }

    @Test fun dictationPartialsReplaceTheProvisionalAndFinalLandsInTheDraft() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState()) {
            this[DictationClient] = DictationClient(
                start = { feed },
                stop = {
                    feed.trySend("hola, mundo final.")
                    feed.close()
                },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = ""))
        }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        feed.trySend("hola")
        store.receive(Action.dictationUpdated("hola")) { it.withHoldText("hola") }
        assertEquals("hola", store.state.dictationBarTranscript)
        feed.trySend("hola mundo")
        store.receive(Action.dictationUpdated("hola mundo")) { it.withHoldText("hola mundo") }
        assertEquals("hola mundo", store.state.dictationBarTranscript)
        assertEquals("", store.state.draft)
        store.send(Action.dictationInsertTapped) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = null)) }
        store.receive(Action.dictationUpdated("hola, mundo final.")) { it.withHoldText("hola, mundo final.") }
        assertEquals("hola, mundo final.", store.state.dictationBarTranscript)
        store.receive(Action.dictationStopped(errorMessage = null)) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationHold(null)
                .withDraft("hola, mundo final.").copy(draftFromDictation = true)
        }
        assertEquals("hola, mundo final.", store.state.dictationBarTranscript)
        assertTrue(store.state.items.isEmpty())
    }

    @Test fun heldDictationBarShowsTheProvisionalWithoutTheTypedBase() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState(draft = "Check")) {
            this[DictationClient] = DictationClient(
                start = { feed },
                stop = {
                    feed.trySend("hola, mundo final.")
                    feed.close()
                },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = "Check"))
        }
        assertEquals("A hold with no words draws nothing", "", store.state.dictationBarTranscript)
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        store.send(Action.micPressLocked) { it.withDictationHold(it.dictationHold?.copy(isLocked = true)) }
        feed.trySend("hola")
        store.receive(Action.dictationUpdated("hola")) { it.withHoldText("Check hola") }
        assertEquals("The bar shows the provisional without the typed base", "hola", store.state.dictationBarTranscript)
        assertEquals("Check", store.state.draft)
        feed.trySend("hola mundo")
        store.receive(Action.dictationUpdated("hola mundo")) { it.withHoldText("Check hola mundo") }
        assertEquals("A partial replaces the provisional", "hola mundo", store.state.dictationBarTranscript)
        assertEquals("Check", store.state.draft)
        store.send(Action.dictationInsertTapped) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = null)) }
        store.receive(Action.dictationUpdated("hola, mundo final.")) { it.withHoldText("Check hola, mundo final.") }
        assertEquals("The final transcript replaces the provisional", "hola, mundo final.", store.state.dictationBarTranscript)
        store.receive(Action.dictationStopped(errorMessage = null)) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationHold(null)
                .withDraft("Check hola, mundo final.").copy(draftFromDictation = true)
        }
        assertEquals("Check hola, mundo final.", store.state.draft)
        assertEquals("The bar keeps the landed words while it fades", "hola, mundo final.", store.state.dictationBarTranscript)
    }

    @Test fun aLockedDictationKeepsStreamedWordsWhenTheUploadFails() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState()) {
            this[DictationClient] = DictationClient(
                start = { feed },
                stop = { feed.close(DictationError.Timeout()) },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = ""))
        }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        store.send(Action.micPressLocked) { it.withDictationHold(it.dictationHold?.copy(isLocked = true)) }
        feed.trySend("hola")
        store.receive(Action.dictationUpdated("hola")) { it.withHoldText("hola") }
        feed.trySend("hola mundo")
        store.receive(Action.dictationUpdated("hola mundo")) { it.withHoldText("hola mundo") }
        assertEquals("hola mundo", store.state.dictationBarTranscript)
        assertEquals("", store.state.draft)
        store.send(Action.dictationInsertTapped) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = null)) }
        val failure = DictationError.Timeout().errorDescription
        store.receive(Action.dictationStopped(errorMessage = failure)) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationError(failure)
                .withDictationHold(null).withDraft("hola mundo").copy(draftFromDictation = true)
        }
        assertEquals("hola mundo", store.state.draft)
        assertTrue(store.state.draftFromDictation)
        assertEquals("hola mundo", store.state.dictationBarTranscript)
        assertEquals(failure, store.state.dictationError)
    }

    @Test fun aTapDictationKeepsStreamedWordsWhenTheUploadFails() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState()) {
            this[DictationClient] = DictationClient(
                start = { feed },
                stop = { feed.close(DictationError.Timeout()) },
            )
        }
        store.exhaustive = false

        store.send(Action.micTapped) { it.withDictationPhase(DictationFeature.Phase.Preparing) }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        feed.trySend("hola")
        store.receive(Action.dictationUpdated("hola")) { it.withDraft("hola").copy(draftFromDictation = true) }
        feed.trySend("hola mundo")
        store.receive(Action.dictationUpdated("hola mundo")) { it.withDraft("hola mundo").copy(draftFromDictation = true) }
        store.send(Action.micTapped) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = null)) }
        val failure = DictationError.Timeout().errorDescription
        store.receive(Action.dictationStopped(errorMessage = failure)) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationError(failure)
        }
        assertEquals("hola mundo", store.state.draft)
        assertTrue(store.state.draftFromDictation)
        assertEquals(failure, store.state.dictationError)
    }

    @Test fun longMultiSentencePartialsReplaceInTheBarAndTheFinalLandsInTheDraft() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val first = "Esto es una prueba larga de dictado que ya ocupa mas de una frase entera"
        val second = "$first y que sigue creciendo con mas palabras hasta llenar varias lineas de la barra"
        val final = "$second, y termina aqui."
        val store = h.store(h.makeState()) {
            this[DictationClient] = DictationClient(
                start = { feed },
                stop = {
                    feed.trySend(final)
                    feed.close()
                },
            )
        }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = ""))
        }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        store.send(Action.micPressLocked) { it.withDictationHold(it.dictationHold?.copy(isLocked = true)) }
        feed.trySend(first)
        store.receive(Action.dictationUpdated(first)) { it.withHoldText(first) }
        assertEquals("A long partial stays whole in the bar", first, store.state.dictationBarTranscript)
        assertEquals("", store.state.draft)
        feed.trySend(second)
        store.receive(Action.dictationUpdated(second)) { it.withHoldText(second) }
        assertEquals("The latest cumulative partial replaces the previous one whole", second, store.state.dictationBarTranscript)
        assertEquals("", store.state.draft)
        store.send(Action.dictationInsertTapped) { it.withDictationPhase(DictationFeature.Phase.Finishing(send = null)) }
        store.receive(Action.dictationUpdated(final)) { it.withHoldText(final) }
        assertEquals("The final transcript replaces the provisional whole", final, store.state.dictationBarTranscript)
        store.receive(Action.dictationStopped(errorMessage = null)) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationHold(null)
                .withDraft(final).copy(draftFromDictation = true)
        }
        assertEquals(final, store.state.draft)
        assertEquals(final, store.state.dictationBarTranscript)
        assertTrue(store.state.items.isEmpty())
    }

    @Test fun cancellingDuringAProvisionalLeavesTheDraftUntouched() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState(draft = "Check")) {
            this[DictationClient] = DictationClient(start = { feed }, stop = { feed.close() })
        }
        store.exhaustive = false

        store.send(Action.micPressBegan) {
            it.withDictationPhase(DictationFeature.Phase.Preparing).withDictationHold(DictationFeature.Hold(text = "Check"))
        }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        feed.trySend("hola")
        store.receive(Action.dictationUpdated("hola")) { it.withHoldText("Check hola") }
        assertEquals("hola", store.state.dictationBarTranscript)
        feed.trySend("hola mundo")
        store.receive(Action.dictationUpdated("hola mundo")) { it.withHoldText("Check hola mundo") }
        assertEquals("hola mundo", store.state.dictationBarTranscript)
        assertEquals("Check", store.state.draft)

        store.send(Action.micPressCancelled) {
            it.withDictationPhase(DictationFeature.Phase.Idle).withDictationHold(null)
        }
        assertEquals("Cancelling clears the bar transcript", "", store.state.dictationBarTranscript)
        settle()
        feed.trySend("late words")
        feed.close()
        settle()
        store.skipReceivedActions()
        assertEquals("Check", store.state.draft)
        assertNull(store.state.dictationHold)
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
        assertTrue(store.state.items.isEmpty())
    }

    @Test fun editingTheDraftDuringPartialsStopsDictationAndKeepsTheTypedText() = sessionTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val store = h.store(h.makeState(draft = "Fix")) {
            this[DictationClient] = DictationClient(start = { feed })
        }
        store.exhaustive = false

        store.send(Action.micTapped) { it.withDictationPhase(DictationFeature.Phase.Preparing) }
        store.receive(Action.dictationReady) { it.withDictationPhase(DictationFeature.Phase.Recording) }
        feed.trySend("the spinner")
        store.receive(Action.dictationUpdated("the spinner")) {
            it.withDraft("Fix the spinner").copy(draftFromDictation = true)
        }
        feed.trySend("the spinner ring")
        store.receive(Action.dictationUpdated("the spinner ring")) {
            it.withDraft("Fix the spinner ring").copy(draftFromDictation = true)
        }

        store.send(Action.Binding(BindingAction.Draft("Fix it")))
        settle()
        assertEquals("Fix it", store.state.draft)
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
        feed.trySend("late partial")
        feed.close()
        settle()
        store.skipReceivedActions()
        assertEquals("Fix it", store.state.draft)
        assertEquals(DictationFeature.Phase.Idle, store.state.dictationPhase)
    }

    @Test fun sendingADictationCarriesItToThePendingPrompt() = sessionTest { h ->
        val session = testSession(directory = "/tmp/demo")
        val outbox = PromptOutbox()
        val store = h.store(h.makeState(session = session)) {
            this[PromptOutbox] = outbox
            this[DictationClient] = DictationClient(start = { Channel<String>(Channel.UNLIMITED) })
            sendClient(session, "Please refactor")
        }
        store.exhaustive = false

        store.dictateIntoDraft("Please refactor")
        assertTrue(store.state.draftFromDictation)
        store.send(Action.SendTapped)
        assertFalse(store.state.draftFromDictation)

        val pending = outbox.capturedPrompt(testServer.persistenceID, session.id)
        assertEquals("Please refactor", pending.text)
        assertTrue(pending.dictated)
        store.finish()
    }

    @Test fun typedTextCarriesNoDictationMark() = sessionTest { h ->
        val session = testSession()
        val outbox = PromptOutbox()
        val store = h.store(h.makeState(session = session, draft = "Typed")) {
            this[PromptOutbox] = outbox
            sendClient(session, "Typed")
        }
        store.exhaustive = false

        assertFalse(store.state.draftFromDictation)
        store.send(Action.SendTapped)

        val pending = outbox.capturedPrompt(testServer.persistenceID, session.id)
        assertEquals("Typed", pending.text)
        assertFalse(pending.dictated)
        store.finish()
    }

    @Test fun anEmptyTranscriptNeverMarksTheTypedDraft() = sessionTest { h ->
        val state = h.makeState(draft = "Typed").copy(
            dictation = DictationFeature.State(phase = DictationFeature.Phase.Recording, base = "Typed "),
        )
        val shown = h.state { state.showDictation("") }
        assertEquals("Typed", shown.draft.trimEnd())
        assertFalse(shown.draftFromDictation)
    }

    /** The same-session branch of [SessionFeature.keepUnsent]: only words over the typed base count as dictated. */
    @Test fun keepingAWordlessHoldUnsentNeverMarksTheDraft() = sessionTest { h ->
        val feature = h.state { SessionFeature() }
        val session = testSession()
        val state = h.makeState(session = session)
        fun sending(text: String) = DictationFeature.Sending(
            recording = 0,
            draft = DraftState(text = text),
            delivery = OpenCodeDelivery.Steer,
            base = "Typed ",
            sessionID = session.id,
        )

        val wordless = h.state { feature.keepUnsent(sending("Typed"), state) }.state
        assertEquals("Typed", wordless.draft)
        assertFalse(wordless.draftFromDictation)

        val withWords = h.state { feature.keepUnsent(sending("Typed Hola"), state) }.state
        assertEquals("Typed Hola", withWords.draft)
        assertTrue(withWords.draftFromDictation)
    }

    @Test fun aDictationKeepsItsMarkThroughPersistence() = sessionTest {
        var data: ByteArray? = null
        val storage = ComposerPersistenceStorage(
            identity = "keeps-the-mark",
            readStateData = { data },
            writeStateData = { bytes ->
                data = bytes
                true
            },
            readAttachment = { null },
            writeAttachment = { _, _ -> true },
            removeAttachments = {},
            removeAll = { data = null },
        )
        val dictated = PendingPrompt(messageID = "msg_dictated", text = "Hola", attachments = emptyList(), requestEpoch = 1, dictated = true)
        val typed = PendingPrompt(messageID = "msg_typed", text = "Typed", attachments = emptyList(), requestEpoch = 1)
        val first = ComposerPersistence.make(storage)
        first.recordOutbox("srv", "ses_1", null, null, "ses_new", null, dictated, false, null)
        first.recordOutbox("srv", "ses_1", null, null, "ses_new", null, typed, false, null)
        first.flush()
        assertTrue(String(data!!, Charsets.UTF_8).contains("\"dictated\":true"))

        val reopened = ComposerPersistence.make(storage)
        val restored = reopened.loadOutbox("srv", "ses_1").map { it.pending }
        assertEquals(listOf("msg_dictated", "msg_typed"), restored.map { it.messageID })
        assertEquals(listOf(true, false), restored.map { it.dictated })
    }

    /** A state file written before the mark existed decodes it as not dictated. */
    @Test fun aPromptSavedBeforeTheMarkLoadsAsNotDictated() = sessionTest {
        var data: ByteArray? = null
        val storage = ComposerPersistenceStorage(
            identity = "before-the-mark",
            readStateData = { data },
            writeStateData = { bytes ->
                data = bytes
                true
            },
            readAttachment = { null },
            writeAttachment = { _, _ -> true },
            removeAttachments = {},
            removeAll = { data = null },
        )
        val dictated = PendingPrompt(messageID = "msg_old", text = "Hola", attachments = emptyList(), requestEpoch = 1, dictated = true)
        val first = ComposerPersistence.make(storage)
        first.recordOutbox("srv", "ses_1", null, null, "ses_new", null, dictated, false, null)
        first.flush()
        val json = String(data!!, Charsets.UTF_8)
        assertTrue(json.contains("\"dictated\":true"))
        data = json.replace(",\"dictated\":true", "").toByteArray(Charsets.UTF_8)

        val reopened = ComposerPersistence.make(storage)
        assertFalse(reopened.loadOutbox("srv", "ses_1").single().pending.dictated)
    }

    @Test fun retryingAFailedDictationKeepsItsMark() = sessionTest { h ->
        val session = testSession()
        val pending = PendingPrompt(
            messageID = "msg_retry",
            text = "Hola",
            attachments = emptyList(),
            requestEpoch = 1,
            dictated = true,
        )
        val state = h.makeState(session = session).copy(failedSends = listOf(FailedSend(pending, "Couldn’t send message")))
        val outbox = PromptOutbox()
        val store = h.store(state) {
            this[PromptOutbox] = outbox
            sendClient(session, "Hola")
        }
        store.exhaustive = false

        store.send(Action.FailedSendRetryTapped(pending.messageID))
        val retried = outbox.capturedPrompt(testServer.persistenceID, session.id)
        assertEquals("msg_retry", retried.messageID)
        assertTrue(retried.dictated)
        store.finish()
    }

    // endregion

    // region Voice correction

    private fun Harness.correctionStore(
        state: State,
        clock: TestClock = TestClock(),
        haptics: HapticsRecorder? = null,
    ): TestStore<State, Action> {
        val store = store(state) {
            this[Clock] = clock
            this[DictationClient] = DictationClient(start = { Channel<String>(Channel.UNLIMITED) })
            if (haptics != null) this[HapticsClient] = haptics.client
        }
        store.exhaustive = false
        return store
    }

    private suspend fun TestStore<State, Action>.speakCorrection(
        transcript: String? = null,
        selection: TextSpan? = null,
        notice: DictationFeature.Notice? = null,
        errorMessage: String? = null,
    ) {
        send(Action.voiceCorrectionTapped(selection))
        if (transcript != null) send(Action.dictationUpdated(transcript))
        send(Action.micTapped)
        send(Action.dictationStopped(errorMessage = errorMessage, notice = notice))
    }

    @Test fun voiceCorrectionReplacesTheSelectedTextAndNeverShowsPartials() = sessionTest { h ->
        val store = h.correctionStore(h.makeState(draft = "hello there world"))
        store.send(Action.voiceCorrectionTapped(TextSpan(6, 11)))
        assertTrue(store.state.isVoiceCorrecting)

        store.send(Action.dictationUpdated("no, dije aquí"))
        assertEquals("Partials never touch the draft", "hello there world", store.state.draft)

        store.send(Action.micTapped)
        store.send(Action.dictationStopped(errorMessage = null))

        assertEquals("hello aquí world", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        assertNull(store.state.voiceCorrection.selection)
        assertEquals(TextSpan(6, 10), store.state.voiceCorrection.lastDictatedSpan)
        assertNotNull("A correction can be undone", store.state.voiceCorrection.undo)
        h.skipInFlightEffects()
    }

    @Test fun streamedFinalsInCorrectionStayOffTheDraftUntilStopped() = sessionTest { h ->
        val store = h.correctionStore(h.makeState(draft = "hello there world"))
        store.send(Action.voiceCorrectionTapped(TextSpan(6, 11)))
        store.send(Action.dictationUpdated("no, dije"))
        store.send(Action.dictationUpdated("no, dije aquí"))
        store.send(Action.dictationUpdated("no, dije aquí ya"))
        assertEquals("Streamed partials and finals never touch the draft", "hello there world", store.state.draft)
        assertEquals("no, dije aquí ya", store.state.dictation.correctionTranscript)
        store.send(Action.micTapped)
        store.send(Action.dictationStopped(errorMessage = null))
        assertEquals("hello aquí ya world", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun voiceCorrectionWithoutSelectionReplacesTheLastDictatedWord() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BUN")
        assertEquals(TextSpan(0, 8), store.state.voiceCorrection.lastDictatedSpan)

        store.speakCorrection("no, dije BUM")

        assertEquals("hola BUM", store.state.draft)
        assertEquals(TextSpan(5, 8), store.state.voiceCorrection.lastDictatedSpan)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun voiceCorrectionReplacesTheLastDictatedWordAfterATypedPrefix() = sessionTest { h ->
        val store = h.correctionStore(h.makeState(draft = "Dijo "))
        store.dictateIntoDraft("BUN")
        assertEquals("Dijo BUN", store.state.draft)
        assertEquals(TextSpan(5, 8), store.state.voiceCorrection.lastDictatedSpan)

        store.speakCorrection("perdón, era BAN")

        assertEquals("Dijo BAN", store.state.draft)
        assertEquals(TextSpan(5, 8), store.state.voiceCorrection.lastDictatedSpan)
        h.skipInFlightEffects()
    }

    @Test fun literalCorrectionReplacesTheSelection() = sessionTest { h ->
        val store = h.correctionStore(h.makeState(draft = "hello world"))
        store.speakCorrection("adiós", selection = TextSpan(0, 5))
        assertEquals("adiós world", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun literalCorrectionWithoutSelectionWarnsAndKeepsTheDraft() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola mundo")
        store.speakCorrection("adiós")
        assertEquals("hola mundo", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionNoTarget, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun changeReplacesAnExactMatchInsideTheSelection() = sessionTest { h ->
        val store = h.correctionStore(h.makeState(draft = "I said the cat today"))
        store.speakCorrection("change the cat for the dog", selection = TextSpan(0, 19))
        assertEquals("I said the dog today", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun changeFallsBackToTheSingleClosestWord() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BUM")
        store.speakCorrection("cambia BUN por BIS")
        assertEquals("hola BIS", store.state.draft)
        assertEquals(TextSpan(5, 8), store.state.voiceCorrection.lastDictatedSpan)
        h.skipInFlightEffects()
    }

    @Test fun ambiguousChangesKeepTheDraftIntact() = sessionTest { h ->
        val repeated = h.correctionStore(h.makeState())
        repeated.dictateIntoDraft("BUN BUN")
        repeated.speakCorrection("cambia BUN por BIS")
        assertEquals("BUN BUN", repeated.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionAmbiguous, repeated.state.dictationNotice)

        val tie = h.correctionStore(h.makeState())
        tie.dictateIntoDraft("BUM FUN")
        tie.speakCorrection("cambia BUN por BIS")
        assertEquals("BUM FUN", tie.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionAmbiguous, tie.state.dictationNotice)

        val missing = h.correctionStore(h.makeState())
        missing.dictateIntoDraft("hola mundo")
        missing.speakCorrection("cambia BUN por BIS")
        assertEquals("hola mundo", missing.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionAmbiguous, missing.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun deshazRestoresTheDraftBeforeTheLastCorrection() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BUN")
        store.speakCorrection("no, dije BUM")
        assertEquals("hola BUM", store.state.draft)

        store.speakCorrection("deshaz")

        assertEquals("hola BUN", store.state.draft)
        assertEquals(TextSpan(0, 8), store.state.voiceCorrection.lastDictatedSpan)
        assertNull("The undo snapshot is spent", store.state.voiceCorrection.undo)
        assertEquals(DictationFeature.Notice.CorrectionUndone, store.state.dictationNotice)

        store.speakCorrection("deshaz")
        assertEquals(DictationFeature.Notice.CorrectionNoUndo, store.state.dictationNotice)
        assertEquals("hola BUN", store.state.draft)
        h.skipInFlightEffects()
    }

    @Test fun undoActionRestoresTheDraftAndClearsTheSnapshot() = sessionTest { h ->
        val store = h.correctionStore(h.makeState(draft = "hello there world"))
        store.speakCorrection("no, dije aquí", selection = TextSpan(6, 11))
        assertEquals("hello aquí world", store.state.draft)

        store.send(Action.voiceCorrectionUndoTapped)

        assertEquals("hello there world", store.state.draft)
        assertNull(store.state.voiceCorrection.undo)
        assertEquals(DictationFeature.Notice.CorrectionUndone, store.state.dictationNotice)

        store.send(Action.voiceCorrectionUndoTapped)
        assertEquals(DictationFeature.Notice.CorrectionNoUndo, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun manualEditInvalidatesTheLastDictatedSpan() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BUN")
        assertEquals(TextSpan(0, 8), store.state.voiceCorrection.lastDictatedSpan)

        store.send(Action.Binding(BindingAction.Draft("hola BUN!")))

        assertNull(store.state.voiceCorrection.lastDictatedSpan)
        store.speakCorrection("no, dije BUM")
        assertEquals("hola BUN!", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionNoTarget, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun chainedCorrectionsUpdateTheSpanAndOverwriteTheUndoSnapshot() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BUN")
        store.speakCorrection("no, dije BUM")
        assertEquals("hola BUM", store.state.draft)
        assertEquals(TextSpan(5, 8), store.state.voiceCorrection.lastDictatedSpan)

        store.speakCorrection("no, dije BIS")
        assertEquals("hola BIS", store.state.draft)
        assertEquals(TextSpan(5, 8), store.state.voiceCorrection.lastDictatedSpan)

        store.speakCorrection("deshaz")
        assertEquals("One level only: BUM, not the original BUN", "hola BUM", store.state.draft)
        h.skipInFlightEffects()
    }

    @Test fun replacingWithTheSameWordIsAQuietNoOp() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BUN")
        store.speakCorrection("no, dije BUN")
        assertEquals("hola BUN", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionUnchanged, store.state.dictationNotice)
        assertNull("No snapshot for a no-op", store.state.voiceCorrection.undo)
        assertEquals(TextSpan(0, 8), store.state.voiceCorrection.lastDictatedSpan)
        h.skipInFlightEffects()
    }

    @Test fun cancellingACorrectionLeavesTheDraftUntouched() = sessionTest { h ->
        val store = h.correctionStore(h.makeState(draft = "hello there world"))
        store.send(Action.voiceCorrectionTapped(TextSpan(6, 11)))
        store.send(Action.dictationUpdated("no, dije aquí"))
        store.send(Action.micPressCancelled)

        assertEquals("hello there world", store.state.draft)
        assertNull(store.state.dictationNotice)
        assertNull(store.state.dictationError)
        assertNull(store.state.voiceCorrection.selection)
        assertFalse(store.state.dictation.hasLive)
        h.skipInFlightEffects()
    }

    @Test fun emptyOrSilentCorrectionsWarnWithoutTouchingTheDraft() = sessionTest { h ->
        val blank = h.correctionStore(h.makeState(draft = "hello world"))
        blank.speakCorrection("   ", selection = TextSpan(0, 5))
        assertEquals("hello world", blank.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionEmpty, blank.state.dictationNotice)

        val silent = h.correctionStore(h.makeState(draft = "hello world"))
        silent.send(Action.voiceCorrectionTapped(TextSpan(0, 5)))
        silent.send(Action.micTapped)
        silent.send(Action.dictationStopped(errorMessage = null, notice = DictationFeature.Notice.NoSpeech))
        assertEquals("hello world", silent.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionEmpty, silent.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun sttErrorWarnsAndLeavesTheDraftUntouched() = sessionTest { h ->
        val haptics = HapticsRecorder()
        val store = h.correctionStore(h.makeState(draft = "hello there world"), haptics = haptics)
        store.speakCorrection(
            transcript = "no, dije aquí",
            selection = TextSpan(6, 11),
            errorMessage = "Couldn’t reach the dictation server.",
        )

        assertEquals("hello there world", store.state.draft)
        assertEquals("Couldn’t reach the dictation server.", store.state.dictationError)
        assertNull(store.state.dictationNotice)
        assertNull(store.state.voiceCorrection.selection)
        assertEquals(Haptic.error, haptics.log.last())
        h.skipInFlightEffects()
    }

    @Test fun correctionNoticeAutoDismissesAfterFourSeconds() = sessionTest { h ->
        val clock = TestClock()
        val store = h.correctionStore(h.makeState(draft = "hello there world"), clock = clock)
        store.speakCorrection("no, dije aquí", selection = TextSpan(6, 11))
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)

        clock.advance(3.seconds)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        clock.advance(1.seconds)
        store.receive(Action.Dictation(DictationFeature.Action.NoticeExpired(recording = 0)))
        assertNull(store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllAppliesTheParserExampleToEveryOccurrenceAndUndoesIt() = sessionTest { h ->
        val original = "¿puedes hacer una búsqueda de BOOM y decirme qué tal va? BOOM, B-U-N."
        val expected = "¿puedes hacer una búsqueda de BUN y decirme qué tal va? BUN, B-U-N."
        val parserCommand = CorrectionParser.parse("oye, no es BOOM, B-O-O-M, es BOOM, B-U-N")
        assertEquals(CorrectionCommand.ReplaceAll("BOOM", "BUN"), parserCommand)

        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft(original)
        assertTrue(store.state.draftFromDictation)
        assertEquals(TextSpan(0, original.length), store.state.voiceCorrection.lastDictatedSpan)

        store.speakCorrection("oye, no es BOOM, B-O-O-M, es BOOM, B-U-N")

        assertEquals(expected, store.state.draft)
        assertTrue(store.state.draftFromDictation)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        assertEquals(2, store.state.dictationNoticeCount)
        assertEquals(TextSpan(0, expected.length), store.state.voiceCorrection.lastDictatedSpan)
        assertNull(store.state.voiceCorrection.selection)
        assertNotNull(store.state.voiceCorrection.undo)

        store.speakCorrection("deshaz")
        assertEquals(original, store.state.draft)
        assertTrue(store.state.draftFromDictation)
        assertEquals(TextSpan(0, original.length), store.state.voiceCorrection.lastDictatedSpan)
        assertNull(store.state.voiceCorrection.undo)
        assertEquals(DictationFeature.Notice.CorrectionUndone, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllMatchesWholeTokensIgnoringCaseAccentsAndSpellingSeparators() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("B-O-O-M, boom, B.O.O.M, bóom, BOOMBOX, BOON")
        store.speakCorrection("no es BOOM, es BUN")

        assertEquals("BUN, BUN, BUN, BUN, BOOMBOX, BOON", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        assertEquals(4, store.state.dictationNoticeCount)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllSelectionRestrictsScopeAndNeverFallsBackToTheDictatedBlock() = sessionTest { h ->
        val scoped = h.correctionStore(h.makeState(draft = "BOOM uno BOOM"))
        scoped.speakCorrection("no es BOOM, es BUN", selection = TextSpan(0, 4))
        assertEquals("BUN uno BOOM", scoped.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, scoped.state.dictationNotice)
        assertEquals(1, scoped.state.dictationNoticeCount)

        val missed = h.correctionStore(h.makeState(draft = "BOOM uno BOOM"))
        missed.speakCorrection("no es BOOM, es BUN", selection = TextSpan(5, 8))
        assertEquals("BOOM uno BOOM", missed.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionUnchanged, missed.state.dictationNotice)
        assertNull(missed.state.voiceCorrection.undo)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllWithoutTargetOrMatchesLeavesTheDraftAndPreviousUndoAlone() = sessionTest { h ->
        val noTarget = h.correctionStore(h.makeState(draft = "hola BOOM"))
        noTarget.speakCorrection("no es BOOM, es BUN")
        assertEquals("hola BOOM", noTarget.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionNoTarget, noTarget.state.dictationNotice)

        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BUN")
        store.speakCorrection("no, dije BUM")
        assertEquals("hola BUM", store.state.draft)
        assertNotNull(store.state.voiceCorrection.undo)
        store.speakCorrection("no es XYZ, es QRS")
        assertEquals("hola BUM", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionUnchanged, store.state.dictationNotice)
        assertNotNull("A no-op keeps the previous undo snapshot", store.state.voiceCorrection.undo)
        store.speakCorrection("deshaz")
        assertEquals("hola BUN", store.state.draft)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllAfterManualEditHasNoTarget() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BOOM")
        store.send(Action.Binding(BindingAction.Draft("hola BOOM!")))
        assertNull(store.state.voiceCorrection.lastDictatedSpan)
        store.speakCorrection("no es BOOM, es BUN")
        assertEquals("hola BOOM!", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionNoTarget, store.state.dictationNotice)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllSelectionCuttingAWordLeavesTheDraftAlone() = sessionTest { h ->
        assertEquals(CorrectionCommand.ReplaceAll("BOO", "BUN"), CorrectionParser.parse("no es BOO, es BUN"))
        assertEquals(CorrectionCommand.ReplaceAll("BOOM", "BUN"), CorrectionParser.parse("no es BOOM, es BUN"))

        val cutEnd = h.correctionStore(h.makeState(draft = "BOOM"))
        cutEnd.speakCorrection("no es BOO, es BUN", selection = TextSpan(0, 3))
        assertEquals("BOOM", cutEnd.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionUnchanged, cutEnd.state.dictationNotice)
        assertNull(cutEnd.state.dictationNoticeCount)
        assertNull(cutEnd.state.voiceCorrection.undo)

        val cutStart = h.correctionStore(h.makeState(draft = "XBOOM"))
        cutStart.speakCorrection("no es BOOM, es BUN", selection = TextSpan(1, 5))
        assertEquals("XBOOM", cutStart.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionUnchanged, cutStart.state.dictationNotice)
        assertNull(cutStart.state.voiceCorrection.undo)

        val aligned = h.correctionStore(h.makeState(draft = "XBOOM BOOM"))
        aligned.speakCorrection("no es BOOM, es BUN", selection = TextSpan(6, 10))
        assertEquals("XBOOM BUN", aligned.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, aligned.state.dictationNotice)
        assertEquals(1, aligned.state.dictationNoticeCount)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllSelectionWithoutMatchesNeverFallsBackToTheLastDictatedBlock() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BOOM")
        assertEquals(TextSpan(0, 9), store.state.voiceCorrection.lastDictatedSpan)

        store.speakCorrection("no es BOOM, es BUN", selection = TextSpan(0, 4))

        assertEquals("hola BOOM", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionUnchanged, store.state.dictationNotice)
        assertNull(store.state.dictationNoticeCount)
        assertNull(store.state.voiceCorrection.undo)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllMatchesStraightAndTypographicApostrophes() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("I don’t know, I don't care")
        store.speakCorrection("no es don't, es do")

        assertEquals("I do know, I do care", store.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, store.state.dictationNotice)
        assertEquals(2, store.state.dictationNoticeCount)

        val curlyTarget = h.correctionStore(h.makeState())
        curlyTarget.dictateIntoDraft("I don't know")
        curlyTarget.speakCorrection("no es don’t, es do")

        assertEquals("I do know", curlyTarget.state.draft)
        assertEquals(DictationFeature.Notice.CorrectionApplied, curlyTarget.state.dictationNotice)
        assertEquals(1, curlyTarget.state.dictationNoticeCount)
        h.skipInFlightEffects()
    }

    @Test fun replaceAllNoticeCountClearsOnExpiryDismissAndNextRecording() = sessionTest { h ->
        val clock = TestClock()
        val expired = h.correctionStore(h.makeState(), clock = clock)
        expired.dictateIntoDraft("hola BOOM y BOOM")
        expired.speakCorrection("no es BOOM, es BUN")
        assertEquals(2, expired.state.dictationNoticeCount)
        clock.advance(4.seconds)
        expired.receive(Action.Dictation(DictationFeature.Action.NoticeExpired(recording = expired.state.dictationRecording)))
        assertNull(expired.state.dictationNotice)
        assertNull(expired.state.dictationNoticeCount)

        val dismissed = h.correctionStore(h.makeState())
        dismissed.dictateIntoDraft("hola BOOM")
        dismissed.speakCorrection("no es BOOM, es BUN")
        assertEquals(1, dismissed.state.dictationNoticeCount)
        dismissed.send(Action.Dictation(DictationFeature.Action.ErrorDismissed))
        assertNull(dismissed.state.dictationNotice)
        assertNull(dismissed.state.dictationNoticeCount)

        val started = h.correctionStore(h.makeState())
        started.dictateIntoDraft("hola BOOM")
        started.speakCorrection("no es BOOM, es BUN")
        assertEquals(1, started.state.dictationNoticeCount)
        started.send(Action.micTapped)
        assertNull(started.state.dictationNotice)
        assertNull(started.state.dictationNoticeCount)
        h.skipInFlightEffects()
    }

    @Test fun chainedReplaceAllCorrectionsOverwriteTheUndoSnapshotAndMoveTheCaret() = sessionTest { h ->
        val store = h.correctionStore(h.makeState())
        store.dictateIntoDraft("hola BOOM y BOOM fin")
        store.speakCorrection("no es BOOM, es BUN")
        assertEquals("hola BUN y BUN fin", store.state.draft)
        assertEquals(2, store.state.dictationNoticeCount)
        assertEquals(TextSpan(0, "hola BUN y BUN fin".length), store.state.voiceCorrection.lastDictatedSpan)
        assertEquals("hola BUN y BUN".length, store.state.autocomplete.caretUTF16Offset)

        store.speakCorrection("no es BUN, es BIS")
        assertEquals("hola BIS y BIS fin", store.state.draft)
        assertEquals(2, store.state.dictationNoticeCount)

        store.speakCorrection("deshaz")
        assertEquals("One level only: back to the first ReplaceAll", "hola BUN y BUN fin", store.state.draft)
        store.speakCorrection("deshaz")
        assertEquals(DictationFeature.Notice.CorrectionNoUndo, store.state.dictationNotice)
        assertEquals("hola BUN y BUN fin", store.state.draft)
        h.skipInFlightEffects()
    }

    // endregion
}

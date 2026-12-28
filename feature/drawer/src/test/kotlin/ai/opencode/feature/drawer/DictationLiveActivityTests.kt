package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.store.PresentationAction
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.composer.DictationClient
import ai.opencode.feature.composer.DictationFeature
import ai.opencode.feature.composer.DictationRecordingServiceClient
import ai.opencode.feature.composer.DictationServiceState
import ai.opencode.feature.composer.DraftState
import ai.opencode.feature.composer.SharedDraftTarget
import ai.opencode.feature.drawer.HomeFeatureTestSupport.LockIsolated
import ai.opencode.feature.drawer.HomeFeatureTestSupport.append
import ai.opencode.feature.drawer.HomeFeatureTestSupport.detail
import ai.opencode.feature.drawer.HomeFeatureTestSupport.homeTest
import ai.opencode.feature.drawer.HomeFeatureTestSupport.receiveBounded
import ai.opencode.feature.drawer.HomeFeatureTestSupport.settle
import ai.opencode.feature.session.SessionFeature
import ai.opencode.feature.session.dictationHold
import ai.opencode.feature.session.hasLiveDictation
import ai.opencode.feature.session.isDictating
import ai.opencode.feature.session.sendingDictations
import ai.opencode.feature.session.withSendingDictations
import ai.opencode.feature.system.liveactivity.DictationActivityAttributes
import ai.opencode.feature.system.liveactivity.DictationCommand
import ai.opencode.feature.system.liveactivity.DictationLiveActivity
import ai.opencode.feature.system.liveactivity.DictationLiveActivityClient
import ai.opencode.feature.voice.VoiceFeature
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodeSession
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

class DictationLiveActivityTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://127.0.0.1:9", username = "opencode", password = "pw")
    private val first = OpenCodeSession(id = "ses_first", serverTitle = "First", projectID = "p", directory = "/work", updatedAt = Instant.ofEpochSecond(2_000))
    private val second = OpenCodeSession(id = "ses_second", serverTitle = "Second", projectID = "p", directory = "/work", updatedAt = Instant.ofEpochSecond(1_000))
    private val t0: Instant = Instant.ofEpochSecond(3_000)

    private fun home(): HomeFeature.State =
        HomeFeature.State(server, OpenCodeHomeSnapshot(projects = emptyList(), sessions = listOf(first, second), activeSessionIDs = emptySet()))
            .copy(transcriptCache = mapOf(first.id to emptyList(), second.id to emptyList()))
            .openingDetail(first, cachedItems = emptyList())

    private fun dictation(match: (DictationFeature.Action) -> Boolean): (HomeFeature.Action) -> Boolean = { action ->
        val presented = (action as? HomeFeature.Action.SessionDetail)?.action as? PresentationAction.Presented
        val dictation = (presented?.action as? SessionFeature.Action.Dictation)?.action
        dictation != null && match(dictation)
    }

    /**
     * A locked mic's recording shows the first session's activity, which keeps that title
     * while the second session is on screen. Stop there ends it and leaves the words in the
     * first session's draft; the second's composer is untouched and nothing is sent.
     */
    @Test
    fun aHandsFreeRecordingShowsItsActivityUntilStop() = homeTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val pushes = LockIsolated(listOf<DictationActivityAttributes.ContentState?>())
        val sent = LockIsolated(listOf<String>())
        val store = h.store(h.state { home() }) {
            this[Clock] = ImmediateClock()
            this[DateClient] = DateClient.constant(t0)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                homeAttention = { _, _, _ -> emptySet() },
                sendPrompt = { _, sessionID, _, _, _, _, _ -> sent.append(sessionID) },
            )
            this[DictationClient] = DictationClient(
                start = { feed },
                stop = {
                    feed.trySend("the words")
                    feed.close()
                },
            )
            this[DictationLiveActivityClient] = DictationLiveActivityClient(update = { content, _ -> pushes.append(content) }, endAll = {}, commands = { emptyFlow() })
        }
        store.exhaustive = false

        store.send(detail(SessionFeature.Action.micPressBegan))
        store.receive(detail(SessionFeature.Action.dictationReady))
        settle(20)
        assertTrue("a held mic goes out with its press", pushes.value.isEmpty())

        store.send(detail(SessionFeature.Action.micPressLocked))
        settle(20)
        val firstActivity = DictationActivityAttributes.ContentState(title = "First", startedAt = t0)
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(firstActivity), pushes.value)

        // The second session shows no dictation bar or words, and the activity keeps First's title.
        store.send(HomeFeature.Action.SessionTapped(second.id))
        assertEquals(second, store.state.sessionDetail?.session)
        assertEquals(false, store.state.sessionDetail?.isDictating)
        assertNull(store.state.sessionDetail?.dictationHold)
        assertEquals("", store.state.sessionDetail?.draft)
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(firstActivity), pushes.value)
        feed.trySend("the")
        store.receiveBounded(dictation { it is DictationFeature.Action.Updated }, "dictationUpdated")
        assertEquals("", store.state.sessionDetail?.draft)
        assertEquals("the", store.state.sessionDetail?.dictation?.hold?.text)
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(firstActivity), pushes.value)

        store.send(HomeFeature.Action.DictationCommandReceived(DictationCommand.Stop))
        store.receive(detail(SessionFeature.Action.dictationStopRequested))
        store.receiveBounded(dictation { it is DictationFeature.Action.Stopped }, "dictationStopped")
        store.receiveBounded(
            { action ->
                val delegate = (action.detailAction as? SessionFeature.Action.Delegate)?.delegate as? SessionFeature.Delegate.KeepDraft
                delegate?.target == SharedDraftTarget.Session(first.id) && delegate.draft.text == "the words"
            },
            "delegate.keepDraft(first)",
        )
        repeat(100) { if (pushes.value.size < 2) settle(1) }

        assertEquals(listOf(firstActivity, null), pushes.value)
        assertNull(store.state.dictationActivity)
        assertEquals(second, store.state.sessionDetail?.session)
        assertEquals("the words must not land in the second session", "", store.state.sessionDetail?.draft)
        assertEquals(true, store.state.sessionDetail?.items?.isEmpty())
        assertEquals("the words", store.withDependencies { store.state.sharedDrafts[SharedDraftTarget.Session(first.id)]?.text })
        assertTrue("Stop on the activity must not send", sent.value.isEmpty())

        // Back in the first session, its words are waiting in its composer.
        store.send(HomeFeature.Action.SessionTapped(first.id))
        assertEquals("the words", store.state.sessionDetail?.draft)
        assertEquals(false, store.state.sessionDetail?.isDictating)
        h.skipInFlightEffects()
    }

    /** A Stop that no recording receives (the app relaunched) ends the activity. */
    @Test
    fun aStopWithNoRecordingEndsTheActivity() = homeTest { h ->
        val pushes = LockIsolated(listOf<DictationActivityAttributes.ContentState?>())
        val store = h.store(h.state { home().copy(dictationActivity = DictationActivityAttributes.ContentState(title = "First", startedAt = t0)) }) {
            this[DateClient] = DateClient.constant(t0)
            this[DictationLiveActivityClient] = DictationLiveActivityClient(update = { content, _ -> pushes.append(content) }, endAll = {}, commands = { emptyFlow() })
        }
        store.exhaustive = false
        store.send(HomeFeature.Action.DictationCommandReceived(DictationCommand.Stop))
        store.finish()
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(null), pushes.value)
        assertNull(store.state.dictationActivity)
    }

    /**
     * A message from the first session still finalizing when the screen moves
     * on goes to that first session, never the next one; the recording started
     * there carries on hidden in the second, and returning to the first brings
     * the recording back with no message words in its composer.
     */
    @Test
    fun aFinalizingMessageStaysWithItsSessionAcrossASwitch() = homeTest { h ->
        val firstWords = Channel<String>(Channel.UNLIMITED)
        val secondWords = Channel<String>(Channel.UNLIMITED)
        val streams = LockIsolated(listOf(firstWords, secondWords))
        val sent = LockIsolated(listOf<String>())
        val store = h.store(h.state { home() }) {
            this[Clock] = ImmediateClock()
            this[DateClient] = DateClient.constant(t0)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                homeAttention = { _, _, _ -> emptySet() },
                sendPrompt = { _, sessionID, _, _, _, _, _ -> sent.append(sessionID) },
                waitForIdle = { _, _ -> },
                transcript = { _, _, _ -> emptyList() },
            )
            this[DictationClient] = DictationClient(
                start = {
                    synchronized(streams) {
                        val next = streams.value.first()
                        streams.setValue(streams.value.drop(1))
                        next
                    }
                },
                stop = { },
            )
        }
        store.exhaustive = false

        store.send(detail(SessionFeature.Action.micPressBegan))
        store.receive(detail(SessionFeature.Action.dictationReady))
        firstWords.trySend("first message")
        store.receiveBounded(dictation { it == DictationFeature.Action.Updated("first message", 0) }, "dictationUpdated(first message)")
        store.send(detail(SessionFeature.Action.micPressReleased))
        assertEquals(DictationFeature.Phase.Idle, store.state.sessionDetail?.dictation?.phase)
        assertEquals(first.id, store.state.sessionDetail?.dictation?.sendings?.lastOrNull()?.sessionID)
        store.send(detail(SessionFeature.Action.micPressBegan))
        store.receiveBounded(dictation { it == DictationFeature.Action.Ready }, "dictationReady")

        store.send(HomeFeature.Action.SessionTapped(second.id))
        assertEquals(second, store.state.sessionDetail?.session)
        firstWords.trySend("first message, all of it")
        firstWords.close()
        store.receiveBounded(dictation { it == DictationFeature.Action.Stopped(null, 0) }, "dictationStopped(nil, 0)")
        withTimeout(5.seconds) {
            while (sent.value.isEmpty()) {
                store.skipReceivedActions()
                delay(1)
            }
        }
        assertEquals(listOf(first.id), sent.value)
        assertNull(store.withDependencies { store.state.sharedDrafts[SharedDraftTarget.Session(first.id)] })
        // The second session shows no bar; the recording stays with the first.
        assertEquals(false, store.state.sessionDetail?.isDictating)
        assertEquals(true, store.state.sessionDetail?.hasLiveDictation)
        assertEquals("", store.state.sessionDetail?.draft)

        // Back in the first session, the recording is shown and no message words sit in its composer.
        store.send(HomeFeature.Action.SessionTapped(first.id))
        assertEquals(first, store.state.sessionDetail?.session)
        assertEquals("", store.state.sessionDetail?.draft)
        assertEquals(true, store.state.sessionDetail?.isDictating)
        h.skipInFlightEffects()
    }

    /**
     * Only hands-free once the mic is live, outside a call: a held mic shows nothing, and a call
     * that failed or dropped doesn't count as a call.
     */
    @Test fun onlyALiveHandsFreeRecordingOutsideACallShows() = homeTest { h ->
        var detail = requireNotNull(h.state { home() }.sessionDetail)
        fun edit(change: (DictationFeature.State) -> DictationFeature.State) { detail = detail.copy(dictation = change(detail.dictation)) }
        edit { it.copy(phase = DictationFeature.Phase.Preparing) }
        assertNull(liveActivityRecording(detail, detail.session?.title))
        edit { it.copy(phase = DictationFeature.Phase.Recording) }
        assertEquals(DictationLiveActivity.Recording(title = "First", serverID = server.id), liveActivityRecording(detail, detail.session?.title))
        edit { it.copy(hold = DictationFeature.Hold(text = "")) }
        assertNull(liveActivityRecording(detail, detail.session?.title))
        edit { it.copy(hold = it.hold?.copy(isLocked = true)) }
        assertNotNull(liveActivityRecording(detail, detail.session?.title))
        val call = h.state { VoiceFeature.State(server, first) }.withPhase(VoiceFeature.State.Phase.Live)
        detail = detail.copy(voice = call)
        assertNull(liveActivityRecording(detail, detail.session?.title))
        detail = detail.copy(voice = call.withPhase(VoiceFeature.State.Phase.Dropped))
        assertNotNull(liveActivityRecording(detail, detail.session?.title))
    }

    /**
     * A delivery job keeps the recording service and the Live Update up, titled with its origin
     * session, through a session switch; Cancel from the service discards its press, retires both
     * notifications and never posts.
     */
    @Test
    fun aSendingJobKeepsTheServiceAndActivityUpAcrossASessionSwitchUntilCancelled() = homeTest { h ->
        val feed = Channel<String>(Channel.UNLIMITED)
        val serviceStates = LockIsolated(listOf<DictationServiceState?>())
        val pushes = LockIsolated(listOf<DictationActivityAttributes.ContentState?>())
        val cancelled = LockIsolated(listOf<Int>())
        val sent = LockIsolated(listOf<String>())
        val store = h.store(h.state { home() }) {
            this[Clock] = ImmediateClock()
            this[DateClient] = DateClient.constant(t0)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                homeAttention = { _, _, _ -> emptySet() },
                sendPrompt = { _, sessionID, _, _, _, _, _ -> sent.append(sessionID) },
                waitForIdle = { _, _ -> },
                transcript = { _, _, _ -> emptyList() },
            )
            this[DictationClient] = DictationClient(
                begin = { 42 },
                start = { feed },
                stop = { },
                cancel = { cancelled.append(it) },
            )
            this[DictationLiveActivityClient] = DictationLiveActivityClient(
                update = { content, _ -> pushes.append(content) },
                endAll = {},
                commands = { emptyFlow() },
            )
            this[DictationRecordingServiceClient] = DictationRecordingServiceClient(
                update = { state -> serviceStates.append(state) },
                cancels = { emptyFlow() },
            )
        }
        store.exhaustive = false

        store.send(detail(SessionFeature.Action.micPressBegan))
        store.receiveBounded(dictation { it == DictationFeature.Action.Ready }, "dictationReady")
        feed.trySend("the words")
        store.receiveBounded(dictation { it == DictationFeature.Action.Updated("the words", 0) }, "dictationUpdated")
        store.send(detail(SessionFeature.Action.micPressReleased))
        assertEquals(DictationFeature.Phase.Idle, store.state.sessionDetail?.dictation?.phase)
        assertEquals(first.id, store.state.sessionDetail?.sendingDictations?.lastOrNull()?.sessionID)
        assertEquals(42, store.state.sessionDetail?.sendingDictations?.lastOrNull()?.press)
        settle(20)

        val sending = DictationActivityAttributes.ContentState(title = "First", startedAt = t0, sending = 0)
        assertEquals(
            listOf<DictationServiceState?>(
                DictationServiceState.Recording,
                DictationServiceState.Sending("First", 0),
            ),
            serviceStates.value,
        )
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(sending), pushes.value)

        // Moving to another session keeps the job, the service and the notification on First.
        store.send(HomeFeature.Action.SessionTapped(second.id))
        assertEquals(second, store.state.sessionDetail?.session)
        assertEquals(first.id, store.state.sessionDetail?.sendingDictations?.lastOrNull()?.sessionID)
        assertEquals("", store.state.sessionDetail?.draft)
        settle(20)
        assertEquals(DictationServiceState.Sending("First", 0), serviceStates.value.last())
        assertEquals(sending, pushes.value.last())

        // Cancel from the service discards the job's press; no prompt posts and both go away.
        store.send(HomeFeature.Action.DictationSendingCancelled(0))
        withTimeout(5.seconds) {
            while (cancelled.value.isEmpty() || serviceStates.value.last() != null || pushes.value.last() != null) {
                store.skipReceivedActions()
                delay(1)
            }
        }
        assertEquals(listOf(42), cancelled.value)
        assertTrue(store.state.sessionDetail?.sendingDictations.isNullOrEmpty())
        assertEquals("", store.state.sessionDetail?.draft)
        assertEquals(
            listOf<DictationServiceState?>(
                DictationServiceState.Recording,
                DictationServiceState.Sending("First", 0),
                null,
            ),
            serviceStates.value,
        )
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(sending, null), pushes.value)
        assertTrue("cancel must not send", sent.value.isEmpty())
        h.skipInFlightEffects()
    }

    /** Cancel on the Live Update's sending command discards the job's press without posting. */
    @Test
    fun aCancelFromTheLiveUpdateDiscardsTheSendingJobWithoutPosting() = homeTest { h ->
        val job = DictationFeature.Sending(
            recording = 0,
            press = 7,
            draft = DraftState(text = "Typed words"),
            delivery = OpenCodeDelivery.Steer,
            base = "Typed ",
            sessionID = first.id,
            origin = first,
        )
        val initial = home().let {
            it.copy(
                sessionDetail = it.sessionDetail!!.withSendingDictations(listOf(job)),
                dictationActivity = DictationActivityAttributes.ContentState(title = "First", startedAt = t0, sending = 0),
            )
        }
        val cancelled = LockIsolated(listOf<Int>())
        val serviceStates = LockIsolated(listOf<DictationServiceState?>())
        val pushes = LockIsolated(listOf<DictationActivityAttributes.ContentState?>())
        val sent = LockIsolated(listOf<String>())
        val store = h.store(initial) {
            this[DateClient] = DateClient.constant(t0)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                sendPrompt = { _, sessionID, _, _, _, _, _ -> sent.append(sessionID) },
            )
            this[DictationClient] = DictationClient(cancel = { cancelled.append(it) })
            this[DictationLiveActivityClient] = DictationLiveActivityClient(
                update = { content, _ -> pushes.append(content) },
                endAll = {},
                commands = { emptyFlow() },
            )
            this[DictationRecordingServiceClient] = DictationRecordingServiceClient(
                update = { state -> serviceStates.append(state) },
                cancels = { emptyFlow() },
            )
        }
        store.exhaustive = false

        store.send(HomeFeature.Action.DictationCommandReceived(DictationCommand.CancelSending(0)))
        withTimeout(5.seconds) {
            while (cancelled.value.isEmpty() || serviceStates.value.isEmpty() || pushes.value.isEmpty()) {
                store.skipReceivedActions()
                delay(1)
            }
        }
        assertEquals(listOf(7), cancelled.value)
        assertTrue(store.state.sessionDetail?.sendingDictations.isNullOrEmpty())
        assertEquals("", store.state.sessionDetail?.draft)
        assertNull(store.state.dictationActivity)
        assertEquals(listOf<DictationServiceState?>(null), serviceStates.value)
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(null), pushes.value)
        assertTrue("cancel must not send", sent.value.isEmpty())
        h.skipInFlightEffects()
    }

    /**
     * A sending job that fails without final words restores the typed base to its origin draft,
     * keeps the quiet notice, stops the service and retires the Live Update.
     */
    @Test
    fun aFailedSendingStopsTheServiceAndRetiresTheActivity() = homeTest { h ->
        val job = DictationFeature.Sending(
            recording = 0,
            press = 7,
            draft = DraftState(text = "Typed "),
            delivery = OpenCodeDelivery.Steer,
            base = "Typed ",
            sessionID = first.id,
            origin = first,
        )
        val initial = home().let {
            it.copy(
                sessionDetail = it.sessionDetail!!.withSendingDictations(listOf(job)),
                dictationActivity = DictationActivityAttributes.ContentState(title = "First", startedAt = t0, sending = 0),
            )
        }
        val serviceStates = LockIsolated(listOf<DictationServiceState?>())
        val pushes = LockIsolated(listOf<DictationActivityAttributes.ContentState?>())
        val store = h.store(initial) {
            this[Clock] = TestClock()
            this[DateClient] = DateClient.constant(t0)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("A failed dictation must not send") },
            )
            this[DictationLiveActivityClient] = DictationLiveActivityClient(
                update = { content, _ -> pushes.append(content) },
                endAll = {},
                commands = { emptyFlow() },
            )
            this[DictationRecordingServiceClient] = DictationRecordingServiceClient(
                update = { state -> serviceStates.append(state) },
                cancels = { emptyFlow() },
            )
        }
        store.exhaustive = false

        store.send(
            detail(
                SessionFeature.Action.dictationStopped(
                    errorMessage = null,
                    notice = DictationFeature.Notice.NoSpeech,
                    recording = 0,
                ),
            ),
        )
        assertEquals("Typed ", store.state.sessionDetail?.draft)
        assertNull(store.state.sessionDetail?.dictation?.error)
        assertEquals(DictationFeature.Notice.NoSpeech, store.state.sessionDetail?.dictation?.notice)
        assertTrue(store.state.sessionDetail?.sendingDictations.isNullOrEmpty())
        withTimeout(5.seconds) {
            while (serviceStates.value.isEmpty() || pushes.value.isEmpty()) {
                store.skipReceivedActions()
                delay(1)
            }
        }
        assertNull(store.state.dictationActivity)
        assertEquals(listOf<DictationServiceState?>(null), serviceStates.value)
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(null), pushes.value)
        h.skipInFlightEffects()
    }

    /** Cancel for a sending job no screen owns still retires its notification and service. */
    @Test
    fun aServiceCancelWithNoSendingJobRetiresTheNotificationAndService() = homeTest { h ->
        val pushes = LockIsolated(listOf<DictationActivityAttributes.ContentState?>())
        val serviceStates = LockIsolated(listOf<DictationServiceState?>())
        val store = h.store(
            h.state {
                home().copy(dictationActivity = DictationActivityAttributes.ContentState(title = "First", startedAt = t0, sending = 0))
            },
        ) {
            this[DateClient] = DateClient.constant(t0)
            this[DictationLiveActivityClient] = DictationLiveActivityClient(
                update = { content, _ -> pushes.append(content) },
                endAll = {},
                commands = { emptyFlow() },
            )
            this[DictationRecordingServiceClient] = DictationRecordingServiceClient(
                update = { state -> serviceStates.append(state) },
                cancels = { emptyFlow() },
            )
        }
        store.exhaustive = false

        store.send(HomeFeature.Action.DictationSendingCancelled(0))
        withTimeout(5.seconds) {
            while (pushes.value.isEmpty() || serviceStates.value.isEmpty()) {
                store.skipReceivedActions()
                delay(1)
            }
        }
        assertNull(store.state.dictationActivity)
        assertEquals(listOf<DictationActivityAttributes.ContentState?>(null), pushes.value)
        assertEquals(listOf<DictationServiceState?>(null), serviceStates.value)
        h.skipInFlightEffects()
    }

    /**
     * A new hands-free recording started while a delivery job is still sending takes over the
     * service and the Live Update as recording; cancelling the job meanwhile leaves them recording.
     */
    @Test
    fun aLiveRecordingOverASendingJobSwitchesTheServiceAndKeepsItAfterTheJobCancels() = homeTest { h ->
        val streams = ArrayDeque<Channel<String>>()
        val cancelled = LockIsolated(listOf<Int>())
        val sent = LockIsolated(listOf<String>())
        val serviceStates = LockIsolated(listOf<DictationServiceState?>())
        val pushes = LockIsolated(listOf<DictationActivityAttributes.ContentState?>())
        var press = 0
        val store = h.store(h.state { home() }) {
            this[Clock] = ImmediateClock()
            this[DateClient] = DateClient.constant(t0)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                homeAttention = { _, _, _ -> emptySet() },
                sendPrompt = { _, sessionID, _, _, _, _, _ -> sent.append(sessionID) },
                waitForIdle = { _, _ -> },
                transcript = { _, _, _ -> emptyList() },
            )
            this[DictationClient] = DictationClient(
                begin = { press++ },
                start = { streams.removeFirst() },
                stop = {},
                cancel = { cancelled.append(it) },
            )
            this[DictationLiveActivityClient] = DictationLiveActivityClient(
                update = { content, _ -> pushes.append(content) },
                endAll = {},
                commands = { emptyFlow() },
            )
            this[DictationRecordingServiceClient] = DictationRecordingServiceClient(
                update = { state -> serviceStates.append(state) },
                cancels = { emptyFlow() },
            )
        }
        store.exhaustive = false

        val feedA = Channel<String>(Channel.UNLIMITED)
        streams.addLast(feedA)
        store.send(detail(SessionFeature.Action.micPressBegan))
        store.receiveBounded(dictation { it == DictationFeature.Action.Ready }, "dictationReadyA")
        feedA.trySend("the words")
        store.receiveBounded(dictation { it == DictationFeature.Action.Updated("the words", 0) }, "dictationUpdatedA")
        store.send(detail(SessionFeature.Action.micPressReleased))
        settle(20)
        assertEquals(0, store.state.sessionDetail?.sendingDictations?.single()?.recording)
        assertEquals(DictationServiceState.Sending("First", 0), serviceStates.value.last())
        val sending = DictationActivityAttributes.ContentState(title = "First", startedAt = t0, sending = 0)
        assertEquals(sending, pushes.value.last())

        // Recording B starts over A's in-flight job: both the service and the Live Update follow B.
        val feedB = Channel<String>(Channel.UNLIMITED)
        streams.addLast(feedB)
        store.send(detail(SessionFeature.Action.micPressBegan))
        store.receiveBounded(dictation { it == DictationFeature.Action.Ready }, "dictationReadyB")
        store.send(detail(SessionFeature.Action.micPressLocked))
        settle(20)
        assertEquals(true, store.state.sessionDetail?.hasLiveDictation)
        assertEquals(DictationFeature.Phase.Recording, store.state.sessionDetail?.dictation?.phase)
        assertEquals(DictationServiceState.Recording, serviceStates.value.last())
        val recording = DictationActivityAttributes.ContentState(title = "First", startedAt = t0)
        assertEquals(recording, pushes.value.last())

        // Cancelling A while B records keeps the service and activity on B, never stopping them.
        store.send(HomeFeature.Action.DictationSendingCancelled(0))
        withTimeout(5.seconds) {
            while (cancelled.value.isEmpty() || store.state.sessionDetail?.sendingDictations?.isNotEmpty() == true) {
                store.skipReceivedActions()
                delay(1)
            }
        }
        assertEquals(listOf(0), cancelled.value)
        assertEquals(true, store.state.sessionDetail?.hasLiveDictation)
        assertEquals(DictationFeature.Phase.Recording, store.state.sessionDetail?.dictation?.phase)
        assertEquals(DictationServiceState.Recording, serviceStates.value.last())
        assertEquals(recording, pushes.value.last())
        assertTrue("cancel must not send", sent.value.isEmpty())
        h.skipInFlightEffects()
    }

    /**
     * A sending job that fails while another recording is live keeps the recording service,
     * notification and Live Update on that recording.
     */
    @Test
    fun aSendingJobFailingDuringANewRecordingLeavesTheServiceOnRecording() = homeTest { h ->
        val streams = ArrayDeque<Channel<String>>()
        val sent = LockIsolated(listOf<String>())
        val serviceStates = LockIsolated(listOf<DictationServiceState?>())
        val pushes = LockIsolated(listOf<DictationActivityAttributes.ContentState?>())
        var press = 0
        val store = h.store(h.state { home() }) {
            this[Clock] = ImmediateClock()
            this[DateClient] = DateClient.constant(t0)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                homeAttention = { _, _, _ -> emptySet() },
                sendPrompt = { _, sessionID, _, _, _, _, _ -> sent.append(sessionID) },
                waitForIdle = { _, _ -> },
                transcript = { _, _, _ -> emptyList() },
            )
            this[DictationClient] = DictationClient(
                begin = { press++ },
                start = { streams.removeFirst() },
                stop = {},
            )
            this[DictationLiveActivityClient] = DictationLiveActivityClient(
                update = { content, _ -> pushes.append(content) },
                endAll = {},
                commands = { emptyFlow() },
            )
            this[DictationRecordingServiceClient] = DictationRecordingServiceClient(
                update = { state -> serviceStates.append(state) },
                cancels = { emptyFlow() },
            )
        }
        store.exhaustive = false

        val feedA = Channel<String>(Channel.UNLIMITED)
        streams.addLast(feedA)
        store.send(detail(SessionFeature.Action.micPressBegan))
        store.receiveBounded(dictation { it == DictationFeature.Action.Ready }, "dictationReadyA")
        feedA.trySend("the words")
        store.receiveBounded(dictation { it == DictationFeature.Action.Updated("the words", 0) }, "dictationUpdatedA")
        store.send(detail(SessionFeature.Action.micPressReleased))
        settle(20)

        val feedB = Channel<String>(Channel.UNLIMITED)
        streams.addLast(feedB)
        store.send(detail(SessionFeature.Action.micPressBegan))
        store.receiveBounded(dictation { it == DictationFeature.Action.Ready }, "dictationReadyB")
        store.send(detail(SessionFeature.Action.micPressLocked))
        settle(20)
        assertEquals(DictationServiceState.Recording, serviceStates.value.last())
        val recording = DictationActivityAttributes.ContentState(title = "First", startedAt = t0)
        assertEquals(recording, pushes.value.last())

        store.send(detail(SessionFeature.Action.dictationStopped(errorMessage = "boom", recording = 0)))
        settle(20)
        assertTrue(store.state.sessionDetail?.sendingDictations.isNullOrEmpty())
        assertEquals(true, store.state.sessionDetail?.hasLiveDictation)
        assertEquals(DictationFeature.Phase.Recording, store.state.sessionDetail?.dictation?.phase)
        assertNull(store.state.sessionDetail?.dictation?.error)
        assertEquals(DictationServiceState.Recording, serviceStates.value.last())
        assertEquals(recording, pushes.value.last())
        assertTrue("a failed dictation must not send", sent.value.isEmpty())
        h.skipInFlightEffects()
    }
}

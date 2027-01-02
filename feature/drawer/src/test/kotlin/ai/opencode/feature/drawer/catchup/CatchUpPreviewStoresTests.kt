package ai.opencode.feature.drawer.catchup

import ai.opencode.feature.transcript.SessionSeenWatermark
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.CatchUpPreviewStores
import ai.opencode.feature.drawer.HomeDrawer
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.drawer.notingUnopenedCopy
import ai.opencode.feature.session.SessionFeature
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeTranscriptItem
import java.time.Instant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Rule
import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.experiments.key
import ai.opencode.core.motion.MotionTunables
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Store
import ai.opencode.core.store.TestStore
import ai.opencode.core.tuning.TuneValue
import ai.opencode.core.tuning.TuningStore
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.drawer.HomeLifecycle
import ai.opencode.feature.drawer.HomeLifecycleTracker
import ai.opencode.feature.drawer.HomeViewState
import ai.opencode.feature.drawer.InboxSidebarFeature
import ai.opencode.feature.drawer.HomeSnapshotDate
import ai.opencode.feature.drawer.container.SessionDrawerContainer
import ai.opencode.feature.drawer.container.rememberSessionDrawerController
import ai.opencode.feature.drawer.list.DrawerListShortcutKind
import ai.opencode.feature.drawer.list.DrawerListShortcutRow
import ai.opencode.feature.drawer.list.DrawerListShortcuts
import ai.opencode.feature.drawer.makeDetail
import ai.opencode.feature.drawer.motion.DrawerShortcutMotion
import ai.opencode.feature.drawer.motion.rememberDrawerKeyboardHold
import ai.opencode.feature.drawer.rememberHomeViewState
import ai.opencode.feature.session.from
import ai.opencode.feature.drawer.openingCatchUpCard
import ai.opencode.feature.drawer.persistingTranscriptCache
import ai.opencode.feature.drawer.publishingTranscript
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeLiveContentEvent
import ai.opencode.server.OpenCodeServerEvent
import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Apart from `CatchUpTests.kt` because the preview's real `Store` needs Android's main looper
 * (Robolectric). Android replaces the preview's state after composition (`commit()`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CatchUpPreviewStoresTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://localhost:9", username = "", password = "")
    private fun session(id: String, updated: Long) = OpenCodeSession(
        id = id, serverTitle = id, projectID = "p", directory = "/project",
        updatedAt = Instant.ofEpochSecond(updated), idleMilliseconds = 2_000, viewedMilliseconds = 1_000,
    )

    @Test
    fun previewStoresPreserveFirstFrameFlagAcrossSameSessionRefreshesAndResetOnNewSession() = DependencyValues.withValues(DependencyValues.testing()) {
        val newer = session("newer", 20)
        val older = session("older", 10)
        var state = HomeFeature.State(server, OpenCodeHomeSnapshot(projects = emptyList(), sessions = listOf(older, newer), activeSessionIDs = emptySet()))
        val previews = CatchUpPreviewStores()
        try {
            val store1 = previews.store(newer, state)
            assertFalse(store1.state.hasRenderedFirstContentFrame)
            store1.send(SessionFeature.Action.FirstContentFrameRendered)
            assertTrue(store1.state.hasRenderedFirstContentFrame)

            // Same session refreshed with updated transcript cache preserves hasRenderedFirstContentFrame.
            state = state.copy(transcriptCache = state.transcriptCache + ("newer" to listOf(OpenCodeTranscriptItem.UserText(id = "u1", text = "Updated preview"))))
            val store2 = previews.store(newer, state)
            previews.commit()
            assertSame(store1, store2)
            assertTrue("Same-session cache refresh preserves first-frame state", store2.state.hasRenderedFirstContentFrame)

            // Advancing to a different preview session resets hasRenderedFirstContentFrame for its new transcript.
            val store3 = previews.store(older, state)
            previews.commit()
            assertSame(store1, store3)
            assertFalse(store3.state.hasRenderedFirstContentFrame)
        } finally {
            previews.close()
        }
    }

    @Test fun catchUpPreviewRefreshesWhenPreviewTranscriptIsPrefetchedOrRefreshed() = runTest {
        val now = Instant.ofEpochSecond(100)
        val fixture = CatchUpTests()
        var initial = fixture.home()
        initial = initial.withCatchUp(CatchUpFeature.Stack(queue = listOf("waiting", "newer", "older"), returnSessionID = "read"))
        initial = initial.openingCatchUpCard().first

        val store = TestStore(initial, HomeFeature(), this) {
            this[Clock] = ImmediateClock()
            this[DateClient] = DateClient.constant(now)
            this[HomeSnapshotDate] = DateClient.constant(now)
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                transcript = { _, _, _ -> listOf(OpenCodeTranscriptItem.UserText(id = "u_refreshed", text = "Refreshed preview")) },
            )
        }

        val previews = CatchUpPreviewStores()
        val newer = store.state.sessions.first { it.id == "newer" }
        val preview = previews.store(newer, store.state)
        assertTrue(preview.state.items.isEmpty())
        assertEquals(0, store.state.previewRevision)

        // 1. Prefetching a session behind the preview card ("older") does not bump previewRevision.
        val olderItems = listOf(OpenCodeTranscriptItem.UserText(id = "u_older", text = "Older card"))
        store.send(HomeFeature.Action.TranscriptPrefetched(sessionID = "older", items = olderItems)) {
            store.withDependencies { it.publishingTranscript("older", olderItems).persistingTranscriptCache(including = "older") }
        }
        assertEquals(0, store.state.previewRevision)

        // 2. Prefetching the Catch Up preview session ("newer") bumps previewRevision.
        val prefetchedItems = listOf(OpenCodeTranscriptItem.UserText(id = "u_prefetched", text = "Prefetched preview"))
        store.send(HomeFeature.Action.TranscriptPrefetched(sessionID = "newer", items = prefetchedItems)) {
            store.withDependencies {
                it.publishingTranscript("newer", prefetchedItems).persistingTranscriptCache(including = "newer")
            }.copy(previewRevision = 1)
        }
        assertEquals(1, store.state.previewRevision)
        // The card re-reads its store when the revision changes.
        assertSame(preview, previews.store(newer, store.state))
        previews.commit()
        assertEquals(prefetchedItems, preview.state.items)

        // 3. Refreshing the cached transcript for "newer" bumps previewRevision again.
        val refreshedItems = listOf(OpenCodeTranscriptItem.UserText(id = "u_refreshed", text = "Refreshed preview"))
        store.send(HomeFeature.Action.DrawerRowPressed("newer")) { it.copy(refreshingTranscripts = setOf("newer"), fetchingTranscripts = setOf("newer")) }
        store.receive(HomeFeature.Action.CachedTranscriptRefreshed(sessionID = "newer", items = refreshedItems)) {
            store.withDependencies {
                it.copy(refreshingTranscripts = emptySet(), fetchingTranscripts = emptySet(), transcriptReadAt = it.transcriptReadAt + ("newer" to now))
                    .notingUnopenedCopy("newer")
                    .publishingTranscript("newer", refreshedItems)
                    .persistingTranscriptCache(including = "newer")
            }.copy(previewRevision = 2)
        }
        assertEquals(2, store.state.previewRevision)
        assertSame(preview, previews.store(newer, store.state))
        previews.commit()
        assertEquals(refreshedItems, preview.state.items)
        previews.close()
        store.finish()
    }

    /**
     * The next Catch Up card previews marked as it will open, so it doesn't jump to a divider once
     * it's promoted. Here rather than in `NewMessagesTests` because the preview's `Store` needs the
     * main looper, and the second card's state lands with `commit()` as it does after composition.
     */
    @Test
    fun catchUpPreviewMarksWhatArrivedLikeTheOpenCard() = DependencyValues.withValues(DependencyValues.testing()) {
        fun user(id: String) = OpenCodeTranscriptItem.UserText(id = id, text = id)
        fun reply(id: String) = OpenCodeTranscriptItem.AssistantMarkdown(id = id, text = "Reply $id")
        val next = session("next", 20)
        val copy = session("copy", 10)
        var home = HomeFeature.State(server, OpenCodeHomeSnapshot(projects = emptyList(), sessions = listOf(next, copy), activeSessionIDs = emptySet()))
        val seen = SessionFeature.State.session(server, next, cachedItems = listOf(user("n1")))
        home = home.copy(
            sessionSnapshots = mapOf(next.id to checkNotNull(SessionFeature.SwitchSnapshot.from(seen))),
            transcriptCache = mapOf(next.id to listOf(user("n1"), reply("n2")), copy.id to listOf(user("c1"), reply("c2"))),
            unopenedSeen = mapOf(copy.id to setOf("c1")),
        )
        val previews = CatchUpPreviewStores()
        try {
            val marked = previews.store(next, home).state.newMessages?.itemID
            val unopened = previews.store(copy, home).also { previews.commit() }.state.newMessages?.itemID
            val opened = home.makeDetail(next, cachedItems = home.transcriptCache[next.id]).second.newMessages?.itemID
            assertEquals("n2", opened)
            assertEquals(opened, marked)
            assertEquals("c2", unopened)
        } finally {
            previews.close()
        }
    }

    /**
     * Recreating the activity mid-stream (dark mode, font scale) keeps the live SSE connection on
     * `HomeLifecycle` instead of starting a new socket epoch. A real background-to-foreground
     * return after recreation still reconnects.
     */
    @Test
    fun activityRecreationKeepsLiveStreamAndContinuesStreamingReply() {
        val h = LifecycleHarness().setup()
        try {
            h.stream.trySend(OpenCodeServerEvent.Connected)
            h.pump()

            h.store.send(
                HomeFeature.Action.detail(
                    SessionFeature.Action.ContentBatch(
                        sessionID = h.streaming.id,
                        events = listOf(
                            OpenCodeLiveContentEvent.TextStarted(messageID = "msg_1", ordinal = 0),
                            OpenCodeLiveContentEvent.TextDelta(messageID = "msg_1", ordinal = 0, delta = "Line 1\n"),
                        ),
                    ),
                ),
            )
            h.await("Line 1\n") { h.store.state.sessionDetail?.liveText?.get("msg_1-text-0") == "Line 1\n" }

            // Simulate dark/light or font-scale recreation mid-stream.
            h.controller.recreate()
            h.pump()
            assertEquals("Activity recreation must not reconnect the event stream", 1, h.subscriptions)
            assertEquals("In-flight liveText accumulator survives activity recreation", "Line 1\n", h.store.state.sessionDetail?.liveText?.get("msg_1-text-0"))

            // Subsequent streamed deltas continue updating the reply immediately instead of freezing.
            h.store.send(
                HomeFeature.Action.detail(
                    SessionFeature.Action.ContentBatch(
                        sessionID = h.streaming.id,
                        events = listOf(OpenCodeLiveContentEvent.TextDelta(messageID = "msg_1", ordinal = 0, delta = "Line 2")),
                    ),
                ),
            )
            h.await("Line 1\nLine 2") {
                h.store.state.sessionDetail?.items?.filterIsInstance<OpenCodeTranscriptItem.AssistantMarkdown>()?.singleOrNull()?.text == "Line 1\nLine 2"
            }

            // A real background-to-foreground cycle still reconnects the stream.
            h.controller.pause().stop()
            h.pump()
            h.controller.start().resume()
            h.await("The stream reconnects") { h.subscriptions == 2 }
        } finally {
            h.close()
        }
    }

    @Test
    fun backgroundRecreationReturnsToForegroundAndReconnects() {
        val h = LifecycleHarness().setup()
        try {
            h.stream.trySend(OpenCodeServerEvent.Connected)
            h.pump()
            h.controller.pause().stop()
            h.pump()
            // A real background recreation doesn't compose the new activity until the return;
            // mounting then sees an already RESUMED lifecycle with the pending return retained.
            h.deferNextContent()
            h.controller.recreate()
            h.controller.start().resume()
            h.mountDeferredContent()
            h.await("Returning from the background after recreation reconnects the stream") { h.subscriptions == 2 }
        } finally {
            h.close()
        }
    }

    @Test
    fun lifecycleMountedAlreadyResumedDeliversThePendingReturn() {
        val h = LifecycleHarness().setup()
        try {
            // Recreation while resumed mounts the observer on an already RESUMED lifecycle; the
            // not-yet-live stream makes that pending return observable as a second subscription.
            h.controller.recreate()
            h.await("An observer mounted already RESUMED emits the pending return") { h.subscriptions == 2 }
        } finally {
            h.close()
        }
    }

    @Test
    fun configurationChangeInBackgroundKeepsThePendingReturn() {
        val h = LifecycleHarness().setup()
        try {
            h.controller.pause().stop()
            h.pump()
            // Robolectric applies changing=true pause/stop to an already stopped activity on
            // configurationChange; a real background configuration recreation destroys it
            // without those events, and the recreated observer mounts already RESUMED. Deferring
            // composition reproduces that and requires the registration catch-up to recover.
            h.deferNextContent()
            h.controller.recreate()
            h.controller.start().resume()
            h.mountDeferredContent()
            h.await("A configuration change in the background must not drop the return") { h.subscriptions == 2 }
        } finally {
            h.close()
        }
    }

    @Test
    fun aResumedRegistrationDeliversABackgroundPendingReturnOnce() {
        val tracker = HomeLifecycleTracker()
        assertEquals(HomeLifecycleTracker.Outcome(flushOnPause = true), tracker.onPause(changingConfigurations = false))
        assertEquals(HomeLifecycleTracker.Outcome(enteredBackground = true), tracker.onStop(changingConfigurations = false))
        assertTrue(tracker.leftActive)

        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onRegistered(resumed = false))
        assertTrue("A non-resumed registration leaves the return pending", tracker.leftActive)
        assertEquals(HomeLifecycleTracker.Outcome(becameActive = true), tracker.onRegistered(resumed = true))
        assertFalse(tracker.leftActive)
        assertEquals("A later resume does not duplicate the recovered return", HomeLifecycleTracker.Outcome(), tracker.onResume())
        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onRegistered(resumed = true))
    }

    @Test
    fun lifecycleTrackerKeepsTheReturnThroughConfigurationChanges() {
        val tracker = HomeLifecycleTracker()
        assertFalse(tracker.leftActive)
        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onRegistered(resumed = true))
        assertFalse(tracker.leftActive)

        // A foreground configuration change leaves no background side effect, but the return waits.
        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onPause(changingConfigurations = true))
        assertTrue(tracker.leftActive)
        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onStop(changingConfigurations = true))
        assertTrue("A configuration change keeps the return pending", tracker.leftActive)
        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onRegistered(resumed = false))
        assertTrue(tracker.leftActive)
        assertEquals(HomeLifecycleTracker.Outcome(becameActive = true), tracker.onRegistered(resumed = true))
        assertFalse(tracker.leftActive)
        assertEquals("The recovered return is not emitted again on resume", HomeLifecycleTracker.Outcome(), tracker.onResume())

        // In the background, a configuration change doesn't emit a second SceneEnteredBackground.
        assertEquals(HomeLifecycleTracker.Outcome(flushOnPause = true), tracker.onPause(changingConfigurations = false))
        assertEquals(HomeLifecycleTracker.Outcome(enteredBackground = true), tracker.onStop(changingConfigurations = false))
        assertTrue(tracker.leftActive)
        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onPause(changingConfigurations = true))
        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onStop(changingConfigurations = true))
        assertTrue("A background configuration change preserves leftActive", tracker.leftActive)
        assertEquals(HomeLifecycleTracker.Outcome(becameActive = true), tracker.onResume())
        assertFalse(tracker.leftActive)
        assertEquals(HomeLifecycleTracker.Outcome(), tracker.onResume())
    }

    private inner class LifecycleHarness {
        val now = Instant.ofEpochSecond(100)
        val streaming = session("ses_stream", 20)
        val snapshot = OpenCodeHomeSnapshot(
            projects = emptyList(),
            sessions = listOf(streaming),
            activeSessionIDs = setOf(streaming.id),
        )
        var subscriptions = 0
        val stream = Channel<OpenCodeServerEvent>(Channel.UNLIMITED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val deps = DependencyValues.testing().let { base ->
            DependencyValues.withValues(base) {
                DependencyValues.current
                    .with(Clock, ImmediateClock())
                    .with(DateClient, DateClient.constant(now))
                    .with(HomeSnapshotDate, DateClient.constant(now))
                    .with(
                        OpenCodeClient,
                        DependencyValues.current[OpenCodeClient].copy(
                            homeSnapshot = { snapshot },
                            getSession = { _, _ -> streaming },
                            transcript = { _, _, _ -> emptyList() },
                            events = {
                                subscriptions += 1
                                stream.receiveAsFlow()
                            },
                        ),
                    )
            }
        }
        val store: Store<HomeFeature.State, HomeFeature.Action> = DependencyValues.withValues(deps) {
            val base = HomeFeature.State(server, snapshot)
            val (next, detail) = base.makeDetail(streaming, cachedItems = emptyList())
            Store(next.copy(sessionDetail = detail), HomeFeature(), dependencies = deps, scope = scope)
        }
        val app: Application = RuntimeEnvironment.getApplication()
        private var deferNextContent = false
        private var deferredContentActivity: ComponentActivity? = null
        private fun mountHome(activity: ComponentActivity) {
            activity.setContent {
                val view = rememberHomeViewState(store, initiallyOpenDrawer = false)
                HomeLifecycle(store, view)
            }
        }
        private val callbacks: Application.ActivityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                val component = activity as? ComponentActivity ?: return
                if (deferNextContent) deferredContentActivity = component else mountHome(component)
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        val controller: ActivityController<ComponentActivity>

        init {
            app.registerActivityLifecycleCallbacks(callbacks)
            controller = Robolectric.buildActivity(ComponentActivity::class.java)
        }

        fun deferNextContent() {
            deferNextContent = true
        }

        fun mountDeferredContent() {
            val activity = checkNotNull(deferredContentActivity) { "No activity awaited deferred content" }
            deferredContentActivity = null
            deferNextContent = false
            mountHome(activity)
        }

        fun setup(): LifecycleHarness {
            controller.setup()
            await("Initial launch opens exactly one event stream") { subscriptions == 1 }
            return this
        }

        fun pump() = repeat(4) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20)) }

        /** Pumps frames until [condition] holds, failing the test instead of waiting forever. */
        fun await(what: String, condition: () -> Boolean) {
            repeat(50) {
                if (condition()) return
                pump()
            }
            assertTrue("$what (subscriptions=$subscriptions)", condition())
        }

        fun close() {
            app.unregisterActivityLifecycleCallbacks(callbacks)
            deferredContentActivity = null
            deferNextContent = false
            controller.pause().stop().destroy()
            store.close()
            scope.cancel()
            stream.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun whatsNewRowSurvivesABouncyLayoutSpringWhenCatchUpAppears() = runTest {
        val tuning = TuningStore.shared
        val wasEnabled = tuning.isEnabled
        val bounce = MotionTunables.layoutSpring.bounce.key
        try {
            tuning.setEnabled(true)
            tuning.set(bounce, TuneValue.Number(0.4))
            val clock = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext + clock)
            launch(clock) { recomposer.runRecomposeAndApplyChanges() }
            var shortcuts by mutableStateOf(DrawerListShortcuts(showsWhatsNew = true))
            val controller = Robolectric.buildActivity(ComponentActivity::class.java)
            try {
                controller.setup()
                controller.get().setContent(recomposer) {
                    OpenCodeAppTheme {
                        DrawerListShortcutRow(
                            kind = DrawerListShortcutKind.WhatsNew,
                            motion = DrawerShortcutMotion(),
                            shortcuts = shortcuts,
                            animates = true,
                            exitDelay = 0.0,
                            reducedMotion = false,
                            openCatchUp = {},
                            markAllRead = {},
                            openWhatsNew = {},
                            hideWhatsNew = {},
                        )
                    }
                }
                runCurrent()
                shortcuts = shortcuts.copy(catchUpCount = 1)
                for (frame in 1..60) {
                    Snapshot.sendApplyNotifications()
                    runCurrent()
                    clock.sendFrame(frame * 16_000_000L)
                    runCurrent()
                }
            } finally {
                recomposer.cancel()
                controller.pause().stop().destroy()
            }
        } finally {
            tuning.reset(bounce)
            tuning.setEnabled(wasEnabled)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun theListScrollsAgainAfterTheDrawerClosesUnderAFinger() {
        for ((inbox, sidebar) in listOf(false to false, true to false, false to true, true to true)) {
            val case = "inbox=$inbox sidebar=$sidebar"
            DependencyValues.withValues(DependencyValues.testing()) {
                shared(InboxSidebarFeature.experiment.key).set(inbox)
                val sessions = (0 until 40).map { session("s$it", updated = it.toLong()) }
                val state = HomeFeature.State(server, OpenCodeHomeSnapshot(projects = emptyList(), sessions = sessions, activeSessionIDs = emptySet()))
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val store = Store(state, HomeFeature(), dependencies = DependencyValues.current, scope = scope)
                val home = HomeViewState(store, initiallyOpenDrawer = true)
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                val view = ComposeView(controller.get())
                controller.get().setContentView(view)
                fun pump(milliseconds: Long) {
                    repeat((milliseconds / 16).toInt()) {
                        Snapshot.sendApplyNotifications()
                        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
                        (view.getChildAt(0) as? RootForTest)?.measureAndLayoutForTest()
                    }
                }
                var downAt = 0L
                fun touch(action: Int, y: Float) {
                    if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
                    val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, 60f, y, 0)
                    view.dispatchTouchEvent(event)
                    event.recycle()
                    pump(16)
                }
                try {
                    view.setContent {
                        OpenCodeAppTheme {
                            SessionDrawerContainer(
                                controller = rememberSessionDrawerController(initiallyPresented = !sidebar),
                                isPresented = !sidebar && home.isSessionDrawerPresented,
                                onPresentationChanged = { home.isSessionDrawerPresented = it },
                                width = 260.dp,
                                sidebarShown = if (sidebar) home.isSessionDrawerPresented else null,
                                reducedMotion = false,
                                catchUp = null,
                                catchUpProxy = remember { CatchUpStageProxy() },
                                keyboardHold = rememberDrawerKeyboardHold(home.keyboardMonitor),
                                panRegions = home.panRegions,
                                content = { Box(Modifier.fillMaxSize()) },
                                drawer = { HomeDrawer(store, home) },
                                chrome = {},
                                preview = { _, _ -> },
                            )
                        }
                    }
                    pump(1_000)
                    assertEquals("$case: at the top", 0f, home.headerScroll.scrolledUnderHeader)

                    touch(MotionEvent.ACTION_DOWN, 200f)
                    touch(MotionEvent.ACTION_MOVE, 230f)
                    home.isSessionDrawerPresented = false
                    touch(MotionEvent.ACTION_MOVE, 260f)
                    pump(2_000)
                    touch(MotionEvent.ACTION_UP, 260f)
                    pump(500)

                    home.isSessionDrawerPresented = true
                    pump(2_000)
                    assertEquals("$case: still at the top", 0f, home.headerScroll.scrolledUnderHeader)

                    touch(MotionEvent.ACTION_DOWN, 300f)
                    for (y in listOf(260f, 220f, 180f, 140f)) touch(MotionEvent.ACTION_MOVE, y)
                    touch(MotionEvent.ACTION_UP, 140f)
                    pump(1_000)
                    assertTrue("$case: the swipe scrolls the list", home.headerScroll.scrolledUnderHeader > 0f)
                } finally {
                    controller.pause().stop().destroy()
                    store.close()
                    scope.cancel()
                    shared(InboxSidebarFeature.experiment.key).set(false)
                    shadowOf(Looper.getMainLooper()).idle()
                }
            }
        }
    }
}

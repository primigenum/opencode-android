package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeFeatureTestSupport.Harness
import ai.opencode.feature.drawer.HomeFeatureTestSupport.detail
import ai.opencode.feature.drawer.HomeFeatureTestSupport.homeTest
import ai.opencode.feature.session.SessionFeature
import ai.opencode.feature.session.SessionSheetFeature
import ai.opencode.feature.session.isDraft
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.ServerCapabilities
import java.time.Instant
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Each `TestStore` has its own shared store. */
class SessionSheetTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://localhost:9", username = "", password = "")
    private fun session(id: String = "ses_sheet", title: String = "Sheet") =
        OpenCodeSession(id = id, serverTitle = title, projectID = "prj", directory = "/work/app", updatedAt = Instant.ofEpochSecond(100))

    private fun key(id: String) = "${server.persistenceID}|$id"

    private fun delegate(d: SessionFeature.Delegate) = HomeFeature.Action.detail(SessionFeature.Action.Delegate(d))

    /** Home with [old] open and its sheet ready to restart, plus [pins] already pinned. */
    private fun Harness.restartHome(
        old: OpenCodeSession,
        fresh: OpenCodeSession,
        pins: List<String>,
        capabilities: ServerCapabilities = ServerCapabilities.forVersion("1.18.32"),
    ): HomeFeature.State = state {
        val initial = HomeFeature.State(server, OpenCodeHomeSnapshot(projects = emptyList(), sessions = listOf(old), activeSessionIDs = emptySet()))
            .updatingPinnedSessionKeys { pins }
            .markingReadLocally(old)
        initial.copy(
            sessionDetail = SessionFeature.State.session(server = server, session = old, cachedItems = emptyList()).copy(
                sessionSheet = SessionSheetFeature.State(
                    server = server,
                    sessionID = old.id,
                    sessionTitle = old.serverTitle,
                    directory = old.directory,
                    capabilities = capabilities,
                ),
            ),
            transcriptCache = initial.transcriptCache + (fresh.id to emptyList()),
        )
    }

    /** Drives the sheet's Restart confirmation to [decision] and lets every resulting effect run. */
    private suspend fun TestStore<HomeFeature.State, HomeFeature.Action>.restart(decision: SessionSheetFeature.RestartDecision) {
        exhaustive = false
        send(detail(SessionFeature.Action.SessionMenu(SessionSheetFeature.Action.RestartTapped)))
        skipReceivedActions()
        send(detail(SessionFeature.Action.SessionMenu(SessionSheetFeature.Action.RestartChoice(decision))))
        skipReceivedActions()
        repeat(20) {
            skipReceivedActions()
            yield()
        }
    }

    @Test
    fun homeOpensForksAndRoutesSheetActionsThroughTheDrawerPaths() = runTest {
        val open = session()
        val forked = session("ses_fork", title = "Sheet (fork)")
        var state = HomeFeature.State(server, OpenCodeHomeSnapshot(projects = emptyList(), sessions = listOf(open), activeSessionIDs = emptySet()))
        state = state.copy(sessionDetail = SessionFeature.State.session(server = server, session = open, cachedItems = emptyList()))
        state = state.markingReadLocally(open)
        state = state.copy(transcriptCache = state.transcriptCache + (forked.id to emptyList()))
        val deleted = Collections.synchronizedList(mutableListOf<String>())
        val store = TestStore(state, HomeFeature(), backgroundScope) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                viewSession = { _, _, _ -> },
                deleteSession = { _, id -> deleted += id },
            )
        }
        store.exhaustive = false

        store.send(delegate(SessionFeature.Delegate.TogglePin(open.id)))
        store.receive({ it is HomeFeature.Action.TogglePin }, "togglePin")
        assertTrue(store.state.isPinned(open.id))
        store.send(delegate(SessionFeature.Delegate.ToggleRead(open.id)))
        store.receive({ it is HomeFeature.Action.MarkUnread }, "markUnread")
        assertTrue(store.state.isUnread(open))
        store.send(delegate(SessionFeature.Delegate.ToggleMute(open.id)))
        store.receive({ it is HomeFeature.Action.ToggleMute }, "toggleMute")
        assertTrue(store.state.isMuted(open.id))

        store.send(delegate(SessionFeature.Delegate.OpenSession(forked)))
        store.receive({ it is HomeFeature.Action.SessionTapped }, "sessionTapped")
        assertEquals(listOf(forked.id, open.id), store.state.sessions.map { it.id })
        assertEquals(forked.id, store.state.sessionDetail?.session?.id)

        store.send(delegate(SessionFeature.Delegate.DeleteSession(forked.id)))
        store.receive({ it == HomeFeature.Action.DeleteSessionConfirmed }, "deleteSessionConfirmed")
        store.receive({ it is HomeFeature.Action.DeleteSessionResponse }, "deleteSessionResponse")
        assertEquals(listOf(forked.id), deleted.toList())
        assertEquals(listOf(open.id), store.state.sessions.map { it.id })
        assertEquals(true, store.state.sessionDetail?.isDraft)
    }

    @Test
    fun restartOpensTheNewSessionWhenTheOldSessionsDeletionEventArrivesFirst() = homeTest { h ->
        val old = session()
        val fresh = session("ses_restarted")
        val deleted = Collections.synchronizedList(mutableListOf<String>())
        val deleteStarted = CompletableDeferred<Unit>()
        val deleteGate = CompletableDeferred<Unit>()
        val state = h.state {
            val initial = HomeFeature.State(server, OpenCodeHomeSnapshot(projects = emptyList(), sessions = listOf(old), activeSessionIDs = emptySet()))
                .markingReadLocally(old)
            initial.copy(
                sessionDetail = SessionFeature.State.session(server = server, session = old, cachedItems = emptyList()).copy(
                    sessionSheet = SessionSheetFeature.State(
                        server = server,
                        sessionID = old.id,
                        sessionTitle = old.serverTitle,
                        directory = old.directory,
                        capabilities = ServerCapabilities.forVersion("1.18.32"),
                    ),
                ),
                transcriptCache = initial.transcriptCache + (fresh.id to emptyList()),
            )
        }
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                viewSession = { _, _, _ -> },
                createSession = { _, _, _ -> fresh },
                renameSession = { _, _, _ -> },
                deleteSession = { _, id ->
                    deleted += id
                    deleteStarted.complete(Unit)
                    deleteGate.await()
                },
            )
        }
        store.exhaustive = false

        store.send(detail(SessionFeature.Action.SessionMenu(SessionSheetFeature.Action.RestartTapped)))
        store.skipReceivedActions()
        store.send(detail(SessionFeature.Action.SessionMenu(SessionSheetFeature.Action.RestartChoice(SessionSheetFeature.RestartDecision.Delete))))
        store.skipReceivedActions()
        deleteStarted.await()
        // The server can push the old session's deletion before the restart effect gets its answer.
        store.send(HomeFeature.Action.ServerEvent(OpenCodeServerEvent.SessionDeleted(old.id)))
        deleteGate.complete(Unit)
        repeat(20) {
            store.skipReceivedActions()
            yield()
        }

        assertEquals(listOf(old.id), deleted.toList())
        assertEquals(fresh.id, store.state.sessionDetail?.session?.id)
        assertEquals(false, store.state.sessionDetail?.isDraft)
    }

    @Test
    fun restartDeleteMovesThePinToTheSamePosition() = homeTest { h ->
        val old = session()
        val fresh = session("ses_restarted")
        val deleted = Collections.synchronizedList(mutableListOf<String>())
        val pins = listOf(key("ses_a"), key(old.id), key("ses_b"))
        val state = h.restartHome(old, fresh, pins)
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                viewSession = { _, _, _ -> },
                createSession = { _, _, _ -> fresh },
                renameSession = { _, _, _ -> },
                deleteSession = { _, id -> deleted += id },
            )
        }

        store.restart(SessionSheetFeature.RestartDecision.Delete)

        assertEquals(listOf(old.id), deleted.toList())
        assertEquals(listOf(key("ses_a"), key(fresh.id), key("ses_b")), store.state.pinnedSessionKeys)
        assertEquals(store.state.pinnedSessionKeys, h.shared(SharedKeys.pinnedSessionKeys))
        assertFalse(store.state.isPinned(old.id))
        assertTrue(store.state.isPinned(fresh.id))
        assertTrue(store.state.restartPinned.isEmpty())
        assertEquals(fresh.id, store.state.sessionDetail?.session?.id)
    }

    @Test
    fun restartTransfersThePinWhenTheDeletionEventArrivesFirst() = homeTest { h ->
        val old = session()
        val fresh = session("ses_restarted")
        val deleteStarted = CompletableDeferred<Unit>()
        val deleteGate = CompletableDeferred<Unit>()
        val state = h.restartHome(old, fresh, listOf(key("ses_a"), key(old.id), key("ses_b")))
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                viewSession = { _, _, _ -> },
                createSession = { _, _, _ -> fresh },
                renameSession = { _, _, _ -> },
                deleteSession = { _, _ ->
                    deleteStarted.complete(Unit)
                    deleteGate.await()
                },
            )
        }
        store.exhaustive = false

        store.send(detail(SessionFeature.Action.SessionMenu(SessionSheetFeature.Action.RestartTapped)))
        store.skipReceivedActions()
        store.send(detail(SessionFeature.Action.SessionMenu(SessionSheetFeature.Action.RestartChoice(SessionSheetFeature.RestartDecision.Delete))))
        store.skipReceivedActions()
        deleteStarted.await()
        // The server can push the old session's deletion before the restart effect gets its answer.
        store.send(HomeFeature.Action.ServerEvent(OpenCodeServerEvent.SessionDeleted(old.id)))
        assertEquals(listOf(key("ses_a"), key("ses_b")), store.state.pinnedSessionKeys)
        deleteGate.complete(Unit)
        repeat(20) {
            store.skipReceivedActions()
            yield()
        }

        assertEquals(listOf(key("ses_a"), key(fresh.id), key("ses_b")), store.state.pinnedSessionKeys)
        assertEquals(store.state.pinnedSessionKeys, h.shared(SharedKeys.pinnedSessionKeys))
        assertFalse(store.state.isPinned(old.id))
        assertTrue(store.state.isPinned(fresh.id))
        assertTrue(store.state.restartPinned.isEmpty())
        assertEquals(fresh.id, store.state.sessionDetail?.session?.id)
    }

    @Test
    fun restartArchiveMovesThePinAndDropsTheOldKey() = homeTest { h ->
        val old = session()
        val fresh = session("ses_restarted")
        val archived = Collections.synchronizedList(mutableListOf<String>())
        val state = h.restartHome(
            old,
            fresh,
            listOf(key("ses_a"), key(old.id), key("ses_b")),
            capabilities = ServerCapabilities.forVersion("2.1.0"),
        )
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                viewSession = { _, _, _ -> },
                createSession = { _, _, _ -> fresh },
                renameSession = { _, _, _ -> },
                archiveSession = { _, id -> archived += id },
            )
        }

        store.restart(SessionSheetFeature.RestartDecision.Archive)

        assertEquals(listOf(old.id), archived.toList())
        assertEquals(listOf(key("ses_a"), key(fresh.id), key("ses_b")), store.state.pinnedSessionKeys)
        assertEquals(store.state.pinnedSessionKeys, h.shared(SharedKeys.pinnedSessionKeys))
        assertFalse(store.state.isPinned(old.id))
        assertTrue(store.state.isPinned(fresh.id))
        assertTrue(store.state.restartPinned.isEmpty())
        assertEquals(fresh.id, store.state.sessionDetail?.session?.id)
    }

    @Test
    fun restartWithoutPinDoesNotPinTheNewSession() = homeTest { h ->
        val old = session()
        val fresh = session("ses_restarted")
        val pins = listOf(key("ses_a"), key("ses_b"))
        val state = h.restartHome(old, fresh, pins)
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                viewSession = { _, _, _ -> },
                createSession = { _, _, _ -> fresh },
                renameSession = { _, _, _ -> },
                deleteSession = { _, _ -> },
            )
        }

        store.restart(SessionSheetFeature.RestartDecision.Delete)

        assertEquals(pins, store.state.pinnedSessionKeys)
        assertEquals(pins, h.shared(SharedKeys.pinnedSessionKeys))
        assertFalse(store.state.isPinned(old.id))
        assertFalse(store.state.isPinned(fresh.id))
        assertTrue(store.state.restartPinned.isEmpty())
        assertEquals(fresh.id, store.state.sessionDetail?.session?.id)
    }

    @Test
    fun restartCreateFailureDropsTheSnapshotWithoutTransferringThePin() = homeTest { h ->
        val old = session()
        val fresh = session("ses_restarted")
        val pins = listOf(key("ses_a"), key(old.id), key("ses_b"))
        val state = h.restartHome(old, fresh, pins)
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                viewSession = { _, _, _ -> },
                createSession = { _, _, _ -> throw OpenCodeClientError(message = "Server busy", statusCode = 503) },
            )
        }

        store.restart(SessionSheetFeature.RestartDecision.Delete)

        assertEquals(pins, store.state.pinnedSessionKeys)
        assertEquals(pins, h.shared(SharedKeys.pinnedSessionKeys))
        assertFalse(store.state.isPinned(fresh.id))
        assertTrue(store.state.restartPinned.isEmpty())
        assertEquals(old.id, store.state.sessionDetail?.session?.id)
        assertEquals("Server busy", store.state.sessionDetail?.sessionSheet?.failure?.message)
    }

    @Test
    fun restartReplaceFailureDropsTheSnapshotAndKeepsTheOldPin() = homeTest { h ->
        val old = session()
        val fresh = session("ses_restarted")
        val pins = listOf(key("ses_a"), key(old.id), key("ses_b"))
        val state = h.restartHome(old, fresh, pins)
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                viewSession = { _, _, _ -> },
                createSession = { _, _, _ -> fresh },
                renameSession = { _, _, _ -> },
                deleteSession = { _, _ -> throw OpenCodeClientError(message = "Delete unavailable") },
            )
        }

        store.restart(SessionSheetFeature.RestartDecision.Delete)

        assertEquals(pins, store.state.pinnedSessionKeys)
        assertEquals(pins, h.shared(SharedKeys.pinnedSessionKeys))
        assertFalse(store.state.isPinned(fresh.id))
        assertTrue(store.state.isPinned(old.id))
        assertTrue(store.state.restartPinned.isEmpty())
        assertEquals(old.id, store.state.sessionDetail?.session?.id)
        assertTrue(store.state.sessionDetail?.sessionSheet?.failure != null)
    }
}

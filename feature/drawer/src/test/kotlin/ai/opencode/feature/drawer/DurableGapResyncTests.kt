package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeFeature.Action
import ai.opencode.feature.drawer.HomeFeatureTestSupport.Harness
import ai.opencode.feature.drawer.HomeFeatureTestSupport.LockIsolated
import ai.opencode.feature.drawer.HomeFeatureTestSupport.date
import ai.opencode.feature.drawer.HomeFeatureTestSupport.homeTest
import ai.opencode.feature.drawer.HomeFeatureTestSupport.receiveDetail
import ai.opencode.feature.drawer.HomeFeatureTestSupport.session
import ai.opencode.feature.drawer.HomeFeatureTestSupport.settle
import ai.opencode.feature.drawer.HomeFeatureTestSupport.snapshot
import ai.opencode.feature.session.SessionFeature
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodeSessionFamily
import ai.opencode.server.model.OpenCodeTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * A durable stream gap (`DurableGap`) settles the affected state from REST: a bounded home
 * snapshot, a dirty mark for a cached background session, and a bounded page read for the open
 * one. Nothing here assumes server replay.
 */
class DurableGapResyncTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://127.0.0.1:9", username = "opencode", password = "pw")

    private fun Harness.quietStore(
        state: HomeFeature.State,
        homeSnapshots: LockIsolated<Int>,
        sessionReads: LockIsolated<Int>,
        transcriptReads: LockIsolated<List<Pair<String, Int>>>,
        fresh: List<OpenCodeTranscriptItem>,
        snapshotSessions: List<ai.opencode.server.model.OpenCodeSession>,
        sessionToRead: ai.opencode.server.model.OpenCodeSession,
    ) = store(state) {
        this[Clock] = ImmediateClock()
        this[OpenCodeClient] = OpenCodeClient.testValue.copy(
            homeSnapshot = { _ -> homeSnapshots.update { it + 1 }; snapshot(snapshotSessions) },
            getSession = { _, _ -> sessionReads.update { it + 1 }; sessionToRead },
            transcript = { _, id, limit -> transcriptReads.update { it + (id to limit) }; fresh },
            familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList()) },
            pendingInputs = { _, _ -> emptyList() },
            sessionFamily = { _, root -> OpenCodeSessionFamily(listOf(root), emptySet()) },
            runningShells = { _, _ -> emptyList() },
            modelCatalog = { _, _ -> OpenCodeModelCatalog(models = emptyList(), defaultModel = null) },
            homeAttention = { _, _, _ -> emptySet() },
            viewSession = { _, _, _ -> },
        )
    }.also { it.exhaustive = false }

    @Test
    fun aDurableGapResyncsTheOpenSessionWithABoundedPageReadAndRefreshesHome() = homeTest { h ->
        val open = session("ses_open", title = "Open", updatedAt = date(10))
        val fresh = listOf<OpenCodeTranscriptItem>(OpenCodeTranscriptItem.UserText(id = "m_fresh", text = "Fresh"))
        val state = h.state {
            HomeFeature.State(server, snapshot(listOf(open))).copy(
                sessionDetail = SessionFeature.State.session(server, open, cachedItems = emptyList()).copy(streamIsHealthy = true),
            )
        }
        val snapshots = LockIsolated(0)
        val sessionReads = LockIsolated(0)
        val transcriptReads = LockIsolated(listOf<Pair<String, Int>>())
        val store = h.quietStore(state, snapshots, sessionReads, transcriptReads, fresh, listOf(open), open)

        store.send(Action.ServerEvent(OpenCodeServerEvent.DurableGap(open.id)))
        store.receiveDetail(SessionFeature.Action.RefreshRequested::class)
        repeat(6) {
            settle()
            store.skipReceivedActions()
        }

        assertEquals("Home re-read its bounded snapshot", 1, snapshots.value)
        assertEquals("The open session was re-read", 1, sessionReads.value)
        assertEquals(
            "The reread is a bounded page, not a replay or full history",
            listOf(open.id to SessionFeature.initialFetchLimit),
            transcriptReads.value,
        )
        assertEquals(listOf("m_fresh"), store.state.sessionDetail?.items?.map { it.id })
        h.skipInFlightEffects()
    }

    @Test
    fun aDurableGapForACachedBackgroundSessionMarksItDirtyAndRefreshesItsBoundedCache() = homeTest { h ->
        val open = session("ses_open", title = "Open", updatedAt = date(10))
        val cached = session("ses_cached", title = "Cached", updatedAt = date(5))
        val fresh = listOf<OpenCodeTranscriptItem>(OpenCodeTranscriptItem.UserText(id = "m_cached", text = "Cached fresh"))
        val state = h.state {
            HomeFeature.State(server, snapshot(listOf(open, cached))).copy(
                sessionDetail = SessionFeature.State.session(server, open, cachedItems = emptyList()).copy(streamIsHealthy = true),
                transcriptCache = mapOf(cached.id to listOf(OpenCodeTranscriptItem.UserText(id = "m_old", text = "Old"))),
            )
        }
        val snapshots = LockIsolated(0)
        val sessionReads = LockIsolated(0)
        val transcriptReads = LockIsolated(listOf<Pair<String, Int>>())
        val store = h.quietStore(state, snapshots, sessionReads, transcriptReads, fresh, listOf(open, cached), open)

        store.send(Action.ServerEvent(OpenCodeServerEvent.DurableGap(cached.id)))
        assertTrue("The cached session is marked dirty instead of read inline", cached.id in store.state.dirtyCachedTranscriptIDs)
        repeat(6) {
            settle()
            store.skipReceivedActions()
        }

        assertEquals(1, snapshots.value)
        assertEquals("The open session was not the gap's aggregate", 0, sessionReads.value)
        assertEquals(
            "The dirty cache drains with a bounded page read",
            listOf(cached.id to SessionFeature.initialFetchLimit),
            transcriptReads.value,
        )
        assertFalse(cached.id in store.state.dirtyCachedTranscriptIDs)
        assertEquals(fresh, store.state.transcriptCache[cached.id])
        h.skipInFlightEffects()
    }

    @Test
    fun aDurableGapForAnUnknownAggregateOnlyRefreshesTheBoundedHomeSnapshot() = homeTest { h ->
        val open = session("ses_open", title = "Open", updatedAt = date(10))
        val state = h.state {
            HomeFeature.State(server, snapshot(listOf(open))).copy(
                sessionDetail = SessionFeature.State.session(server, open, cachedItems = emptyList()).copy(streamIsHealthy = true),
            )
        }
        val snapshots = LockIsolated(0)
        val sessionReads = LockIsolated(0)
        val transcriptReads = LockIsolated(listOf<Pair<String, Int>>())
        val store = h.quietStore(state, snapshots, sessionReads, transcriptReads, emptyList(), listOf(open), open)

        store.send(Action.ServerEvent(OpenCodeServerEvent.DurableGap("ses_unknown")))
        repeat(6) {
            settle()
            store.skipReceivedActions()
        }

        assertEquals(1, snapshots.value)
        assertEquals(0, sessionReads.value)
        assertEquals(emptyList<Pair<String, Int>>(), transcriptReads.value)
        h.skipInFlightEffects()
    }
}

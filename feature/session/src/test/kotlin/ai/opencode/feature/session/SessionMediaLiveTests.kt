package ai.opencode.feature.session

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.session.SessionMedia.Filter
import ai.opencode.feature.session.SessionTestSupport.increment
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeSessionDescendants
import ai.opencode.server.model.OpenCodeSessionFamily
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.OpenCodeTranscriptPage
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Session Media's live refresh: incremental scans, coalescing, cancellation and stable month keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionMediaLiveTests {
    @get:Rule val isolation = TestIsolationRule()
    private val server = OpenCodeServer("https://fixture.invalid", "", "")
    private val now = Instant.EPOCH

    private fun session(
        id: String = ROOT,
        updatedAtMillis: Long = 100_000,
        directory: String = dir,
    ) = OpenCodeSession(
        id = id,
        serverTitle = id,
        projectID = "prj",
        directory = directory,
        updatedAt = Instant.ofEpochMilli(updatedAtMillis),
    )

    private fun mediaHash(id: String) = "$id#".padEnd(64, '0')
    private fun mediaID(id: String) = "media:${mediaHash(id)}"

    private fun mediaAt(id: String, at: Long?) = OpenCodeTranscriptItem.UserImages(
        "$id-images",
        listOf(OpenCodeImageAttachment(id, mediaHash = mediaHash(id))),
        createdAt = at?.let(Instant::ofEpochMilli),
    )

    private fun media(id: String) = mediaAt(id, null)

    private fun pages(
        pagesBySession: Map<String, List<List<OpenCodeTranscriptItem>>>,
        onCall: (String, String?) -> Unit = { _, _ -> },
    ): suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage = { _, sessionID, cursor ->
        onCall(sessionID, cursor)
        val sourcePages = pagesBySession.getValue(sessionID)
        val index = cursor?.removePrefix("c")?.toInt() ?: 0
        OpenCodeTranscriptPage(sourcePages[index], next = "c${index + 1}".takeIf { index + 1 < sourcePages.size })
    }

    private fun descendantsOf(children: List<OpenCodeSession>): suspend (OpenCodeServer, String, String?) -> OpenCodeSessionDescendants =
        { _, _, _ -> OpenCodeSessionDescendants(children) }

    private fun familyOf(root: OpenCodeSession, children: List<OpenCodeSession> = emptyList()) =
        SessionMediaFamily(root.toMediaSource(), children.map { it.toMediaSource() })

    private fun windowsOf(scan: SessionMediaScan): SessionMediaWindows {
        val keyed = LinkedHashMap<String, SessionMediaSnapshot>()
        for ((sessionID, snapshot) in scan.snapshots) keyed[sessionMediaWindowKey(server.persistenceID, sessionID)] = snapshot
        return SessionMediaWindows().storing(keyed, 0)
    }

    private fun SessionTestSupport.Harness.seed(scan: SessionMediaScan) {
        state { shared(SharedKeys.sessionMediaWindows).set(windowsOf(scan)) }
    }

    private suspend fun window(
        root: OpenCodeSession,
        children: List<OpenCodeSession> = emptyList(),
        pages: Map<String, List<List<OpenCodeTranscriptItem>>>,
        atLeast: Int,
    ): SessionMediaScan {
        val history = SessionMediaHistory(pages(pages), descendantsOf(children))
        val family = familyOf(root, children)
        var scan = history.refresh(server, root.toMediaSource(), now = now, family = family)
        while (scan.items.size < atLeast && scan.canLoadMore) {
            scan = history.loadMore(server, root.toMediaSource(), windowsOf(scan), shown = scan.items, now = now, family = scan.family)
        }
        return scan
    }

    private fun SessionTestSupport.Harness.openState(
        root: OpenCodeSession,
        initial: SessionMediaScan,
        children: List<OpenCodeSession> = emptyList(),
    ): State = state { State.session(server, root) }.copy(
        sessionMediaFilter = Filter.media,
        sessionMediaWindow = initial,
        familySessions = listOf(root) + children,
        hasRenderedFirstContentFrame = true,
        initialTranscriptIsFresh = true,
        isVisible = true,
    )

    private fun storedWindow(h: SessionTestSupport.Harness, sessionID: String = ROOT): SessionMediaSnapshot? =
        h.state { shared(SharedKeys.sessionMediaWindows).value["${server.persistenceID}|$sessionID"] }

    private fun rootAndChildPages(): Pair<List<OpenCodeTranscriptItem>, List<OpenCodeTranscriptItem>> {
        val rootPage = (0 until 40).map { mediaAt("r-$it", 1_000_000L + it) }
        val childPage = (0 until 40).map { mediaAt("c-$it", 2_000_000L + it) }
        return rootPage to childPage
    }

    private fun rootOnlyPages(count: Int = 80): List<OpenCodeTranscriptItem> =
        (0 until count).map { mediaAt("m-$it", 1_000_000L + it) }

    @Test fun aRootEventPrependsNewMediaToTheOpenWindowWithoutRereadingCachedChildren() = sessionTest { h ->
        val root = session(id = ROOT, updatedAtMillis = 100_000)
        val child = session(id = CHILD, updatedAtMillis = 200_000, directory = "/child")
        val (rootPage, childPage) = rootAndChildPages()
        val initial = window(root, listOf(child), mapOf(ROOT to listOf(rootPage), CHILD to listOf(childPage)), atLeast = 75)
        assertEquals(75, initial.items.size)
        h.seed(initial)
        val clock = TestClock()
        val rootReads = SessionTestSupport.LockIsolated(0)
        val store = h.store(h.openState(root, initial, listOf(child))) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                getSession = { _, _ -> root },
                transcript = { _, _, _ -> emptyList() },
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
                historyPage = { _, sessionID, _ ->
                    if (sessionID == CHILD) throw AssertionError("cached child must not be read")
                    rootReads.increment()
                    OpenCodeTranscriptPage(
                        listOf(mediaAt("r-39", 1_000_039), mediaAt("new-1", 1_000_040), mediaAt("new-2", 1_000_050)),
                        next = null,
                    )
                },
            )
        }.also { it.exhaustive = false }

        store.send(Action.RefreshRequested(RefreshReason.Invalidation))
        assertEquals(0, rootReads.value)
        assertFalse(store.state.sessionMediaWindowLoading)
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        store.receive(Action.SessionMediaWindowResponse::class)

        assertEquals(1, rootReads.value)
        val shown = store.state.sessionMediaWindow!!
        val previousIDs = initial.items.map { it.id }
        val previousRows = initial.toItems().associate { it.id to it.row }
        assertEquals(listOf(mediaID("new-2"), mediaID("new-1")) + previousIDs, shown.items.map { it.id })
        val rows = shown.toItems().associate { it.id to it.row }
        for (id in previousIDs) assertEquals(previousRows.getValue(id), rows.getValue(id))
        assertEquals(76, rows.getValue(mediaID("new-2")))
        assertEquals(75, rows.getValue(mediaID("new-1")))
        assertFalse(store.state.sessionMediaWindowLoading)
        assertFalse(shown.failed)
        store.finish()
    }

    @Test fun aFamilyRunStateChangeReadsOnlyTheChangedChildHead() = sessionTest { h ->
        val root = session(id = ROOT, updatedAtMillis = 100_000)
        val child = session(id = CHILD, updatedAtMillis = 200_000, directory = "/child")
        val (rootPage, childPage) = rootAndChildPages()
        val initial = window(root, listOf(child), mapOf(ROOT to listOf(rootPage), CHILD to listOf(childPage)), atLeast = 75)
        h.seed(initial)
        val updatedChild = child.copy(updatedAt = Instant.ofEpochMilli(200_001))
        val clock = TestClock()
        val childReads = SessionTestSupport.LockIsolated(0)
        val store = h.store(h.openState(root, initial, listOf(child))) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(updatedChild)) },
                historyPage = { _, sessionID, _ ->
                    if (sessionID == ROOT) throw AssertionError("cached root must not be read")
                    childReads.increment()
                    OpenCodeTranscriptPage(
                        listOf(mediaAt("c-39", 2_000_039), mediaAt("c-new", 2_000_099)),
                        next = null,
                    )
                },
            )
        }.also { it.exhaustive = false }

        store.send(Action.FamilyRunStateChanged(sessionID = CHILD, isRunning = true))
        assertEquals(0, childReads.value)
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        store.receive(Action.SessionMediaWindowResponse::class)

        assertEquals(1, childReads.value)
        val shown = store.state.sessionMediaWindow!!
        assertEquals(listOf(mediaID("c-new")) + initial.items.map { it.id }, shown.items.map { it.id })
        val rows = shown.toItems().associate { it.id to it.row }
        val previousRows = initial.toItems().associate { it.id to it.row }
        for ((id, row) in previousRows) assertEquals(row, rows.getValue(id))
        assertFalse(store.state.sessionMediaWindowLoading)
        store.finish()
    }

    @Test fun aFamilyResponseReadsOnlyTheChangedChildHead() = sessionTest { h ->
        val root = session(id = ROOT, updatedAtMillis = 100_000)
        val child = session(id = CHILD, updatedAtMillis = 200_000, directory = "/child")
        val (rootPage, childPage) = rootAndChildPages()
        val initial = window(root, listOf(child), mapOf(ROOT to listOf(rootPage), CHILD to listOf(childPage)), atLeast = 75)
        h.seed(initial)
        val updatedChild = child.copy(updatedAt = Instant.ofEpochMilli(200_001))
        val clock = TestClock()
        val childReads = SessionTestSupport.LockIsolated(0)
        val store = h.store(h.openState(root, initial, listOf(child))) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(updatedChild)) },
                runningShells = { _, _ -> emptyList() },
                runningJobs = { _, _ -> emptyList() },
                familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList(), forms = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
                historyPage = { _, sessionID, _ ->
                    if (sessionID == ROOT) throw AssertionError("cached root must not be read")
                    childReads.increment()
                    OpenCodeTranscriptPage(
                        listOf(mediaAt("c-39", 2_000_039), mediaAt("c-new", 2_000_099)),
                        next = null,
                    )
                },
            )
        }.also { it.exhaustive = false }

        store.send(Action.FamilyResponse(Result.success(OpenCodeSessionFamily(listOf(root, updatedChild), emptySet()))))
        assertEquals(0, childReads.value)
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        store.receive(Action.SessionMediaWindowResponse::class)

        assertEquals(1, childReads.value)
        assertEquals(
            listOf(mediaID("c-new")) + initial.items.map { it.id },
            store.state.sessionMediaWindow?.items?.map { it.id },
        )
        store.finish()
    }

    @Test fun eventsDuringALiveScanCollapseIntoOnePendingPassAndNeverLoop() = sessionTest { h ->
        val root = session(id = ROOT, updatedAtMillis = 100_000)
        val initial = window(root, pages = mapOf(ROOT to listOf(rootOnlyPages(80))), atLeast = 75)
        assertEquals(75, initial.items.size)
        h.seed(initial)
        val clock = TestClock()
        val gate = SessionFeatureTestsDictation.Gate()
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.store(h.openState(root, initial)) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                getSession = { _, _ -> root },
                transcript = { _, _, _ -> emptyList() },
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
                historyPage = { _, _, _ ->
                    reads.increment()
                    gate.await()
                    OpenCodeTranscriptPage(
                        listOf(mediaAt("m-79", 1_000_079), mediaAt("n-1", 1_000_090)),
                        next = null,
                    )
                },
            )
        }.also { it.exhaustive = false }

        store.send(Action.RefreshRequested(RefreshReason.Invalidation))
        store.skipReceivedActions()
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        store.skipReceivedActions()
        SessionTestSupport.settle()
        assertEquals(1, reads.value)
        assertTrue(store.state.sessionMediaLiveRefresh.isInFlight)
        assertFalse(store.state.sessionMediaWindowLoading)

        // A burst while the scan is blocked waits for it instead of starting more scans.
        repeat(3) {
            store.send(Action.RefreshRequested(RefreshReason.Invalidation))
            store.skipReceivedActions()
        }
        assertEquals(1, reads.value)
        assertTrue(store.state.sessionMediaLiveRefresh.isPending)
        assertFalse(store.state.sessionMediaLiveRefresh.isScheduled)

        gate.open()
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(1, reads.value)
        assertEquals(76, store.state.sessionMediaWindow?.items?.size)
        assertTrue(store.state.sessionMediaLiveRefresh.isScheduled)
        assertFalse(store.state.sessionMediaLiveRefresh.isPending)

        // The pending pass runs once the debounce elapses, then the response starts nothing else.
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        store.skipReceivedActions()
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(2, reads.value)
        assertEquals(76, store.state.sessionMediaWindow?.items?.size)
        assertEquals(mediaID("n-1"), store.state.sessionMediaWindow?.items?.first()?.id)
        assertFalse(store.state.sessionMediaLiveRefresh.isScheduled)
        assertFalse(store.state.sessionMediaLiveRefresh.isPending)
        assertFalse(store.state.sessionMediaLiveRefresh.isInFlight)

        clock.advance(1.seconds)
        store.skipReceivedActions()
        SessionTestSupport.settle()
        assertEquals(2, reads.value)
        assertFalse(store.state.sessionMediaLiveRefresh.isScheduled)
        store.finish()
    }

    @Test fun closedMediaOrNoWindowNeverSchedulesAScan() = sessionTest { h ->
        val root = session(id = ROOT)
        val child = session(id = CHILD, directory = "/child")
        val initial = window(root, pages = mapOf(ROOT to listOf(rootOnlyPages(80))), atLeast = 75)
        h.seed(initial)
        val clock = TestClock()
        val reads = SessionTestSupport.LockIsolated(0)
        val client: OpenCodeClient.() -> OpenCodeClient = {
            copy(
                getSession = { _, _ -> root },
                transcript = { _, _, _ -> emptyList() },
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
                historyPage = { _, _, _ ->
                    reads.increment()
                    OpenCodeTranscriptPage(emptyList(), null)
                },
            )
        }

        val closed = h.store(h.openState(root, initial).copy(sessionMediaFilter = null)) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].let(client)
        }.also { it.exhaustive = false }
        closed.send(Action.FamilyRunStateChanged(sessionID = child.id, isRunning = true))
        closed.send(Action.RefreshRequested(RefreshReason.Invalidation))
        closed.skipReceivedActions()
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        closed.skipReceivedActions()
        assertEquals(0, reads.value)
        assertFalse(closed.state.sessionMediaLiveRefresh.isScheduled)
        assertFalse(closed.state.sessionMediaLiveRefresh.isPending)
        closed.finish()

        val noWindow = h.store(h.openState(root, initial).copy(sessionMediaWindow = null)) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].let(client)
        }.also { it.exhaustive = false }
        noWindow.send(Action.FamilyRunStateChanged(sessionID = child.id, isRunning = true))
        noWindow.skipReceivedActions()
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        noWindow.skipReceivedActions()
        assertEquals(0, reads.value)
        assertFalse(noWindow.state.sessionMediaLiveRefresh.isScheduled)
        noWindow.finish()
    }

    @Test fun dismissingCancelsAScheduledDebounceAndAnInFlightLiveScan() = sessionTest { h ->
        val root = session(id = ROOT)
        val child = session(id = CHILD, directory = "/child")
        val initial = window(root, pages = mapOf(ROOT to listOf(rootOnlyPages(80))), atLeast = 75)
        h.seed(initial)

        // Debounce still sleeping: closing drops it before it fires.
        val clock = TestClock()
        val reads = SessionTestSupport.LockIsolated(0)
        val scheduled = h.store(h.openState(root, initial)) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
                historyPage = { _, _, _ ->
                    reads.increment()
                    OpenCodeTranscriptPage(emptyList(), null)
                },
            )
        }.also { it.exhaustive = false }
        scheduled.send(Action.FamilyRunStateChanged(sessionID = child.id, isRunning = true))
        assertTrue(scheduled.state.sessionMediaLiveRefresh.isScheduled)
        scheduled.send(Action.SessionMediaDismissed)
        assertNull(scheduled.state.sessionMediaFilter)
        assertFalse(scheduled.state.sessionMediaLiveRefresh.isScheduled)
        clock.advance(1.seconds)
        scheduled.skipReceivedActions()
        assertEquals(0, reads.value)
        scheduled.finish()

        // Scan in flight: closing cancels it and leaves the previous window.
        val scanClock = TestClock()
        val scanReads = SessionTestSupport.LockIsolated(0)
        val cancelled = SessionTestSupport.LockIsolated(false)
        val hold = CompletableDeferred<Unit>()
        val inFlight = h.store(h.openState(root, initial)) {
            this[Clock] = scanClock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                getSession = { _, _ -> root },
                transcript = { _, _, _ -> emptyList() },
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
                historyPage = { _, _, _ ->
                    scanReads.increment()
                    try {
                        hold.await()
                    } catch (cancellation: CancellationException) {
                        cancelled.setValue(true)
                        throw cancellation
                    }
                    OpenCodeTranscriptPage(listOf(media("late")), null)
                },
            )
        }.also { it.exhaustive = false }
        inFlight.send(Action.RefreshRequested(RefreshReason.Invalidation))
        inFlight.skipReceivedActions()
        scanClock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        inFlight.skipReceivedActions()
        SessionTestSupport.settle()
        assertEquals(1, scanReads.value)
        assertTrue(inFlight.state.sessionMediaLiveRefresh.isInFlight)

        inFlight.send(Action.SessionMediaDismissed)
        assertNull(inFlight.state.sessionMediaFilter)
        assertFalse(inFlight.state.sessionMediaLiveRefresh.isInFlight)
        SessionTestSupport.eventuallyTrue("live scan was not cancelled") { cancelled.value }
        hold.complete(Unit)
        SessionTestSupport.settle()
        assertSame(initial, inFlight.state.sessionMediaWindow)
        inFlight.finish()
    }

    @Test fun aFailedLiveScanKeepsTheShownWindowAndItsSnapshots() = sessionTest { h ->
        val root = session(id = ROOT)
        val initial = window(root, pages = mapOf(ROOT to listOf(rootOnlyPages(80))), atLeast = 75)
        h.seed(initial)
        val clock = TestClock()
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.store(h.openState(root, initial)) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                getSession = { _, _ -> root },
                transcript = { _, _, _ -> emptyList() },
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
                historyPage = { _, _, _ ->
                    reads.increment()
                    throw OpenCodeClientError(message = "offline")
                },
            )
        }.also { it.exhaustive = false }

        store.send(Action.RefreshRequested(RefreshReason.Invalidation))
        store.skipReceivedActions()
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        store.skipReceivedActions()
        assertFalse(store.state.sessionMediaWindowLoading)
        store.receive(Action.SessionMediaWindowResponse::class)

        assertEquals(1, reads.value)
        assertSame(initial, store.state.sessionMediaWindow)
        assertFalse(store.state.sessionMediaWindowLoading)
        assertFalse(store.state.sessionMediaWindow!!.failed)
        assertEquals(initial.snapshot.newestMessageID, storedWindow(h)?.newestMessageID)
        assertFalse(store.state.sessionMediaLiveRefresh.isScheduled)
        store.finish()
    }

    @Test fun liveScanKeepsA125WindowAndPrependsSortedNewMedia() = sessionTest {
        val root = session(id = ROOT, updatedAtMillis = 100_000)
        val initial = window(root, pages = mapOf(ROOT to listOf(rootOnlyPages(150))), atLeast = 125)
        assertEquals(125, initial.items.size)
        val reads = SessionTestSupport.LockIsolated(0)
        val history = SessionMediaHistory(
            historyPage = { _, sessionID, _ ->
                assertEquals(ROOT, sessionID)
                reads.increment()
                OpenCodeTranscriptPage(
                    listOf(mediaAt("m-149", 1_000_149), mediaAt("new-1", 1_000_200), mediaAt("new-2", 1_000_201)),
                    next = null,
                )
            },
        )
        val scan = history.refreshLive(
            server = server,
            root = root.toMediaSource(),
            windows = windowsOf(initial),
            shown = initial.items,
            now = now,
            family = familyOf(root),
            forceRootHead = true,
        )
        assertEquals(1, reads.value)
        assertFalse(scan.failed)
        assertEquals(127, scan.items.size)
        assertEquals(listOf(mediaID("new-2"), mediaID("new-1")), scan.items.take(2).map { it.id })
        assertEquals(initial.items.map { it.id }, scan.items.drop(2).map { it.id })
        val previousRows = initial.toItems().associate { it.id to it.row }
        val rows = scan.toItems().associate { it.id to it.row }
        for ((id, row) in previousRows) assertEquals(row, rows.getValue(id))
        assertEquals(126, rows.getValue(mediaID("new-2")))
        assertEquals(125, rows.getValue(mediaID("new-1")))
    }

    @Test fun anEmptyCachedRootStillReadsItsHeadOnARootEvent() = sessionTest { h ->
        val root = session(id = ROOT, updatedAtMillis = 100_000)
        val initial = window(root, pages = mapOf(ROOT to listOf(emptyList())), atLeast = 0)
        assertTrue(initial.items.isEmpty())
        assertNull(initial.snapshot.newestMessageID)
        h.seed(initial)
        val clock = TestClock()
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.store(h.openState(root, initial)) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                getSession = { _, _ -> root },
                transcript = { _, _, _ -> emptyList() },
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
                historyPage = { _, sessionID, cursor ->
                    assertEquals(ROOT, sessionID)
                    assertNull(cursor)
                    reads.increment()
                    OpenCodeTranscriptPage(listOf(mediaAt("m-new", 1_000_500)), next = null)
                },
            )
        }.also { it.exhaustive = false }

        store.send(Action.RefreshRequested(RefreshReason.Invalidation))
        store.skipReceivedActions()
        assertEquals(0, reads.value)
        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        store.receive(Action.SessionMediaWindowResponse::class)

        assertEquals(1, reads.value)
        val shown = store.state.sessionMediaWindow!!
        assertEquals(listOf(mediaID("m-new")), shown.items.map { it.id })
        assertEquals(0, shown.toItems().single().row)
        assertFalse(shown.failed)
        store.finish()
    }

    @Test fun aScheduledLivePassSurvivesLoadMoreDuringTheDebounce() = sessionTest { h ->
        val root = session(id = ROOT, updatedAtMillis = 100_000)
        val initial = window(root, pages = mapOf(ROOT to listOf(rootOnlyPages(80))), atLeast = 25)
        assertEquals(25, initial.items.size)
        assertTrue(initial.canLoadMore)
        h.seed(initial)
        val clock = TestClock()
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.store(h.openState(root, initial)) {
            this[Clock] = clock
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                getSession = { _, _ -> root },
                transcript = { _, _, _ -> emptyList() },
                sessionDescendants = { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
                historyPage = { _, sessionID, cursor ->
                    assertEquals(ROOT, sessionID)
                    assertNull(cursor)
                    reads.increment()
                    OpenCodeTranscriptPage(
                        listOf(mediaAt("m-79", 1_000_079), mediaAt("new-1", 1_000_500)),
                        next = null,
                    )
                },
            )
        }.also { it.exhaustive = false }

        store.send(Action.RefreshRequested(RefreshReason.Invalidation))
        store.skipReceivedActions()
        assertTrue(store.state.sessionMediaLiveRefresh.isScheduled)
        store.send(Action.SessionMediaLoadMoreTapped)
        store.receive(Action.SessionMediaWindowResponse::class)

        assertEquals(75, store.state.sessionMediaWindow?.items?.size)
        assertTrue(store.state.sessionMediaLiveRefresh.isScheduled)
        assertFalse(store.state.sessionMediaLiveRefresh.isPending)
        assertEquals(0, reads.value)
        val widenedIDs = store.state.sessionMediaWindow!!.items.map { it.id }

        clock.advance(SessionFeature.sessionMediaLiveRefreshDelay)
        store.skipReceivedActions()
        store.receive(Action.SessionMediaWindowResponse::class)

        assertEquals(1, reads.value)
        val shown = store.state.sessionMediaWindow!!
        assertEquals(listOf(mediaID("new-1")) + widenedIDs, shown.items.map { it.id })
        assertEquals(listOf(mediaID("new-1")) + widenedIDs, shown.items.map { it.id }.distinct())
        assertFalse(store.state.sessionMediaLiveRefresh.isScheduled)
        assertFalse(store.state.sessionMediaLiveRefresh.isPending)
        assertFalse(store.state.sessionMediaLiveRefresh.isInFlight)

        clock.advance(1.seconds)
        store.skipReceivedActions()
        SessionTestSupport.settle()
        assertEquals(1, reads.value)
        assertFalse(store.state.sessionMediaLiveRefresh.isScheduled)
        store.finish()
    }

    @Test fun monthHeaderKeysStayStableWhenANewMonthIsInsertedAbove() {
        val zone = ZoneId.of("UTC")
        val at = Instant.parse("2026-11-17T12:00:00Z")
        fun item(id: String, date: Instant) = SessionMedia.Item(
            id = id,
            content = SessionMedia.Content.Image(OpenCodeImageAttachment(id, mediaHash = mediaHash(id))),
            origin = SessionMedia.Origin.user,
            date = date,
        )
        val november = item("nov", Instant.parse("2026-11-02T10:00:00Z"))
        val october = item("oct", Instant.parse("2026-10-02T10:00:00Z"))
        val september = item("sep", Instant.parse("2025-09-03T10:00:00Z"))
        val december = item("dec", Instant.parse("2026-12-02T10:00:00Z"))

        fun keys(vararg items: SessionMedia.Item) =
            SessionMedia.monthKeys(SessionMedia.months(items.toList(), at, zone, Locale.US))

        val existing = keys(november, october)
        assertEquals(listOf("month-2026-11", "month-2026-10"), existing)
        // A new month inserted above leaves the existing headers' keys untouched.
        assertEquals(existing, keys(september, november, october).drop(1))
        assertEquals(existing, keys(december, november, october).drop(1))
        assertEquals("month-undated", SessionMedia.monthKey(null))
        // A month repeated in a later run gets a unique suffix rather than colliding.
        assertEquals(
            listOf("month-2026-11", "month-2026-10", "month-2026-11-2"),
            keys(november, october, item("nov-again", Instant.parse("2026-11-01T10:00:00Z"))),
        )
    }

    private companion object {
        const val ROOT = "ses_root"
        const val CHILD = "ses_child"
        const val dir = "/project"
    }
}

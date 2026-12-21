package ai.opencode.feature.drawer

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.SessionKeyboardShortcuts.Direction
import ai.opencode.feature.session.FolderBrowserFeature
import ai.opencode.feature.session.SessionFeature
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.UUID

class SessionKeyboardShortcutsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://localhost:4096", username = "", password = "")
    private val otherServer = OpenCodeServer(url = "http://localhost:4097", username = "", password = "")

    private fun session(id: String, updated: Long, title: String = id, parentID: String? = null, unread: Boolean = false, archived: Long? = null) = OpenCodeSession(
        id = id, serverTitle = title, projectID = "proj", directory = "/project",
        updatedAt = Instant.ofEpochSecond(updated), idleMilliseconds = 2_000, viewedMilliseconds = if (unread) 1_000 else 2_000,
        parentID = parentID, archivedMilliseconds = archived,
    )

    private fun home(sessions: List<OpenCodeSession>, open: OpenCodeSession? = null): HomeFeature.State {
        val state = HomeFeature.State(
            server,
            OpenCodeHomeSnapshot(
                projects = listOf(OpenCodeProject(id = "proj", name = "opencode", directory = "/project")),
                sessions = sessions,
                activeSessionIDs = emptySet(),
            ),
        )
        return if (open != null) state.openingDetail(open) else state.copy(sessionDetail = state.makeDraft().second)
    }

    private fun snapshot(state: HomeFeature.State, isSearching: Boolean = false, isSelecting: Boolean = false, showsArchived: Boolean = false) =
        SessionKeyboardShortcuts.snapshot(state, isSearching = isSearching, useInboxSidebar = false, isSelecting = isSelecting, showsArchived = showsArchived)

    @Test fun defaultSidebarOrderPinnedThenRecentsExcludesArchivedHiddenSubagentsAndServerSwitch() {
        val sessions = listOf(
            session("recent_old", 100),
            session("pin_second", 200),
            session("recent_new", 500),
            session("pin_first", 50),
            session("archived_row", 900, archived = 1_700_000_000_000),
            session("archiving_row", 850),
            session("hidden_row", 800),
            session("subagent_row", 950, parentID = "recent_new"),
        )
        val prefix = server.persistenceID + "|"
        var state = home(sessions, open = sessions[2]).copy(
            pinnedSessionKeys = listOf(prefix + "pin_first", "other|recent_old", prefix + "pin_second"),
            hiddenSessionKeys = setOf(prefix + "hidden_row"),
        )
        state = state.copy(inboxSidebarStatus = state.inboxSidebarStatus.copy(archivedIDs = setOf("archiving_row")))

        assertEquals(listOf("pin_first", "pin_second", "recent_new", "recent_old"), snapshot(state).orderedSessionIDs)

        val switching = snapshot(state.copy(switchingTo = otherServer))
        assertTrue(switching.isBlockedByOverlay)
        assertTrue(switching.orderedSessionIDs.isEmpty())
        assertNull(switching.directTarget(1))
        assertNull(switching.relativeTarget(Direction.next))
        assertFalse(switching.canFocusSearch)
        assertFalse(switching.canStartNewSession)
    }

    @Test fun inboxSidebarOrderMatchesNeedsInputUnreadNewestIgnoringPins() {
        val sessions = listOf(
            session("read_old", 100),
            session("unread_new", 400, unread = true),
            session("waiting", 50),
            session("newest_read", 500),
            session("unread_old", 200, unread = true),
            session("archived", 900, unread = true, archived = 1_700_000_000_000),
            session("subagent", 950, parentID = "newest_read", unread = true),
        )
        val state = home(sessions, open = sessions[3]).copy(
            attentionSessionIDs = setOf("waiting"),
            pinnedSessionKeys = listOf(server.persistenceID + "|read_old"),
        )
        val expected = state.inboxSidebarRows().map { it.id }
        assertEquals(listOf("waiting", "unread_new", "unread_old", "newest_read", "read_old"), expected)
        val snapshot = SessionKeyboardShortcuts.snapshot(state, isSearching = false, useInboxSidebar = true)
        assertEquals(expected, snapshot.orderedSessionIDs)
    }

    @Test fun directSlotsCapAtNineAndOmitEmptySlotsAndCleanTitles() {
        val sessions = (1..12).map { session("s$it", updated = 100L - it) }
        val snapshot = snapshot(home(sessions, open = sessions[0]))
        assertEquals(12, snapshot.orderedSessionIDs.size)
        // Slot 1 is already on screen.
        assertNull(snapshot.directTarget(1))
        for (slot in 2..9) assertEquals("s$slot", snapshot.directTarget(slot))
        assertNull(snapshot.directTarget(0))
        assertNull(snapshot.directTarget(10))

        val small = snapshot(home(sessions.take(3)))
        assertEquals("s3", small.directTarget(3))
        assertNull(small.directTarget(4))

        assertEquals("Fix the build", SessionKeyboardShortcuts.menuTitle("  Fix\n  the\tbuild "))
        assertEquals("a".repeat(40) + "…", SessionKeyboardShortcuts.menuTitle("a".repeat(41)))
        assertEquals("a".repeat(40), SessionKeyboardShortcuts.menuTitle("a".repeat(40)))

        // Over a pushed subagent, slot 1 goes back to its root.
        val root = session("root", 200)
        val child = session("child", 250, parentID = "root")
        val state = home(listOf(root, session("second", 100), child), open = root).pushingSubagent(child)
        val overSubagent = snapshot(state)
        assertEquals("root", overSubagent.rootSessionID)
        assertEquals("child", overSubagent.topSessionID)
        assertEquals("root", overSubagent.directTarget(1))
    }

    @Test fun relativeNavigationClampsAtEndsAndStepsThroughMiddle() {
        val sessions = listOf(session("first", 300), session("middle", 200), session("last", 100))
        val atFirst = snapshot(home(sessions, open = sessions[0]))
        assertNull(atFirst.relativeTarget(Direction.previous))
        assertEquals("middle", atFirst.relativeTarget(Direction.next))
        val atMiddle = snapshot(home(sessions, open = sessions[1]))
        assertEquals("first", atMiddle.relativeTarget(Direction.previous))
        assertEquals("last", atMiddle.relativeTarget(Direction.next))
        val atLast = snapshot(home(sessions, open = sessions[2]))
        assertEquals("middle", atLast.relativeTarget(Direction.previous))
        assertNull(atLast.relativeTarget(Direction.next))
        val empty = snapshot(home(emptyList()))
        assertNull(empty.relativeTarget(Direction.previous))
        assertNull(empty.relativeTarget(Direction.next))
    }

    @Test fun relativeNavigationOnDraftAndArchivedSessionFallsBackToFirstOnNext() {
        val a1 = session("a1", 300)
        val a2 = session("a2", 200)
        val archived = session("arch", 400, archived = 1_700_000_000_000)
        val onDraft = snapshot(home(listOf(a1, a2)))
        assertNull(onDraft.rootSessionID)
        assertEquals("a1", onDraft.relativeTarget(Direction.next))
        assertNull(onDraft.relativeTarget(Direction.previous))
        val onArchived = snapshot(home(listOf(a1, a2, archived), open = archived))
        assertEquals(listOf("a1", "a2"), onArchived.orderedSessionIDs)
        assertEquals("a1", onArchived.relativeTarget(Direction.next))
        assertNull(onArchived.relativeTarget(Direction.previous))
    }

    @Test fun relativeNavigationWithPushedSubagentAnchorsOnRoot() {
        val middle = session("middle", 200)
        val child = session("child", 350, parentID = "middle")
        val state = home(listOf(session("first", 300), middle, session("last", 100), child), open = middle).pushingSubagent(child)
        val snapshot = snapshot(state)
        assertEquals("first", snapshot.relativeTarget(Direction.previous))
        assertEquals("last", snapshot.relativeTarget(Direction.next))
    }

    @Test fun sessionLevelOverlaysBlockOnRootAndSubagent() {
        val root = session("root", 300)
        val child = session("child", 350, parentID = "root")
        val base = home(listOf(root, session("second", 200), child), open = root)
        val overlays = listOf<Pair<String, (SessionFeature.State) -> SessionFeature.State>>(
            "picker" to { it.copy(activePicker = SessionFeature.State.ActivePicker.model) },
            "requests sheet" to { it.copy(activePicker = SessionFeature.State.ActivePicker.requests) },
            "folder browser" to { it.copy(folderBrowser = FolderBrowserFeature.State(server = server)) },
            "web page" to { it.copy(browser = it.browser.copy(pageID = UUID.randomUUID())) },
        )
        for ((label, overlay) in overlays) {
            val onRoot = snapshot(base.updatingDetail(overlay))
            val onSubagent = snapshot(base.pushingSubagent(child).updatingSubagents(overlay))
            for (snap in listOf(onRoot, onSubagent)) {
                assertTrue(label, snap.isBlockedByOverlay)
                assertFalse(label, snap.canStartNewSession)
                assertNull(label, snap.directTarget(2))
                assertNull(label, snap.relativeTarget(Direction.next))
            }
        }
        assertEquals("second", snapshot(base).directTarget(2))
    }

    @Test fun duplicateSessionIDsAreDeduplicatedInOrderedSessions() {
        val first = session("dup", 300)
        val other = session("other", 100)
        val key = server.persistenceID + "|dup"
        val state = home(listOf(first, other), open = other).copy(pinnedSessionKeys = listOf(key, key))
        assertEquals(listOf("dup", "other"), snapshot(state).orderedSessionIDs)
        assertEquals(listOf("dup", "other"), SessionKeyboardShortcuts.snapshot(state, isSearching = false, useInboxSidebar = true).orderedSessionIDs)
    }

    @Test fun guardsBlockOverlaysSearchAndDisconnectedNewSession() {
        val sessions = listOf(session("s1", 200), session("s2", 100))
        val base = home(sessions, open = sessions[0])
        val blocked = listOf(
            "Settings" to snapshot(base.copy(settings = SettingsFeature.State(server = server))),
            "Pending deletion" to snapshot(base.copy(pendingDeletion = sessions[0])),
            "Server switch" to snapshot(base.copy(switchingTo = otherServer)),
            "Picker" to snapshot(base.updatingDetail { it.copy(activePicker = SessionFeature.State.ActivePicker.model) }),
            "Selection" to snapshot(base, isSelecting = true),
            "Archived page" to snapshot(base, showsArchived = true),
        )
        for ((label, snap) in blocked) {
            assertTrue(label, snap.isBlockedByOverlay)
            assertFalse(label, snap.canNavigateSessions)
            assertFalse(label, snap.canFocusSearch)
            assertFalse(label, snap.canStartNewSession)
            assertNull(label, snap.directTarget(2))
            assertNull(label, snap.relativeTarget(Direction.next))
        }

        // Search stops session navigation but keeps search and New Session.
        val searching = snapshot(base, isSearching = true)
        assertFalse(searching.isBlockedByOverlay)
        assertTrue(searching.canFocusSearch)
        assertTrue(searching.canStartNewSession)
        assertNull(searching.directTarget(2))
        assertNull(searching.relativeTarget(Direction.next))
        val withQuery = snapshot(base.copy(search = "s2"))
        assertTrue(withQuery.isSearchActive)
        assertNull(withQuery.directTarget(2))

        // Disconnected stops New Session only.
        val disconnected = snapshot(base.copy(connection = base.connection.copy(connectionStatus = HomeConnectionFeature.State.ConnectionStatus.disconnected)))
        assertFalse(disconnected.canStartNewSession)
        assertTrue(disconnected.canFocusSearch)
        assertEquals("s2", disconnected.directTarget(2))
        assertEquals("s2", disconnected.relativeTarget(Direction.next))
    }
}

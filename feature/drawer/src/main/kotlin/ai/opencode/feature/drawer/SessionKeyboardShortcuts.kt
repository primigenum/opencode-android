package ai.opencode.feature.drawer

import ai.opencode.core.store.StoreOf
import ai.opencode.feature.drawer.list.rememberInboxSidebarOn
import ai.opencode.feature.settings.HomeSettingsFeature
import ai.opencode.server.model.OpenCodeSession
import android.content.Context
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState

/**
 * Hardware keyboard shortcuts for moving between sessions: Ctrl+1–9 opens one of the top nine
 * sessions in the drawer's order, Ctrl+Alt+↑/↓ the previous or next one, Ctrl+F searches the
 * drawer and Ctrl+Shift+N starts a new session. Nothing happens while something covers Home.
 */
object SessionKeyboardShortcuts {
    const val maxDirectSlots = 9
    const val maxTitleLength = 40

    enum class Direction { previous, next }

    data class Snapshot(
        /** The drawer's sessions in its order; empty while blocked or searching. */
        val orderedSessions: List<OpenCodeSession>,
        /** The root session shown; null on a draft. */
        val rootSessionID: String?,
        /** The topmost screen's session (a pushed subagent's, else the root's). */
        val topSessionID: String?,
        val isBlockedByOverlay: Boolean,
        val isSearchActive: Boolean,
        val canStartNewSession: Boolean,
    ) {
        val orderedSessionIDs: List<String> get() = orderedSessions.map { it.id }
        val canFocusSearch: Boolean get() = !isBlockedByOverlay
        val canNavigateSessions: Boolean get() = !isBlockedByOverlay && !isSearchActive

        /** Ctrl+[slot]: null when it's out of range or already on top. Over a pushed subagent it's the root, so it goes back. */
        fun directTarget(slot: Int): String? {
            if (!canNavigateSessions || slot < 1 || slot > maxDirectSlots || slot > orderedSessions.size) return null
            val targetID = orderedSessions[slot - 1].id
            return if (targetID == topSessionID) null else targetID
        }

        /** Ctrl+Alt+↑/↓ from the root session, stopping at the ends. On a draft or an unlisted session, next is the first. */
        fun relativeTarget(direction: Direction): String? {
            if (!canNavigateSessions || orderedSessions.isEmpty()) return null
            val index = orderedSessions.indexOfFirst { it.id == rootSessionID }
            if (index < 0) return if (direction == Direction.next) orderedSessions.first().id else null
            return when (direction) {
                Direction.previous -> if (index > 0) orderedSessions[index - 1].id else null
                Direction.next -> if (index + 1 < orderedSessions.size) orderedSessions[index + 1].id else null
            }
        }
    }

    /**
     * Something covers Home: Settings (and What's New in it), Catch Up, a delete confirmation, a
     * server switch, the drawer's selection or Archived page, or a sheet or web page on a screen.
     */
    fun isBlockedByOverlay(state: HomeFeature.State, isSelecting: Boolean = false, showsArchived: Boolean = false): Boolean {
        if (isSelecting || showsArchived) return true
        if (state.isSettingsShown || state.catchUp != null || state.pendingDeletion != null || state.switchingTo != null) return true
        val screens = listOfNotNull(state.sessionDetail) + state.subagentStack
        for (screen in screens) {
            if (screen.activePicker != null || screen.folderBrowser != null || screen.shellOutput != null || screen.browser.isOpen) return true
        }
        return false
    }

    /** The drawer's sessions as it lists them: Pinned then Recents, or the Inbox Sidebar's rows. */
    fun orderedSessions(state: HomeFeature.State, useInboxSidebar: Boolean): List<OpenCodeSession> {
        if (state.switchingTo != null || state.search.isNotEmpty()) return emptyList()
        val sessions = if (useInboxSidebar) {
            val byID = state.visibleSessions.associateBy { it.id }
            state.inboxSidebarRows().mapNotNull { byID[it.id] }
        } else {
            state.drawerSessions.pinned + state.drawerSessions.recents
        }
        val seen = HashSet<String>()
        val ordered = mutableListOf<OpenCodeSession>()
        for (session in sessions) {
            if (seen.add(session.id)) ordered += session
        }
        return ordered
    }

    fun snapshot(
        state: HomeFeature.State,
        isSearching: Boolean,
        useInboxSidebar: Boolean,
        isSelecting: Boolean = false,
        showsArchived: Boolean = false,
    ): Snapshot {
        val blocked = isBlockedByOverlay(state, isSelecting, showsArchived)
        val searchActive = isSearching || state.search.isNotEmpty()
        val canNavigate = !blocked && !searchActive
        return Snapshot(
            orderedSessions = if (canNavigate) orderedSessions(state, useInboxSidebar) else emptyList(),
            rootSessionID = state.sessionDetail?.session?.id,
            topSessionID = state.topDetail?.session?.id,
            isBlockedByOverlay = blocked,
            isSearchActive = searchActive,
            canStartNewSession = !blocked && state.connectionStatus != HomeConnectionFeature.State.ConnectionStatus.disconnected,
        )
    }

    /** A session's title for the shortcuts list: whitespace runs made one space, cut to [maxTitleLength] with “…”. */
    fun menuTitle(rawTitle: String): String {
        val cleaned = rawTitle.trim().split(Regex("\\s+")).joinToString(" ")
        if (cleaned.length <= maxTitleLength) return cleaned
        return cleaned.take(maxTitleLength).trimEnd() + "…"
    }

    /** The shortcuts for the system's keyboard shortcuts list (Meta+/), with the sessions Ctrl+1–9 open. */
    fun group(context: Context, snapshot: Snapshot): KeyboardShortcutGroup {
        val group = KeyboardShortcutGroup(context.getString(R.string.drawer_shortcuts_title))
        val ctrl = KeyEvent.META_CTRL_ON
        group.addItem(KeyboardShortcutInfo(context.getString(R.string.drawer_new_session), KeyEvent.KEYCODE_N, ctrl or KeyEvent.META_SHIFT_ON))
        group.addItem(KeyboardShortcutInfo(context.getString(R.string.drawer_shortcut_search), KeyEvent.KEYCODE_F, ctrl))
        group.addItem(KeyboardShortcutInfo(context.getString(R.string.drawer_shortcut_previous), KeyEvent.KEYCODE_DPAD_UP, ctrl or KeyEvent.META_ALT_ON))
        group.addItem(KeyboardShortcutInfo(context.getString(R.string.drawer_shortcut_next), KeyEvent.KEYCODE_DPAD_DOWN, ctrl or KeyEvent.META_ALT_ON))
        for ((index, session) in snapshot.orderedSessions.take(maxDirectSlots).withIndex()) {
            group.addItem(KeyboardShortcutInfo(menuTitle(session.title), KeyEvent.KEYCODE_1 + index, ctrl))
        }
        return group
    }
}

/** A window that hands its hardware key presses to Home's session shortcuts before its views see them. */
interface SessionKeyboardShortcutHost {
    var sessionKeyboardShortcuts: SessionKeyboardShortcutHandler?
}

/** Home's session shortcuts for one window ([HomeView] registers it with its [SessionKeyboardShortcutHost]). */
interface SessionKeyboardShortcutHandler {
    /** True when [event] was a session shortcut and ran. */
    fun onKeyEvent(event: KeyEvent): Boolean

    fun group(context: Context): KeyboardShortcutGroup
}

/** Registers Home's session shortcuts with the window while Home is shown. */
@Composable
internal fun HomeKeyboardShortcuts(store: StoreOf<HomeFeature.State, HomeFeature.Action>, view: HomeViewState) {
    val host = LocalActivity.current as? SessionKeyboardShortcutHost ?: return
    val inboxSidebarOn by rememberUpdatedState(rememberInboxSidebarOn())
    DisposableEffect(host, store, view) {
        val handler = object : SessionKeyboardShortcutHandler {
            fun snapshot() = SessionKeyboardShortcuts.snapshot(
                state = store.state,
                isSearching = view.search.isSearching,
                useInboxSidebar = inboxSidebarOn,
                isSelecting = view.selection.isActive,
                showsArchived = view.showsArchived,
            )

            fun open(sessionID: String) {
                // Over a pushed subagent the root's own row goes back to it.
                if (sessionID == view.selectedSessionID) store.send(HomeFeature.Action.SessionTapped(sessionID))
                else view.selectSession(sessionID)
            }

            override fun onKeyEvent(event: KeyEvent): Boolean {
                if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
                if (event.isCtrlPressed == event.isMetaPressed) return false
                val snapshot = snapshot()
                val code = event.keyCode
                if (code in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 && !event.isShiftPressed && !event.isAltPressed) {
                    open(snapshot.directTarget(code - KeyEvent.KEYCODE_0) ?: return false)
                    return true
                }
                if ((code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) && event.isAltPressed && !event.isShiftPressed) {
                    val direction = if (code == KeyEvent.KEYCODE_DPAD_UP) SessionKeyboardShortcuts.Direction.previous else SessionKeyboardShortcuts.Direction.next
                    open(snapshot.relativeTarget(direction) ?: return false)
                    return true
                }
                if (code == KeyEvent.KEYCODE_F && !event.isShiftPressed && !event.isAltPressed) {
                    if (!snapshot.canFocusSearch) return false
                    if (view.usesSidebar) {
                        if (!store.state.isSidebarShown) store.send(HomeFeature.Action.Settings(HomeSettingsFeature.Action.SidebarToggled))
                    } else {
                        view.isSessionDrawerPresented = true
                    }
                    view.search.isSearching = true
                    return true
                }
                if (code == KeyEvent.KEYCODE_N && event.isShiftPressed && !event.isAltPressed) {
                    if (!snapshot.canStartNewSession) return false
                    view.startNewSessionFromDrawer()
                    return true
                }
                return false
            }

            override fun group(context: Context): KeyboardShortcutGroup = SessionKeyboardShortcuts.group(context, snapshot())
        }
        host.sessionKeyboardShortcuts = handler
        onDispose {
            if (host.sessionKeyboardShortcuts === handler) host.sessionKeyboardShortcuts = null
        }
    }
}

package ai.opencode.feature.drawer

import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.OpenAtLaunch
import ai.opencode.server.model.OpenCodeSession

/** Settings › Sessions › Open at Launch for this server. */
val HomeFeature.State.openAtLaunch: OpenAtLaunch
    get() = OpenAtLaunch.resolve(server.persistenceID, openAtLaunchChoices)

fun HomeFeature.State.isOpenAtLaunch(sessionID: String): Boolean = openAtLaunch.sessionID == sessionID

/** The chosen session's title, for Settings › Sessions, while one is chosen and listed. */
val HomeFeature.State.openAtLaunchTitle: String?
    get() {
        val id = openAtLaunch.sessionID ?: return null
        return sessions.firstOrNull { it.id == id }?.title
    }

/** Saves [next] for this server. Reducers only. */
internal fun HomeFeature.State.settingOpenAtLaunch(next: OpenAtLaunch): HomeFeature.State {
    if (openAtLaunch == next) return this
    return updatingOpenAtLaunchChoices { it + (server.persistenceID to next) }
}

/** Choosing a session moves the choice to it; choosing it again returns to the choice it replaced. */
internal fun HomeFeature.State.togglingOpenAtLaunch(sessionID: String): HomeFeature.State {
    val current = openAtLaunch
    val next = if (current.sessionID == sessionID) current.base.choice else OpenAtLaunch.Session(sessionID, unchecked = current.base)
    return settingOpenAtLaunch(next)
}

/**
 * The chosen session while it's listed and not archived. One that's gone (from a loaded list) or
 * archived is cleared quietly, back to the choice it replaced.
 */
internal fun HomeFeature.State.checkingOpenAtLaunchSession(): Pair<HomeFeature.State, OpenCodeSession?> {
    val choice = openAtLaunch
    val id = choice.sessionID ?: return this to null
    val listed = sessions.firstOrNull { it.id == id }
    if (listed != null && listed.archivedMilliseconds == null) return this to listed
    // An unloaded list can't say the session is gone.
    if (listed == null && !snapshotLoaded) return this to null
    AppLog.app.info { "open at launch session is gone; cleared" }
    return settingOpenAtLaunch(choice.base.choice) to null
}

/** Opens [session] as Last Viewed and read, as the drawer would. */
internal fun HomeFeature.State.openingAtLaunch(session: OpenCodeSession, reason: String): HomeFeature.State =
    updatingLastViewedSessionIDs { it + (server.persistenceID to session.id) }
        .markingReadLocally(session)
        .let { it.openingDetail(session, cachedItems = it.cachedTranscriptItems(session), reason = reason) }

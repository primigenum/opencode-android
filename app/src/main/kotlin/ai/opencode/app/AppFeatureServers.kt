package ai.opencode.app

import ai.opencode.core.dependencies.PasteboardClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.feature.system.SessionDirectory
import ai.opencode.feature.composer.ComposerPersistence
import ai.opencode.feature.composer.modelpicker.ModelDisplayNames
import ai.opencode.feature.session.SessionMediaWindows
import ai.opencode.feature.session.sessionMediaWindows
import ai.opencode.feature.system.SystemIntegrationClient
import ai.opencode.feature.transcript.sessionSeenWatermarks
import ai.opencode.feature.system.notifications.PushSetting
import ai.opencode.feature.system.notifications.SessionNotificationsClient
import ai.opencode.feature.system.share.ShareInboxClient
import ai.opencode.feature.voice.VoiceSharedKeys
import ai.opencode.feature.voice.voiceServerID
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.model.ModelVisibility
import ai.opencode.server.rememberName

/** Renames a saved server in place, without reconnecting; Home takes the name too. */
internal fun renameServer(server: OpenCodeServer, name: String, state: AppFeature.State): AppFeature.State {
    val trimmed = name.trim()
    val renamed = (state.knownServers.firstOrNull { it.persistenceID == server.persistenceID } ?: server)
        .copy(name = trimmed.ifEmpty { null })
    var next = state
    val home = next.home
    if (home != null && home.server.persistenceID == renamed.persistenceID) {
        next = next.copy(home = home.copy(connection = home.connection.copy(server = home.server.copy(name = renamed.name))))
    }
    renamed.rememberName()
    return next
}

internal fun AppFeature.selectServer(
    server: OpenCodeServer,
    state: AppFeature.State,
    preservingPending: Boolean = false,
    keepingHome: Boolean = false,
    pairing: PairingArrival? = null,
): Reduced<AppFeature.State, AppFeature.Action> = connect(
    state.copy(isScanningPairingCode = false, isEditingServer = false, editingSavedServer = null).load(server),
    preservingPending = preservingPending,
    keepingHome = keepingHome,
    pairing = pairing,
)

/** The form opens over Home; Home stays until the edit connects. */
internal fun editServer(server: OpenCodeServer, state: AppFeature.State): AppFeature.State {
    val saved = state.knownServers.firstOrNull { it.persistenceID == server.persistenceID } ?: server
    return state.copy(editingSavedServer = saved, manualEntryDraft = null, isEditingServer = true).load(saved)
}

/** Pairing's own screen: scan a code, or paste the link `opencode pair` prints. */
internal fun beginScanningPairingCode(state: AppFeature.State): AppFeature.State =
    state.copy(editingSavedServer = null, isScanningPairingCode = true)

/** Opens the form for a new server: the last failed entry, or a blank one. */
internal fun beginNewServer(state: AppFeature.State): AppFeature.State {
    val next = state.copy(isEditingServer = true, editingSavedServer = null)
    val draft = next.manualEntryDraft
    return if (draft != null) next.load(draft) else next.copy(
        serverURL = "",
        username = "opencode",
        password = "",
        alternateURLs = emptyList(),
        preferredURLs = emptyList(),
        reportedHostname = null,
        httpsOnly = false,
        httpOrigin = false,
        serverName = "",
        headers = emptyList(),
    )
}

/** Leaving Home to pair. */
internal fun leaveHome(state: AppFeature.State): AppFeature.State {
    val current = state.homeServer ?: return state.withoutHome()
    return state.copy(returnServer = current).withoutHome()
}

/**
 * Pairing starts by leaving Home, unless Resonance is covering an existing Home: then that Home
 * stays alive underneath and comes back if pairing is cancelled or fails.
 */
internal fun preparingPairing(state: AppFeature.State): AppFeature.State =
    if (state.keepsHomeUnderResonance) state.copy(returnServer = state.homeServer) else leaveHome(state)

/** An empty or wrong clipboard is an ordinary mistake: say so beside Paste, not in an error report. */
internal fun pastePairingCode(state: AppFeature.State): Reduced<AppFeature.State, AppFeature.Action> {
    val text = dependency(PasteboardClient).string().orEmpty()
    val problem = pasteProblem(text)
    if (problem != null) {
        dependency(HapticsClient).play(Haptic.error)
        val withError = state.copy(pasteError = problem)
        return if (withError.keepsHomeUnderResonance) {
            cancelResonanceAttempt(withError)
        } else {
            cancelConnection(withError)
        }
    }
    return Reduced(state, Effect.send(AppFeature.Action.PairingCodeScanned(text)))
}

/** Why pasted text can't pair, or null when it can. */
internal fun pasteProblem(text: String): String? {
    if (text.isBlank()) return AppFeature.EMPTY_CLIPBOARD_MESSAGE
    val error = validatePairing(text).exceptionOrNull() ?: return null
    return pairingProblem(error.message.orEmpty())
}

internal fun cancelConnection(
    state: AppFeature.State,
    connection: AppFeature.State.Connection = AppFeature.State.Connection.Picking,
): Reduced<AppFeature.State, AppFeature.Action> = Reduced(
    state.copy(connection = connection, connectionAttempt = null, pendingNotification = null, pendingSystemAction = null),
    Effect.cancel(
        listOf(
            AppFeature.CancelID.Health, AppFeature.CancelID.Home, AppFeature.CancelID.Notification,
            AppFeature.CancelID.SystemSession, AppFeature.CancelID.SwitchTimeout,
        ),
    ),
)

/** Removing the server in use leaves Home for the saved servers, or the welcome screen when none is left. */
internal fun serverDeleted(state: AppFeature.State, server: OpenCodeServer): Reduced<AppFeature.State, AppFeature.Action> {
    var next = state
    val wasInUse = next.homeServer?.persistenceID == server.persistenceID
    if (wasInUse) next = next.withoutHome()
    if (next.returnServer?.persistenceID == server.persistenceID) next = next.copy(returnServer = null)
    val wasEditingServer = next.editingSavedServer?.persistenceID == server.persistenceID
    if (wasEditingServer) next = next.copy(editingSavedServer = null, isEditingServer = false)
    next.savedServers.update { servers -> servers.filterNot { it.persistenceID == server.persistenceID } }
    if (next.savedServer.value?.persistenceID == server.persistenceID) next.savedServer.set(null)
    discardStagedFiles(next.pendingShares.filter { it.handoff.serverID == server.persistenceID })
    next = next.copy(pendingShares = next.pendingShares.filterNot { it.handoff.serverID == server.persistenceID })
    dependency(ShareInboxClient).removeTargets(server.persistenceID)
    val sessionNotifications = dependency(SessionNotificationsClient)
    val forgotten = Effect.concatenate(
        Effect.run<AppFeature.Action> { sessionNotifications.setSetting(server, PushSetting(isOn = false)) },
        forgetIdentity(server, next).effect,
    )
    if (wasInUse || wasEditingServer || next.connectingServerID == server.id) {
        val cancelled = cancelConnection(next)
        return Reduced(cancelled.state, Effect.merge(cancelled.effect, forgotten))
    }
    return Reduced(next, forgotten)
}

/**
 * Forgets what the system, notifications, the composer, the drawer and voice keep for a server
 * that is no longer saved.
 */
internal fun forgetIdentity(server: OpenCodeServer, state: AppFeature.State): Reduced<AppFeature.State, AppFeature.Action> {
    val persistenceID = server.persistenceID
    dependency(ComposerPersistence).removeServer(persistenceID)
    if (persistenceID in state.cachedHomeSnapshots.value) state.cachedHomeSnapshots.update { it - persistenceID }
    if (persistenceID in state.lastViewedSessionIDs.value) state.lastViewedSessionIDs.update { it - persistenceID }
    val transcripts = ServerSharedKeys.cachedTranscriptSnapshots()
    if (transcripts.value.entries.any { it.serverID == persistenceID }) transcripts.update { it.removeEntries(persistenceID) }
    forgetServerKeys(server)
    dependency(SystemIntegrationClient).removeServer(SessionDirectory.serverKey(persistenceID))
    val sessionNotifications = dependency(SessionNotificationsClient)
    return Reduced(state, Effect.run { sessionNotifications.forget(persistenceID) })
}

/**
 * Drops what the shared keys keep for a removed server: `$persistenceID|sessionID` entries, its
 * own ID, and voice transcripts keyed by any address it was reached at.
 */
private fun forgetServerKeys(server: OpenCodeServer) {
    val persistenceID = server.persistenceID
    val prefix = "$persistenceID|"
    fun forgetListKeys(key: SharedKey<List<String>>) {
        val stored = shared(key)
        if (stored.value.any { it.startsWith(prefix) }) stored.update { keys -> keys.filterNot { it.startsWith(prefix) } }
    }
    fun forgetSetKeys(key: SharedKey<Set<String>>) {
        val stored = shared(key)
        if (stored.value.any { it.startsWith(prefix) }) stored.update { keys -> keys.filterNot { it.startsWith(prefix) }.toSet() }
    }
    fun forgetServerEntry(key: SharedKey<Set<String>>) {
        val stored = shared(key)
        if (persistenceID in stored.value) stored.update { it - persistenceID }
    }
    fun <V> forgetServerMapEntry(key: SharedKey<Map<String, V>>) {
        val stored = shared(key)
        if (persistenceID in stored.value) stored.update { it - persistenceID }
    }
    forgetListKeys(SharedKeys.pinnedSessionKeys)
    forgetListKeys(SharedKeys.openSessionKeys)
    forgetSetKeys(SharedKeys.hiddenSessionKeys)
    forgetSetKeys(SharedKeys.manuallyUnreadSessionKeys)
    forgetSetKeys(SharedKeys.mutedSessionKeys)
    val reads = shared(SharedKeys.sessionReadDates)
    if (reads.value.keys.any { it.startsWith(prefix) }) reads.update { dates -> dates.filterKeys { !it.startsWith(prefix) } }
    val watermarks = shared(SharedKeys.sessionSeenWatermarks)
    val seen = watermarks.value.entries.keys.filter { it.startsWith(prefix) }
    if (seen.isNotEmpty()) watermarks.update { current -> seen.fold(current) { wm, key -> wm.removing(key) } }
    forgetServerEntry(SharedKeys.initializedInboxServerIDs)
    forgetServerEntry(SharedKeys.sessionListHiddenServerIDs)
    forgetServerEntry(SharedKeys.uploadUnsupportedServerIDs)
    val windows = shared(SharedKeys.sessionMediaWindows)
    val stale = windows.value.entries.keys.filter { it.startsWith(prefix) }
    if (stale.isNotEmpty()) {
        windows.update { current ->
            SessionMediaWindows(
                entries = current.entries - stale.toSet(),
                order = current.order.filterNot { it in stale },
            )
        }
    }
    val voices = shared(VoiceSharedKeys.voiceTranscripts)
    val addresses = server.candidateURLs
    // A session ID never holds `:`, so an address without port cannot claim a same-host
    // server that has one ("https://host:" is also the prefix of "https://host:49374:ses").
    val voiceKeys = voices.value.keys.filter { key ->
        addresses.any { address ->
            val prefix = "$address:"
            key.startsWith(prefix) && ':' !in key.removePrefix(prefix)
        }
    }
    if (voiceKeys.isNotEmpty()) voices.update { records -> records - voiceKeys.toSet() }
    val delegators = shared(VoiceSharedKeys.voiceDelegatorSessionIDs)
    val voiceID = voiceServerID(server)
    if (voiceID in delegators.value) delegators.update { it - voiceID }
    forgetServerMapEntry(VoiceSharedKeys.voiceModelsByServer)
    forgetServerMapEntry(VoiceSharedKeys.voiceModelsEpochs)
    forgetServerMapEntry(VoiceSharedKeys.serverVoiceSupportByServer)
    forgetServerMapEntry(ModelVisibility.modelVisibilityByServer)
    forgetServerMapEntry(ModelDisplayNames.modelDisplayNamesByServer)
}

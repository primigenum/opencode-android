package ai.opencode.feature.session

import ai.opencode.core.strings.localized
import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.PasteboardClient
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.feature.session.sheet.clientError
import ai.opencode.feature.session.sheet.clientResult
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerIDClient
import ai.opencode.server.model.OpenCodeExportFormat
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.ServerCapabilities
import ai.opencode.server.model.ServerCapability
import ai.opencode.server.model.SessionTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * The Session sheet's own work (rename, compact, fork, export, and the confirmations around them).
 * What the sheet shows (title, model, context, cost) is read from the session; list-level actions
 * are delegated to Home.
 */
class SessionSheetFeature : Reducer<SessionSheetFeature.State, SessionSheetFeature.Action> {
    data class State(
        val server: OpenCodeServer,
        val sessionID: String,
        val renameDraft: String = "",
        /** The title the rename prompt opened with: submitting it unchanged sends nothing. */
        val renameOriginalTitle: String = "",
        val isRenaming: Boolean = false,
        val operation: Operation? = null,
        val confirmsDeletion: Boolean = false,
        val confirmsRestart: Boolean = false,
        val exportedFile: ExportedFile? = null,
        val failure: Failure? = null,
        /** Auto Rename failed: the title stays and says so briefly, no alert. */
        val autoRenameFailed: Boolean = false,
        /** The composer's pick waiting for the next send: compaction applies it first, as the TUI does. */
        val pendingModel: OpenCodeModelRef? = null,
        /** True when this sheet belongs to a session started by a subagent tool call. */
        val isSubagent: Boolean = false,
        /** The session's server title and working directory, as Restart reads them. */
        val sessionTitle: String = "",
        val directory: String = "",
        /** The server's version table; unknown until [Action.CapabilitiesRequested] resolves it. */
        val capabilities: ServerCapabilities = ServerCapabilities.unknown,
    ) {
        /** A subagent session forks only once the server is known to support it; root sessions fork on any server. */
        val canFork: Boolean get() = !isSubagent || capabilities.supports(ServerCapability.SubagentFork)

        /** Archiving exists from 2.1.0; Restart falls back to Delete elsewhere. */
        val canArchive: Boolean get() = capabilities.supports(ServerCapability.SessionArchive)
    }

    /** The answer to the Restart confirmation: keep it, archive it or delete it once the new session opens. */
    enum class RestartDecision { Cancel, Archive, Delete }

    sealed interface Operation {
        data object Renaming : Operation
        data object Compacting : Operation
        data object Forking : Operation
        /** The server is writing a title; the title breathes until it arrives. */
        data object AutoRenaming : Operation
        data class Exporting(val format: OpenCodeExportFormat) : Operation
        /** Creating the new session, renaming it and archiving or deleting this one. */
        data object Restarting : Operation
    }

    sealed interface RestartResult {
        data class Restarted(val session: OpenCodeSession) : RestartResult
        /** The new session wasn't created or renamed: this one stays as it was. */
        data class CreateFailed(val error: OpenCodeClientError) : RestartResult
        /** The new session is ready but this one wasn't archived or deleted: it stays. */
        data class ReplaceFailed(val session: OpenCodeSession, val decision: RestartDecision, val error: OpenCodeClientError) : RestartResult
    }

    /** A written export, by absolute path. */
    data class ExportedFile(val path: String) {
        val id: String get() = path
    }

    data class Failure(val title: String, val message: String)

    sealed interface Action {
        // Bindings.
        data class RenameDraftChanged(val draft: String) : Action
        /** The rename prompt was dismissed (Cancel, back, outside tap). */
        data class IsRenamingChanged(val isRenaming: Boolean) : Action
        data class ConfirmsDeletionChanged(val confirmsDeletion: Boolean) : Action
        data class PendingModelChanged(val model: OpenCodeModelRef?) : Action

        data class RenameTapped(val currentTitle: String) : Action
        data object RenameSubmitted : Action
        /** The server writes a title from the conversation, as for a new session. */
        data object AutoRenameTapped : Action
        data class RenameFinished(val title: String, val error: OpenCodeClientError?, val sessionID: String) : Action
        data object AutoRenameFailureCleared : Action
        data object CompactTapped : Action
        data class CompactFinished(val error: OpenCodeClientError?, val model: OpenCodeModelRef?) : Action
        data object CapabilitiesRequested : Action
        data class CapabilitiesLoaded(val capabilities: ServerCapabilities) : Action
        data object ForkTapped : Action
        data class ForkFinished(val result: Result<OpenCodeSession>) : Action
        data class ExportTapped(val format: OpenCodeExportFormat, val title: String) : Action
        data class ExportFinished(val result: Result<String>) : Action
        /** The share sheet closed: the written file is removed. */
        data object ExportDismissed : Action
        data object CopySessionIDTapped : Action
        data object PinTapped : Action
        data object ReadTapped : Action
        data object MuteTapped : Action
        data object OpenAtLaunchTapped : Action
        data object DeleteTapped : Action
        data object DeleteConfirmed : Action
        data object RestartTapped : Action
        data class RestartChoice(val decision: RestartDecision) : Action
        data class RestartFinished(val result: RestartResult) : Action
        data object FailureDismissed : Action
        data class Delegate(val delegate: SessionSheetFeature.Delegate) : Action
    }

    sealed interface Delegate {
        data class Renamed(val title: String) : Delegate
        /** With the waiting pick it applied first, if any. */
        data class Compacted(val model: OpenCodeModelRef?) : Delegate
        data class Forked(val session: OpenCodeSession) : Delegate
        /** Restart of [sessionID] starts: Home snapshots its pin before the old session can be purged. */
        data class RestartStarted(val sessionID: String) : Delegate
        /** Restart of [sessionID] failed: Home drops its pin snapshot. */
        data class RestartFailed(val sessionID: String) : Delegate
        data class Restarted(val session: OpenCodeSession, val previousSessionID: String) : Delegate
        data object TogglePin : Delegate
        data object ToggleRead : Delegate
        data object ToggleMute : Delegate
        data object ToggleOpenAtLaunch : Delegate
        data object DeleteSession : Delegate
    }

    private enum class CancelID { AutoRenameFailure }

    override fun reduce(state: State, action: Action): Reduced<State, Action> {
        val haptics = dependency(HapticsClient)
        return when (action) {
            is Action.Delegate -> Reduced(state)
            is Action.RenameDraftChanged -> Reduced(state.copy(renameDraft = action.draft))
            is Action.IsRenamingChanged -> Reduced(state.copy(isRenaming = action.isRenaming))
            is Action.ConfirmsDeletionChanged -> Reduced(state.copy(confirmsDeletion = action.confirmsDeletion))
            is Action.PendingModelChanged -> Reduced(state.copy(pendingModel = action.model))

            is Action.RenameTapped -> {
                if (state.operation != null) return Reduced(state)
                Reduced(state.copy(renameDraft = action.currentTitle, renameOriginalTitle = action.currentTitle, isRenaming = true))
            }

            Action.RenameSubmitted -> {
                val next = state.copy(isRenaming = false)
                val title = next.renameDraft.trim()
                if (next.operation != null || title.isEmpty() || title == next.renameOriginalTitle.trim()) return Reduced(next)
                val client = dependency(OpenCodeClient)
                val (server, sessionID) = next.server to next.sessionID
                Reduced(
                    next.copy(operation = Operation.Renaming),
                    Effect.run { send ->
                        val error = clientError { client.renameSession(server, sessionID, title) }
                        send(Action.RenameFinished(title, error, sessionID))
                    },
                )
            }

            Action.AutoRenameTapped -> {
                val next = state.copy(isRenaming = false)
                if (next.operation != null) return Reduced(next)
                val client = dependency(OpenCodeClient)
                val (server, sessionID) = next.server to next.sessionID
                Reduced(
                    next.copy(operation = Operation.AutoRenaming, autoRenameFailed = false),
                    Effect.run { send ->
                        var title = ""
                        // An empty title asks the server to generate one; it answers once the new title is saved.
                        val error = clientError {
                            client.renameSession(server, sessionID, "")
                            title = client.getSession(server, sessionID).serverTitle
                        }
                        send(Action.RenameFinished(if (error == null) title else "", error, sessionID))
                    },
                )
            }

            is Action.RenameFinished -> {
                // A rename for a session this sheet no longer shows isn't its business.
                if (action.sessionID != state.sessionID) return Reduced(state)
                val wasAuto = state.operation == Operation.AutoRenaming
                var next = state.copy(operation = null)
                // The server answers Auto Rename the same way whether or not it wrote a title: when
                // its title model fails, it keeps the old one and still succeeds. A title that comes
                // back unchanged, or still unnamed (shown as its first prompt), failed too.
                val autoRenameChangedNothing = wasAuto && action.error == null &&
                    (action.title == state.renameOriginalTitle || SessionTitle.isPlaceholder(action.title))
                if (wasAuto && (action.error != null || autoRenameChangedNothing)) {
                    // The old title stays; the line under it says so for a moment.
                    next = next.copy(autoRenameFailed = true)
                    haptics.play(Haptic.error)
                    val clock = dependency(Clock)
                    return Reduced(
                        next,
                        Effect.run<Action> { send ->
                            clock.sleep(2200.milliseconds)
                            send(Action.AutoRenameFailureCleared)
                        }.cancellable(CancelID.AutoRenameFailure, cancelInFlight = true),
                    )
                }
                action.error?.let { return fail(next, localized(R.string.session_sheet_rename_failed_title), it, haptics) }
                Reduced(next, Effect.send(Action.Delegate(Delegate.Renamed(action.title))))
            }

            Action.AutoRenameFailureCleared -> Reduced(state.copy(autoRenameFailed = false))

            Action.CompactTapped -> {
                if (state.operation != null) return Reduced(state)
                val client = dependency(OpenCodeClient)
                val (server, sessionID, model) = Triple(state.server, state.sessionID, state.pendingModel)
                Reduced(
                    state.copy(operation = Operation.Compacting),
                    Effect.run { send ->
                        val error = clientError {
                            if (model != null) client.switchModel(server, sessionID, model)
                            client.compactSession(server, sessionID)
                        }
                        send(Action.CompactFinished(error, if (error == null) model else null))
                    },
                )
            }

            is Action.CompactFinished -> {
                val next = state.copy(operation = null)
                action.error?.let { return fail(next, localized(R.string.session_sheet_compact_failed_title), it, haptics) }
                haptics.play(Haptic.success)
                Reduced(next, Effect.send(Action.Delegate(Delegate.Compacted(action.model))))
            }

            Action.CapabilitiesRequested -> {
                if (state.capabilities.isKnown) return Reduced(state)
                val client = dependency(OpenCodeClient)
                val server = state.server
                Reduced(
                    state,
                    Effect.run { send ->
                        val capabilities = clientResult { client.capabilities(server) }.getOrElse { ServerCapabilities.unknown }
                        send(Action.CapabilitiesLoaded(capabilities))
                    },
                )
            }

            is Action.CapabilitiesLoaded -> Reduced(state.copy(capabilities = action.capabilities))

            Action.ForkTapped -> {
                if (state.operation != null || !state.canFork) return Reduced(state)
                val client = dependency(OpenCodeClient)
                val (server, sessionID) = state.server to state.sessionID
                Reduced(
                    state.copy(operation = Operation.Forking),
                    Effect.run { send -> send(Action.ForkFinished(clientResult { client.forkSession(server, sessionID, null) })) },
                )
            }

            is Action.ForkFinished -> action.result.fold(
                onSuccess = { Reduced(state.copy(operation = null), Effect.send(Action.Delegate(Delegate.Forked(it)))) },
                onFailure = { fail(state, localized(R.string.session_sheet_fork_failed_title), it.asClientError(), haptics) },
            )

            is Action.ExportTapped -> {
                if (state.operation != null) return Reduced(state)
                val client = dependency(OpenCodeClient)
                val sessionExport = dependency(SessionExportClient)
                val exportID = dependency(UuidClient).next()
                val (server, sessionID) = state.server to state.sessionID
                val (format, title) = action.format to action.title
                Reduced(
                    state.copy(operation = Operation.Exporting(format)),
                    Effect.run { send ->
                        val result = clientResult {
                            val body = client.exportSession(server, sessionID)
                            try {
                                withContext(Dispatchers.IO) { sessionExport.write(body, format, title, exportID) }
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (_: Exception) {
                                throw OpenCodeClientError(localized(R.string.session_sheet_save_export_failed))
                            }
                        }
                        send(Action.ExportFinished(result))
                    },
                )
            }

            is Action.ExportFinished -> action.result.fold(
                onSuccess = { path ->
                    val sessionExport = dependency(SessionExportClient)
                    // Android: the system share sheet is started by the client (an Intent), never by a composable.
                    Reduced(
                        state.copy(operation = null, exportedFile = ExportedFile(path)),
                        Effect.run { sessionExport.share(path) },
                    )
                },
                onFailure = { fail(state, localized(R.string.session_sheet_export_failed_title), it.asClientError(), haptics) },
            )

            Action.ExportDismissed -> {
                val file = state.exportedFile ?: return Reduced(state)
                val sessionExport = dependency(SessionExportClient)
                Reduced(state.copy(exportedFile = null), Effect.run { sessionExport.remove(file.path) })
            }

            Action.CopySessionIDTapped -> {
                haptics.play(Haptic.tap)
                val sessionID = state.sessionID
                val pasteboard = dependency(PasteboardClient)
                Reduced(state, Effect.run { pasteboard.setString(sessionID) })
            }

            Action.PinTapped -> Reduced(state, Effect.send(Action.Delegate(Delegate.TogglePin)))
            Action.ReadTapped -> Reduced(state, Effect.send(Action.Delegate(Delegate.ToggleRead)))
            Action.MuteTapped -> Reduced(state, Effect.send(Action.Delegate(Delegate.ToggleMute)))
            Action.OpenAtLaunchTapped -> Reduced(state, Effect.send(Action.Delegate(Delegate.ToggleOpenAtLaunch)))

            Action.DeleteTapped -> Reduced(state.copy(confirmsDeletion = true))
            Action.DeleteConfirmed -> Reduced(state.copy(confirmsDeletion = false), Effect.send(Action.Delegate(Delegate.DeleteSession)))

            Action.RestartTapped -> {
                if (state.operation != null || state.isSubagent) return Reduced(state)
                val next = state.copy(confirmsRestart = true)
                if (state.capabilities.isKnown) Reduced(next) else Reduced(next, Effect.send(Action.CapabilitiesRequested))
            }

            is Action.RestartChoice -> when (action.decision) {
                RestartDecision.Cancel -> Reduced(state.copy(confirmsRestart = false))
                RestartDecision.Archive, RestartDecision.Delete -> {
                    if (!state.confirmsRestart || state.operation != null) return Reduced(state)
                    if (action.decision == RestartDecision.Archive && !state.canArchive) return Reduced(state)
                    val client = dependency(OpenCodeClient)
                    val newSessionID = dependency(ServerIDClient).sessionID()
                    val server = state.server
                    val sessionID = state.sessionID
                    val title = state.sessionTitle
                    val directory = state.directory
                    val decision = action.decision
                    Reduced(
                        state.copy(confirmsRestart = false, operation = Operation.Restarting),
                        // The notice goes out before the network call: the pin must be snapshotted
                        // before deleting the old session can purge its key.
                        Effect.merge(
                            Effect.send(Action.Delegate(Delegate.RestartStarted(sessionID))),
                            Effect.run<Action> { send ->
                                val created = clientResult {
                                    val session = client.createSession(server, directory, newSessionID)
                                    if (SessionTitle.isPlaceholder(title)) {
                                        session
                                    } else {
                                        client.renameSession(server, newSessionID, title)
                                        session.copy(serverTitle = title)
                                    }
                                }
                                val failure = created.exceptionOrNull()
                                if (failure != null) {
                                    send(Action.RestartFinished(RestartResult.CreateFailed(failure.asClientError())))
                                } else {
                                    val session = created.getOrThrow()
                                    val replaced = clientResult {
                                        when (decision) {
                                            RestartDecision.Archive -> client.archiveSession(server, sessionID)
                                            RestartDecision.Delete -> client.deleteSession(server, sessionID)
                                            RestartDecision.Cancel -> Unit
                                        }
                                    }
                                    val replaceFailure = replaced.exceptionOrNull()
                                    send(
                                        Action.RestartFinished(
                                            if (replaceFailure == null) RestartResult.Restarted(session)
                                            else RestartResult.ReplaceFailed(session, decision, replaceFailure.asClientError()),
                                        ),
                                    )
                                }
                            },
                        ),
                    )
                }
            }

            is Action.RestartFinished -> when (val result = action.result) {
                is RestartResult.Restarted -> {
                    haptics.play(Haptic.success)
                    Reduced(
                        state.copy(confirmsRestart = false, operation = null),
                        Effect.send(Action.Delegate(Delegate.Restarted(result.session, previousSessionID = state.sessionID))),
                    )
                }
                is RestartResult.CreateFailed -> {
                    val failed = fail(state.copy(confirmsRestart = false), localized(R.string.session_restart_failed_title), result.error, haptics)
                    Reduced(failed.state, Effect.send(Action.Delegate(Delegate.RestartFailed(state.sessionID))))
                }
                is RestartResult.ReplaceFailed -> {
                    val title = localized(
                        if (result.decision == RestartDecision.Archive) R.string.session_restart_archive_failed_title
                        else R.string.session_restart_delete_failed_title,
                    )
                    val message = localized(R.string.session_restart_remove_failed_message, result.error.message)
                    val failed = fail(state.copy(confirmsRestart = false), title, OpenCodeClientError(message), haptics)
                    Reduced(failed.state, Effect.send(Action.Delegate(Delegate.RestartFailed(state.sessionID))))
                }
            }

            Action.FailureDismissed -> Reduced(state.copy(failure = null))
        }
    }

    private fun fail(state: State, title: String, error: OpenCodeClientError, haptics: HapticsClient): Reduced<State, Action> {
        haptics.play(Haptic.error)
        return Reduced(state.copy(operation = null, failure = Failure(title, error.message)))
    }
}

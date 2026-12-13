package ai.opencode.feature.session

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.PasteboardClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.log.AppLog
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.core.strings.localized
import ai.opencode.feature.session.sheet.clientError
import ai.opencode.feature.session.sheet.clientResult
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodePty
import ai.opencode.server.model.OpenCodePtyCreateInput
import ai.opencode.server.model.OpenCodePtyEvent
import ai.opencode.server.model.OpenCodePtySession
import ai.opencode.server.model.OpenCodePtyStatus
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.milliseconds

/**
 * A live terminal on one server PTY. Lists the folder's PTYs, opens the WebSocket of the running
 * one (or starts a new PTY), and turns its raw output into the text a person reads. The stream and
 * the rendered buffers live beside the state so the immutable [State] only changes when something
 * visible changes.
 */
class TerminalFeature : Reducer<TerminalFeature.State, TerminalFeature.Action> {
    companion object {
        /** How long the copied cue stays up. */
        val copiedFeedback = 1_500.milliseconds
    }

    data class State(
        val server: OpenCodeServer,
        val directory: String,
        /** Every PTY the folder has listed, running or finished. */
        val ptys: List<OpenCodePty> = emptyList(),
        val selectedPtyID: String? = null,
        /** The rendered text of each PTY, kept here so a new chunk changes the state. */
        val outputs: Map<String, String> = emptyMap(),
        /** The last replay cursor each PTY reported, for a reconnect that neither repeats nor drops output. */
        val cursors: Map<String, Long> = emptyMap(),
        /** The command bar's text, not yet sent. */
        val input: String = "",
        /** A send waiting for the socket: it goes out once the stream connects. */
        val sendOnConnect: Boolean = false,
        val isLoading: Boolean = true,
        val isConnecting: Boolean = false,
        val isConnected: Boolean = false,
        val error: String? = null,
        /** The copied cue; [CopyOutputTapped] sets it and [CopiedFeedbackEnded] clears it. */
        val hasCopiedOutput: Boolean = false,
    ) {
        val selectedPty: OpenCodePty? get() = ptys.firstOrNull { it.id == selectedPtyID }
        val output: String get() = selectedPtyID?.let { outputs[it] }.orEmpty()
        val isRunning: Boolean get() = selectedPty?.status == OpenCodePtyStatus.Running
    }

    sealed interface Action {
        /** Sent by the view while it is on screen: list the folder's PTYs and open one. */
        data object Task : Action
        /** Android: the view left the screen or the sheet closed. */
        data object TaskEnded : Action
        data class PtysLoaded(val result: Result<List<OpenCodePty>>) : Action
        data class PtyCreated(val result: Result<OpenCodePty>) : Action
        data class StreamConnected(val ptyID: String, val generation: Int) : Action
        data class OutputReceived(val ptyID: String, val generation: Int, val text: String) : Action
        data class CursorReceived(val ptyID: String, val generation: Int, val cursor: Long) : Action
        data class StreamClosed(val ptyID: String, val generation: Int) : Action
        data class StreamFailed(val ptyID: String, val generation: Int) : Action
        data object NewTabTapped : Action
        data class TabSelected(val ptyID: String) : Action
        data class CloseTabTapped(val ptyID: String) : Action
        data object StopCurrentTapped : Action
        data class PtyRemoved(val ptyID: String, val error: OpenCodeClientError?) : Action
        data object ReconnectTapped : Action
        data class InputChanged(val text: String) : Action
        data object SendInputTapped : Action
        /** The socket's answer to one frame: [accepted] false keeps the text and shows the failure. */
        data class InputDelivery(val sentText: String, val accepted: Boolean) : Action
        data class QuickKeyTapped(val sequence: String) : Action
        data class ResizeRequested(val rows: Int, val cols: Int) : Action
        data class ResizeFinished(val result: Result<OpenCodePty>) : Action
        data object CopyOutputTapped : Action
        data object ShareOutputTapped : Action
        data object CopiedFeedbackEnded : Action
    }

    private enum class CancelID { Load, Stream, CopiedFeedback }

    /** The rendered screens, per PTY; they survive chunks and are dropped with their tab. */
    private val buffers = mutableMapOf<String, TerminalBuffer>()

    /** The open socket, if any, and the PTY it belongs to. */
    private var session: OpenCodePtySession? = null
    private var sessionPtyID: String? = null

    /**
     * A connection's token: actions from a stream that was replaced or ended carry an older one
     * and are dropped, so a slow frame can't write into another PTY's screen.
     */
    private var generation = 0

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> {
            val client = dependency(OpenCodeClient)
            val (server, directory) = state.server to state.directory
            Reduced(
                state.copy(isLoading = state.ptys.isEmpty(), error = null),
                Effect.run<Action> { send ->
                    send(Action.PtysLoaded(clientResult { client.listPtys(server, directory) }))
                }.cancellable(CancelID.Load, cancelInFlight = true),
            )
        }

        Action.TaskEnded -> {
            generation += 1
            session = null
            sessionPtyID = null
            Reduced(
                state.copy(isConnecting = false, isConnected = false, sendOnConnect = false),
                Effect.cancel(listOf(CancelID.Load, CancelID.Stream, CancelID.CopiedFeedback)),
            )
        }

        is Action.PtysLoaded -> {
            val next = state.copy(isLoading = false)
            action.result.fold(
                onSuccess = { ptys ->
                    val listed = next.copy(ptys = ptys)
                    val selected = listed.selectedPty?.takeIf { it.status == OpenCodePtyStatus.Running }
                    val running = selected ?: ptys.firstOrNull { it.status == OpenCodePtyStatus.Running }
                    when {
                        running == null -> create(listed)
                        running.id == listed.selectedPtyID && listed.isConnected -> Reduced(listed)
                        else -> open(listed, running.id)
                    }
                },
                onFailure = {
                    Reduced(next.copy(error = localized(R.string.session_shell_refresh_failed), isConnecting = false))
                },
            )
        }

        is Action.PtyCreated -> {
            val next = state.copy(isLoading = false)
            action.result.fold(
                onSuccess = { pty ->
                    val listed = next.copy(ptys = next.ptys.filterNot { it.id == pty.id } + pty)
                    open(listed, pty.id, restart = true)
                },
                onFailure = {
                    Reduced(next.copy(error = localized(R.string.session_shell_refresh_failed), isConnecting = false))
                },
            )
        }

        is Action.StreamConnected -> {
            if (!isCurrent(state, action.ptyID, action.generation)) {
                Reduced(state)
            } else {
                AppLog.stream.notice { "connected pty=${action.ptyID} generation=${action.generation}" }
                val next = state.copy(isConnecting = false, isConnected = true, error = null)
                val active = activeSession(next)
                if (next.sendOnConnect && active != null) {
                    val text = next.input + "\n"
                    Reduced(next, Effect.run<Action> { send -> send(Action.InputDelivery(text, deliver(active, action.ptyID, text))) })
                } else {
                    Reduced(next)
                }
            }
        }

        is Action.OutputReceived -> {
            if (!isCurrent(state, action.ptyID, action.generation)) {
                Reduced(state)
            } else {
                val buffer = buffer(action.ptyID, seed = state.outputs[action.ptyID])
                buffer.append(action.text)
                Reduced(
                    state.copy(
                        outputs = state.outputs + (action.ptyID to buffer.text()),
                        error = null,
                    ),
                )
            }
        }

        is Action.CursorReceived -> {
            if (!isCurrent(state, action.ptyID, action.generation)) {
                Reduced(state)
            } else {
                Reduced(state.copy(cursors = state.cursors + (action.ptyID to action.cursor)))
            }
        }

        is Action.StreamClosed -> {
            if (!isCurrent(state, action.ptyID, action.generation)) {
                Reduced(state)
            } else {
                if (sessionPtyID == action.ptyID) {
                    session = null
                    sessionPtyID = null
                }
                Reduced(state.copy(isConnecting = false, isConnected = false, sendOnConnect = false))
            }
        }

        is Action.StreamFailed -> {
            if (!isCurrent(state, action.ptyID, action.generation)) {
                Reduced(state)
            } else {
                if (sessionPtyID == action.ptyID) {
                    session = null
                    sessionPtyID = null
                }
                Reduced(
                    state.copy(
                        isConnecting = false,
                        isConnected = false,
                        sendOnConnect = false,
                        error = localized(R.string.session_shell_refresh_failed),
                    ),
                )
            }
        }

        Action.NewTabTapped -> create(state)

        is Action.TabSelected -> {
            if (state.ptys.none { it.id == action.ptyID }) {
                Reduced(state)
            } else if (action.ptyID == state.selectedPtyID && state.isConnected) {
                Reduced(state)
            } else {
                open(state, action.ptyID)
            }
        }

        is Action.CloseTabTapped -> closeTab(state, action.ptyID)

        Action.StopCurrentTapped -> state.selectedPtyID?.let { closeTab(state, it) } ?: Reduced(state)

        is Action.PtyRemoved -> {
            if (action.error == null || action.error.statusCode == 404) {
                Reduced(state)
            } else {
                Reduced(state.copy(error = localized(R.string.session_shell_stop_failed)))
            }
        }

        Action.ReconnectTapped -> {
            val selected = state.selectedPty
            if (selected != null) open(state, selected.id) else Reduced(state, Effect.send(Action.Task))
        }

        is Action.InputChanged -> Reduced(state.copy(input = action.text))

        Action.SendInputTapped -> {
            val active = activeSession(state)
            val selected = state.selectedPtyID
            when {
                state.sendOnConnect -> Reduced(state)
                active != null -> {
                    val text = state.input + "\n"
                    Reduced(
                        state,
                        Effect.run<Action> { send ->
                            send(Action.InputDelivery(text, deliver(active, selected.orEmpty(), text)))
                        },
                    )
                }
                selected != null -> open(state.copy(sendOnConnect = true), selected)
                else -> Reduced(state)
            }
        }

        is Action.InputDelivery -> {
            AppLog.stream.notice { "delivery accepted=${action.accepted} length=${action.sentText.length}" }
            if (action.accepted) {
                Reduced(
                    state.copy(
                        input = if (state.input + "\n" == action.sentText) "" else state.input,
                        sendOnConnect = false,
                    ),
                )
            } else {
                session = null
                sessionPtyID = null
                Reduced(
                    state.copy(
                        sendOnConnect = false,
                        isConnecting = false,
                        isConnected = false,
                        error = localized(R.string.session_shell_refresh_failed),
                    ),
                )
            }
        }

        is Action.QuickKeyTapped -> {
            val active = activeSession(state)
            if (active == null) {
                val selected = state.selectedPtyID
                AppLog.stream.notice { "quick key dropped pty=${selected ?: "none"} length=${action.sequence.length}" }
                if (selected == null) Reduced(state) else open(state, selected)
            } else {
                dependency(HapticsClient).play(Haptic.selection)
                Reduced(state, Effect.run { active.send(action.sequence) })
            }
        }

        is Action.ResizeRequested -> {
            val selected = state.selectedPty
            if (selected == null || action.rows <= 0 || action.cols <= 0) {
                Reduced(state)
            } else {
                val client = dependency(OpenCodeClient)
                val (server, directory) = state.server to state.directory
                Reduced(
                    state,
                    Effect.run<Action> { send ->
                        send(Action.ResizeFinished(clientResult { client.updatePty(server, directory, selected.id, null, action.rows, action.cols) }))
                    },
                )
            }
        }

        is Action.ResizeFinished -> {
            val error = action.result.exceptionOrNull()
            if (error == null) Reduced(state) else Reduced(state.copy(error = localized(R.string.session_shell_refresh_failed)))
        }

        Action.CopyOutputTapped -> {
            val output = state.output
            if (output.isEmpty()) {
                Reduced(state)
            } else {
                dependency(HapticsClient).play(Haptic.tap)
                val pasteboard = dependency(PasteboardClient)
                val clock = dependency(Clock)
                Reduced(
                    state.copy(hasCopiedOutput = true),
                    Effect.merge(
                        Effect.run { pasteboard.setString(output) },
                        Effect.run<Action> { send ->
                            clock.sleep(copiedFeedback)
                            send(Action.CopiedFeedbackEnded)
                        }.cancellable(CancelID.CopiedFeedback, cancelInFlight = true),
                    ),
                )
            }
        }

        Action.CopiedFeedbackEnded -> Reduced(if (state.hasCopiedOutput) state.copy(hasCopiedOutput = false) else state)

        Action.ShareOutputTapped -> {
            val output = state.output
            if (output.isEmpty()) {
                Reduced(state)
            } else {
                val title = state.selectedPty?.let { ttyLabel(it) } ?: state.directory
                val sessionExport = dependency(SessionExportClient)
                Reduced(state, Effect.run { sessionExport.shareText(output, title) })
            }
        }
    }

    /** Starts a PTY for the folder and opens it. */
    private fun create(state: State): Reduced<State, Action> {
        val client = dependency(OpenCodeClient)
        val (server, directory) = state.server to state.directory
        return Reduced(
            state.copy(isLoading = false, error = null),
            Effect.run<Action> { send ->
                send(Action.PtyCreated(clientResult { client.createPty(server, directory, OpenCodePtyCreateInput()) }))
            }.cancellable(CancelID.Load, cancelInFlight = true),
        )
    }

    /** Removes a tab, moves to a neighbour, and stops its socket. */
    private fun closeTab(state: State, ptyID: String): Reduced<State, Action> {
        if (state.ptys.none { it.id == ptyID }) return Reduced(state)
        val client = dependency(OpenCodeClient)
        val (server, directory) = state.server to state.directory
        val remove = Effect.run<Action> { send ->
            send(Action.PtyRemoved(ptyID, clientError { client.removePty(server, directory, ptyID) }))
        }.cancellable(CloseID(ptyID), cancelInFlight = true)
        buffers.remove(ptyID)
        val remaining = state.ptys.filterNot { it.id == ptyID }
        val next = state.copy(
            ptys = remaining,
            outputs = state.outputs - ptyID,
            cursors = state.cursors - ptyID,
        )
        if (ptyID != state.selectedPtyID) {
            return Reduced(next, remove)
        }
        generation += 1
        session = null
        sessionPtyID = null
        val neighbour = remaining.firstOrNull { it.status == OpenCodePtyStatus.Running } ?: remaining.firstOrNull()
        if (neighbour == null) {
            return Reduced(
                next.copy(selectedPtyID = null, isConnecting = false, isConnected = false),
                Effect.merge(remove, Effect.cancel(CancelID.Stream)),
            )
        }
        val opened = open(next.copy(selectedPtyID = null), neighbour.id)
        return Reduced(opened.state, Effect.merge(remove, opened.effect))
    }

    /**
     * Selects [ptyID] and opens its socket. A cursor already reported resumes the replay where
     * the screen ends; anything else starts over, so no byte is shown twice.
     */
    private fun open(state: State, ptyID: String, restart: Boolean = false): Reduced<State, Action> {
        val cursor = if (restart) null else state.cursors[ptyID]
        val resumes = cursor != null && state.outputs.containsKey(ptyID)
        if (!resumes) {
            buffers[ptyID] = TerminalBuffer()
        } else {
            buffer(ptyID, seed = state.outputs[ptyID])
        }
        val generation = ++this.generation
        AppLog.stream.notice { "open pty=$ptyID cursor=${cursor ?: "none"} generation=$generation resumes=$resumes" }
        val client = dependency(OpenCodeClient)
        val (server, directory) = state.server to state.directory
        val next = state.copy(
            selectedPtyID = ptyID,
            outputs = if (resumes) state.outputs else state.outputs + (ptyID to ""),
            isConnecting = true,
            isConnected = false,
            error = null,
        )
        return Reduced(next, stream(server, directory, ptyID, cursor, generation, client))
    }

    private fun stream(
        server: OpenCodeServer,
        directory: String,
        ptyID: String,
        cursor: Long?,
        generation: Int,
        client: OpenCodeClient,
    ): Effect<Action> = Effect.run<Action> { send ->
        val opened = client.connectPty(server, directory, ptyID, cursor)
        if (generation != this.generation) {
            opened.close()
            return@run
        }
        session = opened
        sessionPtyID = ptyID
        try {
            opened.events.collect { event ->
                when (event) {
                    OpenCodePtyEvent.Connected -> send(Action.StreamConnected(ptyID, generation))
                    is OpenCodePtyEvent.Output -> send(Action.OutputReceived(ptyID, generation, event.text))
                    is OpenCodePtyEvent.Cursor -> send(Action.CursorReceived(ptyID, generation, event.cursor))
                    is OpenCodePtyEvent.Closed -> {
                        AppLog.stream.notice { "closed pty=$ptyID code=${event.code} generation=$generation" }
                        send(Action.StreamClosed(ptyID, generation))
                    }
                    is OpenCodePtyEvent.Failed -> {
                        AppLog.stream.error { "failed pty=$ptyID generation=$generation" }
                        send(Action.StreamFailed(ptyID, generation))
                    }
                }
            }
        } finally {
            // Cancelling the collect (another tab, the sheet closing) must take the socket with it.
            opened.close()
        }
    }.cancellable(CancelID.Stream, cancelInFlight = true)

    private fun activeSession(state: State): OpenCodePtySession? {
        val selected = state.selectedPtyID ?: return null
        if (sessionPtyID != selected) return null
        return session
    }

    /** Sends one frame and reports whether the socket took it; a throw is a rejection, not a loss. */
    private suspend fun deliver(session: OpenCodePtySession, ptyID: String, text: String): Boolean {
        AppLog.stream.notice { "send pty=$ptyID length=${text.length}" }
        return try {
            session.send(text)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            AppLog.stream.error { "send failed pty=$ptyID: ${error.javaClass.simpleName}" }
            false
        }
    }

    private fun isCurrent(state: State, ptyID: String, generation: Int): Boolean =
        generation == this.generation && ptyID == state.selectedPtyID

    private fun buffer(ptyID: String, seed: String? = null): TerminalBuffer =
        buffers.getOrPut(ptyID) {
            TerminalBuffer().also { buffer -> if (!seed.isNullOrEmpty()) buffer.append(seed) }
        }
}

/** A tab's label: its title, else the command it runs. */
internal fun ttyLabel(pty: OpenCodePty): String = pty.title.ifBlank { pty.command.ifBlank { "tty" } }

/** A close's own cancellation key, so dismissing one tab can't cancel another's removal. */
private data class CloseID(val ptyID: String)

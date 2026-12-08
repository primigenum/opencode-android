package ai.opencode.server.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.Serializable

/** A server PTY (`Pty.Info`), driven over `/api/pty/{id}/connect`. */
data class OpenCodePty(
    val id: String,
    val title: String = "",
    val command: String = "",
    val args: List<String> = emptyList(),
    val cwd: String = "",
    val status: OpenCodePtyStatus = OpenCodePtyStatus.Running,
    val pid: Int = 0,
)

enum class OpenCodePtyStatus(val rawValue: String) {
    Running("running"),
    Exited("exited"),
    ;

    companion object {
        /** An unknown future status reads as finished, never as running. */
        fun of(raw: String): OpenCodePtyStatus = entries.firstOrNull { it.rawValue == raw } ?: Exited
    }
}

@Serializable
data class OpenCodePtyCreateInput(
    val command: String? = null,
    val args: List<String>? = null,
    val cwd: String? = null,
    val title: String? = null,
    val env: Map<String, String>? = null,
)

@Serializable
data class OpenCodePtySize(val rows: Int, val cols: Int)

@Serializable
data class OpenCodePtyUpdateInput(
    val title: String? = null,
    val size: OpenCodePtySize? = null,
)

/** What a PTY WebSocket carries: output, the replay cursor, and its lifecycle. */
sealed interface OpenCodePtyEvent {
    data object Connected : OpenCodePtyEvent
    data class Output(val text: String) : OpenCodePtyEvent
    data class Cursor(val cursor: Long) : OpenCodePtyEvent
    data class Closed(val code: Int, val reason: String) : OpenCodePtyEvent
    data class Failed(val message: String) : OpenCodePtyEvent
}

/** One live PTY connection: [events] is cold and opens the socket when collected. */
class OpenCodePtySession(
    val events: Flow<OpenCodePtyEvent>,
    val send: suspend (data: String) -> Boolean,
    val close: () -> Unit,
) {
    companion object {
        val empty = OpenCodePtySession(events = emptyFlow(), send = { false }, close = {})
    }
}

package ai.opencode.server.live

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.opencode.server.R
import ai.opencode.server.internal.WireJson
import ai.opencode.server.internal.lng
import ai.opencode.server.internal.obj
import ai.opencode.server.internal.opt
import ai.opencode.server.model.OpenCodePty
import ai.opencode.server.model.OpenCodePtyCreateInput
import ai.opencode.server.model.OpenCodePtyEvent
import ai.opencode.server.model.OpenCodePtySession
import ai.opencode.server.model.OpenCodePtySize
import ai.opencode.server.model.OpenCodePtyStatus
import ai.opencode.server.model.OpenCodePtyUpdateInput
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

private const val NORMAL_CLOSURE = 1000
private const val PTY_EVENT_BUFFER = 256

/** `Pty.Info` as the server sends it; optionals keep their defaults so older payloads decode. */
@Serializable
internal data class PtyInfo(
    val id: String,
    val title: String = "",
    val command: String = "",
    val args: List<String> = emptyList(),
    val cwd: String = "",
    val status: String = "running",
    val pid: Int = 0,
) {
    fun pty() = OpenCodePty(
        id = id,
        title = title,
        command = command,
        args = args,
        cwd = cwd,
        status = OpenCodePtyStatus.of(status),
        pid = pid,
    )
}

internal suspend fun requestPtys(server: OpenCodeServer, directory: String): List<OpenCodePty> =
    request<DataPayload<List<PtyInfo>>>("/api/pty", query = locationQuery(directory), server = server).data.map { it.pty() }

internal suspend fun requestCreatePty(server: OpenCodeServer, directory: String, input: OpenCodePtyCreateInput): OpenCodePty =
    request<DataPayload<PtyInfo>>(
        "/api/pty",
        query = locationQuery(directory),
        method = "POST",
        body = encodedBody(input, "pty"),
        server = server,
    ).data.pty()

internal suspend fun requestPty(server: OpenCodeServer, directory: String, ptyID: String): OpenCodePty =
    request<DataPayload<PtyInfo>>("/api/pty/$ptyID", query = locationQuery(directory), server = server).data.pty()

internal suspend fun requestUpdatePty(
    server: OpenCodeServer,
    directory: String,
    ptyID: String,
    title: String?,
    rows: Int?,
    cols: Int?,
): OpenCodePty {
    val size = if (rows != null && cols != null) OpenCodePtySize(rows = rows, cols = cols) else null
    val input = OpenCodePtyUpdateInput(title = title, size = size)
    return request<DataPayload<PtyInfo>>(
        "/api/pty/$ptyID",
        query = locationQuery(directory),
        method = "PUT",
        body = encodedBody(input, "pty"),
        server = server,
    ).data.pty()
}

internal suspend fun requestRemovePty(server: OpenCodeServer, directory: String, ptyID: String) {
    perform("/api/pty/$ptyID", query = locationQuery(directory), method = "DELETE", server = server)
}

/**
 * Opens the PTY's WebSocket. The flow is cold: collecting it opens the socket; [OpenCodePtySession.close]
 * or cancelling the collector closes it.
 */
internal fun connectPty(
    server: OpenCodeServer,
    directory: String,
    ptyID: String,
    cursor: Long?,
): OpenCodePtySession {
    val socket = AtomicReference<WebSocket?>(null)
    val closed = AtomicBoolean(false)
    val events = callbackFlow {
        val url = server.endpoint(
            "/api/pty/$ptyID/connect",
            query = locationQuery(directory) + (cursor?.let { listOf("cursor" to it.toString()) } ?: emptyList()),
        ) ?: throw OpenCodeClientError(localized(R.string.server_error_invalid_url))
        val request = server.authorize(Request.Builder().url(url)).build()
        val listener = object : WebSocketListener() {
            private val sawClose = AtomicBoolean(false)

            override fun onOpen(webSocket: WebSocket, response: Response) {
                this@callbackFlow.trySend(OpenCodePtyEvent.Connected)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                ptyEvent(text)?.let { this@callbackFlow.trySend(it) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                ptyEvent(bytes)?.let { this@callbackFlow.trySend(it) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (sawClose.compareAndSet(false, true)) this@callbackFlow.trySend(OpenCodePtyEvent.Closed(code, reason))
                webSocket.close(NORMAL_CLOSURE, null)
                this@callbackFlow.close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (sawClose.compareAndSet(false, true)) this@callbackFlow.trySend(OpenCodePtyEvent.Closed(code, reason))
                this@callbackFlow.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (sawClose.compareAndSet(false, true)) {
                    this@callbackFlow.trySend(OpenCodePtyEvent.Failed(t.message ?: t::class.java.simpleName))
                }
                this@callbackFlow.close()
            }
        }
        val webSocket = ptySocketClient().newWebSocket(request, listener)
        socket.set(webSocket)
        if (closed.get()) webSocket.close(NORMAL_CLOSURE, null)
        awaitClose {
            closed.set(true)
            webSocket.close(NORMAL_CLOSURE, null)
        }
    }.buffer(PTY_EVENT_BUFFER)
    return OpenCodePtySession(
        events = events,
        send = { data -> socket.get()?.send(data) ?: false },
        close = {
            closed.set(true)
            socket.getAndSet(null)?.close(NORMAL_CLOSURE, null)
        },
    )
}

/**
 * A WebSocket frame as the PTY protocol carries it: text or binary output, and the replay's
 * `0x00`-prefixed `{"cursor": N}` control frame, which must not reach the screen.
 */
internal fun ptyEvent(text: String): OpenCodePtyEvent? = when {
    text.isEmpty() -> null
    text[0] != '\u0000' -> OpenCodePtyEvent.Output(text)
    else -> ptyCursor(text.substring(1))?.let(OpenCodePtyEvent::Cursor)
}

internal fun ptyEvent(bytes: ByteString): OpenCodePtyEvent? = when {
    bytes.size == 0 -> null
    bytes[0] != 0.toByte() -> bytes.utf8().takeIf { it.isNotEmpty() }?.let(OpenCodePtyEvent::Output)
    else -> ptyCursor(bytes.substring(1).utf8())?.let(OpenCodePtyEvent::Cursor)
}

private fun ptyCursor(payload: String): Long? = try {
    WireJson.parseToJsonElement(payload).obj().opt("cursor") { it.lng() }
} catch (_: RuntimeException) {
    null
}

/** WebSocket pool: no read deadline (output is idle between commands), OkHttp pings keep it alive. */
private fun ptySocketClient(): OkHttpClient = dependency(OpenCodeTransport).eventStream.newBuilder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(0, TimeUnit.MILLISECONDS)
    .pingInterval(20, TimeUnit.SECONDS)
    .build()

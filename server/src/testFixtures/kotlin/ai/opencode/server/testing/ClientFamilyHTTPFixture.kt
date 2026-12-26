package ai.opencode.server.testing

import ai.opencode.server.OpenCodeServer
import ai.opencode.server.TestNetworkBlock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Scripted HTTP fixture for one test's unique host: held responses and request-start signals
 * provide ordering, never sleeps. Subclasses key each request to hold, answer and signal it;
 * requests to any other host are never intercepted.
 */
abstract class ClientFamilyHTTPFixture(
    hostPrefix: String,
    held: Set<String> = emptySet(),
) : AutoCloseable {
    data class Response(val status: Int = 200, val body: String)

    private class Connection(val request: Request) {
        val done = CountDownLatch(1)
        @Volatile var response: Response? = null
    }

    val host = "$hostPrefix-${UUID.randomUUID().toString().lowercase()}.invalid"
    val server: OpenCodeServer get() = OpenCodeServer(url = "https://$host", username = "", password = "")

    private val lock = Any()
    private val held = held.toMutableSet()
    private val started = mutableListOf<Request>()
    private val running = LinkedHashSet<Connection>()
    private val waiters = HashMap<String, MutableList<CompletableDeferred<Unit>>>()
    private val idleWaiters = mutableListOf<CompletableDeferred<Unit>>()
    private var peakAll = 0

    init {
        TestNetworkBlock.registerMock(host, Interceptor { chain -> intercept(chain) })
    }

    /** The key a request is held and signalled under. */
    protected abstract fun requestKey(url: HttpUrl): String

    /** The reply to [request]. */
    protected abstract fun respond(request: Request): Response

    /** Called under the fixture's lock with every request running when [request] starts. */
    protected open fun onStarted(request: Request, running: List<Request>) {}

    val requests: List<Request> get() = synchronized(lock) { started.toList() }
    val peakRequests: Int get() = synchronized(lock) { peakAll }
    val outstandingRequests: Int get() = synchronized(lock) { running.size }

    private fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val connection = Connection(chain.request())
        start(connection)
        while (!connection.done.await(5, TimeUnit.MILLISECONDS)) {
            if (chain.call().isCanceled()) {
                remove(connection)
                throw IOException("Canceled")
            }
        }
        val response = connection.response ?: throw IOException("Canceled")
        return okhttp3.Response.Builder()
            .request(connection.request)
            .protocol(Protocol.HTTP_1_1)
            .code(response.status)
            .message("")
            .header("Content-Type", "application/json")
            .body(response.body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun start(connection: Connection) {
        val startedKey = requestKey(connection.request.url)
        val (ready, respond) = synchronized(lock) {
            started += connection.request
            running += connection
            peakAll = maxOf(peakAll, running.size)
            onStarted(connection.request, running.map { it.request })
            (waiters.remove(startedKey) ?: mutableListOf()) to (startedKey !in held)
        }
        for (waiter in ready) waiter.complete(Unit)
        if (respond) finish(connection)
    }

    private fun finish(connection: Connection) {
        if (!remove(connection)) return
        connection.response = respond(connection.request)
        connection.done.countDown()
    }

    private fun remove(connection: Connection): Boolean {
        val (removed, idle) = synchronized(lock) {
            val removed = running.remove(connection)
            val idle = if (running.isEmpty()) idleWaiters.toList().also { idleWaiters.clear() } else emptyList()
            removed to idle
        }
        for (waiter in idle) waiter.complete(Unit)
        return removed
    }

    fun release(keys: List<String>) {
        val connections = synchronized(lock) {
            held.removeAll(keys.toSet())
            running.filter { requestKey(it.request.url) in keys }
        }
        for (connection in connections) finish(connection)
    }

    /** Waits (in real time: requests run on OkHttp's threads) until every key's request has started. */
    suspend fun waitForStarts(keys: List<String>) {
        val pending = synchronized(lock) {
            keys.mapNotNull { wanted ->
                if (started.any { requestKey(it.url) == wanted }) return@mapNotNull null
                CompletableDeferred<Unit>().also { waiters.getOrPut(wanted) { mutableListOf() } += it }
            }
        }
        if (pending.isEmpty()) return
        // Timeout is a deadlock guard, not a performance assertion.
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { pending.awaitAll() } }
    }

    suspend fun waitForIdle() {
        val waiter = synchronized(lock) {
            if (running.isEmpty()) return
            CompletableDeferred<Unit>().also { idleWaiters += it }
        }
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { waiter.await() } }
    }

    override fun close() {
        val connections = synchronized(lock) { running.toList().also { running.clear() } }
        for (connection in connections) connection.done.countDown()
        TestNetworkBlock.unregisterMock(host)
    }
}

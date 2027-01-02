package ai.opencode.server.live

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.log.logDescription as coreLogDescription
import ai.opencode.core.log.logSummary
import ai.opencode.core.strings.localized
import ai.opencode.server.ConnectionFailureDetail
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.opencode.server.R
import ai.opencode.server.ServerLinkClient
import ai.opencode.server.ServerLinkEpoch
import ai.opencode.server.UrlErrorCode
import ai.opencode.server.internal.WireJson
import ai.opencode.server.model.OpenCodeMediaReference
import ai.opencode.server.retry.NetworkRetry
import ai.opencode.server.retry.RequestIdempotency
import ai.opencode.server.retry.RetryPolicy
import ai.opencode.server.retry.ServerContact
import ai.opencode.server.retry.TransportFailure
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.AsyncTimeout
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Response bytes with the identity of the request that fetched them. */
internal class MeasuredResponse(val data: ByteArray, val requestID: String, val correlation: NetworkRetry.Correlation) {
    val count: Int get() = data.size
}

/** An answered call: status, headers, the body read in full, and the final URL. */
internal class RawResponse(val code: Int, val headers: okhttp3.Headers, val body: ByteArray, val url: HttpUrl)

internal val JSON_MEDIA_TYPE = "application/json".toMediaType()
internal val EMPTY_JSON_OBJECT = "{}".toByteArray()

internal fun locationQuery(directory: String?): List<Pair<String, String>> =
    directory?.let { listOf("location[directory]" to it) } ?: emptyList()

/** A route as the log shows it: IDs stay, a pairing code doesn't. */
/**
 * Advertises `X-OpenCode-Capabilities: experimental-media-uri` (merged into an existing
 * comma-separated list); the server decides whether to answer with media references or inline data.
 * Sent with every request that carries correlation headers.
 */
internal fun applyCapabilities(request: Request.Builder): Request.Builder {
    val capability = OpenCodeMediaReference.CAPABILITY
    val existing = request.build().header(CAPABILITIES_HEADER)?.trim()
    if (existing.isNullOrEmpty()) return request.header(CAPABILITIES_HEADER, capability)
    val values = existing.split(",").map { it.trim() }
    if (capability in values) return request
    return request.header(CAPABILITIES_HEADER, (values + capability).joinToString(", "))
}

internal const val CAPABILITIES_HEADER = "X-OpenCode-Capabilities"

internal fun loggablePath(path: String): String = if (path.startsWith("/auth/")) "/auth/…" else path

/** An exception's `URLError` equivalent and type: never its message, which can carry the URL. */
internal fun logDescription(error: Throwable): String = coreLogDescription(error, UrlErrorCode::fromThrowable)

internal inline fun <reified T> encodedBody(value: T, name: String = "request"): ByteArray =
    try { WireJson.encodeToString(serializer<T>(), value).toByteArray() } catch (_: Exception) {
        throw OpenCodeClientError("The $name could not be encoded.")
    }

/** Decodes with a JSON-element walker; any shape mismatch is the V2-contract error. */
internal fun <T> decoded(data: ByteArray, name: String = "server response", decode: (JsonElement) -> T): T =
    mappingDecodeErrors(name) { decode(WireJson.parseToJsonElement(data.decodeToString())) }

@OptIn(ExperimentalSerializationApi::class)
internal fun <T> decoded(data: ByteArray, serializer: KSerializer<T>, name: String = "server response"): T =
    mappingDecodeErrors(name) { WireJson.decodeFromStream(serializer, ByteArrayInputStream(data)) }

private inline fun <T> mappingDecodeErrors(name: String, decode: () -> T): T =
    try { decode() } catch (_: Exception) {
        throw OpenCodeClientError.contractMismatch(name)
    } catch (_: OutOfMemoryError) {
        throw OpenCodeClientError(localized(R.string.server_error_response_too_large))
    }

internal inline fun <reified T> decodedAs(data: ByteArray, name: String = "server response"): T =
    decoded(data, serializer<T>(), name)

/** A quarter of the heap: reading and decoding a body takes several times its size. */
internal val MAX_RESPONSE_BYTES = Runtime.getRuntime().maxMemory() / 4

/** Runs [call], reading the whole body on OkHttp's thread; cancelling the coroutine cancels the call. */
internal suspend fun Call.awaitResponse(maxBytes: Long = MAX_RESPONSE_BYTES): RawResponse = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use {
                    val source = it.body.source()
                    if (it.body.contentLength() > maxBytes || source.request(maxBytes + 1)) {
                        null
                    } else {
                        RawResponse(it.code, it.headers, source.readByteArray(), it.request.url)
                    }
                }
            } catch (e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
                return
            } catch (_: OutOfMemoryError) {
                null
            }
            if (result == null) {
                if (continuation.isActive) continuation.resumeWithException(OpenCodeClientError(localized(R.string.server_error_response_too_large)))
                return
            }
            continuation.resume(result)
        }
    })
}

internal val DEFAULT_TIMEOUT = 10.seconds

internal fun OkHttpClient.withTimeout(timeout: Duration, followsRedirects: Boolean = true, connectTimeout: Duration = timeout): OkHttpClient {
    val millis = timeout.inWholeMilliseconds
    val connectMillis = connectTimeout.inWholeMilliseconds
    return newBuilder()
        .connectTimeout(connectMillis, TimeUnit.MILLISECONDS)
        .readTimeout(millis, TimeUnit.MILLISECONDS)
        .writeTimeout(connectMillis, TimeUnit.MILLISECONDS)
        .followRedirects(followsRedirects)
        .followSslRedirects(followsRedirects)
        .build()
}

/** OkHttp bounds the TLS handshake by the read timeout, so a long read needs its own limit there. */
private class HandshakeDeadline(private val call: Call, limit: Duration) : EventListener() {
    @Volatile var expired = false
        private set
    private var armed = false
    private val deadline = object : AsyncTimeout() {
        override fun timedOut() {
            expired = true
            call.cancel()
        }
    }.apply { timeout(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS) }

    override fun secureConnectStart(call: Call) = synchronized(this) {
        if (!armed && !expired) {
            armed = true
            deadline.enter()
        }
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) = disarm()

    override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) = disarm()

    override fun connectionAcquired(call: Call, connection: Connection) = disarm()

    fun disarm() = synchronized(this) {
        if (armed) {
            armed = false
            deadline.exit()
        }
    }
}

private fun OkHttpClient.newCall(request: Request, expiresAt: TimeMark?): Call = newCall(request).also { call ->
    if (expiresAt != null) {
        // OkHttp reads a zero timeout as none.
        call.timeout().timeout((-expiresAt.elapsedNow()).inWholeMilliseconds.coerceAtLeast(0) + 1, TimeUnit.MILLISECONDS)
    }
}
internal suspend fun OkHttpClient.awaitResponse(request: Request, handshakeTimeout: Duration?, expiresAt: TimeMark? = null, maxBytes: Long = MAX_RESPONSE_BYTES): RawResponse {
    if (handshakeTimeout == null) return newCall(request, expiresAt).awaitResponse(maxBytes)
    var deadline: HandshakeDeadline? = null
    val previous = eventListenerFactory
    val client = newBuilder().eventListenerFactory { call ->
        previous.create(call) + HandshakeDeadline(call, handshakeTimeout).also { deadline = it }
    }.build()
    val call = client.newCall(request, expiresAt)
    try {
        return call.awaitResponse(maxBytes)
    } catch (error: IOException) {
        if (deadline?.expired == true) throw SocketTimeoutException("TLS handshake timed out").apply { initCause(error) }
        throw error
    } finally {
        deadline?.disarm()
    }
}

internal fun requestBody(method: String, body: ByteArray?): RequestBody? = when {
    body != null -> body.toRequestBody(JSON_MEDIA_TYPE)
    method == "POST" || method == "PUT" || method == "PATCH" -> ByteArray(0).toRequestBody(null)
    else -> null
}

/** The status error copy shared by every route. */
internal suspend fun statusError(
    status: Int,
    retryAfterHeader: String?,
    locationMissing: Boolean = false,
    requestFailure: String? = null,
): OpenCodeClientError = OpenCodeClientError(
    message = when {
        status == 401 -> localized(R.string.server_error_credentials_rejected)
        locationMissing -> OpenCodeClientError.FOLDER_GONE_MESSAGE
        requestFailure != null -> requestFailure
        else -> localized(R.string.server_error_http_status, status)
    },
    statusCode = status,
    retryAfter = OpenCodeClientError.retryAfter(retryAfterHeader),
    locationMissing = locationMissing,
)

/** A transport exception as the client error retries classify. */
internal fun transportError(error: Throwable, transport: TransportFailure?): OpenCodeClientError {
    // Cancellation (and failures sending again can't fix) carry no transport, so no loop retries them.
    val failure = transport?.let(OpenCodeClientError::unreachable) ?: OpenCodeClientError.unreachable()
    return failure.copy(urlErrorCode = UrlErrorCode.fromThrowable(error), transportException = error::class.java.simpleName)
}

internal suspend inline fun <reified T> request(
    path: String,
    query: List<Pair<String, String>> = emptyList(),
    method: String = "GET",
    body: ByteArray? = null,
    timeout: Duration = DEFAULT_TIMEOUT,
    idempotency: RequestIdempotency? = null,
    retry: RetryPolicy? = null,
    followsRedirects: Boolean = true,
    isConnectionProbe: Boolean = false,
    connectTimeout: Duration = timeout,
    server: OpenCodeServer,
): T {
    val response = perform(
        path, query, method, body, timeout, idempotency, retry, followsRedirects,
        isConnectionProbe = isConnectionProbe, connectTimeout = connectTimeout, server = server,
    )
    return decodedAs(response.data)
}

/** [request] with the failure captured as a value. */
internal suspend inline fun <reified T> capturedRequest(
    path: String,
    query: List<Pair<String, String>> = emptyList(),
    timeout: Duration = 10.seconds,
    server: OpenCodeServer,
): Result<T> = try { Result.success(request<T>(path, query, timeout = timeout, server = server)) } catch (error: OpenCodeClientError) {
    Result.failure(error)
}

/**
 * Sends one request under the shared retry policy ([NetworkRetry]): transient failures are
 * sent again with backoff, a non-idempotent request only when it provably never reached the
 * server. [idempotency] defaults from the method; POSTs the server dedupes opt in. [deadline]
 * bounds every attempt together.
 */
internal suspend fun perform(
    path: String,
    query: List<Pair<String, String>> = emptyList(),
    method: String = "GET",
    body: ByteArray? = null,
    timeout: Duration = DEFAULT_TIMEOUT,
    idempotency: RequestIdempotency? = null,
    retry: RetryPolicy? = null,
    followsRedirects: Boolean = true,
    longPoll: Boolean = false,
    isConnectionProbe: Boolean = false,
    connectTimeout: Duration = timeout,
    server: OpenCodeServer,
    deadline: Duration? = null,
): MeasuredResponse {
    require(deadline == null || deadline > Duration.ZERO) { "A deadline must be positive" }
    val expiresAt = deadline?.let { TimeSource.Monotonic.markNow() + it }
    val url = server.endpoint(path, query) ?: throw OpenCodeClientError(localized(R.string.server_error_invalid_url))
    val contact = server.persistenceID
    val idempotency = idempotency ?: RequestIdempotency.forMethod(method)
    val clock = dependency(Clock)
    // Only a read that can be sent again is cut off when the link changes: not a send or a reply
    // (whether it acted would be unknown), not a GET that spends something (a pairing code), not
    // a long poll, and not a probe, which tests the one address it was given.
    val interruptible = method == "GET" && !longPoll && !isConnectionProbe && idempotency == RequestIdempotency.Idempotent
    val link = dependency(ServerLinkClient)
    try {
        return NetworkRetry.run(
            retry ?: NetworkRetry.currentPolicy(),
            idempotency = idempotency,
            label = "$method ${loggablePath(path)}",
            reachable = { ServerContact.shared.next(contact) },
            expiresAt = expiresAt,
        ) {
            // Each attempt goes to whichever address answers now, so a retry follows the server
            // to the address a race just found. A probe tests the one address it was given.
            // Read before routing, so a change while the route is found counts.
            val epoch = link.epoch()
            val target = if (isConnectionProbe) server else link.route(server)
            val targetURL = target.endpoint(path, query) ?: url
            val sentAt = clock.now()
            try {
                performOnce(
                    targetURL, path, method, body, timeout, connectTimeout, followsRedirects, longPoll, isConnectionProbe,
                    interruptibleSince = if (interruptible) epoch else null, server = target, expiresAt = expiresAt,
                )
            } catch (error: OpenCodeClientError) {
                // The address in use didn't answer: the next attempt races again.
                val transport = error.transport
                if (!isConnectionProbe && transport != null) {
                    if (transport == TransportFailure.NotSent) {
                        link.invalidate(server, target.url)
                    } else {
                        link.requestFailed(server, target.url, sentAt)
                    }
                }
                throw error
            }
        }
    } catch (error: OpenCodeClientError) {
        var failure = error
        if (isConnectionProbe && currentCoroutineContext().isActive) {
            val addresses = if (failure.statusCode == null) ConnectionFailureDetail.resolve(url.host) else emptyList()
            if (currentCoroutineContext().isActive) {
                val detail = ConnectionFailureDetail(url, failure, addresses)
                failure = failure.copy(connectionFailures = listOf(detail))
                AppLog.network.notice { "Connection probe: ${detail.logSummary}" }
            }
        }
        throw failure
    } catch (passed: DeadlinePassed) {
        throw passed.error
    }
}

/** Leaves [NetworkRetry] without another attempt. */
private class DeadlinePassed(val error: OpenCodeClientError) : Exception()

private suspend fun performOnce(
    url: HttpUrl,
    path: String,
    method: String,
    body: ByteArray?,
    timeout: Duration,
    connectTimeout: Duration,
    followsRedirects: Boolean,
    longPoll: Boolean,
    isConnectionProbe: Boolean,
    interruptibleSince: ServerLinkEpoch?,
    server: OpenCodeServer,
    expiresAt: TimeMark?,
): MeasuredResponse {
    val result = attemptHttp(
        server = server,
        url = url,
        method = method,
        path = path,
        body = requestBody(method, body),
        pool = { if (longPoll) it.longPoll else it.request },
        timeout = timeout,
        connectTimeout = connectTimeout,
        followsRedirects = followsRedirects,
        longPoll = longPoll,
        isConnectionProbe = isConnectionProbe,
        interruptibleSince = interruptibleSince,
        expiresAt = expiresAt,
    )
    return MeasuredResponse(result.response.body, result.requestID, result.correlation)
}

/** How an unsuccessful attempt is logged: route calls, uploads, or nothing (media reports its own). */
internal enum class AttemptLog { Route, Upload, None }

/** The response one attempt produced, with the request identity that carried it. */
internal class AttemptResult(val response: RawResponse, val requestID: String, val correlation: NetworkRetry.Correlation)

/**
 * One HTTP attempt of a route: request identity/correlation, authorization, capabilities, pool
 * with its timeout and redirect policy, and the shared transport and status error mapping. Every
 * deliberate difference between routes (pool, timeout, redirects, Accept, streaming body, logs,
 * upload's 404, timeout and answer bookkeeping) is an explicit parameter.
 */
internal suspend fun attemptHttp(
    server: OpenCodeServer,
    url: HttpUrl,
    method: String,
    path: String,
    body: RequestBody? = requestBody(method, null),
    accept: String = "application/json",
    pool: (OpenCodeTransport) -> OkHttpClient = { it.request },
    timeout: Duration? = null,
    connectTimeout: Duration? = null,
    followsRedirects: Boolean = true,
    longPoll: Boolean = false,
    isConnectionProbe: Boolean = false,
    interruptibleSince: ServerLinkEpoch? = null,
    contactFailure: Boolean = true,
    reportLocationMissing: Boolean = true,
    uploadNotFound: Boolean = false,
    noteTimeout: Boolean = true,
    noteAnswer: Boolean = true,
    heardOrigin: Boolean = true,
    log: AttemptLog = AttemptLog.Route,
    expiresAt: TimeMark? = null,
    maxBytes: Long = MAX_RESPONSE_BYTES,
): AttemptResult {
    // Never contact a server that requires HTTPS over cleartext, password or not.
    if (server.requiresHTTPS && !url.isHttps) throw OpenCodeClientError("This server requires HTTPS.")
    val requestID = UUID.randomUUID().toString().uppercase()
    val correlation = NetworkRetry.correlation.current() ?: NetworkRetry.Correlation()
    val clock = dependency(Clock)
    val started = clock.now()
    val transport = dependency(OpenCodeTransport)
    val link = dependency(ServerLinkClient)
    val label = "$method ${loggablePath(path)}"
    val builder = Request.Builder().url(url)
        .method(method, body)
        .header("Accept", accept)
    server.authorize(builder)
    applyCapabilities(builder)
    correlation.identify(builder, requestID)
    // A read hung on a socket the phone has moved away from goes again on fresh pools or the
    // server's new address instead of waiting out its timeout (`perform` decides which requests
    // may be cut off).
    val response = try {
        val send: suspend () -> RawResponse = {
            val base = pool(transport)
            val connect = connectTimeout ?: timeout
            val client = if (timeout != null) base.withTimeout(timeout, followsRedirects, connect ?: timeout) else base
            client.awaitResponse(builder.build(), handshakeTimeout = connect?.takeIf { timeout != null && it < timeout }, expiresAt = expiresAt, maxBytes = maxBytes)
        }
        if (interruptibleSince != null) untilLinkChanges(interruptibleSince, server, link, send) else send()
    } catch (changed: LinkChanged) {
        AppLog.network.notice {
            "$label: interrupted by a route or pool change after ${(clock.now() - started).logSummary}"
        }
        throw OpenCodeClientError.unreachable(TransportFailure.Interrupted)
    } catch (error: IOException) {
        if (expiresAt?.hasPassedNow() == true) {
            throw DeadlinePassed(transportError(error, TransportFailure.TimedOut))
        }
        val failure = if (contactFailure) TransportFailure.of(error, url, ServerContact.shared) else TransportFailure.of(error)
        if (noteTimeout && failure == TransportFailure.TimedOut && !longPoll && !isConnectionProbe && !NetworkRetry.environment.current().isOffline()) {
            link.noteTimeout()
        }
        if (currentCoroutineContext().isActive) {
            when (log) {
                AttemptLog.Route -> AppLog.network.notice {
                    "$label: ${logDescription(error)} → ${failure?.rawValue ?: "not retryable"} after ${(clock.now() - started).logSummary}"
                }
                AttemptLog.Upload -> AppLog.network.notice {
                    "Upload: ${logDescription(error)} → ${failure?.rawValue ?: "not retryable"}"
                }
                AttemptLog.None -> Unit
            }
        }
        throw transportError(error, failure)
    }
    if (response.code !in 200..299) {
        if (uploadNotFound && response.code == 404 && !response.body.decodeToString().contains("Location")) {
            throw OpenCodeClientError.uploadsUnsupported
        }
        val notFoundTag = if (reportLocationMissing) OpenCodeClientError.notFoundTag(response.code, response.body) else null
        val locationMissing = notFoundTag == "LocationNotFoundError"
        if (log == AttemptLog.Route) {
            AppLog.network.notice {
                "$label: HTTP ${response.code}${if (locationMissing) " (location missing)" else ""} after ${(clock.now() - started).logSummary}"
            }
        }
        val requestFailure = if (reportLocationMissing) OpenCodeClientError.requestFailureMessage(response.body) else null
        val error = statusError(response.code, response.headers["Retry-After"], locationMissing, requestFailure)
        throw if (notFoundTag == null) error else error.copy(notFoundTag = notFoundTag)
    }
    ServerContact.shared.heard(server.persistenceID, if (heardOrigin) response.url else null)
    if (noteAnswer) link.noteAnswer(if (isConnectionProbe) null else server.persistenceID)
    return AttemptResult(response, requestID, correlation)
}

private class LinkChanged : Exception()

/**
 * [work], unless the connection pools are reset or [server] moves to another address after
 * [start] (read before the address was chosen): then it's cancelled and [LinkChanged] thrown.
 */
internal suspend fun <T> untilLinkChanges(
    start: ServerLinkEpoch,
    server: OpenCodeServer,
    link: ServerLinkClient,
    work: suspend () -> T,
): T = coroutineScope {
    val watch = launch {
        while (true) {
            // Checked before waiting too: a change may already have landed.
            val now = link.epoch()
            if (now.pools != start.pools || link.resolve(server).url != server.url) throw LinkChanged()
            link.changed(now.changes)
        }
    }
    try {
        work()
    } finally {
        watch.cancel()
    }
}

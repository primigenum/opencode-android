package ai.opencode.server.live

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.R
import ai.opencode.server.ServerLinkClient
import ai.opencode.server.retry.NetworkRetry
import ai.opencode.server.retry.RequestIdempotency
import ai.opencode.server.retry.ServerContact

/**
 * One `GET /api/experimental/media/<hash>` on the transport's uncached `media` pool, through
 * `NetworkRetry`. It lives here because it shares `perform`'s correlation, capabilities and error
 * mapping; `:feature:media`'s `MediaReferenceLoader` owns the caches and coalescing.
 */
object MediaReferenceFetch {
    data class Response(val statusCode: Int, val data: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Response && statusCode == other.statusCode && data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * statusCode + data.contentHashCode()
    }

    const val MAX_BYTES = 25 * 1024 * 1024

    /** Enough of a hash to tell logs apart. */
    fun shortHash(hash: String): String = hash.take(12)

    /** Throws [OpenCodeClientError]. */
    suspend fun live(server: OpenCodeServer, hash: String): Response {
        val path = "/api/experimental/media/$hash"
        val url = dependency(ServerLinkClient).resolve(server).endpoint(path) ?: throw OpenCodeClientError(localized(R.string.server_error_invalid_url))
        val contact = server.persistenceID
        return NetworkRetry.run(
            NetworkRetry.currentPolicy(),
            idempotency = RequestIdempotency.Idempotent,
            label = "GET /api/experimental/media/${shortHash(hash)}",
            reachable = { ServerContact.shared.next(contact) },
        ) {
            // The `media` pool has no cache and OkHttp keeps no cookies, so `Accept: */*` is enough.
            val result = attemptHttp(
                server = server,
                url = url,
                method = "GET",
                path = path,
                accept = "*/*",
                pool = { it.media },
                reportLocationMissing = false,
                noteTimeout = false,
                noteAnswer = false,
                log = AttemptLog.None,
                maxBytes = minOf(MAX_BYTES.toLong(), MAX_RESPONSE_BYTES),
            )
            Response(result.response.code, result.response.body)
        }
    }
}

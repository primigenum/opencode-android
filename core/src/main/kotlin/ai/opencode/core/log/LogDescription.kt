package ai.opencode.core.log

import kotlin.coroutines.cancellation.CancellationException

/**
 * An exception's description for logs: only its type and its cause's, never its message (which can
 * carry a URL). Cancellations read "cancelled"; [urlErrorCode] supplies a platform URLError number
 * for transport failures (`:server` passes `UrlErrorCode::fromThrowable`).
 */
fun logDescription(error: Throwable, urlErrorCode: (Throwable) -> Int? = { null }): String {
    if (error is CancellationException) return "cancelled"
    val type = error::class.java.simpleName
    var description = urlErrorCode(error)?.let { "URLError $it ($type)" } ?: type
    error.cause?.let { description += " (${it::class.java.simpleName})" }
    return description
}

package ai.opencode.feature.system

import ai.opencode.feature.system.notifications.NotificationCrypto
import java.net.URI

/**
 * T3's thread links: `opencode://threads/<sessionID>` and the single-slash path form
 * (`opencode:/threads/<sessionID>`). Strict on purpose: a query, a fragment, userinfo, a port,
 * another host or a session ID OpenCode wouldn't accept make the link invalid, so a link can only
 * open one thread.
 */
internal object ThreadLink {
    private const val HOST = "threads"

    /** The session ID in [url], or null when [url] isn't a valid thread link. */
    fun sessionID(url: String): String? = runCatching { URI(url) }.getOrNull()?.let(::sessionID)

    /** The session ID in [uri], or null when [uri] isn't a valid thread link. */
    fun sessionID(uri: URI): String? {
        if (uri.scheme?.lowercase() != SystemAction.URL_SCHEME) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        if (uri.rawUserInfo != null || uri.port != -1) return null
        val host = uri.host?.lowercase()
        if (host == null && !uri.rawAuthority.isNullOrEmpty()) return null
        val rawPath = uri.rawPath ?: return null
        val id = when (host) {
            HOST -> rawPath.takeIf { it.startsWith("/") && it.indexOf('/', 1) < 0 }?.substring(1)
            null -> rawPath.takeIf { it.startsWith("/$HOST/") }?.removePrefix("/$HOST/")?.takeIf { '/' !in it }
            else -> null
        } ?: return null
        return id.takeIf(NotificationCrypto::isValid)
    }
}

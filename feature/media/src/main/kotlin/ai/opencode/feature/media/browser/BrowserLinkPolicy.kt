package ai.opencode.feature.media

import ai.opencode.server.OpenCodePairingLink
import ai.opencode.server.model.AgentFileReference
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.IDN

/** Where a link tapped in a reply goes. URLs are strings. */
sealed interface BrowserLinkRoute {
    /** A file the agent named: the file viewer. */
    data class File(val reference: AgentFileReference) : BrowserLinkRoute

    /** A web page the in-app browser takes, with the in-app browser on. */
    data class InAppBrowser(val url: String) : BrowserLinkRoute

    /** Everything else, as before: the browser or the app that owns the link. */
    data object System : BrowserLinkRoute
}

/**
 * Which links the in-app browser takes. A page the reader taps may be public or reach their own
 * network (Tailscale, loopback, RFC 1918); previews stay strict ([LinkPreviewPolicy]). Links with
 * credentials or a signed query never enter the browser.
 */
object BrowserLinkPolicy {
    fun route(url: String, inAppBrowser: Boolean): BrowserLinkRoute {
        AgentFileReference.fromLinkURL(url)?.let { return BrowserLinkRoute.File(it) }
        if (!inAppBrowser || !isBrowsableWebPage(url)) return BrowserLinkRoute.System
        return BrowserLinkRoute.InAppBrowser(url)
    }

    /**
     * Loopback pages the session lab serves count as public in debug lab runs
     * (`debug.opencode.lab_browser_loopback`, debuggable builds only).
     */
    val allowsLoopbackForLab: Boolean by lazy {
        if (!isDebuggable) return@lazy false
        System.getenv("OPENCODE_LAB_BROWSER_LOOPBACK") == "1" || systemProperty("debug.opencode.lab_browser_loopback") == "1"
    }

    /**
     * Public pages under the same host and credential rules as link previews
     * ([LinkPreviewPolicy]: no IP literals, single-label, local, or tailnet hosts, trailing dots
     * folded, no credentials or signed queries). Unlike a preview, any port may load.
     */
    fun isPublicWebPage(url: String, allowsLoopback: Boolean = allowsLoopbackForLab): Boolean =
        LinkPreviewPolicy.isPublicWebURL(url, allowsCustomPort = true, allowsLoopback = allowsLoopback)

    /**
     * A page the browser may load from a deliberate action: a public page, or one on the reader's
     * own network (Tailscale, loopback, RFC 1918). Credentials, signed queries and other schemes
     * are out, as are IPv6 literals other than `[::1]`.
     */
    fun isBrowsableWebPage(url: String, allowsLoopback: Boolean = true): Boolean {
        if (OpenCodePairingLink.shouldHandleOpenURL(url)) return false
        val components = url.toHttpUrlOrNull() ?: return false
        val scheme = components.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (components.username.isNotEmpty() || components.password.isNotEmpty()) return false
        if (components.queryParameterNames.any(::isCredentialName)) return false
        if (hasIPv6Host(url) && components.host != "::1") return false
        if (isPublicWebPage(url, allowsLoopback)) return true
        val host = components.host.lowercase().trim('.')
        if (host.isEmpty()) return false
        if (allowsLoopback && isLoopback(host)) return true
        return isTailnetHost(host) || isPrivateIPv4(host)
    }

    fun isLoopback(host: String): Boolean =
        host.trim('.') in setOf("localhost", "127.0.0.1", "::1", "[::1]")

    private fun isTailnetHost(host: String): Boolean = host.endsWith(".ts.net") && host.split(".").size >= 3

    private fun isPrivateIPv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
            // `010` and `001` read differently to a router than they do here.
            if (part.length > 1 && part[0] == '0') return false
            octets[index] = part.toInt()
            if (octets[index] > 255) return false
        }
        return octets[0] == 10 ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && octets[1] in 16..31)
    }

    /** `[::ffff:127.0.0.1]` normalises to a loopback host, so the original authority decides. */
    private fun hasIPv6Host(url: String): Boolean {
        val start = url.indexOf("://")
        return start >= 0 && url.getOrNull(start + 3) == '['
    }

    private fun isCredentialName(name: String): Boolean {
        val lower = name.lowercase()
        return lower in credentialQueryNames || credentialQueryFragments.any { lower.contains(it) }
    }

    private val credentialQueryNames = setOf(
        "key", "apikey", "api_key", "auth", "authorization", "code", "sig", "sid", "session", "sessionid",
        "jwt", "otp", "ticket", "pass", "pwd", "credential", "credentials", "x-amz-credential", "x-goog-credential",
    )

    private val credentialQueryFragments = listOf("token", "signature", "secret", "password")

    /**
     * The host a page is named by: Unicode rather than punycode, without `www.`; null when the
     * URL has none. The browser's bar and the link menu's header share it.
     */
    fun displayHost(url: String): String? {
        val parsed = url.toHttpUrlOrNull()?.host ?: return null
        val host = runCatching { IDN.toUnicode(parsed) }.getOrDefault(parsed)
        if (host.isEmpty()) return null
        return if (host.startsWith("www.")) host.drop(4) else host
    }

    private val isDebuggable: Boolean
        get() = runCatching {
            val context = ai.opencode.core.dependencies.dependency(ai.opencode.core.dependencies.AppContext)
            context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        }.getOrDefault(false)

    @Suppress("PrivateApi")
    private fun systemProperty(name: String): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as? String
    }.getOrNull()
}

/**
 * What the page's own navigations may do: public pages load, and a private-network page only when
 * the reader taps it in the main frame. Frames, scripts and redirects never reach a private host;
 * anything else goes to the system from a main-frame tap, and is cancelled otherwise.
 */
object BrowserNavigationPolicy {
    sealed interface Decision {
        data object Allow : Decision
        data object Cancel : Decision
        data class OpenInSystem(val url: String) : Decision
        data class Pair(val url: String) : Decision
    }

    fun decide(
        url: String?,
        isMainFrame: Boolean,
        isUserTap: Boolean,
        allowsLoopback: Boolean = BrowserLinkPolicy.allowsLoopbackForLab,
    ): Decision {
        if (url == null) return Decision.Cancel
        val scheme = schemeOf(url)?.lowercase() ?: return Decision.Cancel
        if (OpenCodePairingLink.shouldHandleOpenURL(url)) {
            return if (isMainFrame && isUserTap) Decision.Pair(url) else Decision.Cancel
        }
        return when (scheme) {
            "about" -> if (!isMainFrame || url in setOf("about:blank", "about:srcdoc")) Decision.Allow else Decision.Cancel
            "data", "blob" -> if (isMainFrame) Decision.Cancel else Decision.Allow
            "http", "https" ->
                if (BrowserLinkPolicy.isPublicWebPage(url, allowsLoopback) ||
                    (isMainFrame && isUserTap && BrowserLinkPolicy.isBrowsableWebPage(url))
                ) {
                    Decision.Allow
                } else {
                    system(url, isMainFrame, isUserTap)
                }
            else -> system(url, isMainFrame, isUserTap)
        }
    }

    private fun system(url: String, isMainFrame: Boolean, isUserTap: Boolean): Decision =
        if (isMainFrame && isUserTap) Decision.OpenInSystem(url) else Decision.Cancel

    /** A response the page can't show, or a download, belongs to the system. */
    fun handsToSystem(canShow: Boolean, disposition: String?): Boolean =
        !canShow || disposition?.trim(' ', '\t')?.lowercase()?.startsWith("attachment") == true

    /** `URL.scheme`: letters, digits, `+`, `-`, `.` before the first colon, starting with a letter. */
    private fun schemeOf(url: String): String? {
        val colon = url.indexOf(':')
        if (colon <= 0) return null
        val scheme = url.substring(0, colon)
        if (!scheme[0].isLetter() || !scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return null
        return scheme
    }
}

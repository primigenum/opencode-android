package ai.opencode.server

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import java.net.UnknownServiceException

/**
 * Plain HTTP only to private networks. Android's network security config can't name address ranges,
 * so the manifest permits cleartext and this refuses the rest with the platform's own
 * [UnknownServiceException].
 */
object TransportSecurity {
    /** Overlay and private-use names ATS's local networking misses. */
    private val exceptionDomains = listOf("ts.net", "netbird.cloud", "netbird.selfhosted", "home.arpa", "internal")

    /** Whether a plain-HTTP load to [host] is allowed. */
    fun allowsInsecureHTTP(host: String): Boolean {
        val address = HostAddress.of(host) ?: return false
        // Loopback, LAN, tailnet and local (mDNS) routes are all allowed over cleartext.
        if (address.route != ConnectionRoute.Internet) return true
        if (address.kind != HostAddress.Kind.Name) return false
        val name = address.host.trimEnd('.')
        // Unqualified names are local networking; public suffixes need an explicit exception.
        return !name.contains('.') || exceptionDomains.any { name == it || name.endsWith(".$it") }
    }

    /**
     * The configured dictation server's base URL, or null when it is empty (use the system
     * recognizer) or invalid. Only clean http(s) bases without credentials, query or fragment;
     * plain HTTP only to hosts [allowsInsecureHTTP] allows.
     */
    fun dictationBaseURL(raw: String): HttpUrl? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val url = trimmed.toHttpUrlOrNull() ?: return null
        if (url.scheme != "http" && url.scheme != "https") return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (url.query != null || url.fragment != null) return null
        if (!url.isHttps && !allowsInsecureHTTP(url.host)) return null
        return url
    }

    /** Refuses plain HTTP to hosts [allowsInsecureHTTP] rejects, before anything is sent. */
    val interceptor = Interceptor { chain ->
        val url = chain.request().url
        if (!url.isHttps && !allowsInsecureHTTP(url.host)) {
            throw UnknownServiceException("CLEARTEXT communication to ${url.host} not permitted by network security policy")
        }
        chain.proceed(chain.request())
    }
}

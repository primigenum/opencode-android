package ai.opencode.server

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.strings.localized
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Whether missing local network access stands between the app and a server. */
sealed interface LocalNetworkAccess {
    sealed interface Known : LocalNetworkAccess

    data object Open : Known
    data object Blocked : Known

    /** Only DNS can tell: a host name may point at a local network address. */
    class Unresolved internal constructor(
        private val names: List<LocalNetworkTarget.Name>,
        private val lookup: suspend (String) -> List<String>,
    ) : LocalNetworkAccess {
        suspend fun resolve(): Known {
            val found = coroutineScope { names.map { name -> async { name.resolve(lookup(name.host)) } }.awaitAll() }
            currentCoroutineContext().ensureActive()
            return if (LocalNetworkTarget.Local in found) Blocked else Open
        }

        internal fun resolvedBy(error: OpenCodeClientError): Known {
            val local = error.connectionFailures.any { detail ->
                val name = LocalNetworkTarget.of(detail.endpoint)
                name is LocalNetworkTarget.Name && name in names && name.resolve(detail.addresses) == LocalNetworkTarget.Local
            }
            return if (local) Blocked else Open
        }
    }
}

internal sealed interface LocalNetworkTarget {
    sealed interface Known : LocalNetworkTarget

    data object Local : Known
    data object Elsewhere : Known

    @JvmInline
    value class Name(val host: String) : LocalNetworkTarget {
        fun resolve(addresses: List<String>): Known =
            if (addresses.any { HostAddress.of(it)?.let(::ofAddress) == Local }) Local else Elsewhere
    }

    companion object {
        fun of(url: String): LocalNetworkTarget {
            val trimmed = url.trim()
            val address = HostAddress.ofUrl(trimmed) ?: return Elsewhere
            if (address.isIP) return ofAddress(address)
            val host = trimmed.toHttpUrlOrNull()?.host ?: address.host
            return when (HostAddress.of(host.trimEnd('.'))?.route) {
                // Resolving a .local name itself needs local network access.
                ConnectionRoute.LocalNetwork -> Local
                ConnectionRoute.Loopback, null -> Elsewhere
                ConnectionRoute.Tailscale, ConnectionRoute.Internet -> Name(host)
            }
        }

        private fun ofAddress(address: HostAddress): Known =
            if (address.isIP && address.route == ConnectionRoute.LocalNetwork) Local else Elsewhere
    }
}

/** [isBlocked]: the attempt reached no server while local network access was off for this one. */
data class LocalNetworkAttempt<T>(val result: Result<T>, val isBlocked: Boolean = false)

/**
 * Android 17 blocks the local network until the app holds `ACCESS_LOCAL_NETWORK` (Nearby devices).
 * The visible activity registers how to ask while it's resumed, as for the microphone.
 */
class LocalNetworkPermission(
    private val isGranted: () -> Boolean,
    val openSettings: () -> Unit,
    private val lookup: suspend (host: String) -> List<String> = { emptyList() },
) {
    private val lock = Any()
    private var requester: (suspend () -> Boolean)? = null

    fun access(server: OpenCodeServer): LocalNetworkAccess {
        if (isGranted()) return LocalNetworkAccess.Open
        val targets = server.allowedURLs.map(LocalNetworkTarget::of)
        if (LocalNetworkTarget.Local in targets) return LocalNetworkAccess.Blocked
        val names = targets.filterIsInstance<LocalNetworkTarget.Name>().distinct()
        return if (names.isEmpty()) LocalNetworkAccess.Open else LocalNetworkAccess.Unresolved(names, lookup)
    }

    /** Asks for access first when [server] needs it, then runs [connect]. */
    suspend fun <T> attempting(server: OpenCodeServer, connect: suspend () -> T): LocalNetworkAttempt<T> {
        val access = access(server)
        val known = when (access) {
            is LocalNetworkAccess.Known -> access
            is LocalNetworkAccess.Unresolved -> access.resolve()
        }
        val asked = known == LocalNetworkAccess.Blocked
        if (asked) request()
        val result = captured(connect)
        val error = result.exceptionOrNull() as? OpenCodeClientError
        if (error == null || isGranted()) return LocalNetworkAttempt(result)
        val unanswered = !reachedServer(error.statusCode, error.urlErrorCode) &&
            error.connectionFailures.none { reachedServer(it.statusCode, it.urlErrorCode) }
        if (!unanswered) return LocalNetworkAttempt(result)
        if (asked) return LocalNetworkAttempt(result, isBlocked = true)
        if (access !is LocalNetworkAccess.Unresolved || access.resolvedBy(error) != LocalNetworkAccess.Blocked) {
            return LocalNetworkAttempt(result)
        }
        return if (request()) LocalNetworkAttempt(captured(connect)) else LocalNetworkAttempt(result, isBlocked = true)
    }

    /** An HTTP status or a TLS failure: the connection got past the local network block. */
    private fun reachedServer(statusCode: Int?, urlErrorCode: Int?): Boolean =
        statusCode != null || (urlErrorCode != null && urlErrorCode in UrlErrorCode.CLIENT_CERTIFICATE_REQUIRED..UrlErrorCode.SECURE_CONNECTION_FAILED)

    private suspend fun <T> captured(connect: suspend () -> T): Result<T> = try {
        Result.success(connect())
    } catch (error: OpenCodeClientError) {
        Result.failure(error)
    }

    fun register(requester: suspend () -> Boolean): () -> Unit {
        synchronized(lock) { this.requester = requester }
        return { synchronized(lock) { if (this.requester === requester) this.requester = null } }
    }

    /** Shows the system dialog; true when it was allowed. */
    suspend fun request(): Boolean {
        val requester = synchronized(lock) { requester } ?: return false
        return withContext(Dispatchers.Main) { requester() }
    }

    companion object Key : DependencyKey<LocalNetworkPermission> {
        const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        val DENIED_MESSAGE: String get() = localized(R.string.server_local_network_denied)

        override val liveValue: LocalNetworkPermission by lazy {
            val context = dependency(AppContext).applicationContext
            LocalNetworkPermission(
                isGranted = { Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED },
                openSettings = {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                },
                lookup = { host -> ConnectionFailureDetail.resolve(host) },
            )
        }
        override val testValue: LocalNetworkPermission get() = LocalNetworkPermission(isGranted = { true }, openSettings = {})
    }
}

package ai.opencode.server.net

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Resolves tailnet hosts through the Tailscale VPN network: after a route change the system
 * resolver can briefly miss MagicDNS while the tunnel is still up. Positive answers are cached
 * for [ttlMillis]; only a host that answered with a tailnet address keeps a last-good answer for
 * when both resolvers fail.
 */
internal class TailnetDns(
    private val tailnet: Resolver,
    private val system: Resolver,
    private val clockMillis: () -> Long,
    private val ttlMillis: Long = 30_000,
) : Dns {
    fun interface Resolver {
        @Throws(UnknownHostException::class)
        fun lookup(hostname: String): List<InetAddress>
    }

    private class Entry(val addresses: List<InetAddress>, val atMillis: Long)

    private val lock = Any()
    private val cached = HashMap<String, Entry>()
    private val lastGood = HashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val now = clockMillis()
        synchronized(lock) { cached[hostname] }?.let { entry ->
            if (now - entry.atMillis < ttlMillis) return entry.addresses
        }
        var failure: UnknownHostException? = null
        for (resolver in listOf(tailnet, system)) {
            val addresses = try {
                resolver.lookup(hostname)
            } catch (error: UnknownHostException) {
                failure = error
                null
            }
            if (addresses.isNullOrEmpty()) continue
            synchronized(lock) {
                cached[hostname] = Entry(addresses, now)
                // Only tailnet addresses are worth retrying: they prove the host lives on the
                // tailnet, and the fallback must never hand out an address outside it.
                val tailnetAddresses = addresses.filter(::isTailnetAddress)
                if (tailnetAddresses.isNotEmpty()) lastGood[hostname] = tailnetAddresses
            }
            return addresses
        }
        // Nothing is cached on failure: the next lookup asks again.
        if (hostname.endsWith(TAILNET_SUFFIX, ignoreCase = true)) {
            synchronized(lock) { lastGood[hostname] }?.let { return it }
        }
        throw failure ?: UnknownHostException(hostname)
    }

    companion object {
        private const val TAILNET_SUFFIX = ".ts.net"
        private const val RESOLVE_TIMEOUT_MILLIS = 2_000L

        /** The live value: the VPN network's resolver, else the system one, both bounded by a timeout. */
        val liveValue: Dns by lazy {
            TailnetDns(
                tailnet = bounded { hostname -> resolveOnVpn(hostname) },
                system = bounded { hostname -> Dns.SYSTEM.lookup(hostname) },
                clockMillis = SystemClock::elapsedRealtime,
            )
        }

        private val executor: ExecutorService by lazy {
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "tailnet-dns").apply { isDaemon = true }
            }
        }

        /**
         * Wraps [lookup] so every call runs on [on] and gives up after [timeoutMillis] as
         * [UnknownHostException] with a [TimeoutException] cause.
         */
        fun bounded(
            timeoutMillis: Long = RESOLVE_TIMEOUT_MILLIS,
            on: ExecutorService = executor,
            lookup: (String) -> List<InetAddress>,
        ): Resolver = Resolver { hostname -> resolveWithin(on, timeoutMillis, hostname, lookup) }

        private fun resolveOnVpn(hostname: String): List<InetAddress> {
            val context = runCatching { dependency(AppContext).applicationContext }.getOrNull()
                ?: throw UnknownHostException(hostname)
            val manager = context.getSystemService(ConnectivityManager::class.java)
                ?: throw UnknownHostException(hostname)
            val network = vpnNetwork(manager) ?: throw UnknownHostException(hostname)
            return network.getAllByName(hostname).toList()
        }

        /**
         * Tailscale's network: the default one when it is already the VPN, otherwise whichever
         * registered network carries the VPN transport.
         */
        private fun vpnNetwork(manager: ConnectivityManager): Network? {
            val active = manager.activeNetwork
            if (active != null && manager.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                return active
            }
            return manager.allNetworks.firstOrNull { network ->
                manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }

        /** Tailscale's address ranges: CGNAT for IPv4 and its ULA prefix for IPv6. */
        fun isTailnetAddress(address: InetAddress): Boolean = when (address) {
            is Inet4Address -> {
                val bytes = address.address
                (bytes[0].toInt() and 0xFF) == 100 && (bytes[1].toInt() and 0xC0) == 0x40
            }
            is Inet6Address -> {
                val bytes = address.address
                bytes[0] == 0xfd.toByte() && bytes[1] == 0x7a.toByte() &&
                    bytes[2] == 0x11.toByte() && bytes[3] == 0x5c.toByte() &&
                    bytes[4] == 0xa1.toByte() && bytes[5] == 0xe0.toByte()
            }
            else -> false
        }
    }
}

/**
 * Runs [resolve] on [executor] and gives up after [timeoutMillis] as [UnknownHostException]:
 * `Network.getAllByName` can hang on a wedged tunnel and OkHttp's dispatcher thread must not.
 */
internal fun resolveWithin(
    executor: ExecutorService,
    timeoutMillis: Long,
    hostname: String,
    resolve: (String) -> List<InetAddress>,
): List<InetAddress> {
    val task = executor.submit<List<InetAddress>> { resolve(hostname) }
    return try {
        task.get(timeoutMillis, TimeUnit.MILLISECONDS)
    } catch (timeout: TimeoutException) {
        task.cancel(true)
        throw UnknownHostException(hostname).apply { initCause(timeout) }
    } catch (error: ExecutionException) {
        throw UnknownHostException(hostname).apply { initCause(error.cause ?: error) }
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw UnknownHostException(hostname).apply { initCause(interrupted) }
    }
}

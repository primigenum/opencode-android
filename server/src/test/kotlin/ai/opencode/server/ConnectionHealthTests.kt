package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class ConnectionHealthTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun routes() {
        assertEquals(ConnectionRoute.Tailscale, ConnectionRoute.of("http://100.101.102.103:4096"))
        assertEquals(ConnectionRoute.Tailscale, ConnectionRoute.of("https://my-mac.tail1234.ts.net"))
        assertEquals(ConnectionRoute.LocalNetwork, ConnectionRoute.of("http://192.168.1.40:4096"))
        assertEquals(ConnectionRoute.LocalNetwork, ConnectionRoute.of("http://studio.local:4096"))
        assertEquals(ConnectionRoute.LocalNetwork, ConnectionRoute.of("http://[fd00::1]:4096"))
        assertEquals(ConnectionRoute.Loopback, ConnectionRoute.of("http://127.0.0.1:4096"))
        assertEquals(ConnectionRoute.Internet, ConnectionRoute.of("https://studio-q9m3.example.com"))
        assertEquals(ConnectionRoute.Internet, ConnectionRoute.of("https://fdroid.example.com"))
        assertEquals(0, OpenCodeServer.reachabilityRank("https://fdroid.example.com"))
        assertEquals(0, OpenCodeServer.reachabilityRank("https://fcm.example.com"))
        assertEquals(5, OpenCodeServer.reachabilityRank("http://[fd00::1]:4096"))
        assertEquals(3, OpenCodeServer.reachabilityRank("http://[fd7a:115c:a1e0::1]:4096"))
    }

    /** ULA and link-local prefixes count only for parsed IPv6 literals; names that happen to start with them are public. */
    @Test
    fun routesClassifyParsedAddressesNotSpellings() {
        val cases = listOf(
            "https://fd.example.com" to ConnectionRoute.Internet,
            "https://fc.example.com:8443" to ConnectionRoute.Internet,
            "https://fe80.example.com" to ConnectionRoute.Internet,
            "http://[fc00::1]:4096" to ConnectionRoute.LocalNetwork,
            "http://[fd12::1]:4096" to ConnectionRoute.LocalNetwork,
            "http://[FD12:3456::1]:4096" to ConnectionRoute.LocalNetwork,
            "http://[fe80::1%25en0]:4096" to ConnectionRoute.LocalNetwork,
            "http://[febf::1]:4096" to ConnectionRoute.LocalNetwork,
            "http://[fec0::1]:4096" to ConnectionRoute.Internet,
            "http://[fd7a:115c:a1e0::1]:4096" to ConnectionRoute.Tailscale,
            "http://[2606:4700:4700::1111]:4096" to ConnectionRoute.Internet,
            "http://100.64.0.1:4096" to ConnectionRoute.Tailscale,
            "http://100.101.102.103:4096" to ConnectionRoute.Tailscale,
            "http://100.128.0.1:4096" to ConnectionRoute.Internet,
            "https://box.tail1234.ts.net" to ConnectionRoute.Tailscale,
            "http://192.168.1.20:4096" to ConnectionRoute.LocalNetwork,
            "http://10.0.0.5:4096" to ConnectionRoute.LocalNetwork,
            "http://172.16.0.1:4096" to ConnectionRoute.LocalNetwork,
            "http://172.32.0.1:4096" to ConnectionRoute.Internet,
            "http://169.254.1.1:4096" to ConnectionRoute.LocalNetwork,
            "http://studio.local:4096" to ConnectionRoute.LocalNetwork,
            "http://localhost:4096" to ConnectionRoute.Loopback,
            "http://127.0.0.1:4096" to ConnectionRoute.Loopback,
            "http://[::1]:4096" to ConnectionRoute.Loopback,
            "http://127.0.0.2:4096" to ConnectionRoute.Loopback,
            "http://127.255.255.254:4096" to ConnectionRoute.Loopback,
            "http://[::ffff:127.0.0.1]:4096" to ConnectionRoute.Loopback,
            "http://[::ffff:192.168.1.20]:4096" to ConnectionRoute.LocalNetwork,
            "http://[::ffff:c0a8:114]:4096" to ConnectionRoute.LocalNetwork,
            "http://[::ffff:10.0.0.5]:4096" to ConnectionRoute.LocalNetwork,
            "http://[::ffff:100.64.0.1]:4096" to ConnectionRoute.Tailscale,
            "http://[::ffff:203.0.113.9]:4096" to ConnectionRoute.Internet,
            "http://[::ffff:0:192.168.1.20]:4096" to ConnectionRoute.Internet,
            "http://203.0.113.9:4096" to ConnectionRoute.Internet,
            "https://example.com" to ConnectionRoute.Internet,
            "http://10.0.0.5.example.com" to ConnectionRoute.Internet,
        )
        for ((url, route) in cases) {
            assertEquals(url, route, ConnectionRoute.of(url))
        }
        assertEquals(0, OpenCodeServer.reachabilityRank("https://fd.example.com"))
        assertEquals(5, OpenCodeServer.reachabilityRank("http://[fc00::1]:4096"))
        assertEquals(7, OpenCodeServer.reachabilityRank("http://localhost:4096"))
        assertEquals(7, OpenCodeServer.reachabilityRank("http://127.0.0.2:4096"))
        assertEquals(7, OpenCodeServer.reachabilityRank("http://[::ffff:127.0.0.1]:4096"))
        assertEquals(5, OpenCodeServer.reachabilityRank("http://[::ffff:192.168.1.20]:4096"))
        assertEquals(3, OpenCodeServer.reachabilityRank("http://[::ffff:100.64.0.1]:4096"))
        assertEquals(1, OpenCodeServer.reachabilityRank("http://[::ffff:203.0.113.9]:4096"))
        assertTrue(OpenCodeServer.isLoopback("http://127.0.0.2:4096"))
        assertEquals(8, OpenCodeServer.reachabilityRank("not a url"))
        assertTrue(OpenCodeServer.isLoopback("http://[::1]:4096"))
        assertFalse(OpenCodeServer.isLoopback("http://localhost.example.com"))
    }

    @Test
    fun httpClientStripsCredentialsFromACleartextAlternateOfAnHTTPSOnlyServer() {
        val server = OpenCodeServer(
            url = "https://100.114.13.77:49374", username = "opencode", password = "token",
            alternateURLs = listOf("http://192.168.1.155:49374"),
        )
        val leaked = Request.Builder()
            .url("http://192.168.1.155:49374/api/info")
            .header("Authorization", "Bearer leaked")
            .build()
        assertEquals(server.basicAuthorization, server.preparedRequest(Request.Builder().url("https://100.114.13.77:49374/api/info").build()).header("Authorization"))
        assertEquals(null, server.preparedRequest(leaked).header("Authorization"))
        val elsewhere = Request.Builder().url("https://elsewhere.example/api/info").header("Authorization", "Bearer other").build()
        assertEquals("Requests elsewhere go out untouched", "Bearer other", server.preparedRequest(elsewhere).header("Authorization"))
    }

    private fun server(url: String, vararg alternates: String) =
        OpenCodeServer(url = url, username = "opencode", password = "", alternateURLs = alternates.toList())

    private fun denied(vararg answers: Pair<String, List<String>>, looked: MutableList<String> = mutableListOf()): LocalNetworkPermission {
        val dns = answers.toMap()
        return LocalNetworkPermission(isGranted = { false }, openSettings = {}) { host ->
            looked += host
            dns[host].orEmpty()
        }
    }

    private suspend fun LocalNetworkPermission.known(server: OpenCodeServer): LocalNetworkAccess.Known = when (val access = access(server)) {
        is LocalNetworkAccess.Known -> access
        is LocalNetworkAccess.Unresolved -> access.resolve()
    }

    private fun timedOut(url: String, vararg addresses: String) = OpenCodeClientError(
        "Timed out",
        connectionFailures = listOf(ConnectionFailureDetail(url.toHttpUrl(), SocketTimeoutException("timeout"), addresses.toList())),
    )

    @Test
    fun hostNamesResolvingToTheLocalNetworkNeedAccess() = runTest {
        for (address in listOf("10.0.0.5", "172.16.4.2", "192.168.1.20", "169.254.1.1", "fd12::1", "fe80::1%wlan0", "::ffff:192.168.1.20")) {
            val permission = denied("opencode.example.com" to listOf(address))
            assertEquals(address, LocalNetworkAccess.Blocked, permission.known(server("https://OpenCode.Example.com")))
        }
        val mixed = denied("nas" to listOf("2606:4700::1", "192.168.1.20"), "public.example.com" to listOf("203.0.113.9"))
        assertEquals(LocalNetworkAccess.Blocked, mixed.known(server("https://public.example.com", "https://nas:4096")))
    }

    @Test
    fun publicTailnetLoopbackAndUnknownHostNamesNeedNoAccess() = runTest {
        for (address in listOf("203.0.113.9", "2606:4700:4700::1111", "100.101.102.103", "fd7a:115c:a1e0::1", "127.0.0.1", "::1", "studio.local")) {
            val permission = denied("opencode.example.com" to listOf(address))
            assertEquals(address, LocalNetworkAccess.Open, permission.known(server("https://opencode.example.com")))
        }
        assertEquals(LocalNetworkAccess.Open, denied().known(server("https://missing.example.com")))
    }

    @Test
    fun onlyUndecidedHostNamesAreLookedUpAndOnlyWithoutAccess() = runTest {
        val looked = mutableListOf<String>()
        val permission = denied(looked = looked)
        assertEquals(LocalNetworkAccess.Blocked, permission.access(server("https://opencode.example.com", "https://192.168.1.20:4096")))
        assertEquals(LocalNetworkAccess.Blocked, permission.access(server("http://studio.local.:4096")))
        assertEquals(LocalNetworkAccess.Open, permission.access(server("https://203.0.113.9", "http://localhost:4096", "http://100.64.0.1:4096")))
        assertEquals(LocalNetworkAccess.Open, permission.access(server("not a url")))
        val granted = LocalNetworkPermission(isGranted = { true }, openSettings = {}) { host -> looked += host; listOf("10.0.0.5") }
        assertEquals(LocalNetworkAccess.Open, granted.access(server("https://opencode.example.com")))
        assertTrue(looked.isEmpty())
        permission.known(server("https://opencode.example.com", "https://opencode.example.com:8443"))
        assertEquals(listOf("opencode.example.com"), looked)
    }

    @Test
    fun attemptingAsksBeforeConnectingToAHostNameOnTheLocalNetwork() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val url = "https://opencode.example.com"
            val steps = mutableListOf<String>()
            var granted = false
            var answer = true
            val permission = LocalNetworkPermission(isGranted = { granted }, openSettings = {}) { listOf("192.168.1.20") }
            permission.register {
                steps += "ask"
                granted = answer
                answer
            }
            val allowed = permission.attempting(server(url)) { steps += "connect"; "ok" }
            assertEquals(listOf("ask", "connect"), steps)
            assertEquals(LocalNetworkAttempt(Result.success("ok")), allowed)

            granted = false
            answer = false
            val error = timedOut(url, "192.168.1.20")
            assertEquals(LocalNetworkAttempt<String>(Result.failure(error), isBlocked = true), permission.attempting(server(url)) { throw error })

            val public = timedOut(url, "203.0.113.9")
            val elsewhere = denied("opencode.example.com" to listOf("203.0.113.9"))
            elsewhere.register { throw AssertionError("A public host needs no access") }
            assertEquals(LocalNetworkAttempt<String>(Result.failure(public)), elsewhere.attempting(server(url)) { throw public })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aLocalAddressFoundOnlyByTheFailureStillAsks() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val url = "https://opencode.example.com"
            val error = timedOut(url, "10.0.0.5")
            assertEquals(LocalNetworkAttempt<String>(Result.failure(error), isBlocked = true), denied().attempting(server(url)) { throw error })

            var granted = false
            val permission = LocalNetworkPermission(isGranted = { granted }, openSettings = {})
            permission.register { granted = true; true }
            val retried = permission.attempting(server(url)) { if (granted) "ok" else throw error }
            assertEquals(LocalNetworkAttempt(Result.success("ok")), retried)

            val refused = error.copy(statusCode = 401)
            assertEquals(LocalNetworkAttempt<String>(Result.failure(refused)), denied().attempting(server(url)) { throw refused })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aServerThatAnsweredAfterAskingKeepsItsOwnError() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val url = "https://opencode.example.com"
            val relay = "https://relay.example.com"
            var asked = 0
            val permission = denied("opencode.example.com" to listOf("2606:4700::1", "192.168.1.20"))
            permission.register { asked += 1; false }
            val untrusted = SSLHandshakeException("untrusted").apply { initCause(CertificateException("expired")) }
            val answers = listOf<Throwable>(
                OpenCodeClientError("Sign-in failed", statusCode = 401),
                OpenCodeClientError("Not found", statusCode = 404),
                OpenCodeClientError("Unavailable", statusCode = 503),
                untrusted,
                SSLPeerUnverifiedException("Hostname mismatch"),
                SSLHandshakeException("Handshake failed"),
            )
            for (answer in answers) {
                val detail = ConnectionFailureDetail(relay.toHttpUrl(), answer, listOf("203.0.113.9"))
                val direct = answer as? OpenCodeClientError
                    ?: OpenCodeClientError("Couldn't connect", urlErrorCode = UrlErrorCode.fromThrowable(answer))
                val timeout = timedOut(url, "192.168.1.20")
                val raced = timeout.copy(connectionFailures = listOf(detail) + timeout.connectionFailures)
                for (error in listOf(direct, raced)) {
                    for (target in listOf(server(url, relay), server("http://192.168.1.20:4096", relay))) {
                        val before = asked
                        assertEquals("$answer", LocalNetworkAttempt<String>(Result.failure(error)), permission.attempting(target) { throw error })
                        assertEquals(before + 1, asked)
                    }
                }
            }

            val late = OpenCodeClientError(
                "Couldn't connect",
                connectionFailures = listOf(ConnectionFailureDetail(url.toHttpUrl(), untrusted, listOf("10.0.0.5"))),
            )
            val unresolved = denied()
            unresolved.register { throw AssertionError("A server that answered needs no access") }
            assertEquals(LocalNetworkAttempt<String>(Result.failure(late)), unresolved.attempting(server(url)) { throw late })
        } finally {
            Dispatchers.resetMain()
        }
    }
}

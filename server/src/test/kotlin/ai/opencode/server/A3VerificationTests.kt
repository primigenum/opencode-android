package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class A3VerificationTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun httpBornPairKeepsCleartextAddressesAfterHttpsWinner() {
        val tailnet = "http://100.114.13.77:49374"
        val lan = "http://192.168.1.155:49374"
        val tunnel = "https://k7f3m2qz9x.opentunnel.dev"
        val paired = OpenCodeServer(
            url = tailnet, username = "opencode", password = "1790000000.token",
            alternateURLs = listOf(lan, tunnel), preferredURLs = listOf(tailnet),
        )
        assertFalse(paired.requiresHTTPS)
        val afterTunnel = paired.at(tunnel)
        assertTrue(
            "An HTTP-born pair keeps its LAN/tailnet addresses after an HTTPS alternate wins",
            lan in afterTunnel.allowedURLs,
        )
    }

    @Test
    fun httpsOnlyServerDoesNotTreatCleartextAlternateAsItsOrigin() {
        val server = OpenCodeServer(
            url = "https://100.114.13.77:49374", username = "opencode", password = "tok",
            alternateURLs = listOf("http://192.168.1.155:49374"),
        )
        assertFalse(
            "An HTTPS-only server must not authorize requests to its plain-HTTP alternate",
            server.matchesOrigin("http://192.168.1.155:49374/api/info"),
        )
    }
}

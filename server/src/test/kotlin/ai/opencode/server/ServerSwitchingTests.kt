package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import kotlinx.serialization.json.Json
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ServerSwitchingTests {
    @get:Rule val isolation = TestIsolationRule()

    // Names

    @Test
    fun serverAddressesDropTrailingSlashesButKeepASavedSpelling() {
        val address = ServerAddress.of("  http://box.example:4096// ")
        assertEquals("http://box.example:4096", address.url)
        assertEquals("http://", ServerAddress.of("http://").url)
        assertEquals("http://box.example:4096", address.keepingSpelling(listOf("http://other.example/")))
        assertEquals("http://box.example:4096/", address.keepingSpelling(listOf("http://box.example:4096/")))
        assertEquals("http://box.example:4096/", address.keepingSpelling(listOf("http://box.example:4096/", "http://box.example:4096")))
        assertEquals("http://box.example:4096", address.keepingSpelling(listOf("http://box.example:4096", "http://box.example:4096/")))
    }

    @Test
    fun aTrailingSlashDoesNotHideTheSameServer() {
        val saved = OpenCodeServer(url = "http://box.example:4096/", username = "opencode", password = "old", name = "Box")
        val paired = OpenCodeServer(url = "http://box.example:4096", username = "opencode", password = "new")
        assertTrue(paired.supersedes(saved))
        assertTrue(saved.supersedes(paired))
        assertEquals("Box", paired.keepingLocalSettings(listOf(saved)).name)
        assertFalse(paired.isNewComputer(listOf(saved)))
        assertFalse(paired.copy(url = "http://other.example", alternateURLs = listOf(paired.url)).isNewComputer(listOf(saved)))
        assertFalse(paired.copy(url = "http://other.example").supersedes(saved))
    }

    @Test
    fun rePairingKeepsTheSavedSpellingOfEveryAddress() {
        val saved = OpenCodeServer(url = "http://box:4096/", username = "opencode", password = "old")
        val paired = OpenCodeServer(url = "http://box:4096", username = "opencode", password = "new", preferredURLs = listOf("http://box:4096"))
        val kept = paired.keepingLocalSettings(listOf(saved))
        assertEquals(saved.persistenceID, kept.persistenceID)
        assertEquals(paired.copy(url = saved.url, preferredURLs = listOf(saved.url)), kept)

        val lan = "http://192.168.1.20:4096"
        val several = saved.copy(alternateURLs = listOf("$lan/"))
        val swapped = paired.copy(url = lan, alternateURLs = listOf(paired.url), preferredURLs = listOf(lan, paired.url))
        val keptSeveral = swapped.keepingLocalSettings(listOf(several))
        assertEquals(several.persistenceID, keptSeveral.persistenceID)
        assertEquals(swapped.copy(url = "$lan/", alternateURLs = listOf(saved.url), preferredURLs = listOf("$lan/", saved.url)), keptSeveral)

        val grown = paired.copy(alternateURLs = listOf("http://other.example/"))
        assertEquals(grown.copy(url = saved.url, preferredURLs = listOf(saved.url)), grown.keepingLocalSettings(listOf(saved)))
    }

    @Test
    fun friendlyNamesNeverShowAnAddress() {
        fun server(url: String, others: List<String>) =
            OpenCodeServer(url = url, username = "opencode", password = "", alternateURLs = others).friendlyName
        // Tailnet and Bonjour names win over the address in use.
        assertEquals("Kits Mac", server("http://100.101.102.103:4096", listOf("http://kits-mac.tail1234.ts.net:4096")))
        assertEquals("My Mac", server("http://192.168.1.20:4096", listOf("http://my-mac.local:4096")))
        assertEquals("Devbox", server("https://devbox.example.com", emptyList()))
        // IPv4, with and without a port.
        assertEquals("Server 20", server("http://192.168.1.20:4096", emptyList()))
        assertEquals("Server 4", server("http://10.0.0.4", emptyList()))
        // IPv6, bracketed with a port, bracketed without, and with a zone.
        assertEquals("Server 1", server("http://[fd7a:115c:a1e0::1]:4096", emptyList()))
        assertEquals("Server 1", server("http://[::1]", emptyList()))
        assertEquals("Server 1c2d", friendlyServerName("fe80::1c2d%en0"))
        assertEquals("Server 5", friendlyServerName("[fd7a:115c::5]:4096"))
        assertEquals("Studio", friendlyServerName("studio:4096"))
        // The user's own name always wins.
        val named = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "").copy(name = "Kit’s Studio")
        assertEquals("Kit’s Studio", named.friendlyName)
    }

    @Test
    fun unnamedServersThatWouldShareANameAddTheirPort() {
        fun server(url: String, name: String? = null) = OpenCodeServer(url = url, username = "opencode", password = "", name = name)
        val first = server("http://10.0.2.2:4196")
        val second = server("http://10.0.2.2:4197")
        val saved = listOf(first, second, server("http://192.168.1.20:4096"))
        assertEquals("Server 2 · 4196", first.friendlyName(among = saved))
        assertEquals("Server 2 · 4197", second.friendlyName(among = saved))
        // No collision: the name is unchanged.
        assertEquals("Server 20", saved[2].friendlyName(among = saved))
        assertEquals("Server 2", first.friendlyName(among = listOf(first)))
        // The same address and port (another user) has nothing to add.
        assertEquals("Server 2", first.friendlyName(among = listOf(first, first.copy(username = "kit"))))
        // A chosen name stays as given; the unnamed one still says which it is.
        val named = server("http://10.0.2.2:4197", name = "Server 2")
        assertEquals("Server 2", named.friendlyName(among = listOf(first, named)))
        assertEquals("Server 2 · 4196", first.friendlyName(among = listOf(first, named)))
        // A port the address leaves out is its scheme's.
        assertEquals("Devbox · 443", server("https://devbox.example.com").friendlyName(among = listOf(server("https://devbox.example.com"), server("http://devbox.example.com:4096"))))
    }

    @Test
    fun defaultNameComesFromATailnetOrBonjourAddressBeforeTheOneInUse() {
        val paired = OpenCodeServer(
            url = "https://k7q2m9x4.opentunnel.xyz", username = "opencode", password = "",
            alternateURLs = listOf("http://192.168.1.20:4096", "http://basebook.tail1234.ts.net:4096"),
        )
        assertEquals("basebook", paired.defaultName)
        assertEquals("basebook", paired.displayName)

        val bonjour = OpenCodeServer(
            url = "http://10.0.0.4:4096", username = "opencode", password = "",
            alternateURLs = listOf("http://studio.local:4096"),
        )
        assertEquals("studio", bonjour.displayName)

        // Nothing better than the address in use: shortened like the Settings card always did.
        assertEquals("192.168.1.20:4096", OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "").displayName)
        assertEquals("devbox", OpenCodeServer(url = "https://devbox.example.com", username = "opencode", password = "").displayName)
    }

    @Test
    fun aReportedHostnameReadsAsTheMachinesName() {
        assertEquals("Olive Box", OpenCodeServer.displayName(fromHostname = "olive-box"))
        assertEquals("MacBook Pro", OpenCodeServer.displayName(fromHostname = "MacBook-Pro.local."))
        assertEquals("Dev Server", OpenCodeServer.displayName(fromHostname = "dev_server.tail1234.ts.net"))
        assertEquals("Box", OpenCodeServer.displayName(fromHostname = "‮box\u0007"))
        for (hostname in listOf(
            "   ", "localhost", "localhost.localdomain", "192.168.1.5", "::1", "ip-10-0-0-5",
            "ip-172-31-42-9.us-east-2.compute.internal", "IP-192-168-0-1", "18272ed1b352d8aa.opentunnel.xyz",
        )) {
            assertNull(hostname, OpenCodeServer.displayName(fromHostname = hostname))
        }
        // A saved server from before the field still decodes.
        val old = """{"url":"https://18272ed1b352d8aa.opentunnel.xyz","username":"opencode","password":"pw"}"""
        assertNull(Json.decodeFromString(OpenCodeServer.serializer(), old).reportedHostname)
    }

    @Test
    fun anOpenTunnelAddressIsNeverTheName() {
        fun server(others: List<String> = emptyList()) =
            OpenCodeServer(url = "https://18272ed1b352d8aa.opentunnel.xyz", username = "opencode", password = "", alternateURLs = others)
        assertEquals("OpenCode Server", server().defaultName)
        assertEquals("OpenCode Server", server().friendlyName(among = emptyList()))
        assertEquals("OpenCode Server", OpenCodeServer.machineName("3383b70c52f321fe.r7anizd3zqwm.opentunnel.xyz:443"))
        assertEquals("OpenCode Server", server(listOf("http://192.168.1.20:4096")).friendlyName(among = emptyList()))
        assertEquals("olive-box", server(listOf("https://olive-box.exe.xyz")).defaultName)
        assertEquals("Olive Box", server(listOf("https://olive-box.exe.xyz")).friendlyName(among = emptyList()))
        assertEquals("devbox", server(listOf("https://devbox.example.com")).defaultName)
        assertEquals("Devbox", server(listOf("https://devbox.example.com")).friendlyName(among = emptyList()))
    }

    @Test
    fun aChosenNameWinsAndABlankOneFallsBack() {
        var server = OpenCodeServer(url = "http://basebook.local:4096", username = "opencode", password = "", name = "  Work Mac ")
        assertEquals("Work Mac", server.displayName)
        server = server.copy(name = "   ")
        assertEquals("basebook", server.displayName)
    }

    @Test
    fun savedServersFromBeforeNamesAndHeadersStillDecode() {
        val old = """{"url":"http://10.0.0.4:4096","username":"opencode","password":"pw"}"""
        val server = Json.decodeFromString(OpenCodeServer.serializer(), old)
        assertNull(server.name)
        assertTrue(server.headers.isEmpty())
        assertTrue(server.alternateURLs.isEmpty())

        val named = server.copy(name = "Studio", headers = listOf(OpenCodeServer.Header("CF-Access-Client-Id", "id")))
        val roundTrip = Json.decodeFromString(OpenCodeServer.serializer(), Json.encodeToString(OpenCodeServer.serializer(), named))
        assertEquals(named, roundTrip)
        // Neither changes which saved entry this is.
        assertEquals(server.persistenceID, named.persistenceID)
    }

    @Test
    fun persistenceIDSurvivesSerializationAndFollowsCopy() {
        val single = OpenCodeServer(url = "http://b.example", username = "user", password = "pw")
        assertEquals(listOf("http://b.example"), single.candidateURLs)
        assertEquals("user|http://b.example", single.persistenceID)

        val several = single.copy(alternateURLs = listOf("http://a.example", "http://b.example", "http://a.example"))
        assertEquals(listOf("http://b.example", "http://a.example"), several.candidateURLs)
        assertEquals("user|http://a.example|http://b.example", several.persistenceID)
        assertEquals("other|http://b.example", single.copy(username = "other").persistenceID)
        assertEquals("user|http://c.example", single.copy(url = "http://c.example").persistenceID)

        val encoded = Json.encodeToString(OpenCodeServer.serializer(), several)
        assertEquals("""{"url":"http://b.example","username":"user","password":"pw","alternateURLs":["http://a.example","http://b.example","http://a.example"]}""", encoded)
        val decoded = Json.decodeFromString(OpenCodeServer.serializer(), encoded)
        assertEquals(several, decoded)
        assertEquals(several.hashCode(), decoded.hashCode())
        assertEquals(several.candidateURLs, decoded.candidateURLs)
        assertEquals(several.persistenceID, decoded.persistenceID)
        assertEquals(single.persistenceID, Json.decodeFromString(OpenCodeServer.serializer(), Json.encodeToString(OpenCodeServer.serializer(), single)).persistenceID)
    }

    @Test
    fun everyAddressTriedKeepsTheNameAndHeaders() {
        val server = OpenCodeServer(
            url = "http://a.example", username = "opencode", password = "", alternateURLs = listOf("http://b.example"),
            name = "Studio", headers = listOf(OpenCodeServer.Header("X-Proxy", "1")),
        )
        val moved = server.at("http://b.example")
        assertEquals("Studio", moved.name)
        assertEquals(server.headers, moved.headers)
    }

    // Headers

    @Test
    fun headersGoOutWithEveryRequestAndThePasswordSuppliesAuthorization() {
        val server = OpenCodeServer(
            url = "https://studio.example", username = "opencode", password = "pw",
            headers = listOf(
                OpenCodeServer.Header("CF-Access-Client-Id", "id"),
                OpenCodeServer.Header("Authorization", "Bearer proxy"),
                OpenCodeServer.Header("Bad Name", "skipped"),
            ),
        )
        val request = server.authorize(Request.Builder().url("https://studio.example/api/info")).build()
        assertEquals("id", request.header("CF-Access-Client-Id"))
        assertEquals(server.basicAuthorization, request.header("Authorization"))
        assertNull(request.header("Bad Name"))

        // File reads (transcript images, the file viewer) carry them too.
        val read = server.fileReadRequest(location = "/work", relativePath = "a.png")
        assertNotNull(read)
        assertEquals("id", read!!.header("CF-Access-Client-Id"))

        // Without a password, an Authorization header for a proxy goes through.
        val open = server.copy(password = "")
        val proxied = open.authorize(Request.Builder().url("https://studio.example/api/info")).build()
        assertEquals("Bearer proxy", proxied.header("Authorization"))
    }
}

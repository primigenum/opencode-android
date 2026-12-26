package ai.opencode.server.live

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.model.OpenCodeAccount
import ai.opencode.server.model.OpenCodeFormField
import ai.opencode.server.model.OpenCodeFormFieldType
import ai.opencode.server.model.OpenCodeFormOption
import ai.opencode.server.model.OpenCodeFormValue
import ai.opencode.server.model.OpenCodeIntegration.Method
import ai.opencode.server.model.OpenCodeMCPServer
import ai.opencode.server.model.ServerCapability
import ai.opencode.server.model.ServerLine
import ai.opencode.server.retry.RequestIdempotency
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ServerDetailsTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun decodesEveryMCPStatus() {
        val json = """
        {"location":{"directory":"/Users/kit"},"data":[
          {"name":"a","status":{"status":"connected"}},
          {"name":"b","status":{"status":"pending"}},
          {"name":"c","status":{"status":"disabled"}},
          {"name":"d","status":{"status":"failed","error":"exited"}},
          {"name":"e","status":{"status":"needs_auth","error":"Sign in"},"integrationID":"linear"},
          {"name":"f","status":{"status":"later"}}
        ]}
        """.trimIndent()
        val payload = decodedAs<LocatedPayload<List<MCPServerPayload>>>(json.toByteArray())
        assertEquals("/Users/kit", payload.location?.directory)
        assertEquals(
            listOf(
                OpenCodeMCPServer.Status.Connected, OpenCodeMCPServer.Status.Pending, OpenCodeMCPServer.Status.Disabled,
                OpenCodeMCPServer.Status.Failed("exited"), OpenCodeMCPServer.Status.NeedsAuth("Sign in"),
                OpenCodeMCPServer.Status.Unknown("later"),
            ),
            payload.data.map { it.server().status },
        )
        assertEquals("linear", payload.data[4].server().integrationID)
    }

    @Test
    fun decodesCredentialAndEnvironmentAccounts() {
        val json = """
        {"location":{"directory":"/Users/kit"},"data":[
          {"id":"opencode","name":"OpenCode Console","methods":[],"connections":[
            {"type":"credential","id":"cred_1","label":"Anomaly","method":"oauth"}]},
          {"id":"openai","name":"OpenAI","methods":[],"connections":[
            {"type":"credential","id":"cred_2","label":"default","method":"oauth"},
            {"type":"env","name":"OPENAI_API_KEY"}]},
          {"id":"linear","name":"Linear","methods":[],"connections":[]}
        ]}
        """.trimIndent()
        val payload = decodedAs<LocatedPayload<List<IntegrationPayload>>>(json.toByteArray())
        val accounts = payload.data.flatMap { it.accounts() }
        assertEquals(listOf("OpenCode Console", "OpenAI", "OpenAI"), accounts.map { it.provider })
        assertEquals(
            listOf(OpenCodeAccount.Method.OAuth, OpenCodeAccount.Method.OAuth, OpenCodeAccount.Method.Environment),
            accounts.map { it.method },
        )
        assertEquals(listOf("Anomaly", "default", "OPENAI_API_KEY"), accounts.map { it.label })
    }

    @Test
    fun decodesIntegrationsMethodsAndFiltersMCP() = runTest {
        val json = """
        {"location":{"directory":"/Users/kit"},"data":[
          {"id":"opencode","name":"OpenCode Console","methods":[
            {"type":"key","label":"API key (service account)"},
            {"type":"env","names":["OPENCODE_API_KEY"]},
            {"id":"device","type":"oauth","label":"OpenCode Console account","form":[
              {"key":"server","hidden":true,"type":"string","default":"https://opencode.ai/console"}
            ]}
          ],"connections":[]},
          {"id":"github-copilot","name":"GitHub Copilot","methods":[
            {"id":"device","type":"oauth","label":"Login with GitHub Copilot","form":[
              {"key":"deploymentType","required":true,"type":"string","options":[{"value":"github.com","label":"GitHub.com","description":"Public"}]}
            ]}
          ],"connections":[]},
          {"id":"bedrock","name":"Amazon Bedrock","methods":[
            {"type":"key","label":"Bedrock API key"},
            {"id":"aws-profile","type":"external","label":"AWS profile"}
          ],"connections":[
            {"type":"credential","id":"cred_work","label":"Work","method":"key","status":{"status":"needs_auth","message":"Token expired"}},
            {"type":"env","name":"AWS_PROFILE"}
          ]},
          {"id":"cli-only","name":"CLI Provider","methods":[
            {"id":"run","type":"command","label":"Run login","command":["cli","login"]}
          ],"connections":[]},
          {"id":"linear","name":"Linear","metadata":{"source":"mcp"},"methods":[
            {"id":"oauth","type":"oauth","label":"Sign in"}
          ],"connections":[]}
        ]}
        """.trimIndent()
        val fixture = WireFixture { Reply.Json(200, json) }
        val integrations = try { requestIntegrations(fixture.server) } finally { fixture.close() }
        assertEquals("GET /api/integration", fixture.requests.single().route)
        val byID = integrations.associateBy { it.id }
        assertEquals(listOf("Amazon Bedrock", "CLI Provider", "GitHub Copilot", "OpenCode Console"), integrations.map { it.name })

        // Sign-ins come before keys, and a method keeps the questions it asks first.
        val serverField = OpenCodeFormField(
            key = "server",
            type = OpenCodeFormFieldType.String,
            hidden = true,
            defaultValue = OpenCodeFormValue.Str("https://opencode.ai/console"),
        )
        assertEquals(
            listOf(Method.OAuth(id = "device", label = "OpenCode Console account", form = listOf(serverField)), Method.Key(label = "API key (service account)")),
            byID["opencode"]?.methods,
        )
        val deploymentType = OpenCodeFormField(
            key = "deploymentType",
            type = OpenCodeFormFieldType.String,
            required = true,
            options = listOf(OpenCodeFormOption("github.com", "GitHub.com", "Public")),
        )
        assertEquals(listOf<Method>(Method.OAuth(id = "device", label = "Login with GitHub Copilot", form = listOf(deploymentType))), byID["github-copilot"]?.methods)
        assertEquals(listOf(Method.External(id = "aws-profile", label = "AWS profile"), Method.Key(label = "Bedrock API key")), byID["bedrock"]?.methods)
        assertEquals(listOf<Method>(Method.Command(id = "run", label = "Run login", command = listOf("cli", "login"))), byID["cli-only"]?.methods)

        // The first saved credential is the one in use; an environment variable has none.
        assertEquals(listOf("cred_work" to "Work", null to "AWS_PROFILE"), byID["bedrock"]?.accounts?.map { it.credentialID to it.label })
        assertEquals("cred_work", byID["bedrock"]?.activeCredentialID)
        assertEquals("Token expired", byID["bedrock"]?.accounts?.first()?.problem)
    }

    @Test
    fun connectRequestsSendTheAnswersOnlyWhenTheMethodAsked() = runTest {
        val fixture = WireFixture { Reply.status(204) }
        try {
            requestConnectIntegrationKey(fixture.server, "azure", "sk-1", mapOf("resourceName" to OpenCodeFormValue.Str("my-models")))
            requestConnectIntegrationExternal(fixture.server, "claude-agent", "claude-code", emptyMap())
            requestRenameCredential(fixture.server, "cred_1", "Work")
        } finally {
            fixture.close()
        }
        assertEquals(
            listOf("POST /api/integration/azure/connect/key", "POST /api/integration/claude-agent/connect/external", "PATCH /api/credential/cred_1"),
            fixture.requests.map { it.route },
        )
        assertEquals(
            listOf("""{"key":"sk-1","answer":{"resourceName":"my-models"}}""", """{"methodID":"claude-code"}""", """{"label":"Work"}"""),
            fixture.requests.map { String(it.body) },
        )
    }
    @Test
    fun onlyMCPConnectIsRetriedWhenUnsent() {
        assertEquals(RequestIdempotency.Unsafe, mcpConnectionIdempotency(connected = true))
        assertEquals(RequestIdempotency.Idempotent, mcpConnectionIdempotency(connected = false))
    }

    @Test
    fun versionCapabilitiesReadV2InfoAndCacheTheAnswer() = runTest {
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/info") Reply.Json(200, """{"version":"2.1.0","pid":1}""") else Reply.status(404)
        }
        try {
            val capabilities = requestCapabilities(fixture.server)
            assertEquals(ServerLine.V2, capabilities.line)
            assertTrue(capabilities.backgroundWait)
            assertTrue(capabilities.sessionArchive)
            assertEquals(listOf("GET /api/info"), fixture.requests.map { it.route })
            assertEquals("A second read reuses the 30 s cache", capabilities, requestCapabilities(fixture.server))
            assertEquals(1, fixture.requests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun versionCapabilitiesFallBackToGlobalHealthForV1() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/info" -> Reply.Json(200, "<!doctype html><html></html>", mapOf("Content-Type" to "text/html"))
                "GET /global/health" -> Reply.Json(200, """{"healthy":true,"version":"1.18.32"}""")
                else -> Reply.status(404)
            }
        }
        try {
            val capabilities = requestCapabilities(fixture.server)
            assertEquals(ServerLine.V1, capabilities.line)
            assertTrue(capabilities.mcpTools)
            assertTrue(capabilities.subagentFork)
            assertFalse(capabilities.backgroundWait)
            assertEquals(listOf("GET /api/info", "GET /global/health"), fixture.requests.map { it.route })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun versionCapabilitiesLeaveUnknownAnswersUncached() = runTest {
        WireFixture { Reply.status(404) }.use { fixture ->
            assertFalse(requestCapabilities(fixture.server).isKnown)
            assertFalse(requestCapabilities(fixture.server).isKnown)
            assertEquals(4, fixture.requests.size)
        }
    }

    @Test
    fun versionCapabilitiesIgnoreIncompleteV2InfoAndUseGlobalHealth() = runTest {
        for (info in listOf("{}", """{"version":"2.1.0"}""", """{"version":"test-current","pid":1}""")) {
            val fixture = WireFixture { request ->
                when (request.route) {
                    "GET /api/info" -> Reply.Json(200, info)
                    "GET /global/health" -> Reply.Json(200, """{"healthy":true,"version":"1.18.32"}""")
                    else -> Reply.status(404)
                }
            }
            try {
                val capabilities = requestCapabilities(fixture.server)
                assertEquals(info, ServerLine.V1, capabilities.line)
                assertTrue(info, capabilities.subagentFork)
                assertEquals(info, listOf("GET /api/info", "GET /global/health"), fixture.requests.map { it.route })
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun versionCapabilitiesStayUnknownWhenBothProbesAreInvalid() = runTest {
        WireFixture { request ->
            when (request.route) {
                "GET /api/info" -> Reply.Json(200, """{"version":"test-current","pid":1}""")
                "GET /global/health" -> Reply.Json(200, """{"healthy":true,"version":"test-current"}""")
                else -> Reply.status(404)
            }
        }.use { fixture ->
            val capabilities = requestCapabilities(fixture.server)
            assertFalse(capabilities.isKnown)
            assertFalse(capabilities.supports(ServerCapability.SubagentFork))
            assertFalse(capabilities.supports(ServerCapability.BackgroundWait))
            assertEquals(listOf("GET /api/info", "GET /global/health"), fixture.requests.map { it.route })
        }
    }

    @Test
    fun serverDetailsCarryTheVersionCapabilityTable() = runTest {
        WireFixture { request ->
            when (request.route) {
                "GET /api/info" -> Reply.Json(200, """{"version":"2.1.0","pid":1}""")
                "GET /api/mcp" -> Reply.Json(200, """{"location":{"directory":"/Users/kit"},"data":[]}""")
                "GET /api/skill" -> Reply.Json(200, """{"location":{"directory":"/Users/kit"},"data":[]}""")
                "GET /api/integration" -> Reply.Json(200, """{"location":{"directory":"/Users/kit"},"data":[]}""")
                else -> Reply.status(404)
            }
        }.use { fixture ->
            val details = requestServerCapabilities(fixture.server)
            assertEquals("/Users/kit", details.location)
            assertEquals(ServerLine.V2, details.capabilities.line)
            assertTrue(details.capabilities.backgroundWait)
            assertTrue(fixture.requests.any { it.route == "GET /api/info" })
        }
    }
}

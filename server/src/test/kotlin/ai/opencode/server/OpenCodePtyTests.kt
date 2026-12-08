package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.internal.WireJson
import ai.opencode.server.live.DataPayload
import ai.opencode.server.live.PtyInfo
import ai.opencode.server.live.decodedAs
import ai.opencode.server.live.encodedBody
import ai.opencode.server.live.ptyEvent
import ai.opencode.server.model.OpenCodePty
import ai.opencode.server.model.OpenCodePtyCreateInput
import ai.opencode.server.model.OpenCodePtyEvent
import ai.opencode.server.model.OpenCodePtySize
import ai.opencode.server.model.OpenCodePtyStatus
import ai.opencode.server.model.OpenCodePtyUpdateInput
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class OpenCodePtyTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun thePtyRoutesCarryTheLocationQueryAndTheBodies() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/pty" ->
                    Reply.Json(200, """{"location":{"directory":"/project"},"data":[{"id":"pty_1","status":"running"}]}""")
                "POST /api/pty" -> Reply.Json(200, """{"data":{"id":"pty_2","status":"running"}}""")
                "GET /api/pty/pty_2" -> Reply.Json(200, """{"data":{"id":"pty_2","status":"exited"}}""")
                "PUT /api/pty/pty_2" -> Reply.Json(200, """{"data":{"id":"pty_2","status":"running"}}""")
                "DELETE /api/pty/pty_2" -> Reply.status(204)
                else -> Reply.Json(404, "{}")
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            assertEquals(
                "pty_2",
                client.createPty(fixture.server, "/project", OpenCodePtyCreateInput(command = "bash", args = listOf("-l"))).id,
            )
            assertEquals(listOf("pty_1"), client.listPtys(fixture.server, "/project").map { it.id })
            assertEquals(OpenCodePtyStatus.Exited, client.getPty(fixture.server, "/project", "pty_2").status)
            client.updatePty(fixture.server, "/project", "pty_2", "Build", 40, 120)
            client.removePty(fixture.server, "/project", "pty_2")

            assertEquals(
                listOf("POST /api/pty", "GET /api/pty", "GET /api/pty/pty_2", "PUT /api/pty/pty_2", "DELETE /api/pty/pty_2"),
                fixture.requests.map { it.route },
            )
            assertTrue(fixture.requests.all { it.queryValue("location[directory]") == "/project" })
            assertTrue(fixture.requests.all { it.header("Authorization")?.startsWith("Basic ") == true })
            assertEquals(
                Json.parseToJsonElement("""{"command":"bash","args":["-l"]}"""),
                Json.parseToJsonElement(fixture.requests[0].bodyText),
            )
            assertEquals(
                Json.parseToJsonElement("""{"title":"Build","size":{"rows":40,"cols":120}}"""),
                Json.parseToJsonElement(fixture.requests[3].bodyText),
            )
        } finally {
            fixture.close()
        }
    }

    @Test fun aMalformedCursorFrameIsDroppedAndNeverShownAsOutput() {
        assertNull(ptyEvent("\u0000{\"cursor\":\"soon\"}"))
        assertNull(ptyEvent("\u0000{\"cursor\":\"soon\"}".encodeUtf8()))
        assertNull(ptyEvent("".encodeUtf8()))
    }

    @Test fun ptyListDecodesFromADataPayload() {
        val payload = decodedAs<DataPayload<List<PtyInfo>>>(
            """
            {"location":{"directory":"/project"},"data":[
              {"id":"pty_1","title":"Terminal","command":"bash","args":["-l"],"cwd":"/project","status":"running","pid":4312},
              {"id":"pty_2","status":"exited"}
            ]}
            """.trimIndent().encodeToByteArray(),
        )
        val ptys = payload.data.map { it.pty() }
        assertEquals(
            OpenCodePty("pty_1", "Terminal", "bash", listOf("-l"), "/project", OpenCodePtyStatus.Running, 4312),
            ptys[0],
        )
        assertEquals(OpenCodePtyStatus.Exited, ptys[1].status)
        assertEquals("", ptys[1].title)
        assertEquals(0, ptys[1].pid)
    }

    @Test fun aSinglePtyDecodesFromADataPayload() {
        val payload = decodedAs<DataPayload<PtyInfo>>(
            """{"location":{"directory":"/project"},"data":{"id":"pty_1","status":"running","pid":99}}""".encodeToByteArray(),
        )
        assertEquals("pty_1", payload.data.pty().id)
        assertEquals(99, payload.data.pty().pid)
    }

    @Test fun createInputSerializesOnlyWhatWasGiven() {
        val body = encodedBody(
            OpenCodePtyCreateInput(
                command = "bash",
                args = listOf("-l"),
                cwd = "/project",
                env = mapOf("TERM" to "xterm-256color"),
            ),
        )
        val json = WireJson.parseToJsonElement(body.decodeToString()) as JsonObject
        assertEquals("bash", json["command"]?.jsonPrimitive?.content)
        assertEquals("[\"-l\"]", json["args"].toString())
        assertEquals("/project", json["cwd"]?.jsonPrimitive?.content)
        assertEquals("{\"TERM\":\"xterm-256color\"}", json["env"].toString())
        assertFalse(json.containsKey("title"))
    }

    @Test fun anEmptyCreateInputEncodesAnEmptyObject() {
        assertEquals("{}", encodedBody(OpenCodePtyCreateInput()).decodeToString())
    }

    @Test fun updateInputSerializesTheSize() {
        val body = encodedBody(OpenCodePtyUpdateInput(title = "Build", size = OpenCodePtySize(rows = 40, cols = 120)))
        assertEquals("""{"title":"Build","size":{"rows":40,"cols":120}}""", body.decodeToString())
        assertEquals("{}", encodedBody(OpenCodePtyUpdateInput()).decodeToString())
    }

    @Test fun textFramesDecodeAsOutput() {
        assertEquals(OpenCodePtyEvent.Output("hello"), ptyEvent("hello"))
        assertNull(ptyEvent(""))
    }

    @Test fun binaryFramesDecodeAsUtf8Output() {
        assertEquals(OpenCodePtyEvent.Output("hola ✓"), ptyEvent("hola ✓".encodeUtf8()))
    }

    @Test fun theReplayCursorFrameIsAControlEventAndNotOutput() {
        val text = ptyEvent("\u0000{\"cursor\":4812}")
        assertEquals(OpenCodePtyEvent.Cursor(4812L), text)
        assertFalse(text is OpenCodePtyEvent.Output)

        val binary = ptyEvent("\u0000{\"cursor\":4812}".encodeUtf8())
        assertEquals(OpenCodePtyEvent.Cursor(4812L), binary)
        assertFalse(binary is OpenCodePtyEvent.Output)

        assertNull(ptyEvent("\u0000not-json"))
    }

    @Test fun anUnknownStatusReadsAsExited() {
        assertEquals(OpenCodePtyStatus.Exited, OpenCodePtyStatus.of("starting"))
        assertTrue(OpenCodePtyStatus.of("running") == OpenCodePtyStatus.Running)
    }
}

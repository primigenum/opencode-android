package ai.opencode.server.model

import ai.opencode.core.testing.TestIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class TaskListAndExecuteTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun execute(code: String) = OpenCodeToolCall(
        callID = "c", name = "execute", status = OpenCodeToolCall.Status.Running,
        input = OpenCodeJSONValue.Object(mapOf("code" to OpenCodeJSONValue.Str(code))),
        output = emptyList(), metadata = emptyMap(),
    )

    @Test
    fun executeRowsNameTheToolsTheirScriptCalls() {
        val code = """
            const all = JSON.parse(await tools.slack.channels({}) || "[]")
            for (const id of all) await tools.slack.search({ query: "dinner" })
            await tools["browser-control"].status()
            await tools.slack.search({ query: "again" })
            devtools.open()
        """.trimIndent()
        assertEquals(listOf("slack.channels", "slack.search", "browser-control.status"), OpenCodeToolCall.calledTools(code))
        assertEquals("slack.channels, slack.search, browser-control.status", execute(code).subtitle)
        assertEquals("return 1 + 1", execute("return 1 + 1").subtitle)
    }

    @Test
    fun executeSubtitleSkipsLeadingInputHeredocs() {
        assertEquals("await agent(inputs.prompt)", execute("// @input: prompt <<'END'\nhello\nEND\n\n  await agent(inputs.prompt)").subtitle)
        assertEquals(
            "return inputs.next",
            execute("\n// @input: old <<'END_OLD'\na\nEND_OLD\n\n// @input: next <<\"END_NEXT\"\nb\nEND_NEXT\n\nreturn inputs.next").subtitle,
        )
        assertEquals("return 1", execute("// @input: a <<END\nx\nEND\nreturn 1").subtitle)
        assertEquals("return 2", execute("// @input: \$a_1 <<'_END\$2'\nx\n_END\$2\nreturn 2").subtitle)
        assertEquals("return 3", execute("// @input: a <<\"END\"\nx\nEND\nreturn 3").subtitle)
        assertEquals("// @input: a <<'END\"", execute("// @input: a <<'END\"\nx\nEND\nreturn 4").subtitle)
        assertEquals("return 5", execute("  //  @input:  a  <<  'END'  \nx\nEND\nreturn 5").subtitle)
        assertEquals("return 6", execute("// @input: a <<'END'\n  END\n// END\nEND\nreturn 6").subtitle)
        assertEquals("return 7", execute("// @input: a <<'END'\nx\nEND  \t \nreturn 7").subtitle)
        assertEquals("return 8", execute("// @input: a <<'END'\r\nx\r\nEND\r\n\r\nreturn 8\r\n").subtitle)
        assertNull(execute("// @input: a <<'END'\r\nx\r\nEND\r\r\nreturn 9\r\n").subtitle)
        assertEquals("return 9", execute("// @input: a <<'END'\r\nx\r\nEND\r\r\nEND\r\nreturn 9\r\n").subtitle)
        assertNull(execute("// @input: a <<'END'\nstill streaming").subtitle)
        assertNull(execute("// @input: a <<'END'\nx\nEND\n  \n").subtitle)
        assertEquals("// Build both", execute("// Build both\n// @input: a <<'END'\nx\nEND\nawait 1").subtitle)
        assertEquals("const x = 1", execute("const x = 1\n// @input: a <<'END'\nx\nEND").subtitle)
    }
}

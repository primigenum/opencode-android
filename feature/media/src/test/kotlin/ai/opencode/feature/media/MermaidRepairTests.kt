package ai.opencode.feature.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MermaidRepairTests {
    // Sequence diagrams

    @Test
    fun repairsKitsSlackbotOptionalMcpSequenceDiagram() {
        val source = """
            sequenceDiagram
              participant Host as OpenCode Host
              participant Opt as Optional MCP (1 of 16)
              Host->>Opt: tools/list -> JSON-RPC error -> sleep 5s -> retry fails
              Opt-->>Host: timeout
        """.trimIndent()

        val repaired = MermaidRepair.repair(source)
        assertEquals(
            """
            sequenceDiagram
              participant Host as OpenCode Host
              participant p_Opt as Optional MCP (1 of 16)
              Host->>p_Opt: tools/list -> JSON-RPC error -> sleep 5s -> retry fails
              p_Opt-->>Host: timeout
            """.trimIndent(),
            repaired,
        )
    }

    @Test
    fun repairsReservedSequenceParticipantsWithoutTouchingRealBlocksOrMessages() {
        val source = """
            sequenceDiagram
              participant Opt
              participant Loop as Event Loop
              participant End as Endpoint
              participant Alt
              participant Note as Notes Store
              opt Startup opt check
                Loop->>+Opt: check opt & end; connect
                alt Ready
                  Opt-->>-End: forward -> ok; commit
                else Busy
                  Note over Loop,End: opt end alt; retry
                  Note left of Note: stored#59; kept
                end
              end
              activate Opt
              deactivate Opt
              destroy End
              Loop-xEnd: close
        """.trimIndent()

        val repaired = MermaidRepair.repair(source)
        assertContains(repaired, "participant p_Opt as Opt")
        assertContains(repaired, "participant p_Loop as Event Loop")
        assertContains(repaired, "participant p_End as Endpoint")
        assertContains(repaired, "participant p_Alt as Alt")
        assertContains(repaired, "participant p_Note as Notes Store")
        assertContains(repaired, "  opt Startup opt check\n")
        assertContains(repaired, "  p_Loop->>+p_Opt: check opt & end#59; connect")
        assertContains(repaired, "    alt Ready\n")
        assertContains(repaired, "      p_Opt-->>-p_End: forward -> ok#59; commit")
        assertContains(repaired, "    else Busy\n")
        assertContains(repaired, "      Note over p_Loop, p_End: opt end alt#59; retry")
        assertContains(repaired, "      Note left of p_Note: stored#59; kept")
        assertContains(repaired, "    end\n  end")
        assertContains(repaired, "  activate p_Opt")
        assertContains(repaired, "  deactivate p_Opt")
        assertContains(repaired, "  destroy p_End")
        assertContains(repaired, "  p_Loop-xp_End: close")
    }

    @Test
    fun repairsUndeclaredReservedSequenceEndpointsAndAvoidsAliasCollisions() {
        val undeclared = """
            sequenceDiagram
              Host->>Opt+: hello
              Opt-->>Host: world
        """.trimIndent()
        assertEquals(
            """
            sequenceDiagram
              Host->>+p_Opt: hello
              p_Opt-->>Host: world
              participant p_Opt as Opt
            """.trimIndent(),
            MermaidRepair.repair(undeclared),
        )

        val colliding = """
            sequenceDiagram
              participant p_Opt as Existing
              participant As as Alias Service
              participant Opt as Colliding Opt
              p_Opt<<->>Opt: sync
              Opt--)As: async
        """.trimIndent()
        val repairedColliding = MermaidRepair.repair(colliding)
        assertContains(repairedColliding, "participant p_Opt as Existing")
        assertContains(repairedColliding, "participant p_As as Alias Service")
        assertContains(repairedColliding, "participant p_2_Opt as Colliding Opt")
        assertContains(repairedColliding, "p_Opt<<->>p_2_Opt: sync")
        assertContains(repairedColliding, "p_2_Opt--)p_As: async")
    }

    @Test
    fun handlesArrowInParticipantAliasProseSemicolonsCreateDestroyConflictAndPostfixMinus() {
        val source = """
            sequenceDiagram
              participant Opt as Optional MCP (stdio -> JSON-RPC: 443)
              Actor ->> Worker+: boot; and warm cache
              Worker-->>Actor-: ready; break idle
              create participant Temp as Temp Job
              Actor->>Temp: run; else abort
              destroy Temp
              Actor->>Opt: done
        """.trimIndent()
        val repaired = MermaidRepair.repair(source)
        assertContains(repaired, "participant p_Opt as Optional MCP (stdio -> JSON-RPC: 443)")
        assertContains(repaired, "p_Actor ->> +Worker: boot#59; and warm cache")
        assertContains(repaired, "Worker-->>-p_Actor: ready#59; break idle")
        assertContains(repaired, "create participant Temp as Temp Job\n  p_Actor->>Temp: run#59; else abort\n  p_Actor->>p_Opt: done")
        assertFalse(repaired.contains("destroy Temp"))
    }

    @Test
    fun preservesRealOptAndElseHeadersAndHandlesHyphenatedActorsAmpEntitiesAndDestroyLifecycle() {
        val source = """
            sequenceDiagram
              participant opt-service as Opt Worker
              create participant Ephemeral as Ignored Create
              alt status == 200; healthy
                Host->>opt-service: GET /api?a=1&amp;b=2
                opt-service()-->>Host: 200 OK
                destroy opt-service
              else -> fallback: retry
                Host->>Ephemeral: fallback
              end
        """.trimIndent()
        val repaired = MermaidRepair.repair(source)
        assertContains(repaired, "participant p_opt_service as Opt Worker")
        assertContains(repaired, "  participant Ephemeral as Ignored Create\n")
        assertContains(repaired, "alt status == 200#59; healthy")
        assertContains(repaired, "Host->>p_opt_service: GET /api?a=1&amp#59;b=2")
        assertContains(repaired, "destroy p_opt_service\n    p_opt_service()-->>Host: 200 OK")
        assertContains(repaired, "else -> fallback: retry")
    }

    // Flowcharts and graphs

    @Test
    fun repairsFlowchartLowercaseEndNodeWithoutTouchingSubgraphEnd() {
        val source = """
            flowchart TD
              subgraph backend
                A[Start] --> end
              end
              end --> B[After]
              style end fill:#f9f,stroke:#333
              class A,end highlighted
        """.trimIndent()
        assertEquals(
            """
            flowchart TD
              subgraph backend
                A[Start] --> n_end["end"]
              end
              n_end --> B[After]
              style n_end fill:#f9f,stroke:#333
              class A,n_end highlighted
            """.trimIndent(),
            MermaidRepair.repair(source),
        )

        // When `end` has a shape elsewhere, bare references keep that shape and label.
        val shapedEnd = """
            flowchart LR
              A --> end
              end([Finished (ok)])
        """.trimIndent()
        assertEquals(
            """
            flowchart LR
              A --> n_end
              n_end(["Finished (ok)"])
            """.trimIndent(),
            MermaidRepair.repair(shapedEnd),
        )
    }

    @Test
    fun quotesHostileFlowchartNodeEdgeAndSubgraphLabelsWhileKeepingShapes() {
        val source = """
            flowchart TD
              subgraph Auth (v2)
                A[foo (bar): baz] -->|check (x > 0) / fast| B(a/b: c)
                B -->|arr[0]| C{is (x > 0)?}
                C --> D([stadium (1)])
                D --> E[[subroutine [0]]]
                E --> F[(postgres (primary): 5432)]
                F --> G((circle (k)))
                G --> H{{hex (k: v)}}
                H --> I[/api/v2/session]
                I --> J[@scope/pkg]
                J --> K["already quoted (ok)"]
              end
        """.trimIndent()
        val repaired = MermaidRepair.repair(source)
        assertContains(repaired, """subgraph sub_1["Auth (v2)"]""")
        assertContains(repaired, """A["foo (bar): baz"] -->|"check (x > 0) / fast"| B("a/b: c")""")
        assertContains(repaired, """B -->|"arr[0]"| C{"is (x > 0)?"}""")
        assertContains(repaired, """C --> D(["stadium (1)"])""")
        assertContains(repaired, """D --> E[["subroutine [0]"]]""")
        assertContains(repaired, """E --> F[("postgres (primary): 5432")]""")
        assertContains(repaired, """F --> G(("circle (k)"))""")
        assertContains(repaired, """G --> H{{"hex (k: v)"}}""")
        assertContains(repaired, """H --> I["/api/v2/session"]""")
        assertContains(repaired, """I --> J["@scope/pkg"]""")
        assertContains(repaired, """J --> K["already quoted (ok)"]""")
        assertTrue(repaired.endsWith("\n  end"))
    }

    @Test
    fun preservesAlreadyValidQuotedArrowsAndPipesAlongsideRepairedNodes() {
        val source = """
            flowchart TD
              accDescr {
                Multi-line description
              }
              A["arr[0] --> arr[1]"] -->|"a | b"| click[Submit (now)]
              click <-- sync (v2) --> B
        """.trimIndent()
        val repaired = MermaidRepair.repair(source)
        assertContains(repaired, """A["arr[0] --> arr[1]"] -->|"a | b"| n_click["Submit (now)"]""")
        assertContains(repaired, """n_click <-- "sync (v2)" --> B""")

        val nestedOps = """
            flowchart LR
              subgraph default pool = ~50ms
                X(f(x) --> g(x)) -- 5" bolt --> Y[arr[0] --> arr[1]]
              end
        """.trimIndent()
        val repairedNested = MermaidRepair.repair(nestedOps)
        assertContains(repairedNested, """subgraph sub_1["default pool = ~50ms"]""")
        assertContains(repairedNested, """X("f(x) --> g(x)") -- "5#quot; bolt" --> Y["arr[0] --> arr[1]"]""")

        val invTrapAndQuotedCyl = """
            flowchart TD
              P[\"arr[0] --> arr[1]"\] --> Q[("1) First (2)")] --> R[foo (bar)]
        """.trimIndent()
        val repairedTrap = MermaidRepair.repair(invTrapAndQuotedCyl)
        assertContains(repairedTrap, """P[\"arr[0] --> arr[1]"\] --> Q[("1) First (2)")] --> R["foo (bar)"]""")

        val frontmatterAndSemi = """
            ---
            title: Auth; Session
            ---
            sequenceDiagram
              participant Opt;
              Host->>Opt: check
        """.trimIndent()
        val repairedFM = MermaidRepair.repair(frontmatterAndSemi)
        assertContains(repairedFM, "title: Auth; Session")
        assertContains(repairedFM, "participant p_Opt as Opt\n  Host->>p_Opt: check")

        val winPathAndAcc = """
            flowchart TD
              accDescr{ Overview (v2); start & end }
              W["C:\Users\"] --> X["Home"]; style end fill:#f9f
              X --> Y[12" pipe] --> Z[${"\u201C"}Quoted${"\u201D"}]
              Z --> end
        """.trimIndent()
        val repairedWin = MermaidRepair.repair(winPathAndAcc)
        assertContains(repairedWin, "accDescr{ Overview (v2); start & end }")
        assertContains(repairedWin, """W["C:\Users\"] --> X["Home"]; style n_end fill:#f9f""")
        assertContains(repairedWin, """X --> Y["12#quot; pipe"] --> Z["Quoted"]""")
        assertContains(repairedWin, """Z --> n_end["end"]""")
    }

    @Test
    fun handlesTrickyFlowchartBracketsOddQuotesReservedHyphensAndInlineEdges() {
        val source = """
            graph LR
              subgraph default
                start-node([1) Start job]) -. v1.2 .-> style-pass[12" pipe]
                style-pass -->|5" bolt| end-node[24" pipe]
              end
              subgraph Read, Write
                A [Step 1 (init)] -->|first (1)| B (1) Run "fast" job) -->|second (2)| C[Range [0, 1)]
                C --> D[(1) First (2)] --> E((a) + (b))
              end
        """.trimIndent()
        val repaired = MermaidRepair.repair(source)
        assertContains(repaired, """subgraph n_default["default"]""")
        assertContains(repaired, """start-node(["1) Start job"]) -. "v1.2" .-> n_style_pass["12#quot; pipe"]""")
        assertContains(repaired, """n_style_pass -->|"5#quot; bolt"| n_end_node["24#quot; pipe"]""")
        assertContains(repaired, """subgraph sub_1["Read, Write"]""")
        assertContains(repaired, """A["Step 1 (init)"] -->|"first (1)"| B("1) Run #quot;fast#quot; job") -->|"second (2)"| C["Range [0, 1)"]""")
        assertContains(repaired, """C --> D["(1) First (2)"] --> E("(a) + (b)")""")
    }

    // Envelope and curly quotes

    @Test
    fun stripsNestedFencesZeroWidthSpacesAndCurlyQuotes() {
        val wrapped = "\uFEFF```mermaid\nflowchart TD\n  A[\u201CKit\u2019s Service (v2)\u201D] --> B[\"Keep \u201Cinner\u201D\"]\n```"
        assertEquals("Flowchart", MermaidSyntax.diagramType(wrapped))
        val repaired = MermaidRepair.repair(wrapped)
        assertEquals("flowchart TD\n  A[\"Kit\u2019s Service (v2)\"] --> B[\"Keep \u201Cinner\u201D\"]", repaired)
    }

    private fun assertContains(text: String, expected: String) {
        assertTrue("Expected to find:\n$expected\nin:\n$text", text.contains(expected))
    }
}
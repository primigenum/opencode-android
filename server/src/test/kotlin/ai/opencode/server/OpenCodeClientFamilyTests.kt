package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.testing.ClientFamilyHTTPFixture
import ai.opencode.server.testing.ClientFamilyHTTPFixture.Response
import ai.opencode.server.testing.expectFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.time.Instant

class OpenCodeClientFamilyTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun overlapsActiveStatusAndBoundsThirtyChildRequests() = runTest {
        val children = (1..30).map { "child-$it" }
        val fixture = FamilyHTTPFixture(
            children = mapOf("root" to children),
            active = listOf("child-2", "unrelated"),
            held = (listOf("root", "active") + children).toSet(),
        )
        try {
            val load = async { OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root) }
            try {
                // Neither request may finish until both have started.
                fixture.waitForStarts(listOf("root", "active"))
                fixture.release(listOf("root"))
                for (start in 0 until 30 step 6) {
                    val batch = children.subList(start, start + 6)
                    fixture.waitForStarts(batch)
                    fixture.release(batch)
                }
                fixture.release(listOf("active"))

                val family = load.await()
                assertEquals(listOf("root") + children, family.sessions.map { it.id })
                assertEquals(setOf("child-2", "unrelated"), family.activeSessionIDs)
                assertEquals(33, fixture.requests.size) // root + 30 leaves + active status + unrelated's parent
                assertEquals(6, fixture.peakChildRequests)
                assertEquals(7, fixture.peakRequests) // six child lookups plus active status
                assertEquals(0, fixture.outstandingRequests)
            } finally {
                load.cancel()
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun discoversAllDepthsInStableBreadthFirstOrderDespiteCyclesAndDuplicateIDs() = runTest {
        val fixture = FamilyHTTPFixture(
            children = mapOf(
                "root" to listOf("a", "b", "a"),
                "a" to listOf("root", "shared", "a-leaf"),
                "b" to listOf("shared", "b-leaf"),
                "shared" to listOf("a"),
                "b-leaf" to listOf("deep"),
            ),
            held = setOf("a", "b"),
        )
        try {
            val load = async { OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root) }
            try {
                fixture.waitForStarts(listOf("a", "b"))
                fixture.release(listOf("b"))
                fixture.release(listOf("a"))
                val family = load.await()

                assertEquals(listOf("root", "a", "b", "shared", "a-leaf", "b-leaf", "deep"), family.sessions.map { it.id })
                assertEquals(fixture.root, family.sessions.first())
                val shared = family.sessions.first { it.id == "shared" }
                assertEquals("a/shared", shared.title) // first parent in traversal order wins
                assertEquals("a", shared.parentID)
                assertEquals(OpenCodeModelRef(id = "model", providerID = "provider"), shared.model)
                assertEquals("explore", shared.agent)
                assertEquals(Instant.ofEpochSecond(1), shared.updatedAt)
                val requests = fixture.requests
                assertEquals(8, requests.size)
                assertEquals(
                    setOf("root", "a", "b", "shared", "a-leaf", "b-leaf", "deep", "active"),
                    requests.map { FamilyHTTPFixture.key(it.url) }.toSet(),
                )
                for (request in requests.filter { FamilyHTTPFixture.key(it.url) != "active" }) {
                    assertEquals("GET", request.method)
                    assertEquals("desc", request.url.queryParameter("order"))
                    assertEquals("100", request.url.queryParameter("limit"))
                }
            } finally {
                load.cancel()
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun emptyFamilyRetainsRoot() = runTest {
        val fixture = FamilyHTTPFixture(children = emptyMap())
        try {
            val family = OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root)
            assertEquals(listOf(fixture.root), family.sessions)
            assertTrue(family.activeSessionIDs.isEmpty())
            assertEquals(2, fixture.requests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun retainsWholeResponseAtTraversalCapWithoutRequestingMoreChildren() = runTest {
        val children = (1..100).map { "child-$it" }
        val fixture = FamilyHTTPFixture(children = mapOf("root" to children))
        try {
            val family = OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root)
            assertEquals(listOf("root") + children, family.sessions.map { it.id })
            assertEquals(2, fixture.requests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun capStopsAtTheSameParentAndCancelsSpeculativeRequests() = runTest {
        val children = (1..98).map { "child-$it" }
        val fixture = FamilyHTTPFixture(
            children = mapOf("root" to children, "child-1" to listOf("grandchild-1", "grandchild-2")),
            held = children.take(6).toSet(),
            overrides = mapOf("child-2" to ClientFamilyHTTPFixture.Response(status = 503, body = "")),
        )
        try {
            val load = async { OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root) }
            try {
                fixture.waitForStarts(children.take(6))
                // This error arrives first but belongs beyond the serial traversal's cap.
                fixture.release(listOf("child-2"))
                fixture.release(listOf("child-1"))
                val family = load.await()

                assertEquals(listOf("root") + children + listOf("grandchild-1", "grandchild-2"), family.sessions.map { it.id })
                assertEquals(8, fixture.requests.size) // root + active + bounded speculation
                fixture.waitForIdle()
                assertEquals(0, fixture.outstandingRequests) // four held lookups were cancelled
            } finally {
                load.cancel()
            }
        } finally {
            fixture.close()
        }
    }

    /**
     * A root past 100 subagents, or a running grandchild under a parent the walk never
     * listed: the TUI counts them, so the family must include them.
     */
    @Test
    fun runningSessionsPastTheWalkJoinThroughTheirParents() = runTest {
        val children = (1..100).map { "child-$it" }
        val fixture = FamilyHTTPFixture(
            children = mapOf("root" to children),
            active = listOf("root", "late", "grandchild", "deep", "elsewhere"),
            overrides = mapOf(
                "/api/session/late" to FamilyHTTPFixture.session("late", parent = "root"),
                "/api/session/grandchild" to FamilyHTTPFixture.session("grandchild", parent = "child-7"),
                "/api/session/deep" to FamilyHTTPFixture.session("deep", parent = "mid"),
                "/api/session/mid" to FamilyHTTPFixture.session("mid", parent = "root"),
                "/api/session/elsewhere" to FamilyHTTPFixture.session("elsewhere", parent = "other-root"),
                "/api/session/other-root" to FamilyHTTPFixture.session("other-root", parent = null),
            ),
        )
        try {
            val family = OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root)

            // Ancestors before descendants, so every member's parent is known.
            assertEquals(listOf("root") + children + listOf("grandchild", "late", "mid", "deep"), family.sessions.map { it.id })
            assertEquals(listOf("child-7", "root", "root", "mid"), family.sessions.takeLast(4).map { it.parentID })
            assertEquals(setOf("root", "late", "grandchild", "deep", "elsewhere"), family.activeSessionIDs)
            val lookups = { fixture.requests.map { FamilyHTTPFixture.key(it.url) }.filter { it.startsWith("/api/session/") } }
            assertEquals(listOf("deep", "elsewhere", "grandchild", "late", "mid", "other-root").map { "/api/session/$it" }, lookups().sorted())

            // Parents are remembered: another family's session costs nothing next time.
            val again = OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root)
            assertEquals(family.sessions.map { it.id }.toSet(), again.sessions.map { it.id }.toSet())
            assertEquals(listOf("deep", "grandchild", "late", "mid").map { "/api/session/$it" }, lookups().drop(6).sorted())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aFailedAncestryLookupKeepsTheWalksFamily() = runTest {
        val fixture = FamilyHTTPFixture(
            children = mapOf("root" to listOf("a")),
            active = listOf("late"),
            overrides = mapOf("/api/session/late" to ClientFamilyHTTPFixture.Response(status = 503, body = "")),
        )
        try {
            val family = OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root)
            assertEquals(listOf("root", "a"), family.sessions.map { it.id })
            assertEquals(setOf("late"), family.activeSessionIDs)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun propagatesHTTPFailuresFromEveryRequiredEndpoint() = runTest {
        for (endpoint in listOf("root", "a", "active")) {
            val fixture = FamilyHTTPFixture(
                children = mapOf("root" to listOf("a")),
                overrides = mapOf(endpoint to ClientFamilyHTTPFixture.Response(status = 503, body = "")),
            )
            try {
                expectFailure(OpenCodeClientError.Kind.Http, statusCode = 503) {
                    OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root)
                }
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun malformedChildResponseFailsInsteadOfReturningAPartialFamily() = runTest {
        val fixture = FamilyHTTPFixture(
            children = mapOf("root" to listOf("a")),
            overrides = mapOf("a" to ClientFamilyHTTPFixture.Response(body = """{"data":[{"id":"broken"}]}""")),
        )
        try {
            expectFailure(
                OpenCodeClientError.Kind.ResponseContract,
                waitFailure = OpenCodeClientError.WaitFailure.ContractMismatch,
            ) {
                OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root)
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun requiredFailureCancelsUnfinishedSiblingAndActiveRequests() = runTest {
        val fixture = FamilyHTTPFixture(
            children = mapOf("root" to listOf("a", "b")),
            held = setOf("a", "b", "active"),
            overrides = mapOf("a" to ClientFamilyHTTPFixture.Response(status = 503, body = "")),
        )
        try {
            val load = async {
                try {
                    Result.success(OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root))
                } catch (error: OpenCodeClientError) {
                    Result.failure(error)
                }
            }
            try {
                fixture.waitForStarts(listOf("a", "b", "active"))
                fixture.release(listOf("a"))
                expectFailure(OpenCodeClientError.Kind.Http, statusCode = 503) { load.await().getOrThrow() }
                fixture.waitForIdle()
                assertEquals(0, fixture.outstandingRequests)
            } finally {
                load.cancel()
            }
        } finally {
            fixture.close()
        }
    }

    /** A cancelled Kotlin job throws `CancellationException`. */
    @Test
    fun callerCancellationCancelsHeldHTTPRequests() = runTest {
        val fixture = FamilyHTTPFixture(children = emptyMap(), held = setOf("root", "active"))
        try {
            val load = async { OpenCodeClient.liveValue.sessionFamily(fixture.server, fixture.root) }
            try {
                fixture.waitForStarts(listOf("root", "active"))
                load.cancel()
                try {
                    load.await()
                    fail("Expected the cancelled load to fail")
                } catch (_: CancellationException) {
                    // Expected.
                }
                fixture.waitForIdle()
                assertEquals(0, fixture.outstandingRequests)
            } finally {
                load.cancel()
            }
        } finally {
            fixture.close()
        }
    }

}

/**
 * Exercises the live client, including request construction and decoding. Every test has its
 * own host; this interceptor never answers other traffic. Held responses and request-start
 * signals provide ordering, not sleeps.
 */
internal class FamilyHTTPFixture(
    children: Map<String, List<String>>,
    active: List<String> = emptyList(),
    archived: Set<String> = emptySet(),
    held: Set<String> = emptySet(),
    overrides: Map<String, Response> = emptyMap(),
) : ClientFamilyHTTPFixture(hostPrefix = "family", held = held) {
    val root = OpenCodeSession(
        id = "root", serverTitle = "Root", projectID = "project", directory = "/fixture", updatedAt = Instant.parse("0001-01-01T00:00:00Z"),
    )

    private val responses: Map<String, Response>
    private val peakLock = Any()
    private var peakChildren = 0

    init {
        val responses = HashMap<String, Response>()
        for (id in (listOf("root") + children.keys + children.values.flatten()).toSet()) {
            val sessions = buildJsonArray {
                for (child in children[id] ?: emptyList()) {
                    add(buildJsonObject {
                        put("id", child)
                        put("title", "$id/$child")
                        put("projectID", "project")
                        put("parentID", id)
                        putJsonObject("location") { put("directory", "/fixture") }
                        putJsonObject("time") {
                            put("updated", 1_000)
                            if (child in archived) put("archived", 2_000)
                        }
                        putJsonObject("model") { put("id", "model"); put("providerID", "provider") }
                        put("agent", "explore")
                    })
                }
            }
            responses[id] = Response(body = JsonObject(mapOf("data" to sessions)).toString())
        }
        responses["active"] = Response(
            body = JsonObject(mapOf("data" to JsonObject(active.associateWith { JsonObject(mapOf("type" to JsonPrimitive("running"))) }))).toString(),
        )
        responses.putAll(overrides)
        this.responses = responses
    }

    val peakChildRequests: Int get() = synchronized(peakLock) { peakChildren }

    override fun requestKey(url: HttpUrl): String = FamilyHTTPFixture.key(url)

    override fun respond(request: Request): Response =
        responses[requestKey(request.url)] ?: Response(status = 404, body = "")

    override fun onStarted(request: Request, running: List<Request>) {
        synchronized(peakLock) {
            peakChildren = maxOf(peakChildren, running.count { FamilyHTTPFixture.key(it.url) != "active" })
        }
    }

    companion object {
        /** `GET /api/session/{id}`. */
        fun session(id: String, parent: String?): Response {
            val session = buildJsonObject {
                put("id", id)
                put("title", id)
                put("projectID", "project")
                putJsonObject("location") { put("directory", "/fixture") }
                putJsonObject("time") { put("updated", 1_000) }
                parent?.let { put("parentID", it) }
            }
            return Response(body = JsonObject(mapOf("data" to session)).toString())
        }

        fun key(url: HttpUrl): String {
            if (url.encodedPath == "/api/session/active") return "active"
            if (url.encodedPath != "/api/session") return url.encodedPath
            return url.queryParameter("parentID") ?: "missing-parent"
        }
    }
}

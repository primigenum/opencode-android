package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.testing.ClientFamilyHTTPFixture
import ai.opencode.server.testing.ClientFamilyHTTPFixture.Response
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

class OpenCodeClientDescendantsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val pageSize = 100

    @Test
    fun discoversNestedDescendantsInStableBreadthFirstOrder() = runTest {
        val fixture = DescendantsHTTPFixture(
            sessions = listOf(
                DescendantSession("root", parentID = "b"),
                DescendantSession("a", parentID = "root"),
                DescendantSession("b", parentID = "root"),
                DescendantSession("b", parentID = "root"),
                DescendantSession("shared", parentID = "a"),
                DescendantSession("a-leaf", parentID = "a"),
                DescendantSession("b-leaf", parentID = "b"),
                DescendantSession("deep", parentID = "b-leaf"),
            ),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", "project")

            assertEquals(listOf("a", "b", "shared", "a-leaf", "b-leaf", "deep"), descendants.sessions.map { it.id })
            assertFalse(descendants.truncated)
            assertFalse(descendants.sessions.any { it.id == "root" })
            assertEquals(listOf("project:project"), fixture.requests.map { DescendantsHTTPFixture.key(it.url) })
            val request = fixture.requests.single()
            assertEquals("GET", request.method)
            assertEquals("/api/session", request.url.encodedPath)
            assertEquals("project", request.url.queryParameter("project"))
            assertEquals("desc", request.url.queryParameter("order"))
            assertEquals("100", request.url.queryParameter("limit"))
            assertNull(request.url.queryParameter("archived"))
            assertTrue(fixture.requests.none { it.url.encodedPath == "/api/session/active" })
            val shared = descendants.sessions.first { it.id == "shared" }
            assertEquals("a", shared.parentID)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun discoversAllDescendantsWithoutTheOldThirtyTwoCap() = runTest {
        val children = (1..40).map { "child-$it" }
        val fixture = DescendantsHTTPFixture(
            sessions = listOf(DescendantSession("root")) + children.map { DescendantSession(it, parentID = "root") },
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", "project")

            assertEquals(children, descendants.sessions.map { it.id })
            assertFalse(descendants.truncated)
            assertEquals(1, fixture.requests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun paginatesProjectSessionsAcrossCursorPagesAndDiscoversGrandchildren() = runTest {
        val children = (1..230).map { "child-$it" }
        val grandchildren = listOf(
            DescendantSession("grand-1a", parentID = "child-1"),
            DescendantSession("grand-1b", parentID = "child-1"),
            DescendantSession("grand-200", parentID = "child-200"),
        )
        val fixture = DescendantsHTTPFixture(
            sessions = listOf(DescendantSession("root")) +
                children.map { DescendantSession(it, parentID = "root") } +
                grandchildren,
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", "project")

            assertEquals(
                children + listOf("grand-1a", "grand-1b", "grand-200"),
                descendants.sessions.map { it.id },
            )
            assertFalse(descendants.truncated)
            assertEquals(
                listOf("project:project", "cursor:project:$pageSize", "cursor:project:${2 * pageSize}"),
                fixture.requests.map { DescendantsHTTPFixture.key(it.url) },
            )
            val first = fixture.requests.first()
            assertEquals("project", first.url.queryParameter("project"))
            assertEquals("desc", first.url.queryParameter("order"))
            assertEquals("100", first.url.queryParameter("limit"))
            for (continuation in fixture.requests.drop(1)) {
                assertNull(continuation.url.queryParameter("project"))
                assertNull(continuation.url.queryParameter("parentID"))
                assertEquals("100", continuation.url.queryParameter("limit"))
            }
            assertTrue(fixture.requests.all { it.url.queryParameter("archived") == null })
            assertTrue(fixture.requests.none { it.url.encodedPath == "/api/session/active" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun startingFromAChildReturnsOnlyItsOwnDescendants() = runTest {
        val fixture = DescendantsHTTPFixture(
            sessions = listOf(
                DescendantSession("root"),
                DescendantSession("child", parentID = "root"),
                DescendantSession("sibling", parentID = "root"),
                DescendantSession("grandchild", parentID = "child"),
                DescendantSession("great", parentID = "grandchild"),
                DescendantSession("nephew", parentID = "sibling"),
                DescendantSession("other-root"),
                DescendantSession("other-child", parentID = "other-root"),
            ),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "child", "project")

            assertEquals(listOf("grandchild", "great"), descendants.sessions.map { it.id })
            assertFalse(descendants.truncated)
            val ids = descendants.sessions.map { it.id }
            assertFalse("root" in ids || "sibling" in ids || "nephew" in ids || "other-child" in ids)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun includesArchivedAndFinishedDescendantsWithoutProbingActiveStatus() = runTest {
        val fixture = DescendantsHTTPFixture(
            sessions = listOf(
                DescendantSession("root"),
                DescendantSession("finished", parentID = "root"),
                DescendantSession("archived", parentID = "root", archived = true),
            ),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", "project")

            assertEquals(listOf("finished", "archived"), descendants.sessions.map { it.id })
            assertTrue(descendants.sessions.first { it.id == "archived" }.isArchived)
            assertFalse(descendants.sessions.first { it.id == "finished" }.isArchived)
            assertFalse(descendants.truncated)
            assertTrue(fixture.requests.none { it.url.encodedPath == "/api/session/active" })
            assertTrue(fixture.requests.none { it.url.queryParameter("archived") != null })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun repeatedCursorStopsTheWalkKeepingEarlierPagesAndMarkingTruncated() = runTest {
        val children = (1..250).map { "child-$it" }
        val sessions = listOf(DescendantSession("root")) + children.map { DescendantSession(it, parentID = "root") }
        val repeatedPage = sessions.drop(pageSize).take(pageSize)
        val fixture = DescendantsHTTPFixture(
            sessions = sessions,
            overrides = mapOf(
                "cursor:project:$pageSize" to ClientFamilyHTTPFixture.Response(
                    body = descendantSessionsBody(repeatedPage, next = "project:$pageSize"),
                ),
            ),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", "project")

            assertEquals(children.take(199), descendants.sessions.map { it.id })
            assertTrue(descendants.truncated)
            assertEquals(
                listOf("project:project", "cursor:project:$pageSize"),
                fixture.requests.map { DescendantsHTTPFixture.key(it.url) },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aFailedOrMalformedLaterPageKeepsWhatWasDiscoveredAndMarksTruncated() = runTest {
        val children = (1..250).map { "child-$it" }
        val sessions = listOf(DescendantSession("root")) + children.map { DescendantSession(it, parentID = "root") }
        for (failure in listOf(
            ClientFamilyHTTPFixture.Response(status = 503, body = ""),
            ClientFamilyHTTPFixture.Response(body = """{"data":[{"id":"broken"}]}"""),
            ClientFamilyHTTPFixture.Response(body = """{"cursor":{"next":"project:$pageSize"}}"""),
        )) {
            val fixture = DescendantsHTTPFixture(
                sessions = sessions,
                overrides = mapOf("cursor:project:$pageSize" to failure),
            )
            try {
                val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", "project")

                assertEquals(children.take(99), descendants.sessions.map { it.id })
                assertTrue(descendants.truncated)
                assertEquals(
                    listOf("project:project", "cursor:project:$pageSize"),
                    fixture.requests.map { DescendantsHTTPFixture.key(it.url) },
                )
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun aFailedOrMalformedFirstPageReturnsNoDescendantsAndMarksTruncated() = runTest {
        for (failure in listOf(
            ClientFamilyHTTPFixture.Response(status = 503, body = ""),
            ClientFamilyHTTPFixture.Response(body = """{"data":[{"id":"broken"}]}"""),
        )) {
            val fixture = DescendantsHTTPFixture(
                sessions = listOf(DescendantSession("root"), DescendantSession("a", parentID = "root")),
                overrides = mapOf("project:project" to failure),
            )
            try {
                val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", "project")

                assertTrue(descendants.sessions.isEmpty())
                assertTrue(descendants.truncated)
                assertEquals(1, fixture.requests.size)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun fallsBackToPaginatedParentListingsWhenProjectIsMissing() = runTest {
        val sessions = listOf(
            DescendantSession("root"),
            DescendantSession("a", parentID = "root"),
            DescendantSession("b", parentID = "root"),
            DescendantSession("c", parentID = "root"),
            DescendantSession("a-child", parentID = "a"),
        )
        val fixture = DescendantsHTTPFixture(
            sessions = sessions,
            overrides = mapOf(
                "parent:root" to ClientFamilyHTTPFixture.Response(
                    body = descendantSessionsBody(listOf(sessions[1], sessions[2]), next = "parent:root:$pageSize"),
                ),
                "cursor:parent:root:$pageSize" to ClientFamilyHTTPFixture.Response(
                    body = descendantSessionsBody(listOf(sessions[3])),
                ),
            ),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", null)

            assertEquals(listOf("a", "b", "c", "a-child"), descendants.sessions.map { it.id })
            assertFalse(descendants.truncated)
            val first = fixture.requests.first()
            assertEquals("/api/session", first.url.encodedPath)
            assertEquals("root", first.url.queryParameter("parentID"))
            assertEquals("desc", first.url.queryParameter("order"))
            assertEquals("100", first.url.queryParameter("limit"))
            assertNull(first.url.queryParameter("project"))
            val second = fixture.requests[1]
            assertEquals("parent:root:$pageSize", second.url.queryParameter("cursor"))
            assertEquals("100", second.url.queryParameter("limit"))
            assertEquals(
                listOf("parent:root", "cursor:parent:root:$pageSize", "parent:a", "parent:b", "parent:c", "parent:a-child"),
                fixture.requests.map { DescendantsHTTPFixture.key(it.url) },
            )
            assertTrue(fixture.requests.all { it.url.queryParameter("archived") == null })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun callerCancellationPropagatesInsteadOfBeingSwallowed() = runTest {
        val fixture = DescendantsHTTPFixture(
            sessions = listOf(DescendantSession("root"), DescendantSession("a", parentID = "root")),
            held = setOf("project:project"),
        )
        try {
            val load = async { OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root", "project") }
            try {
                fixture.waitForStarts(listOf("project:project"))
                load.cancel()
                try {
                    load.await()
                    fail("Expected the cancelled load to fail")
                } catch (_: CancellationException) {
                    // Expected cooperation: the cancellation is propagated, never swallowed.
                }
                fixture.waitForIdle()
                assertEquals(0, fixture.outstandingRequests)
                assertEquals(1, fixture.requests.size)
            } finally {
                load.cancel()
            }
        } finally {
            fixture.close()
        }
    }
}

internal data class DescendantSession(
    val id: String,
    val parentID: String? = null,
    val archived: Boolean = false,
)

internal fun descendantSessionsBody(sessions: List<DescendantSession>, next: String? = null): String =
    buildJsonObject {
        put("data", buildJsonArray {
            for (spec in sessions) add(buildJsonObject {
                put("id", spec.id)
                put("title", spec.id)
                put("projectID", "project")
                spec.parentID?.let { put("parentID", it) }
                putJsonObject("location") { put("directory", "/fixture") }
                putJsonObject("time") {
                    put("updated", 1_000)
                    if (spec.archived) put("archived", 2_000)
                }
                putJsonObject("model") {
                    put("id", "model")
                    put("providerID", "provider")
                }
                put("agent", "explore")
            })
        })
        if (next != null) putJsonObject("cursor") { put("next", next) }
    }.toString()

/**
 * Exercises the session descendants client against a scripted `/api/session` listing: project or
 * parent listings, cursor pages, overrides and held responses. Every test has its own host; this
 * interceptor never answers other traffic.
 */
internal class DescendantsHTTPFixture(
    sessions: List<DescendantSession>,
    overrides: Map<String, Response> = emptyMap(),
    held: Set<String> = emptySet(),
) : ClientFamilyHTTPFixture(hostPrefix = "descendants", held = held) {
    private val sessions = sessions
    private val byParent: Map<String, List<DescendantSession>> =
        sessions.filter { it.parentID != null }.groupBy { it.parentID!! }
    private val overrides = overrides

    override fun requestKey(url: HttpUrl): String = DescendantsHTTPFixture.key(url)

    override fun respond(request: Request): Response =
        overrides[requestKey(request.url)] ?: defaultResponse(request)

    private fun defaultResponse(request: Request): Response {
        val url = request.url
        if (url.encodedPath != "/api/session") return Response(status = 404, body = "")
        val limit = url.queryParameter("limit")?.toIntOrNull()?.takeIf { it > 0 } ?: 100
        val cursor = url.queryParameter("cursor")
        if (cursor != null) {
            val split = cursor.lastIndexOf(':')
            if (split <= 0) return Response(status = 400, body = "")
            val prefix = cursor.substring(0, split + 1)
            val offset = cursor.substring(split + 1).toIntOrNull() ?: return Response(status = 400, body = "")
            val rows = when {
                prefix == "project:" -> sessions
                prefix.startsWith("parent:") -> {
                    val parentID = prefix.removePrefix("parent:").removeSuffix(":")
                    byParent[parentID].orEmpty()
                }
                else -> return Response(status = 400, body = "")
            }
            return page(rows, offset, limit, prefix)
        }
        val project = url.queryParameter("project")
        if (project != null) return page(sessions, 0, limit, "project:")
        val parent = url.queryParameter("parentID") ?: return Response(status = 404, body = "")
        return page(byParent[parent].orEmpty(), 0, limit, "parent:$parent:")
    }

    private fun page(rows: List<DescendantSession>, offset: Int, limit: Int, prefix: String): Response {
        val slice = rows.drop(offset).take(limit)
        val nextOffset = offset + slice.size
        val next = if (slice.isNotEmpty() && nextOffset < rows.size) "$prefix$nextOffset" else null
        return Response(body = descendantSessionsBody(slice, next))
    }

    companion object {
        fun key(url: HttpUrl): String {
            if (url.encodedPath != "/api/session") return url.encodedPath
            url.queryParameter("cursor")?.let { return "cursor:$it" }
            url.queryParameter("project")?.let { return "project:$it" }
            url.queryParameter("parentID")?.let { return "parent:$it" }
            return "session"
        }
    }
}

package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.live.SESSION_DESCENDANT_CONCURRENCY
import ai.opencode.server.live.SESSION_DESCENDANT_LIMIT
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class OpenCodeClientDescendantsTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun discoversNestedDescendantsInStableBreadthFirstOrder() = runTest {
        val fixture = FamilyHTTPFixture(
            children = mapOf(
                "root" to listOf("a", "b", "a"),
                "a" to listOf("root", "shared", "a-leaf"),
                "b" to listOf("shared", "b-leaf"),
                "shared" to listOf("a"),
                "b-leaf" to listOf("deep"),
            ),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, fixture.root.id)

            assertEquals(listOf("a", "b", "shared", "a-leaf", "b-leaf", "deep"), descendants.sessions.map { it.id })
            assertFalse(descendants.truncated)
            assertFalse(descendants.sessions.any { it.id == fixture.root.id })
            val requests = fixture.requests
            assertTrue(requests.none { FamilyHTTPFixture.key(it.url) == "active" })
            for (request in requests) {
                assertEquals("GET", request.method)
                assertEquals("desc", request.url.queryParameter("order"))
                assertEquals("100", request.url.queryParameter("limit"))
            }
            assertEquals(
                setOf("root", "a", "b", "shared", "a-leaf", "b-leaf", "deep"),
                requests.map { FamilyHTTPFixture.key(it.url) }.toSet(),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun startingFromAChildReturnsOnlyItsOwnDescendants() = runTest {
        val fixture = FamilyHTTPFixture(
            children = mapOf(
                "parent" to listOf("child"),
                "child" to listOf("grandchild"),
                "grandchild" to emptyList(),
                "sibling" to listOf("nephew"),
                "nephew" to emptyList(),
            ),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "child")

            assertEquals(listOf("grandchild"), descendants.sessions.map { it.id })
            assertFalse(descendants.truncated)
            val keys = fixture.requests.map { FamilyHTTPFixture.key(it.url) }.toSet()
            assertEquals(setOf("child", "grandchild"), keys)
            assertFalse("parent" in keys)
            assertFalse("sibling" in keys)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun includesArchivedAndFinishedDescendantsWithoutProbingActiveStatus() = runTest {
        val fixture = FamilyHTTPFixture(
            children = mapOf("root" to listOf("finished", "archived")),
            archived = setOf("archived"),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root")

            assertEquals(listOf("finished", "archived"), descendants.sessions.map { it.id })
            assertTrue(descendants.sessions.first { it.id == "archived" }.isArchived)
            assertFalse(descendants.sessions.first { it.id == "finished" }.isArchived)
            assertTrue(fixture.requests.none { FamilyHTTPFixture.key(it.url) == "active" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun capsAtThirtyTwoDescendantsKeepingNewestAndMarkingTruncated() = runTest {
        val children = (1..40).map { "child-$it" }
        val fixture = FamilyHTTPFixture(children = mapOf("root" to children))
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root")

            assertEquals(SESSION_DESCENDANT_LIMIT, descendants.sessions.size)
            assertEquals(32, descendants.sessions.size)
            assertEquals(children.take(32), descendants.sessions.map { it.id })
            assertTrue(descendants.truncated)
            assertEquals(1, fixture.requests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun capCountsGrandchildrenAndStopsWithoutRequestingMoreParents() = runTest {
        val children = (1..30).map { "child-$it" }
        val fixture = FamilyHTTPFixture(
            children = mapOf(
                "root" to children,
                "child-1" to listOf("grand-1", "grand-2", "grand-3"),
            ),
        )
        try {
            val descendants = OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root")

            assertEquals(SESSION_DESCENDANT_LIMIT, descendants.sessions.size)
            assertEquals(children + listOf("grand-1", "grand-2"), descendants.sessions.map { it.id })
            assertTrue(descendants.truncated)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun boundsChildListRequestsToSixAtATime() = runTest {
        val children = (1..12).map { "child-$it" }
        val fixture = FamilyHTTPFixture(
            children = mapOf("root" to children),
            held = children.toSet(),
        )
        try {
            val load = async { OpenCodeClient.liveValue.sessionDescendants(fixture.server, "root") }
            try {
                fixture.waitForStarts(children.take(SESSION_DESCENDANT_CONCURRENCY))
                fixture.release(children.take(SESSION_DESCENDANT_CONCURRENCY))
                fixture.waitForStarts(children.drop(SESSION_DESCENDANT_CONCURRENCY))
                fixture.release(children.drop(SESSION_DESCENDANT_CONCURRENCY))

                val descendants = load.await()
                assertEquals(children, descendants.sessions.map { it.id })
                assertEquals(SESSION_DESCENDANT_CONCURRENCY, fixture.peakChildRequests)
                assertEquals(13, fixture.requests.size)
                assertEquals(0, fixture.outstandingRequests)
            } finally {
                load.cancel()
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun propagatesFailureAndMalformedResponses() = runTest {
        for (override in listOf(
            FamilyHTTPFixture.Response(status = 503, body = ""),
            FamilyHTTPFixture.Response(body = """{"data":[{"id":"broken"}]}"""),
        )) {
            // A failed root listing yields no descendants and marks the walk truncated.
            val rootFailure = FamilyHTTPFixture(
                children = mapOf("root" to listOf("a")),
                overrides = mapOf("root" to override),
            )
            try {
                val descendants = OpenCodeClient.liveValue.sessionDescendants(rootFailure.server, "root")
                assertTrue(descendants.sessions.isEmpty())
                assertTrue(descendants.truncated)
            } finally {
                rootFailure.close()
            }
            // A failed branch is skipped without hiding its healthy siblings, in BFS order.
            val branchFailure = FamilyHTTPFixture(
                children = mapOf(
                    "root" to listOf("a", "failed", "b"),
                    "a" to listOf("a-child"),
                    "b" to listOf("b-child"),
                ),
                overrides = mapOf("failed" to override),
            )
            try {
                val descendants = OpenCodeClient.liveValue.sessionDescendants(branchFailure.server, "root")
                assertEquals(
                    listOf("a", "failed", "b", "a-child", "b-child"),
                    descendants.sessions.map { it.id },
                )
                assertTrue(descendants.truncated)
                assertTrue(branchFailure.requests.any { FamilyHTTPFixture.key(it.url) == "failed" })
                assertTrue(branchFailure.requests.any { FamilyHTTPFixture.key(it.url) == "a-child" })
                assertTrue(branchFailure.requests.any { FamilyHTTPFixture.key(it.url) == "b-child" })
            } finally {
                branchFailure.close()
            }
        }
    }
}

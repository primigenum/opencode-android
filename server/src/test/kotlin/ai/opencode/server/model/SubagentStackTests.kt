package ai.opencode.server.model

import ai.opencode.core.testing.TestIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

class SubagentStackTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun session(id: String, parent: String? = null) = OpenCodeSession(
        id = id, serverTitle = id, projectID = "project", directory = "/project",
        updatedAt = Instant.ofEpochSecond(10), parentID = parent,
    )

    private val root get() = session("root")
    private val child get() = session("child", parent = "root")
    private val grandchild get() = session("grandchild", parent = "child")

    @Test
    fun descendantsFollowTheFamilyTree() {
        val family = listOf(root, child, grandchild, session("sibling", parent = "root"))
        assertEquals(listOf("grandchild"), SessionActivity.descendants("child", family).map { it.id })
        assertEquals(listOf("child", "grandchild", "sibling"), SessionActivity.descendants("root", family).map { it.id })
        assertTrue(SessionActivity.descendants("grandchild", family).isEmpty())
    }

    @Test
    fun ancestorsIncludeEveryChainOnce() {
        val parents = mapOf("child" to "root", "grandchild" to "child", "sibling" to "root")
        assertTrue(SessionActivity.ancestors(emptySet(), parents).isEmpty())
        assertEquals(setOf("grandchild", "child", "root"), SessionActivity.ancestors(setOf("grandchild"), parents))
        assertEquals(setOf("grandchild", "child", "sibling", "root"), SessionActivity.ancestors(setOf("grandchild", "child", "sibling"), parents))
    }

    @Test
    fun ancestorsStopAtCycles() {
        assertEquals(setOf("a"), SessionActivity.ancestors(setOf("a"), mapOf("a" to "a")))
        val parents = mapOf("leaf" to "a", "a" to "b", "b" to "c", "c" to "a")
        assertEquals(setOf("leaf", "a", "b", "c"), SessionActivity.ancestors(setOf("leaf"), parents))
        assertEquals(setOf("leaf", "a", "b", "c"), SessionActivity.ancestors(setOf("leaf", "b"), parents))
    }

    @Test
    fun hasAncestorFollowsTheChainUp() {
        val parents = mapOf("child" to "root", "grandchild" to "child")
        assertTrue(SessionActivity.hasAncestor("grandchild", "child", parents))
        assertTrue(SessionActivity.hasAncestor("grandchild", "root", parents))
        assertFalse(SessionActivity.hasAncestor("child", "grandchild", parents))
        assertFalse(SessionActivity.hasAncestor("root", "root", parents))
        assertFalse(SessionActivity.hasAncestor("child", "root", emptyMap()))
    }

    @Test
    fun hasAncestorStopsAtCycles() {
        assertFalse(SessionActivity.hasAncestor("a", "a", mapOf("a" to "a")))
        val parents = mapOf("leaf" to "a", "a" to "b", "b" to "a")
        assertTrue(SessionActivity.hasAncestor("leaf", "b", parents))
        assertFalse(SessionActivity.hasAncestor("leaf", "other", parents))
        assertFalse(SessionActivity.hasAncestor("a", "leaf", parents))
    }
}

package ai.opencode.server.model

import ai.opencode.core.testing.TestIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ServerCapabilitiesTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun parsesVersionsAndIgnoresSuffixes() {
        assertEquals(ServerVersion(1), ServerVersion.parse("1"))
        assertEquals(ServerVersion(2, 0), ServerVersion.parse("v2"))
        assertEquals(ServerVersion(2, 1), ServerVersion.parse("2.1.0"))
        assertEquals(ServerVersion(2, 1), ServerVersion.parse("v2.1.0"))
        assertEquals(ServerVersion(2, 1, 0), ServerVersion.parse("2.1.0-beta.1"))
        assertEquals(ServerVersion(1, 0), ServerVersion.parse("1.0.x"))
        assertEquals(ServerVersion(1, 18, 32), ServerVersion.parse("1.18.32"))
        assertTrue(ServerVersion.parse("2.1.0")!!.atLeast(ServerVersion(2, 0, 18)))
        assertFalse(ServerVersion.parse("2.0.18")!!.atLeast(ServerVersion(2, 1, 0)))
    }

    @Test
    fun rejectsUnversionedNames() {
        for (raw in listOf(null, "", "test-current", "launcher v2.4.0")) {
            assertNull("raw=$raw", ServerVersion.parse(raw))
        }
    }

    @Test
    fun v1SupportsMcpToolsAndSubagentForkButNotBackgroundWaitOrArchive() {
        val capabilities = ServerCapabilities.forVersion("1.18.32")
        assertEquals(ServerLine.V1, capabilities.line)
        assertTrue(capabilities.isKnown)
        assertTrue(capabilities.mcpTools)
        assertTrue(capabilities.subagentFork)
        assertTrue(capabilities.liveOnlyApprovals)
        assertFalse(capabilities.backgroundWait)
        assertFalse(capabilities.sessionArchive)
        for (capability in listOf(ServerCapability.McpTools, ServerCapability.SubagentFork, ServerCapability.LiveOnlyApprovals)) {
            assertTrue(capability.name, capabilities.supports(capability))
        }
        for (capability in listOf(ServerCapability.BackgroundWait, ServerCapability.SessionArchive)) {
            assertFalse(capability.name, capabilities.supports(capability))
        }
    }

    @Test
    fun v21SupportsBackgroundWaitAndArchiveOnly() {
        val capabilities = ServerCapabilities.forVersion("2.1.0")
        assertEquals(ServerLine.V2, capabilities.line)
        assertTrue(capabilities.isKnown)
        assertFalse(capabilities.mcpTools)
        assertFalse(capabilities.subagentFork)
        assertTrue(capabilities.liveOnlyApprovals)
        assertTrue(capabilities.backgroundWait)
        assertTrue(capabilities.sessionArchive)
        assertTrue(capabilities.supports(ServerCapability.LiveOnlyApprovals))
        assertTrue(capabilities.supports(ServerCapability.BackgroundWait))
        assertTrue(capabilities.supports(ServerCapability.SessionArchive))
        assertFalse(capabilities.supports(ServerCapability.McpTools))
        assertFalse(capabilities.supports(ServerCapability.SubagentFork))
    }

    @Test
    fun v20HasNoArchive() {
        val capabilities = ServerCapabilities.forVersion("2.0.18")
        assertEquals(ServerLine.V2, capabilities.line)
        assertTrue(capabilities.backgroundWait)
        assertFalse(capabilities.sessionArchive)
        assertFalse(capabilities.supports(ServerCapability.SessionArchive))
    }

    @Test
    fun unknownPromisesNoCapabilities() {
        val capabilities = ServerCapabilities.forVersion("test-current")
        assertEquals(ServerCapabilities.unknown, capabilities)
        assertFalse(capabilities.isKnown)
        assertNull(capabilities.version)
        assertFalse(capabilities.supports(ServerCapability.McpTools))
        assertFalse(capabilities.supports(ServerCapability.SubagentFork))
        assertFalse(capabilities.supports(ServerCapability.BackgroundWait))
        assertFalse(capabilities.supports(ServerCapability.SessionArchive))
        assertTrue(capabilities.supports(ServerCapability.LiveOnlyApprovals))
        assertTrue(ServerCapabilities.forVersion("2.1.0").isKnown)
        assertTrue(ServerCapabilities.forVersion("1.18.32").isKnown)
    }

    @Test
    fun futureMajorStaysUnknownAndPromisesNothing() {
        val capabilities = ServerCapabilities.forVersion("3.0.0")
        assertFalse(capabilities.isKnown)
        assertNull(capabilities.line)
        assertEquals(ServerVersion(3), capabilities.version)
        for (capability in listOf(
            ServerCapability.McpTools,
            ServerCapability.SubagentFork,
            ServerCapability.BackgroundWait,
            ServerCapability.SessionArchive,
        )) {
            assertFalse(capability.name, capabilities.supports(capability))
        }
        assertTrue(capabilities.supports(ServerCapability.LiveOnlyApprovals))
    }
}

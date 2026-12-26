package ai.opencode.server.model

/** The OpenCode server version line this client talks to. */
enum class ServerLine { V1, V2 }

/** A server version like `2.1.0`; malformed or absent text parses as null. */
data class ServerVersion(val major: Int, val minor: Int = 0, val patch: Int = 0) : Comparable<ServerVersion> {
    override fun compareTo(other: ServerVersion): Int =
        compareValuesBy(this, other, ServerVersion::major, ServerVersion::minor, ServerVersion::patch)

    fun atLeast(other: ServerVersion): Boolean = this >= other

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val pattern = Regex("""^[vV]?(\d+)(?:\.(\d+))?(?:\.(\d+))?""")

        /** Parses the leading numeric version; `v2.1.0-beta.1` is `2.1.0` and `1.0.x` is `1.0.0`. */
        fun parse(raw: String?): ServerVersion? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            val match = pattern.find(text) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            val patch = match.groupValues[3].toIntOrNull() ?: 0
            return ServerVersion(major, minor, patch)
        }
    }
}

/** The capability flags from T3's OpenCode capability table, plus session archiving. */
enum class ServerCapability {
    /** T3's adapter injects MCP tools into a thread with `mcp.add` only on the V1 line; OpenCode 2.x still has MCP servers and the MCP API, so UI must not hide MCP actions for this flag. */
    McpTools,

    /** A session started from a subagent thread can be forked back to a root session. */
    SubagentFork,

    /** Native approval callbacks only arrive while the session stream is connected. */
    LiveOnlyApprovals,

    /** The server marks background work it resumes from, so the session holds as working. */
    BackgroundWait,

    /** Session archiving (`PATCH {archived}` and its read-back) exists from 2.1.0. */
    SessionArchive,
}

/**
 * What an OpenCode server version supports: 1.x and 2.x differ in MCP tool injection, subagent
 * forking, background waiting and archiving. Unknown versions promise nothing on the UI side
 * (conservative policy); legacy requests that already tolerate older servers, like session
 * archiving, decide their fallback explicitly instead of going through this table.
 */
data class ServerCapabilities(
    val version: ServerVersion?,
    val line: ServerLine?,
    val mcpTools: Boolean,
    val subagentFork: Boolean,
    val liveOnlyApprovals: Boolean,
    val backgroundWait: Boolean,
    val sessionArchive: Boolean,
) {
    val isKnown: Boolean get() = line != null

    fun supports(capability: ServerCapability): Boolean = when (capability) {
        ServerCapability.McpTools -> mcpTools
        ServerCapability.SubagentFork -> subagentFork
        ServerCapability.LiveOnlyApprovals -> liveOnlyApprovals
        ServerCapability.BackgroundWait -> backgroundWait
        ServerCapability.SessionArchive -> sessionArchive
    }

    companion object {
        private val archiveVersion = ServerVersion(major = 2, minor = 1, patch = 0)

        val unknown = ServerCapabilities(
            version = null,
            line = null,
            mcpTools = false,
            subagentFork = false,
            liveOnlyApprovals = true,
            backgroundWait = false,
            sessionArchive = false,
        )

        fun forVersion(raw: String?): ServerCapabilities = forVersion(ServerVersion.parse(raw))

        fun forVersion(version: ServerVersion?): ServerCapabilities = when {
            version == null -> unknown
            // Only 1.x and 2.x are modelled; a newer line stays conservative until the table learns it.
            version.major == 2 -> ServerCapabilities(
                version = version,
                line = ServerLine.V2,
                mcpTools = false,
                subagentFork = false,
                liveOnlyApprovals = true,
                backgroundWait = true,
                sessionArchive = version.atLeast(archiveVersion),
            )
            version.major == 1 -> ServerCapabilities(
                version = version,
                line = ServerLine.V1,
                mcpTools = true,
                subagentFork = true,
                liveOnlyApprovals = true,
                backgroundWait = false,
                sessionArchive = false,
            )
            else -> unknown.copy(version = version)
        }
    }
}

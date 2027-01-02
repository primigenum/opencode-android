package ai.opencode.server.model

import ai.opencode.core.sharing.InstantSerializer
import ai.opencode.core.strings.localized
import ai.opencode.server.R
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.time.Instant

@Serializable
data class OpenCodeToolCall(
    val callID: String,
    val messageID: String? = null,
    val name: String,
    val status: Status,
    val input: OpenCodeJSONValue,
    val output: List<String>,
    val error: String? = null,
    /** The error's `type`, such as `permission.rejected`. */
    val errorType: String? = null,
    val metadata: Map<String, OpenCodeJSONValue>,
    val images: List<OpenCodeImageAttachment>? = null,
    /** When the tool began running (`time.ran`, else `time.created`). REST windows only. */
    @Serializable(with = InstantSerializer::class) val startedAt: Instant? = null,
    /** When it settled (`time.completed`), from REST windows only. */
    @Serializable(with = InstantSerializer::class) val completedAt: Instant? = null,
    /** Blob-backed movies are separate from the image mosaic. */
    val videos: List<OpenCodeTranscriptFile>? = null,
) {
    @Serializable
    enum class Status(val rawValue: String) {
        @SerialName("streaming") Streaming("streaming"),
        @SerialName("running") Running("running"),
        @SerialName("completed") Completed("completed"),
        @SerialName("error") Error("error");

        companion object {
            fun tool(value: String?): Status = entries.firstOrNull { it.rawValue == value } ?: Completed

            fun shell(value: String?, exit: Int?): Status = when {
                value == "running" -> Running
                value == "exited" && (exit == null || exit == 0) -> Completed
                else -> Error
            }
        }
    }

    val imageAttachments: List<OpenCodeImageAttachment> get() = images ?: emptyList()

    /** A call of a tool with an MCP App: where its view is, and the input and result the view draws. */
    data class McpApp(val server: String, val resourceUri: String, val input: OpenCodeJSONValue, val result: OpenCodeJSONValue)

    /**
     * The call's MCP Apps by row: its own (`metadata.mcpApp`), or those of the tools a Code Mode
     * script called (`metadata.toolCalls`).
     */
    val mcpApps: Map<Int, McpApp>
        get() {
            val apps = mutableMapOf<Int, McpApp>()
            if (name != "execute") {
                mcpApp(metadata, input)?.let { apps[0] = it }
                return apps
            }
            val rows = (metadata["toolCalls"] as? OpenCodeJSONValue.Array)?.values ?: return apps
            for ((index, row) in rows.withIndex()) {
                val input = row.obj?.get("input") ?: OpenCodeJSONValue.Object(emptyMap())
                mcpApp(row.obj?.get("metadata")?.obj, input)?.let { apps[index] = it }
            }
            return apps
        }

    private fun mcpApp(metadata: Map<String, OpenCodeJSONValue>?, input: OpenCodeJSONValue): McpApp? {
        val app = metadata?.get("mcpApp")?.obj ?: return null
        val server = app["server"]?.string ?: return null
        val resourceUri = app["resourceUri"]?.string ?: return null
        val result = mutableMapOf("content" to (app["content"] ?: return null))
        app["structuredContent"]?.let { result["structuredContent"] = it }
        app["meta"]?.let { result["_meta"] = it }
        return McpApp(server, resourceUri, input, OpenCodeJSONValue.Object(result))
    }

    val isShell: Boolean get() = name == "shell" || name == "bash"

    val isEdit: Boolean get() = name == "edit" || name == "write" || name == "patch" || name == "apply_patch"

    /** The row title shared with the Used N summary: "Shell", "Read", "Web fetch". */
    val displayName: String get() = displayName(name)

    private fun inputString(key: String): String? = input.obj?.get(key)?.string?.trimmedWhitespace()?.nonEmpty

    /** The path a read, write, or edit touched (`path`, `filePath`, `file_path`). */
    val inputPath: String? get() = listOf("path", "filePath", "file_path").firstNotNullOfOrNull(::inputString)

    /** The file a read, write, or edit touched, when its name is one the viewer can open (folders and globs are not). */
    val fileReference: AgentFileReference?
        get() {
            if (isShell) return null
            val path = inputPath ?: return null
            if (path.contains("*")) return null
            return AgentFileReference.withLocation(path)?.takeIf { it.hasViewableName }
        }

    /** A file the call changed, with its unified diff when the server kept one. */
    data class FileChange(val path: String, val patch: String?)

    /** The files the call changed (`metadata.files`): an edit's own, or everything a Code Mode script changed. */
    val fileChanges: List<FileChange>
        get() {
            val files = (metadata["files"] as? OpenCodeJSONValue.Array)?.values ?: return emptyList()
            return files.mapNotNull { value ->
                val path = value.obj?.get("file")?.string ?: return@mapNotNull null
                FileChange(path, value.obj?.get("patch")?.string?.nonEmpty)
            }
        }

    /** The row's one-line detail: the command, file name, pattern, URL, or query. */
    val subtitle: String?
        get() {
            if (isShell) return inputString("command")?.let(::shellSubtitle)
            if (name == "execute") {
                inputString("code")?.let { code ->
                    val tools = calledTools(code)
                    return if (tools.isEmpty()) code.firstCodeLine else tools.joinToString(", ")
                }
            }
            if (name == "glob" || name == "grep" || name == "search") {
                val pattern = inputString("pattern")?.firstLine ?: inputString("query")?.firstLine
                val folder = inputPath?.trimEnd('/')?.substringAfterLast('/')?.ifEmpty { inputPath }
                if (pattern != null && folder != null) return "$pattern · $folder"
                if (pattern != null) return pattern
            }
            inputPath?.let { path -> return path.trimEnd('/').substringAfterLast('/').ifEmpty { path } }
            return listOf("pattern", "url", "query", "description", "name").firstNotNullOfOrNull(::inputString)?.firstLine
        }

    /** Readable arguments for the expanded row: scalars as text, anything structured as compact JSON. */
    val arguments: List<Pair<String, String>>
        get() {
            val values = input.obj ?: run {
                val raw = (input as? OpenCodeJSONValue.Str)?.value
                return if (!raw.isNullOrEmpty()) listOf("input" to raw) else emptyList()
            }
            return values.keys.sorted().mapNotNull { key ->
                if (isShell && (key == "command" || key == "description")) return@mapNotNull null
                when (val value = values[key] ?: return@mapNotNull null) {
                    OpenCodeJSONValue.Null -> null
                    is OpenCodeJSONValue.Str -> key to value.value
                    is OpenCodeJSONValue.Bool -> key to if (value.value) "true" else "false"
                    is OpenCodeJSONValue.Number -> key to formatPlainNumber(value.value)
                    is OpenCodeJSONValue.Array, is OpenCodeJSONValue.Object -> key to value.compactText
                }
            }
        }

    /** The question tool remains in transcript history after it is answered. */
    val questions: List<OpenCodeQuestion>?
        get() {
            if (name != "question") return null
            val values = (input.obj?.get("questions") as? OpenCodeJSONValue.Array)?.values ?: return null
            return values.mapNotNull(OpenCodeQuestion::fromToolInput).ifEmpty { null }
        }

    /** The question tool's answers, one list per question (`metadata.answers`). */
    val questionAnswers: List<List<String>>
        get() {
            val values = (metadata["answers"] as? OpenCodeJSONValue.Array)?.values ?: return emptyList()
            return values.map { value -> (value as? OpenCodeJSONValue.Array)?.values?.mapNotNull { it.string } ?: emptyList() }
        }

    /** The person said no: a denied permission or a dismissed question. */
    enum class Decline { Denied, Dismissed }

    val decline: Decline?
        get() {
            if (status != Status.Error) return null
            if (name == "question") return Decline.Dismissed
            if (errorType == "permission.rejected" || error == DECLINED_MESSAGE) return Decline.Denied
            return null
        }

    /** What the person said when they denied or dismissed with a reason. */
    val declineReason: String?
        get() {
            if (decline == null) return null
            val error = error?.trimmedWhitespace()?.nonEmpty ?: return null
            if (error == DECLINED_MESSAGE || error == "The user dismissed this question") return null
            return error
        }

    companion object {
        const val DECLINED_MESSAGE = "The user declined this tool call"

        private val CD_PREFIX = Regex("""^cd\s+(?:"[^"]+"|'[^']+'|\S+)\s*(?:&&|;)\s*""")

        private val HOME_PATH = Regex("""(?<![\w.-])/(?:home|Users)/[^\s/"']+/((?:[^\s/"']+/)+[^\s/"']+)""")

        /**
         * A readable shell line: the first useful line without a leading `cd <dir> &&`, with long
         * home paths shortened to their last two segments. The expanded body keeps the full command.
         */
        internal fun shellSubtitle(command: String): String {
            val line = command.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return command.firstLine
            var cleaned = line
            var prefix = CD_PREFIX.find(cleaned)
            while (prefix != null) {
                cleaned = cleaned.removeRange(prefix.range).trimStart()
                prefix = CD_PREFIX.find(cleaned)
            }
            return compactHomePaths(if (cleaned.isEmpty()) line else cleaned)
        }

        private fun compactHomePaths(command: String): String = HOME_PATH.replace(command) { match ->
            val segments = match.groupValues[1].split('/').filter { it.isNotEmpty() }
            if (segments.size < 3) match.value else segments.takeLast(2).joinToString("/")
        }

        fun displayName(name: String): String {
            if (name == "bash") return localized(R.string.server_tool_shell)
            val bare = if (name.startsWith("opencode_") && name.length > 9) name.drop(9) else name
            val words = bare.replace("_", " ").replace("-", " ")
            return words.take(1).uppercase() + words.drop(1)
        }

        private val CALLED_TOOLS = Regex(
            "\\btools(?:\\.([A-Za-z_][\\w]*)|\\[\\s*[\"']([^\"']+)[\"']\\s*\\])(?:\\.([A-Za-z_][\\w]*)|\\[\\s*[\"']([^\"']+)[\"']\\s*\\])?\\s*\\(",
        )

        /** The tools a Code Mode script calls, in order: `slack.search` for `tools.slack.search(`. */
        fun calledTools(code: String): List<String> {
            val seen = mutableListOf<String>()
            for (match in CALLED_TOOLS.findAll(code)) {
                val namespace = match.groups[1]?.value ?: match.groups[2]?.value ?: continue
                val member = match.groups[3]?.value ?: match.groups[4]?.value
                val name = listOfNotNull(namespace, member).joinToString(".")
                if (name !in seen) seen += name
            }
            return seen
        }
    }
}

object OpenCodeToolBounds {
    const val TEXT_LIMIT = 20_000
    /** UTF-8 bytes kept across all of a call's output chunks. */
    private const val TOTAL_OUTPUT_LIMIT = 20_000
    private const val MAX_OUTPUT_CHUNKS = 32
    /** UTF-8 bytes kept across a call's metadata keys and values. */
    private const val METADATA_BYTE_LIMIT = 32_768
    /** Nested arrays and objects kept inside metadata. */
    private const val METADATA_DEPTH_LIMIT = 4
    private const val COLLECTION_LIMIT = 100
    private const val TRUNCATED = "… output truncated"

    // An MCP App's view draws its call's whole result. A Code Mode script's rows are drawn from its
    // `toolCalls`, which keep the per-value bounds and their MCP Apps whole.
    private const val MCP_APP = "mcpApp"
    private const val TOOL_CALLS = "toolCalls"

    /** Small keys the UI reads, kept whole outside the shared budget so a large value can't push them out. */
    private val ESSENTIAL_KEYS = setOf("shellID", "sessionID", "jobID", "title", "name", "exit", "status")

    // A diff or command output can contain multibyte text. Stop at the last complete code point that fits.
    private fun boundedText(text: String, limit: Int): String {
        if (text.length <= limit && utf8Length(text) <= limit) return text
        val input = CharBuffer.wrap(text)
        Charsets.UTF_8.newEncoder().encode(input, ByteBuffer.allocate(limit), true)
        return text.substring(0, input.position()) + "\n$TRUNCATED"
    }

    fun output(texts: List<String>): List<String> {
        var remaining = TOTAL_OUTPUT_LIMIT
        val result = mutableListOf<String>()
        for ((index, text) in texts.withIndex()) {
            if (index >= MAX_OUTPUT_CHUNKS || remaining <= 0) {
                if (!result.last().endsWith(TRUNCATED)) result += TRUNCATED
                break
            }
            val bounded = boundedText(text, remaining)
            result += bounded
            remaining = if (bounded == text) remaining - utf8Length(text) else 0
        }
        return result
    }

    fun metadata(metadata: Map<String, OpenCodeJSONValue>): Map<String, OpenCodeJSONValue> {
        var needsBounding = metadata.size > COLLECTION_LIMIT
        val check = Budget(METADATA_BYTE_LIMIT)
        for ((key, value) in metadata) {
            if (needsBounding) break
            if (key == MCP_APP) continue
            if (key == TOOL_CALLS) {
                needsBounding = value.needsBounding(TEXT_LIMIT, COLLECTION_LIMIT, MCP_APP)
                continue
            }
            check.bytes -= utf8Length(key)
            needsBounding = check.bytes < 0 || check.exceeds(value, METADATA_DEPTH_LIMIT)
        }
        if (!needsBounding) return metadata

        // A fixed order, so a live call and its settled read keep the same keys: the essential keys,
        // then `answers` and a script's `error` flag, then the rest by name.
        val keys = metadata.keys.sortedWith(compareBy<String>({ tier(it) }, { it }))
        val shared = Budget(METADATA_BYTE_LIMIT)
        val result = mutableMapOf<String, OpenCodeJSONValue>()
        for (key in keys.take(COLLECTION_LIMIT)) {
            val value = metadata.getValue(key)
            if (key == MCP_APP) {
                result[key] = value
            } else if (key == TOOL_CALLS) {
                result[key] = value.bounded(keeping = MCP_APP)
            } else if (key in ESSENTIAL_KEYS) {
                result[key] = Budget(TEXT_LIMIT).bound(value, METADATA_DEPTH_LIMIT)
            } else {
                if (shared.bytes <= 0) break
                shared.bytes = maxOf(0, shared.bytes - utf8Length(key))
                result[key] = if (key == "files" && value is OpenCodeJSONValue.Array) {
                    shared.boundFiles(value)
                } else {
                    shared.bound(value, METADATA_DEPTH_LIMIT)
                }
            }
        }
        return result
    }

    private fun tier(key: String): Int {
        if (key == MCP_APP || key == TOOL_CALLS || key in ESSENTIAL_KEYS) return 0
        if (key == "answers" || key == "error") return 1
        return 2
    }

    /** UTF-8 bytes left to spend; scalars count as 8. */
    private class Budget(var bytes: Int) {
        // Reserve the file list first: the transcript uses it to build a row for each edit.
        fun boundFiles(value: OpenCodeJSONValue.Array): OpenCodeJSONValue.Array {
            val files = mutableListOf<OpenCodeJSONValue>()
            val patches = mutableMapOf<Int, String>()
            for ((index, item) in value.values.take(COLLECTION_LIMIT).withIndex()) {
                if (bytes <= 0) break
                val fields = item.obj
                val patch = fields?.get("patch")?.string
                if (patch == null) {
                    files += bound(item, METADATA_DEPTH_LIMIT - 1)
                    continue
                }
                patches[index] = patch
                files += bound(OpenCodeJSONValue.Object(fields - "patch"), METADATA_DEPTH_LIMIT - 1)
            }

            // Keep small patches whole and share the rest among the larger previews.
            var remaining = patches.size
            for ((index, patch) in patches.entries.sortedBy { it.value.length }) {
                val fields = files[index].obj ?: continue
                val share = bytes / remaining - "patch".length
                val limit = minOf(share - utf8Length("\n$TRUNCATED"), TEXT_LIMIT)
                if (limit <= 0) break
                val preview = boundedText(patch, limit)
                files[index] = OpenCodeJSONValue.Object(fields + ("patch" to OpenCodeJSONValue.Str(preview)))
                bytes = maxOf(0, bytes - "patch".length - utf8Length(preview))
                remaining--
            }
            return OpenCodeJSONValue.Array(files)
        }

        /** Whether [value] runs past the budget, a string or collection limit, or the depth limit. */
        fun exceeds(value: OpenCodeJSONValue, depth: Int): Boolean {
            when (value) {
                OpenCodeJSONValue.Null, is OpenCodeJSONValue.Bool, is OpenCodeJSONValue.Number -> {
                    bytes -= 8
                    return bytes < 0
                }
                is OpenCodeJSONValue.Str -> {
                    val size = utf8Length(value.value)
                    bytes -= size
                    return bytes < 0 || size > TEXT_LIMIT
                }
                is OpenCodeJSONValue.Array -> {
                    if (depth <= 0 || value.values.size > COLLECTION_LIMIT) return true
                    for (item in value.values) {
                        if (exceeds(item, depth - 1)) return true
                    }
                    return false
                }
                is OpenCodeJSONValue.Object -> {
                    if (depth <= 0 || value.values.size > COLLECTION_LIMIT) return true
                    for ((key, item) in value.values) {
                        bytes -= utf8Length(key)
                        if (bytes < 0 || exceeds(item, depth - 1)) return true
                    }
                    return false
                }
            }
        }

        /** [value] cut to what's left of the budget; a container past the depth limit becomes a marker. */
        fun bound(value: OpenCodeJSONValue, depth: Int): OpenCodeJSONValue {
            when (value) {
                OpenCodeJSONValue.Null, is OpenCodeJSONValue.Bool, is OpenCodeJSONValue.Number -> {
                    bytes = maxOf(0, bytes - 8)
                    return value
                }
                is OpenCodeJSONValue.Str -> {
                    val cut = boundedText(value.value, minOf(TEXT_LIMIT, bytes))
                    bytes = maxOf(0, bytes - utf8Length(cut))
                    return OpenCodeJSONValue.Str(cut)
                }
                is OpenCodeJSONValue.Array -> {
                    if (depth <= 0) return OpenCodeJSONValue.Str(TRUNCATED)
                    val items = mutableListOf<OpenCodeJSONValue>()
                    for (item in value.values.take(COLLECTION_LIMIT)) {
                        if (bytes <= 0) break
                        items += bound(item, depth - 1)
                    }
                    return OpenCodeJSONValue.Array(items)
                }
                is OpenCodeJSONValue.Object -> {
                    if (depth <= 0) return OpenCodeJSONValue.Str(TRUNCATED)
                    val entries = mutableMapOf<String, OpenCodeJSONValue>()
                    for (key in value.values.keys.sorted().take(COLLECTION_LIMIT)) {
                        if (bytes <= 0) break
                        bytes = maxOf(0, bytes - utf8Length(key))
                        entries[key] = bound(value.values.getValue(key), depth - 1)
                    }
                    return OpenCodeJSONValue.Object(entries)
                }
            }
        }
    }
}

data class OpenCodeQuestion(val question: String, val header: String) {
    companion object {
        internal fun fromToolInput(input: OpenCodeJSONValue): OpenCodeQuestion? {
            val value = input.obj ?: return null
            val question = value["question"]?.string?.trimmedWhitespace()?.ifEmpty { null } ?: return null
            return OpenCodeQuestion(question, value["header"]?.string?.trimmedWhitespace() ?: "")
        }
    }
}

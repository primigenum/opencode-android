package ai.opencode.feature.media

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.MachinePath
import ai.opencode.server.model.OpenCodeTranscriptItem
import android.util.JsonReader
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Whether the files a reply names are there, so a card or a link shows only for a file that exists.
 * A file outside the session folder is looked for in its own folder's listing, since reading it
 * starts the server in that folder. Main thread only.
 */
class AgentFileChecks(
    private val checker: AgentFileChecker?,
    dispatcher: CoroutineDispatcher = Dispatchers.Main,
    /** The server's files may have changed (live: the shared image cache's freshness ends). */
    private val onInvalidate: (serverID: String) -> Unit = {},
) {
    sealed interface Result {
        /** There, at [reference] (a bare name found in a subfolder resolves to its path). */
        data class Found(val reference: AgentFileReference) : Result
        data object Missing : Result
    }

    sealed interface Status {
        /** Its card and link show and open [reference]: checked and there, or a file that isn't checked. */
        data class Found(val reference: AgentFileReference) : Status
        data object Missing : Status
        /** Not checked yet, so whether it's there isn't known. */
        data object Pending : Status
    }

    /** A file the session's tools used, or a folder its shell commands ran in ([isFolder]), as an absolute path. */
    data class ToolPath(val path: String, val isFolder: Boolean = false)

    /** [folders]: the folders the reply names, where a bare name that isn't in the session folder is looked for. */
    data class FileKey(val server: String, val directory: String, val path: String, val folders: List<String> = emptyList())

    private class Checked(val result: Result, val generation: Int)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val results = mutableStateMapOf<FileKey, Checked>()
    private val generations = mutableStateMapOf<String, Int>()
    private val missingTargets = mutableStateSetOf<AgentImageKey>()
    private val watchers = mutableMapOf<FileKey, Int>()
    private val permits = Semaphore(CONCURRENT_CHECKS)
    private val queued = mutableSetOf<FileKey>()

    /** Bumped when the agent may have changed files in [directory]: what was missing is checked again. */
    fun generation(server: OpenCodeServer, directory: String?): Int =
        if (directory == null) 0 else generations[folder(server.persistenceID, directory)] ?: 0

    /** Reads snapshot state, so a composable reading it updates when a check lands. */
    fun status(server: OpenCodeServer?, directory: String?, reference: AgentFileReference, folders: List<String> = emptyList()): Status {
        if (checker == null || server == null) return Status.Found(reference)
        val target = reference.target(directory)
        if (target != null && AgentImageKey(server.persistenceID, target.absolutePath) in missingTargets) return Status.Missing
        if (directory == null || !checks(reference, directory)) return Status.Found(reference)
        return when (val result = results[key(server, directory, reference, folders)]?.result) {
            is Result.Found -> Status.Found(result.reference)
            Result.Missing -> Status.Missing
            null -> Status.Pending
        }
    }

    /** The file a card for [reference] opens, or null while it's unchecked or missing. */
    fun shown(server: OpenCodeServer?, directory: String?, reference: AgentFileReference, folders: List<String> = emptyList()): AgentFileReference? =
        (status(server, directory, reference, folders) as? Status.Found)?.reference

    /**
     * The files whose cards show, each once. The cards show together once every check is in, so a
     * card never lands beside one already shown.
     */
    fun shown(server: OpenCodeServer?, directory: String?, files: List<AgentFileReference>, folders: List<String> = emptyList()): List<AgentFileReference> {
        val shown = mutableListOf<AgentFileReference>()
        val paths = mutableSetOf<String>()
        for (file in files) {
            when (val status = status(server, directory, file, folders)) {
                is Status.Found -> if (paths.add(status.reference.path)) shown += status.reference
                Status.Missing -> Unit
                Status.Pending -> return emptyList()
            }
        }
        return shown
    }

    private fun key(server: OpenCodeServer, directory: String, reference: AgentFileReference, folders: List<String>) =
        FileKey(server.persistenceID, directory, reference.path, if (isBareName(reference.path)) folders else emptyList())

    /**
     * Checks [references] that need it while they're on screen. Returns the release: a check still
     * waiting its turn when nothing watches it any more is skipped. A relative path that isn't at
     * the session root is also looked for where [toolPaths] say it may be.
     */
    fun watch(
        server: OpenCodeServer,
        directory: String,
        references: List<AgentFileReference>,
        folders: List<String> = emptyList(),
        toolPaths: List<ToolPath> = emptyList(),
    ): () -> Unit {
        val checker = checker ?: return {}
        val watched = mutableListOf<FileKey>()
        for (reference in references) {
            if (!checks(reference, directory)) continue
            val key = key(server, directory, reference, folders)
            if (key in watched) continue
            watched += key
            watchers[key] = (watchers[key] ?: 0) + 1
            if (!isStale(key, server, directory)) continue
            if (!queued.add(key)) continue
            scope.launch {
                permits.withPermit {
                    // Again when the folder changed during the check.
                    while (key in watchers && isStale(key, server, directory)) {
                        val generation = generation(server, directory)
                        val result = try {
                            checkIn(key.folders, toolTargets(reference, directory, toolPaths), checker, server, directory, reference)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Result.Found(reference)
                        }
                        results[key] = Checked(result, generation)
                    }
                }
                queued -= key
            }
        }
        return {
            for (key in watched) {
                val count = (watchers[key] ?: 1) - 1
                if (count <= 0) watchers.remove(key) else watchers[key] = count
            }
        }
    }

    /**
     * A bare name that isn't in the session folder is the file of that name in the one of [folders]
     * that has it. Otherwise the first of [targets] that's there.
     */
    private suspend fun checkIn(
        folders: List<String>,
        targets: List<String>,
        checker: AgentFileChecker,
        server: OpenCodeServer,
        directory: String,
        reference: AgentFileReference,
    ): Result {
        val result = checker(server, directory, reference)
        if (result != Result.Missing) return result
        var match: Result = Result.Missing
        for (folder in folders) {
            val found = checker(server, directory, reference.copy(path = "$folder/${reference.name}"))
            if (found == Result.Missing) continue
            if (match != Result.Missing) return Result.Missing
            match = found
        }
        if (match != Result.Missing) return match
        for (target in targets) {
            val found = checker(server, directory, reference.copy(path = target))
            if (found != Result.Missing) return found
        }
        return Result.Missing
    }

    /** Not checked yet, or missing when the folder has changed since. */
    private fun isStale(key: FileKey, server: OpenCodeServer, directory: String): Boolean {
        val checked = results[key] ?: return true
        return checked.result == Result.Missing && checked.generation < generation(server, directory)
    }

    /** The agent may have changed files in [directory]. Safe from any thread. */
    fun invalidate(server: OpenCodeServer, directory: String) {
        onInvalidate(server.persistenceID)
        scope.launch {
            val folder = folder(server.persistenceID, directory)
            generations[folder] = (generations[folder] ?: 0) + 1
        }
    }

    /** The viewer found no file at [absolutePath]: its cards go until the app restarts. */
    fun markMissing(server: OpenCodeServer, absolutePath: String) {
        if (checker == null) return
        missingTargets += AgentImageKey(server.persistenceID, absolutePath)
    }

    private fun folder(server: String, directory: String) = "$server|${AgentFileReference.normalized(directory)}"

    companion object Key : DependencyKey<AgentFileChecks> {
        const val CONCURRENT_CHECKS = 4
        private const val FIND_LIMIT = 50
        private const val MAX_TOOL_TARGETS = 2

        /** Every file with a path on the server. */
        fun checks(reference: AgentFileReference, directory: String): Boolean = reference.target(directory) != null

        /** A name with no folder: if it isn't at the folder's root it may be in a subfolder. */
        fun isBareName(path: String): Boolean =
            !path.contains('/') && !path.contains('\\') && !path.startsWith("~")

        /** A path the agent wrote from the session folder, such as `src/a.ts` or a bare name. */
        fun isRelative(reference: AgentFileReference): Boolean {
            if (reference.media != null || MachinePath.parse(reference.path) != null) return false
            val path = reference.path.replace('\\', '/')
            if (path.isEmpty() || path == ".." || path.startsWith("../")) return false
            if (path.startsWith("/") || path.startsWith("~")) return false
            return !AgentFileReference.isWindowsAbsolute(path)
        }

        /** `./src\\a.ts` → `src/a.ts`. */
        private fun relativePath(path: String): String {
            var result = path.replace('\\', '/')
            while (result.startsWith("./")) result = result.drop(2)
            return result
        }

        /** The files the session's tools read or wrote and the folders its shell commands ran in, newest first. */
        fun toolPaths(items: List<OpenCodeTranscriptItem>, directory: String?): List<ToolPath> {
            val paths = mutableListOf<ToolPath>()
            fun add(raw: String, isFolder: Boolean) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.contains('*')) return
                val path = if (isFolder) trimmed else AgentFileReference.withLocation(trimmed)?.path ?: trimmed
                val absolute = AgentFileReference(path).target(directory)?.absolutePath ?: return
                val toolPath = ToolPath(absolute, isFolder)
                if (toolPath !in paths) paths += toolPath
            }
            for (item in items.asReversed()) {
                if (item is OpenCodeTranscriptItem.UserFiles) {
                    for (file in item.files) {
                        val path = file.path ?: continue
                        add(path, isFolder = false)
                    }
                }
                if (item !is OpenCodeTranscriptItem.Tool) continue
                val input = item.call.input.obj ?: continue
                val name = item.call.name.lowercase()
                val isShell = name == "bash" || name == "shell"
                val keys = if (isShell) listOf("workdir", "cwd", "directory") else listOf("filePath", "path", "file_path")
                for (key in keys) {
                    val value = input[key]?.string ?: continue
                    add(value, isFolder = isShell)
                }
            }
            return paths
        }

        /**
         * Where a relative [reference] that isn't at the session root may be: a file a tool used
         * whose path ends with it, or the same path in a folder a shell command ran in. At most two,
         * those inside the session folder first.
         */
        fun toolTargets(reference: AgentFileReference, directory: String, toolPaths: List<ToolPath>): List<String> {
            if (!isRelative(reference)) return emptyList()
            val relative = relativePath(reference.path)
            if (relative.isEmpty()) return emptyList()
            val tried = reference.target(directory)?.absolutePath
            val inside = mutableListOf<String>()
            val outside = mutableListOf<String>()
            for (toolPath in toolPaths) {
                val path = if (toolPath.isFolder) {
                    toolPath.path.trimEnd('/') + "/" + relative
                } else if (toolPath.path.endsWith("/$relative")) {
                    toolPath.path
                } else {
                    continue
                }
                val target = AgentFileReference(path).target(directory) ?: continue
                val absolute = target.absolutePath
                if (absolute == tried || absolute in inside || absolute in outside) continue
                if (AgentImagePlan.isInside(target, directory)) inside += absolute else outside += absolute
            }
            return (inside + outside).take(MAX_TOOL_TARGETS)
        }

        /**
         * One read of the file's first bytes, or of its folder's listing for a file outside
         * [directory]. A relative path that isn't at the root, such as `src/a.ts` from a subfolder,
         * is looked up by name; it resolves only when one file's path ends with it. A failure other
         * than a 404 keeps the file.
         */
        suspend fun check(
            server: OpenCodeServer,
            directory: String,
            reference: AgentFileReference,
            client: OkHttpClient = AgentFileLoader.client(),
        ): Result {
            val target = reference.target(directory) ?: return Result.Found(reference)
            if (!AgentImagePlan.isInside(target, directory)) {
                val found = try {
                    isListed(server, directory, target, client)
                } catch (error: AgentFileError.NotFound) {
                    false
                } catch (error: AgentFileError) {
                    true
                }
                return if (found) Result.Found(reference) else Result.Missing
            }
            val request = server.fileReadRequest(target) ?: return Result.Found(reference)
            try {
                AgentFileLoader.probe(request, server, client = client)
                return Result.Found(reference)
            } catch (error: AgentFileError.NotFound) {
                if (!isRelative(reference)) return Result.Missing
            } catch (error: AgentFileError) {
                return Result.Found(reference)
            }
            val relative = relativePath(reference.path)
            val files = try {
                dependency(OpenCodeClient).findFiles(server, directory, relative, FIND_LIMIT)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.network.debug("File check: find failed")
                return Result.Missing
            }
            var match: String? = null
            for (file in files) {
                val path = relativePath(file.relativePath)
                if (path != relative && !path.endsWith("/$relative")) continue
                if (match != null) return Result.Missing
                match = file.relativePath
            }
            if (match == null) return Result.Missing
            return Result.Found(reference.copy(path = match))
        }

        /** Whether the folder of [target], a file outside [directory] or on a machine, lists it. */
        private suspend fun isListed(server: OpenCodeServer, directory: String, target: AgentFileReference.Target, client: OkHttpClient): Boolean {
            val request = if (target.machinePath != null) {
                MachinePath.parse(target.location)?.let(server::machineFileListRequest) ?: return true
            } else {
                val url = server.endpoint("/api/fs/list", listOf("location[directory]" to directory, "path" to target.location)) ?: return true
                server.authorize(Request.Builder().url(url)).build()
            }
            return withContext(Dispatchers.IO) {
                client.newCall(request).await().use { response ->
                    AgentFileError.from(response.code)?.let { throw it }
                    lists(JsonReader(response.body.charStream()), target.relativePath)
                }
            }
        }

        /** Whether a `{data: [{path}]}` listing has a file called [name], read an entry at a time since a folder can hold any number. */
        private fun lists(listing: JsonReader, name: String): Boolean {
            listing.beginObject()
            while (listing.nextName() != "data") listing.skipValue()
            listing.beginArray()
            while (listing.hasNext()) {
                listing.beginObject()
                while (listing.nextName() != "path") listing.skipValue()
                val path = listing.nextString()
                if (path.substringAfterLast('/').substringAfterLast('\\') == name) return true
                while (listing.hasNext()) {
                    listing.nextName()
                    listing.skipValue()
                }
                listing.endObject()
            }
            return false
        }

        override val liveValue: AgentFileChecks by lazy {
            val client = AgentFileLoader.client()
            val images = dependency(AgentImageCache)
            AgentFileChecks(checker = { server, directory, reference -> check(server, directory, reference, client) }, onInvalidate = images::invalidate)
        }

        /** Inert: checks nothing, shows every card. */
        override val testValue: AgentFileChecks get() = AgentFileChecks(checker = null, dispatcher = Dispatchers.Unconfined)
    }
}

typealias AgentFileChecker = suspend (OpenCodeServer, String, AgentFileReference) -> AgentFileChecks.Result

/**
 * Checks [files] while they're on screen (or once composed, off a transcript) and gives [content]
 * the ones whose cards show, resolved to the file each opens.
 */
/** The folders a reply names in its text. */
val LocalAgentFileFolders = compositionLocalOf<List<String>> { emptyList() }

/** The files the session's tools used and the folders its shell commands ran in. */
val LocalAgentFileToolPaths = compositionLocalOf<List<AgentFileChecks.ToolPath>> { emptyList() }

@Composable
fun CheckedAgentFiles(
    files: List<AgentFileReference>,
    server: OpenCodeServer?,
    directory: String?,
    content: @Composable (List<AgentFileReference>) -> Unit,
) {
    val checks = remember { dependency(AgentFileChecks) }
    val folders = LocalAgentFileFolders.current
    val toolPaths = LocalAgentFileToolPaths.current
    val shown = checks.shown(server, directory, files, folders)
    Box(Modifier.fillMaxWidth()) {
        if (shown.isNotEmpty()) content(shown)
        if (server == null || directory == null) return@Box
        val needed = remember(files, directory) {
            val needed = mutableListOf<AgentFileReference>()
            for (file in files) {
                if (AgentFileChecks.checks(file, directory)) needed += file
            }
            needed
        }
        if (needed.isEmpty()) return@Box
        val generation = checks.generation(server, directory)
        var visible by remember { mutableStateOf(false) }
        val watches = visible || LocalAgentImageViewport.current == null
        if (LocalAgentImageViewport.current != null) {
            AgentImageVisibilityMarker(Modifier.matchParentSize()) { isVisible, _ -> visible = isVisible }
        }
        DisposableEffect(watches, server, directory, needed, folders, toolPaths, generation) {
            val release = if (watches) checks.watch(server, directory, needed, folders, toolPaths) else null
            onDispose { release?.invoke() }
        }
    }
}

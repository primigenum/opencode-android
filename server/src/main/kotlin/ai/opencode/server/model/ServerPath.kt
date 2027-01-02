package ai.opencode.server.model

import java.io.File

/**
 * A folder path on the connected server's disk. A Windows server answers with drive (`C:\Users\kit`) or UNC
 * (`\\host\share`) paths, which keep their own root and backslashes here; every other path is POSIX.
 */
object ServerPath {
    private val drive = Regex("""^[A-Za-z]:([\\/]|$)""")

    fun isWindows(path: String): Boolean = drive.containsMatchIn(path) || path.startsWith("\\\\")

    /** [relative] resolved against the folder [base], normalised. */
    fun resolve(relative: String, base: String): String {
        if (!isWindows(base) && !isWindows(relative)) {
            val file = if (relative.startsWith("/")) File(relative) else File(base, relative)
            return file.toPath().normalize().toString().ifEmpty { "/" }
        }
        if (isWindows(relative)) return windows(relative).path
        val parsed = windows(base)
        // `\Temp` is the root of the base's drive.
        if (relative.startsWith("\\") || relative.startsWith("/")) return windows(parsed.root + relative).path
        return windows(parsed.path + "\\" + relative).path
    }

    /** The folder holding [path]; null at a root. */
    fun parent(path: String): String? {
        if (!isWindows(path)) {
            val parent = deletingLastPathComponent(path)
            return if (parent.isEmpty() || parent == path) null else parent
        }
        val parsed = windows(path)
        if (parsed.components.isEmpty()) return null
        return Windows(parsed.root, parsed.components.dropLast(1)).path
    }

    /** The last component, or the whole path at a root. */
    fun name(path: String): String {
        val name = if (isWindows(path)) windows(path).components.lastOrNull() ?: "" else lastPathComponent(path)
        return name.ifEmpty { path }
    }

    /** [root] is `C:\` or `\\host\share`. */
    private data class Windows(val root: String, val components: List<String>) {
        val path: String
            get() {
                if (components.isEmpty()) return root
                val prefix = if (root.endsWith("\\")) root else root + "\\"
                return prefix + components.joinToString("\\")
            }
    }

    private fun windows(path: String): Windows {
        val parts = path.split('\\', '/').filter { it.isNotEmpty() }.toMutableList()
        val root: String
        if (path.startsWith("\\\\")) {
            val share = parts.take(2)
            repeat(share.size) { parts.removeAt(0) }
            root = "\\\\" + share.joinToString("\\")
        } else {
            root = parts.removeAt(0) + "\\"
        }
        val components = mutableListOf<String>()
        for (part in parts) {
            when (part) {
                "." -> continue
                ".." -> if (components.isNotEmpty()) components.removeAt(components.size - 1)
                else -> components.add(part)
            }
        }
        return Windows(root, components)
    }

    /** `NSString.lastPathComponent`: trailing slashes ignored; "/" stays "/". */
    private fun lastPathComponent(path: String): String {
        if (path.isEmpty()) return ""
        val trimmed = path.trimEnd('/')
        if (trimmed.isEmpty()) return "/"
        return trimmed.substringAfterLast('/')
    }

    /** `NSString.deletingLastPathComponent`: "/a/b" → "/a", "/a" → "/", "a" → "", "/" → "/". */
    private fun deletingLastPathComponent(path: String): String {
        if (path.isEmpty()) return ""
        val trimmed = path.trimEnd('/')
        if (trimmed.isEmpty()) return "/"
        val slash = trimmed.lastIndexOf('/')
        return when {
            slash < 0 -> ""
            slash == 0 -> "/"
            else -> trimmed.substring(0, slash).trimEnd('/').ifEmpty { "/" }
        }
    }
}
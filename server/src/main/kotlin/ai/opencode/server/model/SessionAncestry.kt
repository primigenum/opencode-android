package ai.opencode.server.model

/** A walk up a session's parent links. */
internal class AncestorWalk(
    /** Visited ids in order from the start; the last one had no parent to follow. */
    val ids: List<String>,
    /** Links followed, including one that closes a cycle, for parent caches. */
    val links: LinkedHashMap<String, String>,
) {
    val end: String get() = ids.last()
}

/**
 * Follows [start]'s parent links through [parent], stopping when it returns null, when [stop]
 * accepts the current id, or when a parent repeats. [parent] must answer the same for the same
 * id throughout one walk.
 */
internal fun walkAncestors(
    start: String,
    stop: (String) -> Boolean = { false },
    parent: (String) -> String?,
): AncestorWalk {
    val ids = ArrayList<String>()
    val links = LinkedHashMap<String, String>()
    val seen = hashSetOf<String>()
    var id = start
    while (id !in seen) {
        if (stop(id)) break
        seen += id
        ids += id
        val next = parent(id) ?: break
        links[id] = next
        id = next
    }
    return AncestorWalk(ids, links)
}

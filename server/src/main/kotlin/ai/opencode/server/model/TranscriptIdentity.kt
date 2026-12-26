package ai.opencode.server.model

/**
 * Semantic part IDs shared by live events, REST decoding and upserts: a part keeps the same
 * identity whichever route delivered it.
 */
internal object TranscriptPartID {
    fun text(messageID: String, ordinal: Int): String = "$messageID-text-$ordinal"
    fun reasoning(messageID: String, ordinal: Int): String = "$messageID-reasoning-$ordinal"
    fun tool(messageID: String, toolID: String): String = "$messageID-tool-$toolID"
    fun indexedTool(messageID: String, index: Int): String = "$messageID-tool-$index"
}

/** Id of an attached image; indices count every file of the message. */
internal fun imageAttachmentID(messageID: String, index: Int): String = "$messageID-img-$index"

/** Id of an attached inline file; indices count every file of the message. */
internal fun fileInlineAttachmentID(messageID: String, index: Int): String = "$messageID-file-inline-$index"

/** MIME families and types are case-insensitive. */
internal fun isImageMime(mime: String?): Boolean = mime?.lowercase()?.startsWith("image/") == true

/** The last non-empty `/` component of a display name. */
internal fun cleanFileName(name: String?): String? = (name ?: "").split("/").lastOrNull { it.isNotEmpty() }

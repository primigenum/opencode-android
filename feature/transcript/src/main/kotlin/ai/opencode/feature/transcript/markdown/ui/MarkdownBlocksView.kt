package ai.opencode.feature.transcript.markdown.ui

import ai.opencode.feature.media.LocalAgentFileFolders
import ai.opencode.feature.media.LocalAgentImageOccurrence
import ai.opencode.feature.media.LocalAgentImageSiblings
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock
import ai.opencode.server.model.AgentFileReference
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.LayoutDirection

/**
 * A run of blocks with the transcript's spacing between them (`MarkdownStyle.gap(after:before:)`).
 *
 * @param rowID the row's identity: keys the reveal records when [revealItem] isn't given.
 * @param isGrowing whether the reply can still grow (its session is running). Once it can't,
 *   text that streamed in settles.
 * @param revealItem a streamed reply's item: text that arrives fades in. Null shows the
 *   blocks as history (compaction summaries, the file viewer).
 * @param imageScope the reply these blocks belong to, when they're only part of it.
 * @param selectionItemID the reply row these blocks are: their text joins the list's one
 *   selection across the reply. Null keeps each block selectable alone.
 * @param leadingKind the block before [blocks] in the reply, for the first block's gap when
 *   [blocks] is only a part of it.
 * @param contextBlocks the reply's whole blocks when [blocks] is a part: what image and folder
 *   lookups and the image link plan read, so a part sees the same context as the whole reply.
 * @param growsTail whether [blocks] holds the reply's growing tail (its last part).
 */
@Composable
fun MarkdownBlocksView(
    blocks: List<OpenCodeMarkdownBlock>,
    modifier: Modifier = Modifier,
    rowID: String? = null,
    isGrowing: Boolean = false,
    revealItem: String? = rowID,
    imageScope: AgentImageScope? = null,
    selectionItemID: String? = null,
    leadingKind: OpenCodeMarkdownBlock.Kind? = null,
    contextBlocks: List<OpenCodeMarkdownBlock> = blocks,
    growsTail: Boolean = isGrowing,
) {
    val style = currentMarkdownStyle()
    // The list's reveal when it provides one; otherwise this row's own (a row LazyColumn brings
    // back starts as history, matching the list-owned records).
    val reveal = LocalTranscriptTextReveal.current ?: remember(rowID) { TranscriptTextReveal() }
    val arrivals = if (revealItem != null) reveal.arrivals(revealItem, blocks, reveal.now()) else emptyMap()
    if (revealItem != null && !isGrowing) reveal.settle(revealItem)
    // Image Link Previews (experimental): thumbnails under prose blocks with direct-image links.
    val imageLinks = ai.opencode.feature.transcript.links.rememberImageLinkPlan(contextBlocks, isGrowing)
    androidx.compose.runtime.CompositionLocalProvider(
        LocalTranscriptTextReveal provides reveal,
        LocalAgentImageOccurrence provides (imageScope?.occurrence ?: rowID ?: LocalAgentImageOccurrence.current),
        LocalAgentImageSiblings provides (imageScope?.siblings ?: remember(contextBlocks) { namedImages(contextBlocks) }),
        LocalLinkPreviewRow provides (rowID ?: LocalLinkPreviewRow.current),
        LocalAgentFileFolders provides remember(contextBlocks) { namedFolders(contextBlocks) },
    ) {
        Column(modifier) {
            var listDirection: LayoutDirection? = null
            for ((index, block) in blocks.withIndex()) {
                val fallbackDirection = listDirection
                listDirection = when (val kind = block.kind) {
                    is OpenCodeMarkdownBlock.Kind.ListItem -> block.direction ?: kind.text.proseDirection() ?: listDirection
                    is OpenCodeMarkdownBlock.Kind.NumberedItem -> block.direction ?: kind.text.proseDirection() ?: listDirection
                    else -> null
                }
                key(block.id) {
                    androidx.compose.runtime.CompositionLocalProvider(ai.opencode.feature.media.LocalAgentImageBlock provides block.id) {
                    Column {
                    MarkdownBlockView(
                        block,
                        gap = style.gap(if (index == 0) leadingKind else blocks[index - 1].kind, block.kind),
                        arrivals = arrivals[block.id].orEmpty(),
                        isGrowingTail = growsTail && index == blocks.size - 1,
                        selectionItemID = selectionItemID,
                        fallbackDirection = fallbackDirection,
                    )
                    imageLinks[block.id]?.let { ai.opencode.feature.transcript.links.BlockImageLinks(block, it) }
                    }
                    }
                }
            }
        }
    }
}

/** The absolute folders the blocks name in inline code: where a file they name by its bare name may be. */
fun namedFolders(blocks: List<OpenCodeMarkdownBlock>): List<String> {
    val folders = mutableListOf<String>()
    for (block in blocks) {
        val texts = when (val kind = block.kind) {
            is OpenCodeMarkdownBlock.Kind.Paragraph -> listOf(kind.text)
            is OpenCodeMarkdownBlock.Kind.NumberedItem -> listOf(kind.text)
            is OpenCodeMarkdownBlock.Kind.ListItem -> listOf(kind.text)
            is OpenCodeMarkdownBlock.Kind.Blockquote -> listOf(kind.text)
            is OpenCodeMarkdownBlock.Kind.Heading -> listOf(kind.text)
            is OpenCodeMarkdownBlock.Kind.Table -> kind.header + kind.rows.flatten()
            else -> emptyList()
        }
        for (text in texts) {
            for (run in text.runs) {
                if (!run.code || run.link != null) continue
                if (!run.text.startsWith("/") && !run.text.startsWith("~/")) continue
                val folder = run.text.trimEnd('/')
                if (folder.isEmpty() || folder.any { it.isWhitespace() } || folder in folders) continue
                folders += folder
            }
        }
    }
    return folders
}

/** The images the blocks name, in reading order. */
fun namedImages(blocks: List<OpenCodeMarkdownBlock>): List<AgentFileReference> = blocks.flatMap { block ->
    when (val kind = block.kind) {
        is OpenCodeMarkdownBlock.Kind.Files -> kind.files.filter { it.kind == AgentFileReference.Kind.Image }
        is OpenCodeMarkdownBlock.Kind.Image -> listOfNotNull(AgentFileReference.fromLink(kind.source))
        else -> emptyList()
    }
}

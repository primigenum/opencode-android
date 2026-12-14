package ai.opencode.feature.transcript.list

import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock
import androidx.compose.runtime.Immutable

/**
 * One lazy row of a reply split across several: part [index] of [count], drawing blocks
 * `[startBlock, endBlock)` of the reply's blocks already filtered of `PullRequest`.
 */
@Immutable
data class MessagePart(
    val stableID: String,
    val index: Int,
    val count: Int,
    val startBlock: Int,
    val endBlock: Int,
)

/**
 * Splits a reply's blocks into lazy rows small enough that no row composes or measures thousands
 * of blocks at once. A budget for LazyColumn rows, not a selection metric: the selection keeps the
 * whole reply as one document.
 */
object MessageParts {
    /** Replies longer than this (chars) may split; shorter ones never do. */
    const val gateChars = 24_000
    const val maxBlocks = 64
    const val maxChars = 16_000

    /** Blocks `[start, endExclusive)` of one part. */
    data class Span(val start: Int, val endExclusive: Int)

    /**
     * Greedy split of [blocks] (already without `PullRequest`), in order: a part takes another
     * block while it holds fewer than [maxBlocks] and its chars stay within [maxChars]. A single
     * block larger than [maxChars] goes alone in its part (a block is never split) and the next
     * part starts after it. Null when there is nothing to split (no blocks, or one part).
     */
    fun plan(blocks: List<OpenCodeMarkdownBlock>): List<Span>? {
        if (blocks.isEmpty()) return null
        val spans = ArrayList<Span>()
        var start = 0
        var chars = 0
        var held = 0
        for ((index, block) in blocks.withIndex()) {
            val blockChars = blockChars(block)
            if (held > 0 && (held >= maxBlocks || chars + blockChars > maxChars)) {
                spans += Span(start, index)
                start = index
                chars = 0
                held = 0
            }
            chars += blockChars
            held++
        }
        spans += Span(start, blocks.size)
        return if (spans.size <= 1) null else spans
    }

    /** What one block costs a row: its text, code or formula chars; cards and drawings nothing. */
    fun blockChars(block: OpenCodeMarkdownBlock): Int = when (val kind = block.kind) {
        is OpenCodeMarkdownBlock.Kind.Paragraph -> kind.text.text.length
        is OpenCodeMarkdownBlock.Kind.Heading -> kind.text.text.length
        is OpenCodeMarkdownBlock.Kind.Blockquote -> kind.text.text.length
        is OpenCodeMarkdownBlock.Kind.ListItem -> kind.text.text.length
        is OpenCodeMarkdownBlock.Kind.NumberedItem -> kind.text.text.length
        is OpenCodeMarkdownBlock.Kind.Code -> kind.code.source.length
        is OpenCodeMarkdownBlock.Kind.Math -> kind.math.source.length
        is OpenCodeMarkdownBlock.Kind.Table -> (kind.header + kind.rows.flatten()).sumOf { it.text.length }
        is OpenCodeMarkdownBlock.Kind.Files,
        is OpenCodeMarkdownBlock.Kind.Image,
        OpenCodeMarkdownBlock.Kind.Divider,
        is OpenCodeMarkdownBlock.Kind.Mermaid,
        is OpenCodeMarkdownBlock.Kind.PullRequest,
        -> 0
    }

    /** The blocks [part] draws; all of them without a part. */
    fun slice(blocks: List<OpenCodeMarkdownBlock>, part: MessagePart?): List<OpenCodeMarkdownBlock> =
        if (part == null) blocks else blocks.subList(part.startBlock, part.endBlock)
}

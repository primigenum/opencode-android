package ai.opencode.feature.drawer

import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock

/** The block's prose text for previews and snippets, or null for non-prose blocks. */
internal fun OpenCodeMarkdownBlock.Kind.proseText(): String? = when (this) {
    is OpenCodeMarkdownBlock.Kind.Paragraph -> text.text
    is OpenCodeMarkdownBlock.Kind.ListItem -> text.text
    is OpenCodeMarkdownBlock.Kind.NumberedItem -> text.text
    is OpenCodeMarkdownBlock.Kind.Blockquote -> text.text
    is OpenCodeMarkdownBlock.Kind.Heading -> text.text
    else -> null
}

/** Whitespace runs collapsed to one space, without leading or trailing space. */
internal fun collapseWhitespace(text: String): String = text.trim().split(Regex("\\s+")).joinToString(" ")

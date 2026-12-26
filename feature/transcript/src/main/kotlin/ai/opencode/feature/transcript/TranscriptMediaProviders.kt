package ai.opencode.feature.transcript

import ai.opencode.core.dependencies.PasteboardClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.feature.media.AgentFileMarkdown
import ai.opencode.feature.media.LinkMenuAction
import ai.opencode.feature.media.LinkShareSheet
import ai.opencode.feature.media.LocalAgentFileMarkdown
import ai.opencode.feature.media.OpenURLClient
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock
import ai.opencode.feature.transcript.markdown.ui.InlineLinkStyle
import ai.opencode.feature.transcript.markdown.ui.LocalInlineLinkStyle
import ai.opencode.feature.transcript.markdown.ui.MarkdownBlocksView
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.SessionLink
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * What `:feature:media` draws with the transcript's renderer, provided once at the app root:
 * Markdown files in the file viewer render as a reply does.
 */
@Composable
fun TranscriptMediaProviders(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalAgentFileMarkdown provides AgentFileMarkdownRenderer, content = content)
}

/**
 * A Markdown file's page: the document as history (no reveal), file cards rather than image
 * previews, links as written. File links push the file; web links open in the browser, and hold
 * menus act on the link here.
 */
private val AgentFileMarkdownRenderer: AgentFileMarkdown = { source, server, directory, onOpenFile ->
    AgentFileMarkdownDocument(source, server, directory, onOpenFile)
}

@Composable
private fun AgentFileMarkdownDocument(
    source: String,
    server: OpenCodeServer,
    directory: String?,
    onOpenFile: (AgentFileReference) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val blocks = remember(source) { OpenCodeMarkdownBlock.blocks(source) }
    val context = remember(server, directory, onOpenFile) {
        TranscriptRowContext(
            server = server,
            sessionID = null,
            directory = directory,
            disclosure = TranscriptDisclosureState(),
            send = { action -> perform(action, scope, onOpenFile) },
            imagePreviews = false,
        )
    }
    CompositionLocalProvider(
        LocalTranscriptRowContext provides context,
        LocalInlineLinkStyle provides InlineLinkStyle.Today,
    ) {
        MarkdownBlocksView(blocks, revealItem = null)
    }
}

/**
 * The document's links and copies, outside a session. Every action is named: the transcript and
 * composer actions have no target in a file page and do nothing, and the link menu's session
 * actions behave as they do in a session.
 */
internal fun perform(action: TranscriptAction, scope: CoroutineScope, onOpenFile: (AgentFileReference) -> Unit) {
    when (action) {
        is TranscriptAction.OpenFile -> onOpenFile(action.file)
        is TranscriptAction.LinkTapped -> {
            val file = action.linkFile()
            if (file != null) onOpenFile(file) else scope.launch { dependency(OpenURLClient).open(action.url) }
        }
        is TranscriptAction.LinkMenu -> when (action.action) {
            LinkMenuAction.OpenInSafari -> scope.launch { dependency(OpenURLClient).openInBrowser(action.url) }
            LinkMenuAction.OpenInApp, LinkMenuAction.OpenInAppBrowser -> scope.launch { dependency(OpenURLClient).open(action.url) }
            LinkMenuAction.Copy -> scope.launch { dependency(PasteboardClient).setURL(action.url) }
            LinkMenuAction.Share -> dependency(LinkShareSheet).present(action.url)
            // No session to navigate to on a file page: opening it is the same as tapping the link.
            LinkMenuAction.OpenSession -> scope.launch { dependency(OpenURLClient).open(action.url) }
            LinkMenuAction.CopySessionID -> {
                val id = SessionLink.id(action.url) ?: return
                dependency(HapticsClient).play(Haptic.tap)
                val pasteboard = dependency(PasteboardClient)
                scope.launch { pasteboard.setString(id) }
            }
        }
        // A code block's Copy button (Android), as `SessionFeature` handles it in a session.
        is TranscriptAction.CopyTextTapped -> {
            if (action.text.isNotEmpty()) {
                dependency(HapticsClient).play(Haptic.tap)
                scope.launch { dependency(PasteboardClient).setString(action.text) }
            }
        }
        // Transcript and composer actions: a file page has no session, list or composer.
        TranscriptAction.FirstContentFrameRendered,
        is TranscriptAction.TranscriptBrowsingChanged,
        is TranscriptAction.NewMessagesPassed,
        is TranscriptAction.NewMessagesFit,
        TranscriptAction.ShowEarlierTapped,
        is TranscriptAction.QuoteTextTapped,
        is TranscriptAction.SessionLinksAppeared,
        is TranscriptAction.SubagentTapped,
        TranscriptAction.MoveToBackgroundTapped,
        is TranscriptAction.FailedSendMoveTapped,
        is TranscriptAction.FailedSendRetryTapped,
        is TranscriptAction.FailedSendEditTapped,
        is TranscriptAction.FailedSendDeleteTapped,
        is TranscriptAction.RunErrorActionTapped,
        is TranscriptAction.RevertToHereTapped,
        TranscriptAction.RedoTapped,
        is TranscriptAction.PendingInputSendNowTapped,
        is TranscriptAction.PendingInputMoveToQueueTapped,
        is TranscriptAction.PendingInputCancelTapped,
        is TranscriptAction.PreviewImage,
        is TranscriptAction.OpenPastedText,
        -> Unit
    }
}

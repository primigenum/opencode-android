package ai.opencode.feature.session

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeMinTapTarget
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.OverlayBackHandler
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.feature.composer.ComposerQuote
import ai.opencode.feature.composer.R as ComposerR
import ai.opencode.feature.transcript.R as TranscriptR
import ai.opencode.feature.transcript.user.QuoteCard
import ai.opencode.feature.transcript.user.QuotePreview
import ai.opencode.feature.transcript.user.TwoLineCard
import ai.opencode.feature.transcript.user.TwoLineCardDetail
import ai.opencode.server.model.PastedText
import ai.opencode.server.model.PastedTextSummary
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.layout
import kotlinx.coroutines.delay
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun ComposerQuoteCard(quote: ComposerQuote, height: Dp, radius: Dp, onOpen: () -> Unit) {
    QuoteCard(
        quote.text,
        quote.comment,
        offersComment = true,
        onOpen = onOpen,
        // The × sits over the top trailing corner.
        titleEndPadding = 26.dp,
        modifier = Modifier.height(height).clip(RoundedCornerShape(radius)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
    )
}

/** A long paste, styled as the quote card beside it: its first line over how long it is. */
@Composable
internal fun ComposerPastedTextCard(summary: PastedTextSummary, height: Dp, radius: Dp, isEditable: Boolean, onOpen: () -> Unit) {
    val firstLine = summary.preview.firstOrNull() ?: PastedText.title
    val openLabel = stringResource(
        if (isEditable) ComposerR.string.composer_pasted_text_open_edit_action else ComposerR.string.composer_pasted_text_open_action,
    )
    TwoLineCard(
        title = firstLine,
        description = "${PastedText.title}, ${summary.summary}",
        openLabel = openLabel,
        onOpen = onOpen,
        titleEndPadding = 26.dp,
        modifier = Modifier
            .testTag("pasted-text-card")
            .height(height)
            .clip(RoundedCornerShape(radius))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) { iconSize ->
        OpenCodeIcon(SFSymbol.DocPlaintext, contentDescription = null, size = iconSize, tint = OpenCodeTheme.colors.secondaryText)
        TwoLineCardDetail(summary.length)
    }
}

@Composable
internal fun rememberCommentingQuote(
    store: StoreOf<SessionFeature.State, SessionFeature.Action>,
    host: SessionComposerHost,
): ComposerQuote? {
    val quotes by store.observe { it.pendingQuotes }
    val requestedID by store.observe { it.quoteCommentRequest }
    var handledRequest by remember { mutableStateOf(requestedID) }
    LaunchedEffect(requestedID) {
        if (requestedID == null || requestedID == handledRequest) return@LaunchedEffect
        handledRequest = requestedID
        if (!host.isCatchUpCard && !host.floatingCallCovers) {
            host.commentingQuoteID = requestedID
        }
    }
    val openedID = host.commentingQuoteID
    val quote = quotes.firstOrNull { it.id == openedID }
    LaunchedEffect(openedID, quote == null) {
        if (openedID != null && quote == null) {
            host.commentingQuoteID = null
        } else if (quote != null) {
            host.messageFieldFocused = false
        }
    }
    return quote
}

@Composable
internal fun QuoteCommentComposer(
    quote: ComposerQuote?,
    onKeep: (id: String, comment: String) -> Unit,
    onSave: (id: String, comment: String) -> Unit,
    onCancel: () -> Unit,
) {
    var shown by remember { mutableStateOf(quote) }
    var focused by remember { mutableStateOf(false) }
    if (quote != null) shown = quote
    val current = shown ?: return
    val open = quote != null
    // Stay attached until Message takes focus so disposing the field doesn't drop the keyboard.
    LaunchedEffect(open, focused) {
        if (!open) {
            if (focused) delay(300)
            shown = null
        }
    }

    val field = remember(current.id) {
        TextFieldState(current.comment.orEmpty()).apply { edit { placeCursorAtEnd() } }
    }
    val currentOnKeep by rememberUpdatedState(onKeep)
    val currentOnSave by rememberUpdatedState(onSave)
    val currentOnCancel by rememberUpdatedState(onCancel)
    var active by remember { mutableStateOf<Pair<ComposerQuote, TextFieldState>?>(null) }
    LaunchedEffect(current.id, open) {
        if (!open) {
            active = null
            return@LaunchedEffect
        }
        val previous = active
        if (previous != null && previous.first.id != current.id) {
            val typed = previous.second.text.toString()
            if (typed.trim() != previous.first.comment.orEmpty().trim()) {
                currentOnKeep(previous.first.id, typed)
            }
        }
        active = current to field
    }

    OverlayBackHandler(enabled = open, onBack = { if (open) currentOnCancel() })

    Box(
        if (open) {
            Modifier.fillMaxWidth()
        } else {
            Modifier.layout { _, _ -> layout(0, 0) {} }.clearAndSetSemantics {}
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(ComposerTunables.cornerRadius.dp))
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 4.dp),
        ) {
            QuotePreview(
                current.text,
                modifier = Modifier.fillMaxWidth().padding(end = 12.dp, bottom = 4.dp),
                maxLines = 4,
            )
            CommentField(
                field = field,
                saved = current.comment.orEmpty(),
                onFocusedChange = { focused = it },
                onSave = { if (open) currentOnSave(current.id, field.text.toString()) },
                onCancel = { if (open) currentOnCancel() },
            )
        }
    }
}

@Composable
private fun CommentField(
    field: TextFieldState,
    saved: String,
    onFocusedChange: (Boolean) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(field) {
        focus.requestFocus()
        keyboard?.show()
    }
    val placeholder = stringResource(R.string.session_quote_comment_placeholder)
    val cancelLabel = stringResource(CoreR.string.common_cancel)
    val hasText = field.text.isNotBlank()
    val changed = field.text.toString().trim() != saved.trim()
    val saveLabel = when {
        saved.isNotBlank() -> stringResource(CoreR.string.common_save)
        hasText -> stringResource(TranscriptR.string.transcript_quote_add_comment)
        else -> stringResource(CoreR.string.common_done)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = OpenCodeMinTapTarget),
        verticalAlignment = Alignment.Bottom,
    ) {
        Box(
            Modifier
                .weight(1f)
                .heightIn(min = OpenCodeMinTapTarget)
                .padding(vertical = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (field.text.isEmpty()) {
                Text(
                    placeholder,
                    style = OpenCodeTextStyles.body,
                    color = colors.tertiaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            BasicTextField(
                state = field,
                textStyle = OpenCodeTextStyles.body.copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 4),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                onKeyboardAction = { onSave() },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focus)
                    .onFocusChanged { onFocusedChange(it.isFocused) }
                    .onPreviewKeyEvent { event ->
                        val saves = event.key == Key.Enter && !event.isShiftPressed
                        if (saves && event.type == KeyEventType.KeyDown) onSave()
                        saves
                    }
                    .semantics { contentDescription = placeholder },
            )
        }
        Box(
            Modifier
                .clickable(role = Role.Button, onClickLabel = cancelLabel, onClick = onCancel)
                .openCodeTapTarget()
                .semantics { contentDescription = cancelLabel },
            contentAlignment = Alignment.Center,
        ) {
            OpenCodeIcon(SFSymbol.Xmark, contentDescription = null, size = 18.dp, tint = colors.secondaryText)
        }
        val emphasized = hasText || changed
        Box(
            Modifier
                .clickable(role = Role.Button, onClickLabel = saveLabel, onClick = onSave)
                .openCodeTapTarget()
                .semantics { contentDescription = saveLabel },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(ComposerTunables.buttonDiameter.dp)
                    .clip(OpenCodeShape.control)
                    .background(OpenCodeSurfaces.neutralFill)
                    .then(if (emphasized) Modifier.openCodeHairline(OpenCodeShape.control) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                OpenCodeIcon(
                    SFSymbol.Checkmark,
                    contentDescription = null,
                    size = 18.dp,
                    tint = if (emphasized) colors.text else colors.secondaryText,
                )
            }
        }
    }
}

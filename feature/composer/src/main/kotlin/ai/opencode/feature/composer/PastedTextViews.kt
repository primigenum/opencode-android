package ai.opencode.feature.composer

import ai.opencode.core.R as CoreR
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticEffect
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.OpenCodeTopBar
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.rememberOverscrollIfContentScrolls
import ai.opencode.feature.media.LocalMediaViewer
import ai.opencode.server.model.PastedText
import ai.opencode.server.model.PastedTextSummary
import android.graphics.text.LineBreaker
import android.text.Editable
import android.text.InputType
import android.text.Layout
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The whole paste, with Copy and Share. Pending composer pastes (with [onSave] and
 * [PastedTextSummary.isEditable]) open directly in an editable text view without raising the
 * keyboard until tapped. Read-only pastes show numbered lines (wrapped, or not), built off the main
 * thread; past the code viewer's 2 MB limit, or with a line longer than 16 KB, as plain selectable
 * text laid out a chunk at a time.
 *
 * Copy and Share go through the caller ([onCopy] → `PasteboardClient`, [onShare] → the share
 * sheet); the viewer only shows “Copied” for 1.5 s and plays `tap`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PastedTextViewer(
    text: String,
    summary: PastedTextSummary,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    onSave: ((String) -> Boolean)? = null,
) {
    val isEditable = onSave != null && summary.isEditable
    val viewer = LocalMediaViewer.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val editor = remember(text) { PastedTextEditorBuffer() }
    var document by remember(text) { mutableStateOf<PastedTextDocument?>(null) }
    var wrapsLines by remember { mutableStateOf(true) }
    var copied by remember { mutableStateOf(false) }
    var copyPresses by remember { mutableIntStateOf(0) }
    var isDirty by remember(text) { mutableStateOf(false) }
    var isEditing by remember(text) { mutableStateOf(false) }
    var isConfirmingDiscard by remember(text) { mutableStateOf(false) }
    var saveFailed by remember(text) { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }

    fun close() {
        editor.endEditing()
        keyboard?.hide()
        focus.clearFocus(force = true)
        onDone()
    }

    fun cancelTapped() {
        if (moreOpen) {
            moreOpen = false
            return
        }
        if (!isDirty || editor.currentText(text) == text) {
            close()
            return
        }
        isConfirmingDiscard = true
    }

    fun copyCurrentText() {
        copyPresses += 1
        onCopy(if (isEditable) editor.currentText(text) else text)
        copied = true
    }

    fun shareCurrentText() {
        onShare(if (isEditable) editor.currentText(text) else text)
    }

    fun save() {
        if (!editor.commit(text, onSave)) {
            saveFailed = true
            return
        }
        close()
    }

    val blocksInteractiveDismiss = isEditable && (isDirty || isEditing || moreOpen)
    val interceptsBack = isEditable && (isDirty || moreOpen)
    val currentCancel by rememberUpdatedState(::cancelTapped)
    DisposableEffect(viewer, blocksInteractiveDismiss, interceptsBack) {
        if (viewer != null) {
            viewer.isInteractiveDismissDisabled = blocksInteractiveDismiss
            viewer.onBack = if (interceptsBack) ({ currentCancel() }) else null
        }
        onDispose {
            if (viewer != null) {
                viewer.isInteractiveDismissDisabled = false
                viewer.onBack = null
            }
        }
    }

    HapticEffect(Haptic.tap, copyPresses) { _, new -> new > 0 }
    LaunchedEffect(isDirty) {
        if (!isDirty) {
            isConfirmingDiscard = false
            moreOpen = false
        }
    }
    LaunchedEffect(copied) {
        if (!copied) return@LaunchedEffect
        delay(1_500)
        copied = false
    }
    LaunchedEffect(text, isEditable) {
        if (!isEditable && document == null) {
            document = withContext(Dispatchers.Default) { PastedTextDocument.make(text, summary.opensAsPlainText) }
        }
    }
    Scaffold(
        modifier = modifier.semantics { testTag = "pasted-text-viewer" },
        containerColor = OpenCodeTheme.colors.canvas,
        topBar = {
            OpenCodeTopBar(
                centerTitle = true,
                title = {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.semantics(mergeDescendants = true) { heading() },
                    ) {
                        Text(PastedText.title, style = OpenCodeTextStyles.headline, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (isDirty) stringResource(R.string.composer_pasted_text_edited) else summary.summary,
                            style = OpenCodeTextStyles.caption1,
                            color = OpenCodeTheme.colors.secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigation = {
                    if (isDirty) {
                        TextButton(onClick = ::cancelTapped, modifier = Modifier.semantics { testTag = "pasted-text-cancel" }) {
                            Text(stringResource(CoreR.string.common_cancel))
                        }
                    } else {
                        TextButton(onClick = ::close, modifier = Modifier.semantics { testTag = "pasted-text-done" }) {
                            Text(stringResource(CoreR.string.common_done))
                        }
                    }
                },
                actions = {
                    if (isDirty) {
                        Box {
                            IconButton(
                                onClick = { moreOpen = true },
                                modifier = Modifier.semantics { testTag = "pasted-text-more" },
                            ) {
                                OpenCodeIcon(
                                    SFSymbol.Ellipsis,
                                    contentDescription = stringResource(R.string.composer_pasted_text_more_description),
                                )
                            }
                            DropdownMenu(
                                expanded = moreOpen,
                                onDismissRequest = { moreOpen = false },
                                properties = PopupProperties(focusable = false),
                            ) {
                                if (!summary.opensAsPlainText) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (wrapsLines) {
                                                    stringResource(R.string.composer_pasted_text_unwrap_description)
                                                } else {
                                                    stringResource(R.string.composer_pasted_text_wrap_description)
                                                },
                                            )
                                        },
                                        leadingIcon = {
                                            OpenCodeIcon(
                                                if (wrapsLines) SFSymbol.ArrowLeftAndRightTextVertical else SFSymbol.TextWordSpacing,
                                                contentDescription = null,
                                            )
                                        },
                                        onClick = {
                                            moreOpen = false
                                            wrapsLines = !wrapsLines
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = {
                                        Text(if (copied) stringResource(CoreR.string.common_copied) else stringResource(CoreR.string.common_copy))
                                    },
                                    leadingIcon = {
                                        OpenCodeIcon(if (copied) SFSymbol.Checkmark else SFSymbol.DocOnDoc, contentDescription = null)
                                    },
                                    onClick = {
                                        moreOpen = false
                                        copyCurrentText()
                                    },
                                    modifier = Modifier.semantics { testTag = "pasted-text-copy" },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(CoreR.string.common_share)) },
                                    leadingIcon = { OpenCodeIcon(SFSymbol.SquareAndArrowUp, contentDescription = null) },
                                    onClick = {
                                        moreOpen = false
                                        shareCurrentText()
                                    },
                                )
                            }
                        }
                        TextButton(onClick = ::save, modifier = Modifier.semantics { testTag = "pasted-text-done" }) {
                            Text(stringResource(CoreR.string.common_done))
                        }
                    } else {
                        if (!summary.opensAsPlainText) {
                            IconButton(onClick = { wrapsLines = !wrapsLines }) {
                                OpenCodeIcon(
                                    if (wrapsLines) SFSymbol.ArrowLeftAndRightTextVertical else SFSymbol.TextWordSpacing,
                                    contentDescription = if (wrapsLines) stringResource(R.string.composer_pasted_text_unwrap_description) else stringResource(R.string.composer_pasted_text_wrap_description),
                                )
                            }
                        }
                        IconButton(
                            onClick = ::copyCurrentText,
                            modifier = Modifier.semantics { testTag = "pasted-text-copy" },
                        ) {
                            OpenCodeIcon(
                                if (copied) SFSymbol.Checkmark else SFSymbol.DocOnDoc,
                                contentDescription = if (copied) stringResource(CoreR.string.common_copied) else stringResource(CoreR.string.common_copy),
                            )
                        }
                        IconButton(onClick = ::shareCurrentText) {
                            OpenCodeIcon(SFSymbol.SquareAndArrowUp, contentDescription = stringResource(CoreR.string.common_share))
                        }
                    }
                },
            )
        },
    ) { padding ->
        val current = document
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
        ) {
            when {
                isEditable -> EditableTextContent(
                    text = text,
                    wrapsLines = wrapsLines,
                    buffer = editor,
                    onDirtyChange = { isDirty = it },
                    onEditingChange = { isEditing = it },
                )
                current == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                summary.opensAsPlainText -> Box(Modifier.semantics { testTag = "pasted-text-plain" }) { PlainTextContent(current) }
                else -> NumberedTextContent(current, wrapsLines)
            }
        }
    }

    if (isConfirmingDiscard) {
        OpenCodeAlertDialog(
            onDismissRequest = { isConfirmingDiscard = false },
            title = { Text(stringResource(R.string.composer_pasted_text_discard_title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        isConfirmingDiscard = false
                        close()
                    },
                ) {
                    Text(stringResource(R.string.composer_pasted_text_discard_confirm), color = OpenCodeTheme.colors.destructive)
                }
            },
            dismissButton = {
                TextButton(onClick = { isConfirmingDiscard = false }) {
                    Text(stringResource(R.string.composer_pasted_text_keep_editing))
                }
            },
        )
    }

    if (saveFailed) {
        OpenCodeAlertDialog(
            onDismissRequest = { saveFailed = false },
            title = { Text(stringResource(R.string.composer_pasted_text_save_failed_title)) },
            text = { Text(stringResource(R.string.composer_pasted_text_save_failed_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        copyCurrentText()
                        saveFailed = false
                    },
                ) {
                    Text(stringResource(R.string.composer_pasted_text_copy_text))
                }
            },
            dismissButton = {
                TextButton(onClick = { saveFailed = false }) {
                    Text(stringResource(CoreR.string.common_ok))
                }
            },
        )
    }
}

internal class PastedTextEditorBuffer {
    var editText: EditText? = null
    var isDirty: Boolean = false

    fun currentText(fallback: String): String = editText?.text?.toString() ?: fallback

    fun commit(original: String, onSave: ((String) -> Boolean)?): Boolean {
        val current = currentText(original)
        if (current == original || onSave == null) return true
        return onSave(current)
    }

    fun endEditing() {
        editText?.clearFocus()
    }

    companion object {
        const val EXACT_COMPARE_CHAR_LIMIT = 64 * 1024

        fun isDirty(current: CharSequence, original: String): Boolean {
            if (current.length != original.length) return true
            if (original.length > EXACT_COMPARE_CHAR_LIMIT) return true
            return !current.contentEquals(original)
        }
    }
}

// Native EditText clips drawing to the visible viewport and uses DynamicLayout; Compose's
// BasicTextField draws every line on each draw and cursor blink.
@Composable
private fun EditableTextContent(
    text: String,
    wrapsLines: Boolean,
    buffer: PastedTextEditorBuffer,
    onDirtyChange: (Boolean) -> Unit,
    onEditingChange: (Boolean) -> Unit,
) {
    val density = LocalDensity.current
    val style = OpenCodeTextStyles.footnote
    val fontSizeSp = style.fontSize.value
    val lineHeightPx = with(density) { style.lineHeight.roundToPx() }
    val paddingPx = with(density) { 12.dp.roundToPx() }
    val textColor = OpenCodeTheme.colors.text.toArgb()
    val selection = OpenCodeTheme.colors.selection
    val cursorColor = selection.toArgb()
    val highlightColor = selection.copy(alpha = 0.3f).toArgb()
    val currentOnDirtyChange by rememberUpdatedState(onDirtyChange)
    val currentOnEditingChange by rememberUpdatedState(onEditingChange)

    AndroidView(
        factory = { context ->
            EditText(context).apply {
                background = null
                // Avoid saving large pasted buffers into the Activity's instance-state Bundle.
                isSaveEnabled = false
                gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
                typeface = context.resources.getFont(CoreR.font.openmono_regular)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
                lineHeight = lineHeightPx
                setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
                isVerticalScrollBarEnabled = true
                scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                breakStrategy = LineBreaker.BREAK_STRATEGY_SIMPLE
                hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                setHorizontallyScrolling(!wrapsLines)
                isHorizontalScrollBarEnabled = !wrapsLines
                setText(text)
                setOnFocusChangeListener { _, hasFocus -> currentOnEditingChange(hasFocus) }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        val dirty = PastedTextEditorBuffer.isDirty(s ?: "", text)
                        if (dirty != buffer.isDirty) {
                            buffer.isDirty = dirty
                            currentOnDirtyChange(dirty)
                        }
                    }
                })
                buffer.editText = this
            }
        },
        update = { view ->
            view.setTextColor(textColor)
            view.highlightColor = highlightColor
            view.textCursorDrawable?.mutate()?.setTint(cursorColor)
            if (view.lineHeight != lineHeightPx) view.lineHeight = lineHeightPx
            val scrollHorizontally = !wrapsLines
            if (view.isHorizontalScrollBarEnabled != scrollHorizontally) {
                view.setHorizontallyScrolling(scrollHorizontally)
                view.isHorizontalScrollBarEnabled = scrollHorizontally
                if (!scrollHorizontally) view.scrollTo(0, view.scrollY)
            }
            buffer.editText = view
        },
        modifier = Modifier
            .fillMaxSize()
            .semantics { testTag = "pasted-text-plain" },
    )
}

/** Plain lines, never highlighted; very long lines are split into chunks so only what's on screen is laid out. */
private class PastedTextDocument(val lines: List<String>, val chunks: List<String>) {
    companion object {
        /** The plain view's unit of layout: lines joined up to about this many characters. */
        private const val CHUNK_CHARACTERS = 4_096

        fun make(text: String, plain: Boolean): PastedTextDocument {
            if (!plain) {
                val lines = text.split("\n").let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }
                return PastedTextDocument(lines, emptyList())
            }
            val chunks = ArrayList<String>()
            var start = 0
            while (start < text.length) {
                var end = minOf(text.length, start + CHUNK_CHARACTERS)
                // Prefer to break after a newline; never inside a surrogate pair.
                val newline = text.lastIndexOf('\n', end - 1)
                if (end < text.length && newline >= start) end = newline + 1
                if (end < text.length && Character.isHighSurrogate(text[end - 1])) end -= 1
                chunks += text.substring(start, end)
                start = end
            }
            return PastedTextDocument(emptyList(), chunks)
        }
    }
}

@Composable
private fun NumberedTextContent(document: PastedTextDocument, wrapsLines: Boolean) {
    val codeStyle = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace, textDirection = TextDirection.Ltr)
    val numberWidth = (document.lines.size.toString().length * 8 + 8).dp
    val horizontal = rememberScrollState()
    val list = rememberLazyListState()
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
    SelectionContainer {
        LazyColumn(
            state = list,
            overscrollEffect = rememberOverscrollIfContentScrolls(list),
            contentPadding = PaddingValues(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .then(if (wrapsLines) Modifier else Modifier.horizontalScroll(horizontal)),
        ) {
            itemsIndexed(document.lines) { index, line ->
                Row(Modifier.then(if (wrapsLines) Modifier.fillMaxWidth() else Modifier)) {
                    Text(
                        (index + 1).toString(),
                        style = codeStyle,
                        color = OpenCodeTheme.colors.tertiaryText,
                        modifier = Modifier.width(numberWidth).semantics { contentDescription = "" },
                        softWrap = false,
                    )
                    Text(
                        line,
                        style = codeStyle,
                        color = OpenCodeTheme.colors.text,
                        softWrap = wrapsLines,
                        modifier = if (wrapsLines) Modifier.weight(1f) else Modifier,
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun PlainTextContent(document: PastedTextDocument) {
    val codeStyle = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace)
    val list = rememberLazyListState()
    SelectionContainer {
        LazyColumn(
            state = list,
            overscrollEffect = rememberOverscrollIfContentScrolls(list),
            contentPadding = PaddingValues(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(document.chunks) { _, chunk ->
                Text(chunk.removeSuffix("\n"), style = codeStyle, color = OpenCodeTheme.colors.text, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

package ai.opencode.feature.session

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeErrorText
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.feature.composer.OpenCodeBottomSheet
import ai.opencode.server.model.OpenCodePtyStatus
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * A live terminal over the session's folder: the folder's PTYs as tabs, the selected PTY's
 * rendered output, the keys a shell needs beyond the keyboard, and a command bar.
 *
 * @param onClose Close (or swipe away): the parent dismisses the presentation (quietly).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalView(
    store: StoreOf<TerminalFeature.State, TerminalFeature.Action>,
    onClose: () -> Unit,
) {
    val state by store.collectState()
    val lifecycleOwner = LocalLifecycleOwner.current
    // Connects only while the sheet is on screen and the app is in front.
    DisposableEffect(store, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> store.send(TerminalFeature.Action.Task)
                Lifecycle.Event.ON_STOP -> store.send(TerminalFeature.Action.TaskEnded)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            store.send(TerminalFeature.Action.Task)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            store.send(TerminalFeature.Action.TaskEnded)
        }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    OpenCodeBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        modifier = Modifier.testTag("terminal-sheet"),
    ) {
        Column(Modifier.fillMaxSize().testTag("terminal")) {
            Toolbar(state, onClose, send = store::send)
            if (state.error != null) {
                OpenCodeErrorText(state.error!!, Modifier.fillMaxWidth().padding(horizontal = 16.dp), style = OpenCodeTextStyles.caption1)
            }
            TabBar(state, send = store::send)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                OutputPane(state)
            }
            QuickKeysBar(onKey = { store.send(TerminalFeature.Action.QuickKeyTapped(it)) })
            CommandBar(state, send = store::send)
        }
    }
}

@Composable
private fun Toolbar(
    state: TerminalFeature.State,
    onClose: () -> Unit,
    send: (TerminalFeature.Action) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OpenCodeIconButton(
            SFSymbol.Xmark,
            contentDescription = stringResource(CoreR.string.common_close),
            onClick = onClose,
            style = OpenCodeIconButtonStyle.Standard,
            modifier = Modifier.testTag("terminal-close"),
        )
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            Text(
                stringResource(R.string.session_terminal_title),
                style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = OpenCodeTheme.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            val subtitle = subtitle(state)
            if (subtitle.isNotEmpty()) {
                Text(
                    subtitle,
                    style = OpenCodeTextStyles.caption1,
                    color = OpenCodeTheme.colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
        }
        if (!state.isConnected && !state.isConnecting) {
            OpenCodeIconButton(
                SFSymbol.ArrowClockwise,
                contentDescription = stringResource(CoreR.string.common_retry),
                onClick = { send(TerminalFeature.Action.ReconnectTapped) },
                style = OpenCodeIconButtonStyle.Standard,
                modifier = Modifier.testTag("terminal-reconnect"),
            )
        }
        OpenCodeIconButton(
            if (state.hasCopiedOutput) SFSymbol.Checkmark else SFSymbol.SquareOnSquare,
            contentDescription = if (state.hasCopiedOutput) {
                stringResource(CoreR.string.common_copied)
            } else {
                stringResource(R.string.session_shell_copy_output)
            },
            onClick = { send(TerminalFeature.Action.CopyOutputTapped) },
            style = OpenCodeIconButtonStyle.Standard,
            enabled = state.output.isNotEmpty(),
        )
        OpenCodeIconButton(
            SFSymbol.SquareAndArrowUp,
            contentDescription = stringResource(R.string.session_shell_share_output),
            onClick = { send(TerminalFeature.Action.ShareOutputTapped) },
            style = OpenCodeIconButtonStyle.Standard,
            enabled = state.output.isNotEmpty(),
        )
        OpenCodeIconButton(
            SFSymbol.StopFill,
            contentDescription = stringResource(R.string.session_shell_stop),
            onClick = { send(TerminalFeature.Action.StopCurrentTapped) },
            style = OpenCodeIconButtonStyle.Standard,
            enabled = state.selectedPtyID != null,
            modifier = Modifier.testTag("terminal-stop"),
        )
    }
}

/** `folder · Running · 4312`: where it runs, whether it does, and the process. */
@Composable
private fun subtitle(state: TerminalFeature.State): String {
    val pty = state.selectedPty
    val cwd = pty?.cwd?.takeIf { it.isNotBlank() } ?: state.directory
    val folder = cwd.trimEnd('/').substringAfterLast('/').ifEmpty { cwd }
    val status = when {
        pty == null -> null
        state.isConnecting -> stringResource(R.string.session_shell_status_stopping)
        pty.status == OpenCodePtyStatus.Running -> stringResource(R.string.session_activity_running_description)
        else -> stringResource(R.string.session_shell_status_exited)
    }
    val pid = pty?.pid?.takeIf { it > 0 }?.toString()
    return listOfNotNull(folder.takeIf { it.isNotEmpty() }, status, pid).joinToString(" · ")
}

/** The folder's PTYs, with the new-tab control at the end. */
@Composable
private fun TabBar(state: TerminalFeature.State, send: (TerminalFeature.Action) -> Unit) {
    if (state.ptys.isEmpty() && state.isLoading) return
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(state.ptys, key = { it.id }) { pty ->
            PtyTab(
                label = ttyLabel(pty),
                isRunning = pty.status == OpenCodePtyStatus.Running,
                isSelected = pty.id == state.selectedPtyID,
                onClick = { send(TerminalFeature.Action.TabSelected(pty.id)) },
            )
        }
        item {
            OpenCodeIconButton(
                SFSymbol.Plus,
                contentDescription = stringResource(CoreR.string.common_add),
                onClick = { send(TerminalFeature.Action.NewTabTapped) },
                style = OpenCodeIconButtonStyle.Standard,
                iconSize = 20.dp,
                modifier = Modifier.testTag("terminal-new-tab"),
            )
        }
    }
}

@Composable
private fun PtyTab(label: String, isRunning: Boolean, isSelected: Boolean, onClick: () -> Unit) {
    val shape = OpenCodeShape.control
    val border = if (isSelected) OpenCodeTheme.colors.selection else OpenCodeTheme.colors.border
    Row(
        Modifier
            .clip(shape)
            .background(if (isSelected) OpenCodeTheme.colors.selection.copy(alpha = 0.16f) else OpenCodeSurfaces.neutralFill)
            .border(1.dp, border, shape)
            .clickable(onClick = onClick)
            .openCodeTapTarget()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(OpenCodeShape.circle)
                .background(if (isRunning) terminalGreen else OpenCodeTheme.colors.tertiaryText),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            label,
            style = OpenCodeTextStyles.footnote,
            color = OpenCodeTheme.colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OutputPane(state: TerminalFeature.State) {
    when {
        state.output.isNotEmpty() -> TerminalOutput(state.output)
        state.isLoading || state.isConnecting -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        else -> OpenCodeContentUnavailable(
            SFSymbol.Terminal,
            stringResource(R.string.session_shell_no_output_yet_title),
            Modifier.fillMaxSize(),
            description = stringResource(R.string.session_shell_no_output_yet_message),
        )
    }
}

/**
 * The rendered screen, monospaced and selectable. New output follows the bottom unless the
 * reader scrolled up; the button brings them back.
 */
@Composable
private fun TerminalOutput(output: String) {
    val lines = remember(output) { output.split('\n') }
    val listState = rememberLazyListState()
    var isFollowing by remember { mutableStateOf(true) }
    var userScrolling by remember { mutableStateOf(false) }
    val followThreshold = with(LocalDensity.current) { 32.dp.toPx() }

    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) userScrolling = true }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { if (!it) userScrolling = false }
    }
    LaunchedEffect(listState, followThreshold) {
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            val distance = when {
                last == null -> 0f
                last.index < info.totalItemsCount - 1 -> Float.MAX_VALUE
                else -> (last.offset + last.size - info.viewportEndOffset + info.afterContentPadding).toFloat()
            }
            distance < followThreshold
        }.distinctUntilChanged().collect {
            if (userScrolling && it != isFollowing) isFollowing = it
        }
    }
    LaunchedEffect(lines.size, isFollowing) {
        if (isFollowing && lines.isNotEmpty()) listState.scrollToItem(lines.lastIndex)
    }
    val style = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace, fontSize = 13.sp, color = OpenCodeTheme.colors.text)
    val terminalOutputDescription = stringResource(R.string.session_terminal_output_description)
    Box(Modifier.fillMaxSize()) {
        SelectionContainer {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("terminal-output")
                    .semantics { contentDescription = terminalOutputDescription },
            ) {
                itemsIndexed(lines) { _, line ->
                    Text(line, style = style, softWrap = true)
                }
            }
        }
        if (!isFollowing && lines.isNotEmpty()) {
            OpenCodeIconButton(
                SFSymbol.ArrowDown,
                contentDescription = stringResource(R.string.session_scroll_to_latest_description),
                onClick = { isFollowing = true },
                iconSize = 20.dp,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).testTag("terminal-scroll-to-latest"),
            )
        }
    }
}

/** The keys a shell needs that the soft keyboard can't send; labels are universal. */
private val quickKeys = listOf(
    "Ctrl+C" to "\u0003",
    "Ctrl+D" to "\u0004",
    "Ctrl+L" to "\u000c",
    "Tab" to "\t",
    "Esc" to "\u001b",
    "↑" to "\u001b[A",
    "↓" to "\u001b[B",
    "←" to "\u001b[D",
    "→" to "\u001b[C",
)

@Composable
private fun QuickKeysBar(onKey: (String) -> Unit) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(quickKeys) { (label, sequence) ->
            val shape = OpenCodeShape.control
            Box(
                Modifier
                    .clip(shape)
                    .background(OpenCodeSurfaces.neutralFill)
                    .border(1.dp, OpenCodeTheme.colors.border, shape)
                    .clickable { onKey(sequence) }
                    .openCodeTapTarget()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    label,
                    style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                    color = OpenCodeTheme.colors.text,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun CommandBar(state: TerminalFeature.State, send: (TerminalFeature.Action) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OpenCodeTextField(
            value = state.input,
            onValueChange = { send(TerminalFeature.Action.InputChanged(it)) },
            modifier = Modifier.weight(1f),
            singleLine = true,
            textStyle = OpenCodeTextStyles.callout.copy(fontFamily = OpenCodeFonts.monospace),
            leadingIcon = {
                Text(
                    "$",
                    style = OpenCodeTextStyles.callout.copy(fontFamily = OpenCodeFonts.monospace),
                    color = OpenCodeTheme.colors.tertiaryText,
                )
            },
            trailingIcon = {
                OpenCodeIconButton(
                    SFSymbol.Paperplane,
                    contentDescription = stringResource(CoreR.string.common_send),
                    onClick = { send(TerminalFeature.Action.SendInputTapped) },
                    style = OpenCodeIconButtonStyle.Standard,
                    iconSize = 20.dp,
                    enabled = state.selectedPtyID != null,
                    modifier = Modifier.testTag("terminal-send"),
                )
            },
            keyboardOptions = KeyboardOptions(
                imeAction = ImeAction.Send,
                autoCorrectEnabled = false,
                capitalization = KeyboardCapitalization.None,
            ),
            keyboardActions = KeyboardActions(onSend = { send(TerminalFeature.Action.SendInputTapped) }),
        )
    }
}

private val terminalGreen = Color(0xFF34C759)

package ai.opencode.feature.session

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconSize
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.OpenCodeTopBar
import ai.opencode.core.ui.OpenCodeTopBarBackButton
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.feature.media.AgentFileChecks
import ai.opencode.feature.media.AgentImageKey
import ai.opencode.feature.media.AgentImagePreviews
import ai.opencode.feature.media.AgentImageThumbnails
import ai.opencode.feature.media.CachedImage
import ai.opencode.feature.media.LocalMediaPresenter
import ai.opencode.feature.media.MediaExportNotice
import ai.opencode.feature.media.MermaidTheme
import ai.opencode.feature.media.TranscriptMetrics
import ai.opencode.feature.media.mediaZoomSource
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.transcript.TranscriptAction
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.model.OpenCodeTranscriptItem
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import ai.opencode.core.R as CoreR
import ai.opencode.feature.media.R as MediaR
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import ai.opencode.feature.media.AgentImageViewport
import ai.opencode.feature.media.AgentImageVisibility
import ai.opencode.feature.media.LocalAgentImageViewport
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import ai.opencode.core.dependencies.DateClient
import ai.opencode.feature.media.AgentImageMarker
import ai.opencode.feature.media.AgentImageSighting
import ai.opencode.feature.media.MediaPoster
import ai.opencode.feature.media.MediaPosterClient
import ai.opencode.feature.media.fileReadRequest
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.opencode.core.motion.Motion
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.PageTransitions
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.SFSymbol
import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import ai.opencode.core.ui.drawerPanHorizontalScroller
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.ui.unit.lerp
import androidx.compose.foundation.shape.CircleShape

/** What the Media tab shows while its window is, or isn't, there. */
internal enum class SessionMediaWindowMode {
    /** The paged window's items. */
    window,

    /** No window yet and a scan is in flight: a spinner. */
    loading,

    /** An undone turn, or no window at all: the transcript's media. */
    fallback,
}

/**
 * [reverted] always falls back: an undone turn hides media, even from a window scanned before the
 * revert arrived. Otherwise the window wins; a scan with no window yet shows its spinner.
 */
internal fun sessionMediaWindowMode(reverted: Boolean, hasWindow: Boolean, loading: Boolean): SessionMediaWindowMode = when {
    reverted -> SessionMediaWindowMode.fallback
    hasWindow -> SessionMediaWindowMode.window
    loading -> SessionMediaWindowMode.loading
    else -> SessionMediaWindowMode.fallback
}

/**
 * Groups the reply cards, window file cards and temporary-file cards to check under the folder
 * of the source that produced them; legacy refs fall back to the session's folder.
 */
internal fun sessionMediaCheckGroups(
    rootDirectory: String?,
    replyFiles: List<AgentFileReference>,
    windowItems: List<SessionMedia.Item>,
    fallbackDirectory: String?,
): Map<String, List<AgentFileReference>> {
    val groups = LinkedHashMap<String, MutableList<AgentFileReference>>()
    fun add(directory: String?, files: List<AgentFileReference>) {
        if (directory == null) return
        val checkable = files.filter { AgentFileChecks.checks(it, directory) }
        if (checkable.isNotEmpty()) groups.getOrPut(directory) { mutableListOf() } += checkable
    }
    add(rootDirectory, replyFiles)
    for (item in windowItems) {
        if (!item.needsCheck) continue
        val reference = (item.content as? SessionMedia.Content.File)?.reference ?: continue
        add(item.directoryOr(fallbackDirectory), listOf(reference))
    }
    return groups.mapValues { (_, files) -> files.distinctBy { it.path } }
}

/** What Session Media reads from the session while it's open. */
@Immutable
private data class SessionMediaModel(
    val items: List<OpenCodeTranscriptItem>,
    val server: OpenCodeServer,
    val directory: String?,
    val hasEarlier: Boolean,
    val isLoadingEarlier: Boolean,
    /** The last older page failed; the button tries again. */
    val earlierFailed: Boolean,
    /** The last Load Earlier brought nothing for this tab. */
    val earlierNothingNew: Boolean,
    /** The Media tab's paged window, newest first, with the cursors the next read starts from. */
    val windowItems: List<SessionMediaRef> = emptyList(),
    val windowPresent: Boolean = false,
    val windowLoading: Boolean = false,
    val windowFailed: Boolean = false,
    val windowCanLoadMore: Boolean = false,
    /** An undone turn: Media shows the transcript, never the window. */
    val windowReverted: Boolean = false,
) {
    val windowMode: SessionMediaWindowMode
        get() = sessionMediaWindowMode(reverted = windowReverted, hasWindow = windowPresent, loading = windowLoading)

    companion object {
        fun from(state: State) = SessionMediaModel(
            items = state.sessionMediaItems,
            server = state.server,
            directory = state.session?.directory,
            hasEarlier = state.hasEarlierItems && state.earlierHistory != State.EarlierHistory.Exhausted,
            isLoadingEarlier = state.isLoadingEarlier,
            earlierFailed = state.earlierHistoryError != null || state.earlierHistoryRetriesOnReconnect,
            earlierNothingNew = state.sessionMediaNothingNew,
            windowItems = state.sessionMediaWindow?.items.orEmpty(),
            windowPresent = state.sessionMediaWindow != null,
            windowLoading = state.sessionMediaWindowLoading,
            windowFailed = state.sessionMediaWindow?.failed == true,
            windowCanLoadMore = state.sessionMediaWindow?.canLoadMore == true,
            windowReverted = state.session?.revertMessageID != null,
        )
    }
}

/**
 * Session Media: the session's attachments, files, media and web links as one list of cards over
 * the session, filtered All, Files or Links. A card opens what the transcript's would: the viewer
 * (which flies from the card and lands back on it) or the link's browser. Back closes it.
 */
@Composable
internal fun SessionMediaPage(store: StoreOf<State, Action>, modifier: Modifier = Modifier) {
    val filter by store.observe { it.sessionMediaFilter }
    val selection by store.observe { it.sessionMediaSelection }
    val notice by store.observe { it.sessionMediaNotice }
    val selecting = selection.isNotEmpty()
    val reducedMotion = rememberReduceMotion()
    val host = LocalSessionComposerHost.current
    val isOpen = filter != null
    LaunchedEffect(isOpen) { if (isOpen) host?.dismissComposerKeyboard() }
    val backProgress = remember { Animatable(0f) }
    var backEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(isOpen) { if (isOpen) backProgress.snapTo(0f) }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(3_000)
            store.send(Action.SessionMediaNoticeDismissed)
        }
    }
    PredictiveBackHandler(enabled = isOpen && !selecting) { events ->
        try {
            events.collect { event ->
                backEdge = event.swipeEdge
                backProgress.snapTo(event.progress)
            }
            store.send(Action.SessionMediaDismissed)
        } catch (cancel: CancellationException) {
            scope.launch { backProgress.animateTo(0f) }
            throw cancel
        }
    }
    BackHandler(enabled = isOpen && selecting) { store.send(Action.SessionMediaSelectionCleared) }
    val density = LocalDensity.current
    val slidePx = with(density) { PageTransitions.SlideDistance.roundToPx() }
    val leanPx = with(density) { PageTransitions.BackPreviewShift.toPx() }
    val cornerPx = with(density) { PageTransitions.BackPreviewCorner.toPx() }
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val slide = tween<IntOffset>(Motion.millis(PageTransitions.DURATION_SECONDS), easing = FastOutSlowInEasing)
    val reducedFade = tween<Float>(Motion.millis(PageTransitions.REDUCED_FADE_SECONDS))
    AnimatedVisibility(
        visible = isOpen,
        modifier = modifier,
        enter = if (reducedMotion) {
            fadeIn(reducedFade)
        } else {
            slideInHorizontally(slide) { slidePx * sign } + fadeIn(
                tween(
                    Motion.millis(PageTransitions.DURATION_SECONDS - PageTransitions.FADE_OUT_SECONDS),
                    delayMillis = Motion.millis(PageTransitions.FADE_OUT_SECONDS),
                    easing = LinearOutSlowInEasing,
                ),
            )
        },
        exit = if (reducedMotion) {
            fadeOut(reducedFade)
        } else {
            slideOutHorizontally(slide) { slidePx * sign } + fadeOut(tween(Motion.millis(PageTransitions.FADE_OUT_SECONDS), easing = FastOutLinearInEasing))
        },
    ) {
        val lastFilter = remember { arrayOf(SessionMedia.Filter.media) }
        filter?.let { lastFilter[0] = it }
        val paneLabel = stringResource(R.string.session_media_title)
        Box(
            Modifier
                .fillMaxSize()
                .semantics { paneTitle = paneLabel }
                .graphicsLayer {
                    val progress = backProgress.value
                    if (reducedMotion || progress <= 0f) return@graphicsLayer
                    val scale = 1f - (1f - PageTransitions.BACK_PREVIEW_SCALE) * progress
                    scaleX = scale
                    scaleY = scale
                    translationX = leanPx * progress * if (backEdge == BackEventCompat.EDGE_LEFT) 1f else -1f
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(cornerPx * progress)
                    clip = true
                },
        ) {
            SessionMediaContent(store, lastFilter[0])
            notice?.let { message ->
                MediaExportNotice(
                    message,
                    Modifier.align(Alignment.BottomCenter)
                        .padding(start = 16.dp, end = 16.dp, bottom = 96.dp)
                        .testTag("session-media-notice"),
                )
            }
        }
    }
}

@Composable
private fun SessionMediaContent(store: StoreOf<State, Action>, filter: SessionMedia.Filter) {
    val model by store.observe(SessionMediaModel::from)
    val layout by store.observe { it.sessionMediaLayout }
    val selection by store.observe { it.sessionMediaSelection }
    val selectedIds = remember(selection) { selection.toSet() }
    val selecting = selection.isNotEmpty()
    val checks = remember { dependency(AgentFileChecks) }
    // Grid and list tiles keep their own 512 px cache, apart from full-size previews and the viewer.
    val previews = remember { dependency(AgentImageThumbnails) }
    val now = remember(model.items) { dependency(DateClient).now() }
    val all by remember(model.items, model.server, model.directory, now) {
        derivedStateOf { SessionMedia.collect(model.items, model.directory, now) { checks.shown(model.server, model.directory, it) } }
    }
    // The Media tab's window, checked like the transcript's reply cards: a card shows once its
    // file is found, with the resolved reference, and every unchecked one is watched meanwhile.
    val windowItems = model.windowItems.toItems()
    val windowShown = windowItems.mapNotNull { item ->
        if (!item.needsCheck) return@mapNotNull item
        val content = item.content as? SessionMedia.Content.File ?: return@mapNotNull item
        val itemDirectory = item.directoryOr(model.directory)
        val found = if (itemDirectory == null) content.reference else checks.shown(model.server, itemDirectory, content.reference) ?: return@mapNotNull null
        item.copy(content = content.copy(reference = found))
    }
    val watchGroups = remember(model.items, windowItems, model.directory) {
        sessionMediaCheckGroups(
            rootDirectory = model.directory,
            replyFiles = SessionMedia.replyFiles(model.items),
            windowItems = windowItems,
            fallbackDirectory = model.directory,
        )
    }
    val generations = watchGroups.keys.map { folder -> folder to checks.generation(model.server, folder) }
    if (watchGroups.isNotEmpty()) {
        DisposableEffect(model.server, watchGroups, generations) {
            val releases = watchGroups.map { (folder, files) -> checks.watch(model.server, folder, files) }
            onDispose { releases.forEach { it() } }
        }
    }
    val mediaShown = when (model.windowMode) {
        SessionMediaWindowMode.window -> windowShown
        SessionMediaWindowMode.loading -> emptyList()
        SessionMediaWindowMode.fallback -> SessionMedia.filtered(all, SessionMedia.Filter.media)
    }
    val selectedItems = if (selecting) mediaShown.filter { it.id in selectedIds } else emptyList()
    val selectedSavable = selectedItems.filter(SessionMedia::isSavable)
    // The viewer pages over what the tab shows: the window's own list when it is the one shown.
    val open = rememberSessionMediaOpener(store) { mediaShown }
    val tabs = SessionMedia.Filter.entries
    val pager = rememberPagerState(initialPage = tabs.indexOf(filter)) { tabs.size }
    val scope = rememberCoroutineScope()
    // Each tab keeps its own place while the page is open, swiped away or covered by the viewer.
    val gridState = rememberLazyGridState()
    val mediaListState = rememberLazyListState()
    val filesListState = rememberLazyListState()
    val linksListState = rememberLazyListState()
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { page -> store.send(Action.SessionMediaFilterPicked(tabs[page])) }
    }
    val pickTab: (SessionMedia.Filter) -> Unit = { picked ->
        store.send(Action.SessionMediaFilterPicked(picked))
        val page = tabs.indexOf(picked)
        scope.launch { pager.scrollToPage(page) }
    }
    // Once per opening, the first 25 settle and the window widens in the background to 75.
    var mediaToppedUp by remember { mutableStateOf(false) }
    val windowCanTopUp = filter == SessionMedia.Filter.media &&
        model.windowMode == SessionMediaWindowMode.window &&
        !model.windowLoading && !model.windowFailed && model.windowCanLoadMore &&
        model.windowItems.size < SessionMediaWindows.backgroundTarget
    LaunchedEffect(windowCanTopUp) {
        if (windowCanTopUp && !mediaToppedUp) {
            mediaToppedUp = true
            store.send(Action.SessionMediaLoadMoreTapped)
        }
    }
    // Once the window is wider than its first page, only the visible range plus a bounded margin
    // is read ahead at low priority; scrolling recomputes it and cancels what left.
    val prefetchActive = remember(previews) { linkedSetOf<AgentImageSighting>() }
    LaunchedEffect(
        previews,
        filter,
        layout,
        model.windowMode,
        model.windowItems.size,
        model.server,
        model.directory,
        windowShown,
    ) {
        fun cancelAll() {
            prefetchActive.forEach { previews.cancelPrefetch(it) }
            prefetchActive.clear()
        }
        if (filter != SessionMedia.Filter.media ||
            model.windowMode != SessionMediaWindowMode.window ||
            model.windowItems.size <= SessionMediaWindows.maximumItems
        ) {
            cancelAll()
            return@LaunchedEffect
        }
        val visibleKeys = when (layout) {
            SessionMedia.Layout.tiles -> snapshotFlow { gridState.layoutInfo.visibleItemsInfo.map { it.key } }
            SessionMedia.Layout.list -> snapshotFlow { mediaListState.layoutInfo.visibleItemsInfo.map { it.key } }
        }
        visibleKeys.collect { keys ->
            val targets = sessionMediaPrefetchRange(windowShown, keys).mapNotNull { item ->
                val reference = (item.content as? SessionMedia.Content.File)?.reference ?: return@mapNotNull null
                if (reference.kind != AgentFileReference.Kind.Image) return@mapNotNull null
                val imageKey = SessionMedia.imageFileKey(item, model.server, model.directory) ?: return@mapNotNull null
                val target = reference.target(item.directoryOr(model.directory)) ?: return@mapNotNull null
                val request = model.server.fileReadRequest(target) ?: return@mapNotNull null
                AgentImageSighting(imageKey, "session-media") to SessionMedia.tileImageRequest(request)
            }
            val wanted = targets.mapTo(HashSet()) { it.first }
            val leaving = prefetchActive.filter { it !in wanted }
            leaving.forEach { previews.cancelPrefetch(it) }
            prefetchActive.removeAll(leaving.toSet())
            targets.forEach { (sighting, request) ->
                if (prefetchActive.add(sighting)) previews.prefetch(sighting, request)
            }
        }
    }
    DisposableEffect(previews) {
        onDispose {
            prefetchActive.forEach { previews.cancelPrefetch(it) }
            prefetchActive.clear()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(OpenCodeTheme.colors.canvas)
            // Touches stop here rather than reaching the transcript underneath.
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } }
            .testTag("session-media"),
    ) {
        if (selecting) {
            OpenCodeTopBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.session_project_selected_description),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() }.testTag("session-media-selection-title"),
                        )
                        Text(
                            selection.size.toString(),
                            style = OpenCodeTextStyles.caption1.copy(fontFeatureSettings = "tnum"),
                            color = OpenCodeTheme.colors.tertiaryText,
                            maxLines = 1,
                        )
                    }
                },
                navigation = {
                    OpenCodeTopBarBackButton(
                        onClick = { store.send(Action.SessionMediaSelectionCleared) },
                        modifier = Modifier.testTag("session-media-selection-back"),
                    )
                },
                actions = {
                    OpenCodeIconButton(
                        SFSymbol.SquareAndArrowUp,
                        contentDescription = stringResource(CoreR.string.common_share),
                        onClick = { store.send(Action.SessionMediaSelectionShareTapped(selectedItems)) },
                        style = OpenCodeIconButtonStyle.Standard,
                        enabled = selectedItems.isNotEmpty(),
                        modifier = Modifier.testTag("session-media-share-selected"),
                    )
                    OpenCodeIconButton(
                        SFSymbol.Photo,
                        contentDescription = stringResource(MediaR.string.media_viewer_save_to_photos_description),
                        onClick = { store.send(Action.SessionMediaSelectionSaveTapped(selectedItems)) },
                        style = OpenCodeIconButtonStyle.Standard,
                        enabled = selectedSavable.isNotEmpty(),
                        modifier = Modifier.testTag("session-media-save-selected"),
                    )
                },
                hairline = false,
            )
        } else {
            OpenCodeTopBar(
                title = { Text(stringResource(R.string.session_media_title), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() }) },
                navigation = { OpenCodeTopBarBackButton(onClick = { store.send(Action.SessionMediaDismissed) }) },
                actions = {
                    if (filter == SessionMedia.Filter.media) {
                        SessionMediaLayoutAction(layout, onPick = { store.send(Action.SessionMediaLayoutPicked(it)) })
                    }
                },
                hairline = false,
            )
        }
        SessionMediaFilters(
            pager = pager,
            counts = mapOf(
                SessionMedia.Filter.media to mediaShown.size,
                SessionMedia.Filter.files to SessionMedia.filtered(all, SessionMedia.Filter.files).size,
                SessionMedia.Filter.links to SessionMedia.filtered(all, SessionMedia.Filter.links).size,
            ),
            onPick = pickTab,
            modifier = Modifier.align(Alignment.CenterHorizontally).widthIn(max = TranscriptMetrics.readableColumnWidth),
        )
        HorizontalPager(
            state = pager,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                // The drawer still opens from Media; on the other tabs a rightward swipe goes back a tab.
                .drawerPanHorizontalScroller({ pager.canScrollBackward }, { pager.canScrollForward })
                .testTag("session-media-pager"),
            key = { tabs[it].id },
            verticalAlignment = Alignment.Top,
        ) { page ->
            val pageFilter = tabs[page]
            val transcriptShown = remember(all, pageFilter) { SessionMedia.filtered(all, pageFilter) }
            val shown = if (pageFilter == SessionMedia.Filter.media) mediaShown else transcriptShown
            BoxWithConstraints(Modifier.fillMaxSize().testTag("session-media-page-${pageFilter.id}")) {
                val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val side = ((maxWidth - TranscriptMetrics.readableColumnWidth) / 2).coerceAtLeast(0.dp)
                val windowFooter: @Composable () -> Unit = { SessionMediaWindowFooter(store, model) }
                if (pageFilter == SessionMedia.Filter.media && model.windowMode == SessionMediaWindowMode.loading) {
                    SessionMediaWindowLoading(Modifier.fillMaxSize())
                } else if (pageFilter == SessionMedia.Filter.media && shown.isNotEmpty()) {
                    // One list of months for both layouts: the same items in the same order.
                    val months = remember(shown, now) { SessionMedia.months(shown, now) }
                    when (layout) {
                        SessionMedia.Layout.tiles -> SessionMediaGrid(
                            months, model, previews, side, bottom, gridState, shown, open,
                            selected = selectedIds,
                            selecting = selecting,
                            onLongPress = { store.send(Action.SessionMediaItemLongPressed(it.id)) },
                            onToggle = { store.send(Action.SessionMediaItemSelectionToggled(it.id)) },
                            onLoadMore = { store.send(Action.SessionMediaLoadMoreTapped) },
                            footer = windowFooter,
                        )
                        SessionMedia.Layout.list -> {
                            // The list's cards read image files as their rows come on screen, as the grid's tiles are.
                            val viewport = remember { SessionMediaImageViewport() }
                            val visibility = remember { dependency(AgentImageVisibility) }
                            DisposableEffect(viewport) {
                                visibility.register(viewport)
                                onDispose { visibility.unregister(viewport) }
                            }
                            LaunchedEffect(mediaListState) {
                                snapshotFlow { mediaListState.firstVisibleItemIndex to mediaListState.firstVisibleItemScrollOffset }.collect { visibility.setNeedsUpdate() }
                            }
                            val currentShown by rememberUpdatedState(shown)
                            val canAutoLoad = model.windowMode == SessionMediaWindowMode.window &&
                                !model.windowLoading && !model.windowFailed && model.windowCanLoadMore
                            val currentCanAutoLoad by rememberUpdatedState(canAutoLoad)
                            LaunchedEffect(mediaListState) {
                                snapshotFlow {
                                    Triple(
                                        sessionMediaLastVisibleIndex(currentShown, mediaListState.layoutInfo.visibleItemsInfo.map { it.key }),
                                        currentShown.size,
                                        currentCanAutoLoad,
                                    )
                                }
                                    .distinctUntilChanged()
                                    .collect { (lastVisibleIndex, shownCount, canAutoLoad) ->
                                        if (canAutoLoad && sessionMediaAutoLoadDue(shownCount, lastVisibleIndex)) {
                                            store.send(Action.SessionMediaLoadMoreTapped)
                                        }
                                    }
                            }
                            CompositionLocalProvider(LocalAgentImageViewport provides viewport) {
                                LazyColumn(
                                    Modifier.fillMaxSize().testTag("session-media-media-list").onGloballyPositioned {
                                        viewport.bounds = it.boundsInWindow()
                                        visibility.setNeedsUpdate()
                                    },
                                    state = mediaListState,
                                    contentPadding = PaddingValues(start = side, end = side, bottom = bottom + 24.dp),
                                ) {
                                    val monthKeys = SessionMedia.monthKeys(months)
                                    for ((index, month) in months.withIndex()) {
                                        month.label?.let { label -> stickyHeader(key = monthKeys[index], contentType = "month") { SessionMediaMonthLabel(label) } }
                                        items(month.items, key = { it.id }, contentType = { "card" }) { item ->
                                            SessionMediaCard(
                                                item, model.server, model.directory, previews,
                                                onOpen = { open(item) },
                                                selected = item.id in selectedIds,
                                                selecting = selecting,
                                                onLongPress = { store.send(Action.SessionMediaItemLongPressed(item.id)) },
                                                onToggle = { store.send(Action.SessionMediaItemSelectionToggled(item.id)) },
                                            )
                                        }
                                    }
                                    if (pageFilter == SessionMedia.Filter.media) item(key = "window-footer") { windowFooter() }
                                    else if (model.hasEarlier) item(key = "earlier") { SessionMediaEarlier(store, model) }
                                }
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        Modifier.fillMaxSize().testTag("session-media-list"),
                        state = when (pageFilter) {
                            SessionMedia.Filter.files -> filesListState
                            SessionMedia.Filter.links -> linksListState
                            SessionMedia.Filter.media -> mediaListState
                        },
                        contentPadding = PaddingValues(start = side, end = side, top = 8.dp, bottom = bottom + 24.dp),
                    ) {
                        if (shown.isEmpty()) {
                            item(key = "empty") { SessionMediaEmpty(pageFilter, model.hasEarlier) }
                        }
                        items(shown, key = { it.id }) { item ->
                            SessionMediaCard(item, model.server, model.directory, previews, onOpen = { open(item) })
                        }
                        if (pageFilter == SessionMedia.Filter.media) item(key = "window-footer") { windowFooter() }
                        else if (model.hasEarlier) item(key = "earlier") { SessionMediaEarlier(store, model) }
                    }
                }
            }
        }
    }
}

/** No window yet and its first scan is in flight: a spinner where the Media list will be. */
@Composable
private fun SessionMediaWindowLoading(modifier: Modifier = Modifier) {
    Column(
        modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp, color = OpenCodeTheme.colors.secondaryText)
        Text(
            stringResource(R.string.session_media_looking_for_images),
            style = OpenCodeTextStyles.footnote,
            color = OpenCodeTheme.colors.secondaryText,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("session-media-window-loading"),
        )
    }
}

/**
 * Media's window footer: a quiet note while a scan runs, a retry after a failure, or "Load more
 * media" as a fallback while the window is still its first page. A wider window widens itself by
 * scrolling, so it shows no button. An undone turn shows nothing: the tab is the transcript's.
 */
@Composable
private fun SessionMediaWindowFooter(store: StoreOf<State, Action>, model: SessionMediaModel) {
    if (model.windowReverted) return
    val loading = model.windowLoading
    val failed = model.windowFailed
    val canManualLoadMore = !loading && !failed && model.windowCanLoadMore &&
        model.windowItems.size <= SessionMediaWindows.maximumItems
    if (!loading && !failed && !canManualLoadMore) return
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (loading) {
            Text(
                stringResource(R.string.session_media_looking_for_images),
                style = OpenCodeTextStyles.footnote,
                color = OpenCodeTheme.colors.secondaryText,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("session-media-window-note"),
            )
        } else if (failed) {
            Text(
                stringResource(R.string.session_media_window_failed),
                style = OpenCodeTextStyles.footnote,
                color = OpenCodeTheme.colors.destructive,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("session-media-window-note"),
            )
            SessionMediaFooterButton(
                label = stringResource(CoreR.string.common_try_again),
                symbol = "arrow.clockwise",
                onClick = { store.send(Action.SessionMediaTapped) },
            )
        } else if (canManualLoadMore) {
            SessionMediaFooterButton(
                label = stringResource(R.string.session_media_load_more_images),
                symbol = "photo.on.rectangle",
                onClick = { store.send(Action.SessionMediaLoadMoreTapped) },
            )
        }
    }
}

/** A footer action with its icon, shared by the retry and the first-page fallback button. */
@Composable
private fun SessionMediaFooterButton(label: String, symbol: String, onClick: () -> Unit) {
    OpenCodeSecondaryButton(
        onClick = onClick,
        modifier = Modifier.testTag("session-media-load-more"),
    ) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            OpenCodeIcon(symbol, contentDescription = null, size = 16.dp)
        }
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun SessionMediaEarlier(store: StoreOf<State, Action>, model: SessionMediaModel) {
    val loading = model.isLoadingEarlier
    val note = when {
        loading -> R.string.session_media_earlier_note
        model.earlierFailed -> R.string.session_media_earlier_failed
        model.earlierNothingNew -> R.string.session_media_earlier_nothing_new
        else -> R.string.session_media_earlier_note
    }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(note),
            style = OpenCodeTextStyles.footnote,
            color = if (!loading && model.earlierFailed) OpenCodeTheme.colors.destructive else OpenCodeTheme.colors.secondaryText,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("session-media-earlier-note"),
        )
        // Busy, it keeps its label and width: a spinner takes the icon's place, and it takes no taps.
        val loadingDescription = stringResource(R.string.session_media_loading_earlier)
        val reducedMotion = rememberReduceMotion()
        OpenCodeSecondaryButton(
            onClick = { store.send(Action.SessionMediaLoadEarlierTapped) },
            enabled = !loading,
            modifier = Modifier
                .semantics { if (loading) stateDescription = loadingDescription }
                .testTag("session-media-load-earlier"),
        ) {
            Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                if (loading && !reducedMotion) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = OpenCodeTheme.colors.secondaryText)
                } else {
                    OpenCodeIcon(if (model.earlierFailed) "arrow.clockwise" else "clock.arrow.circlepath", contentDescription = null, size = 16.dp)
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                if (!loading && model.earlierFailed) stringResource(CoreR.string.common_try_again) else stringResource(R.string.session_media_load_earlier),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
            )
        }
    }
}

/** Media as square tiles, at least [SessionMediaTileMinSize] across, under month headings. */
@Composable
private fun SessionMediaGrid(
    months: List<SessionMedia.Month>,
    model: SessionMediaModel,
    previews: AgentImagePreviews,
    side: Dp,
    bottom: Dp,
    grid: LazyGridState,
    shown: List<SessionMedia.Item>,
    open: (SessionMedia.Item) -> Unit,
    selected: Set<String>,
    selecting: Boolean,
    onLongPress: (SessionMedia.Item) -> Unit,
    onToggle: (SessionMedia.Item) -> Unit,
    onLoadMore: () -> Unit,
    footer: @Composable () -> Unit,
) {
    // Image files are read as their tiles come on screen, as the transcript's previews are.
    val viewport = remember { SessionMediaImageViewport() }
    val visibility = remember { dependency(AgentImageVisibility) }
    DisposableEffect(viewport) {
        visibility.register(viewport)
        onDispose { visibility.unregister(viewport) }
    }
    LaunchedEffect(grid) {
        snapshotFlow { grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset }.collect { visibility.setNeedsUpdate() }
    }
    val currentShown by rememberUpdatedState(shown)
    val canAutoLoad = model.windowMode == SessionMediaWindowMode.window &&
        !model.windowLoading && !model.windowFailed && model.windowCanLoadMore
    val currentCanAutoLoad by rememberUpdatedState(canAutoLoad)
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    LaunchedEffect(grid) {
        snapshotFlow {
            Triple(
                sessionMediaLastVisibleIndex(currentShown, grid.layoutInfo.visibleItemsInfo.map { it.key }),
                currentShown.size,
                currentCanAutoLoad,
            )
        }
            .distinctUntilChanged()
            .collect { (lastVisibleIndex, shownCount, canAutoLoad) ->
                if (canAutoLoad && sessionMediaAutoLoadDue(shownCount, lastVisibleIndex)) currentOnLoadMore()
            }
    }
    CompositionLocalProvider(LocalAgentImageViewport provides viewport) {
    LazyVerticalGrid(
        GridCells.Adaptive(SessionMediaTileMinSize),
        Modifier.fillMaxSize().testTag("session-media-grid").onGloballyPositioned {
            viewport.bounds = it.boundsInWindow()
            visibility.setNeedsUpdate()
        },
        grid,
        contentPadding = PaddingValues(start = side + SessionMediaGridInset, end = side + SessionMediaGridInset, bottom = bottom + 24.dp),
        horizontalArrangement = Arrangement.spacedBy(SessionMediaTileGutter),
        verticalArrangement = Arrangement.spacedBy(SessionMediaTileGutter),
    ) {
        val monthKeys = SessionMedia.monthKeys(months)
        for ((index, month) in months.withIndex()) {
            val label = month.label
            if (label != null) {
                stickyHeader(key = monthKeys[index], contentType = "month") { _ -> SessionMediaMonthLabel(label, inset = SessionMediaGridInset) }
            }
            gridItems(month.items, key = { it.id }, contentType = { "tile" }) { item ->
                SessionMediaTile(
                    item, model.server, model.directory, previews,
                    onOpen = { open(item) },
                    selected = item.id in selected,
                    selecting = selecting,
                    onLongPress = { onLongPress(item) },
                    onToggle = { onToggle(item) },
                )
            }
        }
        item(key = "window-footer", span = { GridItemSpan(maxLineSpan) }) { footer() }
    }
    }
}

private class SessionMediaImageViewport : AgentImageViewport {
    var bounds: Rect = Rect.Zero
    override val imageViewportVisibleRect: Rect get() = bounds
    override val imageViewportIsSettling: Boolean get() = false
    override val imageViewportIsVisible: Boolean get() = true
    override fun imageContentRevised(row: Any?) {}
}

internal val SessionMediaTileMinSize = 104.dp
internal val SessionMediaTileGutter = 2.dp
private val SessionMediaGridInset = 2.dp

/** A month's sticky header. */
@Composable
private fun SessionMediaMonthLabel(label: String, inset: Dp = 0.dp) {
    Text(
        label,
        Modifier
            .fillMaxWidth()
            .background(OpenCodeTheme.colors.canvas)
            .semantics { heading() }
            .padding(start = 16.dp - inset, end = 16.dp - inset, top = 12.dp, bottom = 6.dp),
        style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
        color = OpenCodeTheme.colors.secondaryText,
    )
}

/** What a session media tile or row reads for one item: its pixels, file state and poster. */
private class SessionMediaTileState(
    val content: SessionMedia.Content,
    val directory: String?,
    val reference: AgentFileReference?,
    val imageKey: AgentImageKey?,
    val cached: Bitmap?,
    val attachment: OpenCodeImageAttachment?,
    val imageFileState: SessionMedia.ImageFileState?,
    val poster: MediaPoster?,
)

@Composable
private fun rememberSessionMediaTileState(
    item: SessionMedia.Item,
    server: OpenCodeServer,
    sessionDirectory: String?,
    previews: AgentImagePreviews,
    audioPoster: Boolean = false,
): SessionMediaTileState {
    val content = item.content
    val directory = item.directoryOr(sessionDirectory)
    val reference = (content as? SessionMedia.Content.File)?.reference
    val imageKey = SessionMedia.imageFileKey(item, server, sessionDirectory)
    val entry = imageKey?.let { previews.entry(it) }
    val cached = imageKey?.let(previews::image)
    // The file as the viewer opens it, never an older read's pixels while it loads.
    val attachment = SessionMedia.tileAttachment(content, showsFile = cached != null || (imageKey != null && directory != null))
    // An image file without its own pixels or a read's thumbnail shows its named state, never a generic icon.
    val imageFileState = if (content is SessionMedia.Content.File && reference?.kind == AgentFileReference.Kind.Image && attachment == null && cached == null) {
        if (imageKey == null) SessionMedia.ImageFileState.Unavailable else SessionMedia.imageFileState(entry?.phase, hasPixels = false)
    } else {
        null
    }
    var poster by remember(item.id) { mutableStateOf<MediaPoster?>(null) }
    if (reference != null && reference.kind.isTimeBased && (audioPoster || reference.kind == AgentFileReference.Kind.Video)) {
        LaunchedEffect(item.id) { poster = dependency(MediaPosterClient).poster(server, reference, directory) }
    }
    return SessionMediaTileState(content, directory, reference, imageKey, cached, attachment, imageFileState, poster)
}

/**
 * One square tile: an image's own pixels, a video's poster frame with its length, or an audio
 * tile (waveform, name, length). The viewer flies from it and lands back on it. Holding it enters
 * selection mode; while selecting, a tap toggles it instead of opening the viewer.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionMediaTile(
    item: SessionMedia.Item,
    server: OpenCodeServer,
    sessionDirectory: String?,
    previews: AgentImagePreviews,
    onOpen: () -> Unit,
    selected: Boolean = false,
    selecting: Boolean = false,
    onLongPress: () -> Unit = {},
    onToggle: () -> Unit = onOpen,
) {
    val content = item.content
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(OpenCodeRadius.sm)
    val title = SessionMedia.title(content)
    val state = rememberSessionMediaTileState(item, server, sessionDirectory, previews, audioPoster = true)
    val directory = state.directory
    val reference = state.reference
    val kind = reference?.kind ?: AgentFileReference.Kind.Image
    val imageKey = state.imageKey
    val cached = state.cached
    val attachment = state.attachment
    val frame = state.poster?.frame
    val showsMedia = attachment != null || cached != null || frame != null
    val duration = state.poster?.durationMs?.let(SessionMedia::durationText)
    val imageFileState = state.imageFileState
    val stateLabel = when (imageFileState) {
        SessionMedia.ImageFileState.Loading -> stringResource(MediaR.string.media_image_loading_state)
        SessionMedia.ImageFileState.Missing -> stringResource(MediaR.string.media_image_not_found)
        SessionMedia.ImageFileState.Unavailable -> stringResource(MediaR.string.media_image_load_failed)
        SessionMedia.ImageFileState.Loaded, null -> null
    }
    val description = listOfNotNull(title, SessionMedia.detail(content), duration, stateLabel).joinToString(", ")
    val openLabel = stringResource(R.string.session_media_open_click_label)
    val selectLabel = stringResource(R.string.session_folder_select)
    val selectedLabel = stringResource(R.string.session_project_selected_description)
    val clickLabel = if (selecting) null else openLabel
    val click = if (selecting) onToggle else onOpen
    val audio = kind == AgentFileReference.Kind.Audio
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(shape)
            .background(if (audio) OpenCodeTheme.colors.link.copy(alpha = 0.14f) else OpenCodeTheme.colors.inlineCodeFill, shape)
            .then(if (showsMedia) Modifier else Modifier.openCodeHairline(shape))
            .mediaZoomSource(SessionMedia.zoomSourceID(item), OpenCodeRadius.sm, showsMedia = showsMedia, preferred = true)
            .combinedClickable(onClickLabel = clickLabel, onClick = click, onLongClick = onLongPress)
            .clearAndSetSemantics {
                contentDescription = description
                role = Role.Button
                if (selecting && selected) stateDescription = selectedLabel
                onClick(label = clickLabel) { click(); true }
                onLongClick(label = if (selecting) null else selectLabel) { onLongPress(); true }
            }
            .testTag("session-media-tile"),
    ) {
        if (imageKey != null && directory != null) {
            server.fileReadRequest(reference?.target(directory) ?: return@Box)?.let { request ->
                AgentImageMarker(
                    AgentImageSighting(imageKey, "session-media"),
                    SessionMedia.tileImageRequest(request),
                    Modifier.fillMaxSize(),
                    previews = previews,
                )
            }
        }
        when {
            attachment != null -> CachedImage(
                attachment.id, attachment.data, Modifier.fillMaxSize(),
                mediaHash = attachment.mediaHash, name = attachment.name, server = server,
            )
            cached != null -> Image(remember(cached) { cached.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            frame != null -> Image(remember(frame) { frame.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            imageFileState != null -> SessionMediaImageFilePlaceholder(imageFileState, Modifier.align(Alignment.Center))
            audio -> Column(
                Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            ) {
                OpenCodeIcon("waveform", contentDescription = null, size = 36.dp, tint = OpenCodeTheme.colors.link)
                Text(title, style = OpenCodeTextStyles.caption2, color = OpenCodeTheme.colors.secondaryText, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            }
            else -> OpenCodeIcon(
                SessionMedia.symbolName(content), contentDescription = null, size = OpenCodeIconSize.medium,
                tint = OpenCodeTheme.colors.tertiaryText, modifier = Modifier.align(Alignment.Center),
            )
        }
        when {
            audio -> SessionMediaBadge("music.note", duration, Modifier.align(Alignment.BottomStart))
            kind == AgentFileReference.Kind.Video -> SessionMediaBadge("play.fill", duration, Modifier.align(Alignment.BottomStart))
        }
        if (selecting) {
            SessionMediaSelectionBadge(selected, Modifier.align(Alignment.TopEnd))
        }
    }
}

/** The check circle shown on a tile or row while Session Media selects. */
@Composable
private fun SessionMediaSelectionBadge(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier
            .padding(6.dp)
            .size(22.dp)
            .clip(CircleShape)
            .background(if (selected) OpenCodeTheme.colors.accent else Color.Black.copy(alpha = 0.35f))
            .border(1.5.dp, Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) OpenCodeIcon(SFSymbol.Checkmark, contentDescription = null, size = 14.dp, tint = Color.White)
    }
}

/**
 * An image file's named state while its own pixels aren't in memory: a small spinner while it
 * loads, a marked photo when the file is missing, a warning when it couldn't be read. Never the
 * generic photo symbol, which says nothing about why no pixels are shown.
 */
@Composable
private fun SessionMediaImageFilePlaceholder(
    state: SessionMedia.ImageFileState,
    modifier: Modifier = Modifier,
    statusDescription: String? = null,
) {
    when (state) {
        SessionMedia.ImageFileState.Loading -> SessionMediaImageSpinner(modifier, statusDescription)
        SessionMedia.ImageFileState.Missing -> OpenCodeIcon(
            "photo.badge.exclamationmark", contentDescription = statusDescription, size = OpenCodeIconSize.medium,
            tint = OpenCodeTheme.colors.tertiaryText, modifier = modifier,
        )
        SessionMedia.ImageFileState.Unavailable -> OpenCodeIcon(
            "exclamationmark.triangle", contentDescription = statusDescription, size = OpenCodeIconSize.medium,
            tint = OpenCodeTheme.colors.tertiaryText, modifier = modifier,
        )
        SessionMedia.ImageFileState.Loaded -> Unit
    }
}

/**
 * Nothing at first, so a quick read never flashes a spinner; a slow one shows a small one, faded
 * in. [contentDescription] names the loading state where the caller doesn't carry it elsewhere
 * (the card); null keeps the spinner silent, as the transcript's is.
 */
@Composable
private fun SessionMediaImageSpinner(modifier: Modifier = Modifier, contentDescription: String? = null) {
    val reduceMotion = rememberReduceMotion()
    val opacity = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(900)
        opacity.animateTo(1f, MotionRole.Swap.animation(reduceMotion = reduceMotion))
    }
    CircularProgressIndicator(
        modifier = modifier
            .size(20.dp)
            .graphicsLayer { alpha = opacity.value }
            .then(
                if (contentDescription == null) Modifier.clearAndSetSemantics {}
                else Modifier.semantics { this.contentDescription = contentDescription },
            ),
        color = OpenCodeTheme.colors.secondaryText,
        strokeWidth = 2.dp,
    )
}

@Composable
private fun SessionMediaBadge(symbol: String, text: String?, modifier: Modifier) {
    Row(
        modifier
            .padding(5.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(OpenCodeRadius.xs))
            .background(Color.Black.copy(alpha = 0.6f))
            .padding(horizontal = 5.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        OpenCodeIcon(symbol, contentDescription = null, size = 10.dp, tint = Color.White)
        if (text != null) {
            Text(text, style = OpenCodeTextStyles.caption2.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"), color = Color.White, maxLines = 1)
        }
    }
}

/**
 * What a card opens. Media: the session's full-screen viewer, paging through only the session's
 * media (audio too), starting on the card. Files: the file viewer on its own, or the paste
 * viewer. Links: a tapped link's route.
 */
@Composable
private fun rememberSessionMediaOpener(store: StoreOf<State, Action>, items: () -> List<SessionMedia.Item>): (SessionMedia.Item) -> Unit {
    val context = LocalContext.current
    val host = LocalSessionComposerHost.current
    val presenter = LocalMediaPresenter.current
    val reducedMotion = rememberReduceMotion()
    val theme = if (OpenCodeTheme.colors.isDark) MermaidTheme.Dark else MermaidTheme.Light
    val currentItems by rememberUpdatedState(items)
    return remember(store, context, host, presenter, reducedMotion, theme) {
        { item ->
            fun handle(action: TranscriptAction) = SessionTranscriptView.handle(action, store, context, host, presenter, reducedMotion, theme)
            val state = store.state
            val gallery = SessionMedia.gallery(currentItems(), item, state.server, state.session?.directory)
            when (val content = item.content) {
                is SessionMedia.Content.Image, is SessionMedia.Content.File -> if (gallery != null) {
                    presenter?.presentPreview(gallery, drawingHandler(store), flightAccessories = drawingAccessories(store, context))
                } else if (content is SessionMedia.Content.File) {
                    handle(TranscriptAction.OpenFile(content.reference))
                }
                is SessionMedia.Content.PastedText -> handle(TranscriptAction.OpenPastedText(content.text, content.summary, SessionMedia.zoomSourceID(item)))
                is SessionMedia.Content.Link -> store.send(Action.LinkTapped(content.url))
            }
        }
    }
}

/**
 * Media's Tiles / List choice as a top app bar action (as Android's Files and Photos switch a
 * view): the icon shows the layout a press switches to; TalkBack reads the current one.
 */
@Composable
private fun SessionMediaLayoutAction(selected: SessionMedia.Layout, onPick: (SessionMedia.Layout) -> Unit) {
    val description = stringResource(R.string.session_media_layout_description)
    val current = when (selected) {
        SessionMedia.Layout.tiles -> stringResource(R.string.session_media_layout_tiles)
        SessionMedia.Layout.list -> stringResource(R.string.session_media_layout_list)
    }
    val next = when (selected) {
        SessionMedia.Layout.tiles -> SessionMedia.Layout.list
        SessionMedia.Layout.list -> SessionMedia.Layout.tiles
    }
    OpenCodeIconButton(
        if (next == SessionMedia.Layout.list) SFSymbol.ListBullet else SFSymbol.SquareGrid2x2,
        contentDescription = description,
        onClick = { onPick(next) },
        style = OpenCodeIconButtonStyle.Standard,
        modifier = Modifier
            .semantics { stateDescription = current }
            .testTag("session-media-layout-${next.id}"),
    )
}

/**
 * Media, Files and Links as Material fixed tabs over the [pager]: the indicator follows the pager's
 * offset while it's swiped or animating, and the label nearest it reads as selected.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionMediaFilters(
    pager: PagerState,
    counts: Map<SessionMedia.Filter, Int>,
    onPick: (SessionMedia.Filter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val index = pager.currentPage
    val colors = OpenCodeTheme.colors
    PrimaryTabRow(
        selectedTabIndex = index,
        modifier = modifier.fillMaxWidth().testTag("session-media-tabs"),
        containerColor = colors.canvas,
        contentColor = colors.text,
        indicator = {
            TabRowDefaults.PrimaryIndicator(
                Modifier.tabIndicatorLayout { measurable, constraints, positions ->
                    val position = (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(0f, (positions.size - 1).toFloat())
                    val from = positions[position.toInt()]
                    val to = positions[minOf(position.toInt() + 1, positions.size - 1)]
                    val fraction = position - position.toInt()
                    val width = lerp(from.contentWidth, to.contentWidth, fraction)
                    val start = lerp(from.left + (from.width - from.contentWidth) / 2, to.left + (to.width - to.contentWidth) / 2, fraction)
                    val placeable = measurable.measure(constraints.copy(minWidth = width.roundToPx(), maxWidth = width.roundToPx()))
                    layout(constraints.maxWidth, placeable.height) { placeable.placeRelative(start.roundToPx(), 0) }
                },
                width = Dp.Unspecified,
                color = MaterialTheme.colorScheme.primary,
            )
        },
        divider = { HorizontalDivider(thickness = OpenCodeSurfaces.hairline, color = colors.border) },
    ) {
        for ((tab, filter) in SessionMedia.Filter.entries.withIndex()) {
            val isSelected = tab == index
            val label = when (filter) {
                SessionMedia.Filter.media -> stringResource(R.string.session_media_filter_media)
                SessionMedia.Filter.files -> stringResource(R.string.session_media_filter_files)
                SessionMedia.Filter.links -> stringResource(R.string.session_media_filter_links)
            }
            val count = counts[filter] ?: 0
            Tab(
                selected = isSelected,
                onClick = { onPick(filter) },
                selectedContentColor = colors.text,
                unselectedContentColor = colors.secondaryText,
                modifier = Modifier.testTag("session-media-filter-${filter.id}"),
                text = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            label,
                            style = OpenCodeTextStyles.subheadline.copy(fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium),
                            maxLines = 1,
                        )
                        Text(
                            count.toString(),
                            style = OpenCodeTextStyles.caption1.copy(fontFeatureSettings = "tnum"),
                            color = colors.tertiaryText,
                            maxLines = 1,
                        )
                    }
                },
            )
        }
    }
}

/**
 * One row of a Material list: a leading thumbnail, the title with what it is and who shared it
 * under it, full width with a ripple. Links end in an open-externally mark; other rows, like
 * Material list rows, carry no chevron. Holding a Media row enters selection mode.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionMediaCard(
    item: SessionMedia.Item,
    server: OpenCodeServer,
    sessionDirectory: String?,
    previews: AgentImagePreviews,
    onOpen: () -> Unit,
    selected: Boolean = false,
    selecting: Boolean = false,
    onLongPress: (() -> Unit)? = null,
    onToggle: (() -> Unit)? = null,
) {
    val content = item.content
    val title = SessionMedia.title(content)
    val detail = SessionMedia.detail(content)
    val origin = when (item.origin) {
        SessionMedia.Origin.user -> stringResource(R.string.session_media_origin_user)
        SessionMedia.Origin.agent -> stringResource(R.string.session_media_origin_agent)
    }
    val clickLabel = if (item.isLink) stringResource(R.string.session_media_open_link_click_label) else stringResource(R.string.session_media_open_click_label)
    val selectLabel = stringResource(R.string.session_folder_select)
    val selectedLabel = stringResource(R.string.session_project_selected_description)
    val click = if (selecting && onToggle != null) onToggle else onOpen
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .mediaZoomSource(SessionMedia.zoomSourceID(item), preferred = true)
            .combinedClickable(
                onClickLabel = if (selecting) null else clickLabel,
                onClick = click,
                onLongClick = onLongPress,
            )
            .semantics {
                if (selecting && selected) stateDescription = selectedLabel
                if (onLongPress != null) {
                    onLongClick(label = if (selecting) null else selectLabel) { onLongPress(); true }
                }
            }
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("session-media-item"),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val thumbShape = androidx.compose.foundation.shape.RoundedCornerShape(OpenCodeRadius.sm)
        val state = rememberSessionMediaTileState(item, server, sessionDirectory, previews)
        val directory = state.directory
        val reference = state.reference
        val imageKey = state.imageKey
        val cached = state.cached
        val attachment = state.attachment
        val imageFileState = state.imageFileState
        val statusDescription = when (imageFileState) {
            SessionMedia.ImageFileState.Loading -> stringResource(MediaR.string.media_image_loading_state)
            SessionMedia.ImageFileState.Missing -> stringResource(MediaR.string.media_image_not_found)
            SessionMedia.ImageFileState.Unavailable -> stringResource(MediaR.string.media_image_load_failed)
            else -> null
        }
        Box(
            Modifier.size(48.dp).clip(thumbShape).background(OpenCodeTheme.colors.inlineCodeFill, thumbShape),
            contentAlignment = Alignment.Center,
        ) {
            if (imageKey != null && directory != null) {
                reference?.target(directory)?.let { server.fileReadRequest(it) }?.let { request ->
                    AgentImageMarker(
                        AgentImageSighting(imageKey, "session-media"),
                        SessionMedia.tileImageRequest(request),
                        Modifier.fillMaxSize(),
                        previews = previews,
                    )
                }
            }
            // A video's row shows the poster its tile does.
            val frame = state.poster?.frame
            when {
                attachment != null -> CachedImage(
                    attachment.id, attachment.data, Modifier.fillMaxSize(),
                    mediaHash = attachment.mediaHash, name = attachment.name, server = server, compact = true,
                )
                cached != null -> Image(
                    remember(cached) { cached.asImageBitmap() }, contentDescription = null,
                    contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                )
                frame != null -> Image(remember(frame) { frame.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                imageFileState != null -> SessionMediaImageFilePlaceholder(imageFileState, statusDescription = statusDescription)
                else -> OpenCodeIcon(SessionMedia.symbolName(content), contentDescription = null, size = OpenCodeIconSize.medium, tint = OpenCodeTheme.colors.secondaryText)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.Medium),
                color = OpenCodeTheme.colors.text,
                maxLines = 1,
                overflow = if (item.isLink) TextOverflow.Ellipsis else TextOverflow.MiddleEllipsis,
            )
            Text(
                detail,
                style = OpenCodeTextStyles.footnote,
                color = OpenCodeTheme.colors.secondaryText,
                maxLines = 1,
                overflow = if (item.isLink) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
            )
            Text(origin, style = OpenCodeTextStyles.caption1, color = OpenCodeTheme.colors.tertiaryText, maxLines = 1)
        }
        if (item.isLink) {
            OpenCodeIcon("arrow.up.right", contentDescription = null, size = 18.dp, tint = OpenCodeTheme.colors.secondaryText)
        }
        if (selecting) {
            SessionMediaSelectionBadge(selected)
        }
    }
}

@Composable
private fun SessionMediaEmpty(filter: SessionMedia.Filter, hasEarlier: Boolean) {
    val (title, message) = when (filter) {
        SessionMedia.Filter.media -> R.string.session_media_empty_media_title to R.string.session_media_empty_media_message
        SessionMedia.Filter.files -> R.string.session_media_empty_files_title to R.string.session_media_empty_files_message
        SessionMedia.Filter.links -> R.string.session_media_empty_links_title to R.string.session_media_empty_links_message
    }
    Column(
        Modifier.fillMaxWidth().padding(top = if (hasEarlier) 32.dp else 96.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OpenCodeIcon(
            when (filter) {
                SessionMedia.Filter.media -> "photo.on.rectangle"
                SessionMedia.Filter.files -> "doc"
                SessionMedia.Filter.links -> "link"
            },
            contentDescription = null,
            size = OpenCodeIconSize.hero,
            tint = OpenCodeTheme.colors.tertiaryText,
        )
        Text(stringResource(title), style = OpenCodeTextStyles.headline, color = OpenCodeTheme.colors.text, textAlign = TextAlign.Center)
        Text(stringResource(message), style = OpenCodeTextStyles.subheadline, color = OpenCodeTheme.colors.secondaryText, textAlign = TextAlign.Center)
    }
}

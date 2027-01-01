package ai.opencode.feature.media

import ai.opencode.core.R as CoreR
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.log.AppLog
import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.sharing.ExperimentalFeature
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.experimental
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.PresentationAction
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.cancellable
import ai.opencode.core.store.collectState
import ai.opencode.core.store.ifLet
import ai.opencode.core.store.scope
import ai.opencode.core.strings.localized
import ai.opencode.core.ui.AppearanceColorScheme
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeNotice
import ai.opencode.core.ui.OpenCodeNoticeTone
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.OpenCodeTopBar
import ai.opencode.core.ui.OpenCodeTopBarBackButton
import ai.opencode.core.ui.OpenCodeTopBarDefaults
import ai.opencode.core.ui.OverlayBackHandler
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.rememberAppAppearance
import ai.opencode.feature.media.FullscreenViewerFeature.Action
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.accessibility.AccessibilityManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.media3.common.util.UnstableApi
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference.Kind
import androidx.compose.runtime.staticCompositionLocalOf
import java.io.File
import kotlin.math.min
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

/**
 * A real file or attachment name to show at the top centre when controls are visible, or
 * `null` when [TranscriptImagePreview.Page.label] is a generic accessibility placeholder.
 */
val TranscriptImagePreview.Page.displayTitle: String?
    get() {
        name?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        if (labelIsPlaceholder) return null
        val trimmed = label.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        // Labels that arrive already written (a model's alt text) are matched as English words.
        val placeholders = setOf(
            "image",
            "photo",
            "attachment",
            "attached image",
            "tool image",
            "agent image preview",
            "diagram",
        )
        if (lower in placeholders ||
            lower.startsWith("tool image ") ||
            lower.startsWith("attached image ") ||
            lower.startsWith("image ") ||
            lower.startsWith("photo ") ||
            lower.startsWith("attachment ") ||
            lower.startsWith("diagram, ")
        ) {
            return null
        }
        return trimmed
    }

enum class DocumentStatus { Saving, Saved, SaveFailed, NoApp }

/** Where installing the open APK stands. */
sealed interface ApkInstallState {
    data object Idle : ApkInstallState
    data class PermissionRequired(val file: File) : ApkInstallState
    data class Installing(val file: File) : ApkInstallState
    /** The confirmation dialog is gone; the system result is still on its way. */
    data class AwaitingOutcome(val file: File) : ApkInstallState
    data object Succeeded : ApkInstallState
    data class Failed(
        val reason: ApkInstallFailureReason = ApkInstallFailureReason.Unknown,
        val systemMessage: String? = null,
    ) : ApkInstallState
}

/** Whether a tap on the install button may start a new attempt from this state. */
internal fun ApkInstallState.allowsInstallAttempt(): Boolean = when (this) {
    ApkInstallState.Idle, is ApkInstallState.PermissionRequired, is ApkInstallState.Failed -> true
    // A running or finished session (Succeeded) must not be relaunched by another tap.
    is ApkInstallState.Installing, is ApkInstallState.AwaitingOutcome, ApkInstallState.Succeeded -> false
}

data class DrawingHandOff(val target: String, val image: Bitmap, val drawing: ImageDrawing)

/** What the viewer tells the person about the last save, shown as an accessible notice. */
sealed interface SaveMessage {
    data object Saved : SaveMessage
    data class Failed(val error: MediaExportError) : SaveMessage
}

/** [addDrawing] is the opener's prompt, for a viewer that [State.allowsDrawing]. */
class FullscreenViewerFeature(
    addDrawing: ImageDrawingAdd? = null,
) : Reducer<FullscreenViewerFeature.State, FullscreenViewerFeature.Action> {
    data class State(
        val preview: TranscriptImagePreview,
        val selectedID: String = preview.id,
        val coveredDocument: DocumentReturn? = null,
        val filePath: List<TranscriptImagePreview.Page> = emptyList(),
        val shareError: MediaExportError? = null,
        val documentStatus: DocumentStatus? = null,
        val apkInstall: ApkInstallState = ApkInstallState.Idle,
        val isShowingControls: Boolean = true,
        val isSaving: Boolean = false,
        val saveMessage: SaveMessage? = null,
        val isDismissed: Boolean = false,
        /** Pages can be taken out (a composer's pending photos). */
        val allowsRemove: Boolean = false,
        /** The last page was removed: the viewer goes without flying home. */
        val isDiscarded: Boolean = false,
        /** Draw on Image hands a marked-up copy to the opener's prompt (`addDrawing`). */
        val allowsDrawing: Boolean = false,
        /** Draw on Image's editor, while it's up. */
        val drawing: ImageDrawingFeature.State? = null,
        /** Add to Prompt landed: the viewer goes with the marked-up image to its thumbnail. */
        val handOff: DrawingHandOff? = null,
    ) {
        val selectedPage: TranscriptImagePreview.Page?
            get() = filePath.lastOrNull() ?: preview.pages.firstOrNull { it.id == selectedID } ?: preview.pages.firstOrNull()
    }

    data class DocumentReturn(val preview: TranscriptImagePreview, val selectedID: String, val path: List<TranscriptImagePreview.Page>, val controls: Boolean)

    sealed interface Action {
        data object Task : Action
        data class PageSelected(val id: String) : Action
        /** A drag began on the Media Carousel experiment's filmstrip. */
        data object FilmstripScrubBegan : Action
        data class FilmstripScrubbed(val id: String) : Action
        data class FilmstripTapped(val id: String) : Action
        data class RetryPageTapped(val id: String) : Action
        data class MediaLoaded(val pageID: String, val image: Bitmap?, val unavailable: Boolean = false) : Action
        data class SourceLoaded(val pageID: String, val image: Bitmap?) : Action
        /** A neighbour's pixels decoded ahead (its disk copy, or its inline bytes), so it comes in drawn. */
        data class NeighbourPrepared(val pageID: String, val image: Bitmap) : Action
        data object ImageTapped : Action
        data object CloseTapped : Action
        data class SaveTapped(val file: AgentFileViewerModel? = null, val original: Boolean = false) : Action
        data class SaveFinished(val saved: Boolean, val error: MediaExportError? = null) : Action
        data object SaveMessageDismissed : Action
        data class ShareTapped(val file: AgentFileViewerModel? = null, val original: Boolean = false) : Action
        data class ShareFailed(val error: MediaExportError) : Action
        data object ShareErrorDismissed : Action
        data class CopyImageTapped(val file: AgentFileViewerModel? = null, val original: Boolean = false) : Action
        data class CopyPathTapped(val path: String) : Action
        data class OpenFile(val file: AgentFileDestination, val gallery: TranscriptImagePreview? = null) : Action
        data object BackTapped : Action
        data object SourceTapped : Action
        data object WrapTapped : Action
        data class ExternalOpenTapped(val file: File) : Action
        data class InstallApkTapped(val file: File) : Action
        data object ApkInstallResumed : Action
        data class ApkInstallResumeFinished(val launched: Boolean) : Action
        data class ApkInstallFinished(val result: AgentFileInstallResult) : Action
        data class ApkInstallOutcomeReported(val outcome: AgentFileInstallOutcome) : Action
        data class DownloadFinished(val saved: Boolean) : Action
        data class FileImageLoaded(val file: AgentFileDestination, val image: Bitmap) : Action
        data object RemoveTapped : Action
        data class DrawCapturedFrame(val pageID: String, val frame: Bitmap) : Action
        data object DrawTapped : Action
        data class Drawing(val action: PresentationAction<ImageDrawingFeature.Action>) : Action
        data class Delegate(val action: DelegateAction) : Action

        sealed interface DelegateAction {
            /** The page's media is no longer wanted. */
            data class Removed(val id: String) : DelegateAction
        }
    }

    private data class PageLoadID(val id: String)
    private data class NeighbourLoadID(val id: String)

    private object ExportSlot
    private object DrawingSlot
    private object ApkInstallSlot

    private val body: Reducer<State, Action> = ifLet(
        id = DrawingSlot,
        parent = Reducer(::reduceViewer),
        state = { it.drawing },
        setState = { state, drawing -> state.copy(drawing = drawing) },
        action = { (it as? Action.Drawing)?.action },
        embed = { Action.Drawing(it) },
        child = ImageDrawingFeature(addDrawing ?: { null }),
    )

    override fun reduce(state: State, action: Action): Reduced<State, Action> = body.reduce(state, action)

    private fun reduceViewer(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> loadSelection(state)

        is Action.PageSelected -> if (!state.isDismissed && !state.isDiscarded && state.filePath.isEmpty() &&
            state.selectedID != action.id && state.preview.pages.any { it.id == action.id }
        ) {
            val next = loadSelection(state.copy(selectedID = action.id, apkInstall = ApkInstallState.Idle))
            Reduced(next.state, Effect.merge(Effect.cancel(listOf(ExportSlot, PageLoadID(state.selectedID), ApkInstallSlot)), next.effect))
        } else Reduced(state)

        Action.FilmstripScrubBegan -> {
            dependency(HapticsClient).prepare(Haptic.selection)
            Reduced(state)
        }
        is Action.FilmstripScrubbed -> filmstripSelected(state, action.id)
        is Action.FilmstripTapped -> filmstripSelected(state, action.id)

        is Action.OpenFile -> if (state.selectedPage?.file != null) {
            val gallery = action.gallery
            if (gallery != null && gallery.pages.any { it.id == gallery.id } && gallery.pages.all { gallery.pagesThrough(it) }) {
                val back = DocumentReturn(state.preview, state.selectedID, state.filePath, state.isShowingControls)
                val next = loadSelection(state.copy(preview = gallery, selectedID = gallery.id, filePath = emptyList(),
                    coveredDocument = back, documentStatus = null, apkInstall = ApkInstallState.Idle, shareError = null, isShowingControls = true))
                Reduced(next.state, Effect.merge(Effect.cancel(listOf(ExportSlot, ApkInstallSlot)), next.effect))
            } else navigate(state, state.filePath + TranscriptImagePreview.Page(action.file))
        } else Reduced(state)
        Action.BackTapped -> when {
            state.filePath.isNotEmpty() -> navigate(state, state.filePath.dropLast(1))
            state.coveredDocument != null -> {
                val back = state.coveredDocument
                Reduced(state.copy(preview = back.preview, selectedID = back.selectedID, filePath = back.path,
                    coveredDocument = null, isShowingControls = back.controls, drawing = null, shareError = null,
                    documentStatus = null, apkInstall = ApkInstallState.Idle),
                    Effect.cancel(listOf(ExportSlot, PageLoadID(state.selectedID), ApkInstallSlot)))
            }
            else -> Reduced(state)
        }
        Action.SourceTapped -> {
            val page = state.selectedPage
            if (page?.file == null) Reduced(state) else Reduced(state.withSelectedFile(page.copy(showsSource = !page.showsSource)))
        }
        Action.WrapTapped -> {
            val wraps = shared(SharedKeys.fileViewerWrapsLines)
            wraps.set(!wraps.value)
            Reduced(state)
        }
        is Action.ExternalOpenTapped -> {
            val reference = state.selectedPage?.file?.reference
            val client = dependency(AgentFileShareClient)
            when {
                reference == null || state.documentStatus == DocumentStatus.Saving -> Reduced(state)
                reference.isApk -> Reduced(state.copy(documentStatus = DocumentStatus.Saving),
                    Effect.run<Action>(onError = { error, send ->
                        AppLog.app.error { "File save failed: ${error::class.java.simpleName}" }
                        send(Action.DownloadFinished(false))
                    }) { send ->
                        client.saveToDownloads(action.file, reference.mime)
                        send(Action.DownloadFinished(true))
                    }.cancellable(ExportSlot))
                else -> {
                    val opened = client.view(action.file, reference.mime)
                    Reduced(state.copy(documentStatus = if (opened) null else DocumentStatus.NoApp))
                }
            }
        }
        is Action.InstallApkTapped -> {
            val reference = state.selectedPage?.file?.reference
            when {
                reference == null || !isApkFileName(reference.name) || state.isDismissed || state.isDiscarded -> Reduced(state)
                !state.apkInstall.allowsInstallAttempt() -> Reduced(state)
                else -> startApkInstall(state, action.file)
            }
        }
        Action.ApkInstallResumed -> when (val current = state.apkInstall) {
            is ApkInstallState.PermissionRequired -> {
                if (dependency(AgentFileInstallClient).canRequestPackageInstalls()) startApkInstall(state, current.file) else Reduced(state)
            }
            is ApkInstallState.Installing -> {
                val client = dependency(AgentFileInstallClient)
                val outcome = client.takeOutcome()
                if (outcome != null) {
                    Reduced(state.copy(apkInstall = installOutcomeState(outcome)))
                } else {
                    Reduced(state, Effect.run { send -> send(Action.ApkInstallResumeFinished(client.launchPendingConfirmation())) })
                }
            }
            is ApkInstallState.AwaitingOutcome -> {
                val outcome = dependency(AgentFileInstallClient).takeOutcome()
                Reduced(if (outcome != null) state.copy(apkInstall = installOutcomeState(outcome)) else state)
            }
            else -> Reduced(state)
        }
        is Action.ApkInstallResumeFinished -> when {
            // No deferred dialog left to show: the system dialog is gone. Wait for the system's
            // result; a new attempt stays blocked until an outcome says this one failed.
            state.apkInstall is ApkInstallState.Installing && !action.launched ->
                Reduced(state.copy(apkInstall = ApkInstallState.AwaitingOutcome(state.apkInstall.file)))
            else -> Reduced(state)
        }
        is Action.ApkInstallFinished -> {
            val current = state.apkInstall as? ApkInstallState.Installing
            when {
                current == null -> Reduced(state)
                action.result == AgentFileInstallResult.Started -> Reduced(state)
                action.result == AgentFileInstallResult.PermissionRequired -> {
                    val client = dependency(AgentFileInstallClient)
                    Reduced(state.copy(apkInstall = ApkInstallState.PermissionRequired(current.file)),
                        Effect.run { _ -> client.openInstallPermissionSettings() })
                }
                else -> Reduced(state.copy(apkInstall = ApkInstallState.Failed()))
            }
        }
        is Action.ApkInstallOutcomeReported -> {
            dependency(AgentFileInstallClient).takeOutcome()
            if (state.apkInstall is ApkInstallState.Installing || state.apkInstall is ApkInstallState.AwaitingOutcome) {
                Reduced(state.copy(apkInstall = installOutcomeState(action.outcome)))
            } else {
                Reduced(state)
            }
        }
        is Action.DownloadFinished -> Reduced(state.copy(documentStatus = if (action.saved) DocumentStatus.Saved else DocumentStatus.SaveFailed))
        is Action.FileImageLoaded -> {
            val page = state.selectedPage
            when {
                page == null || page.file != action.file -> Reduced(state)
                else -> {
                    val key = fileImageKey(action.file, state.preview.server)
                    val images = dependency(AgentImageCache)
                    Reduced(state.withSelectedFile(page.copy(image = action.image, placeholderSize = null)),
                        if (key == null || images.image(key) === action.image) Effect.none() else Effect.run { _ -> images.store(key, action.image) })
                }
            }
        }

        is Action.RetryPageTapped -> loadPageIfNeeded(action.id, state, forceRetry = true)

        is Action.MediaLoaded -> {
            val index = state.activePageIndex(action.pageID)
            if (index < 0) Reduced(state) else {
                val page = state.preview.pages[index]
                Reduced(state.withPage(index, page.copy(image = action.image ?: page.image,
                    isUnavailable = action.unavailable, loadFailed = action.image == null && !action.unavailable)))
            }
        }

        is Action.SourceLoaded -> {
            val index = state.activePageIndex(action.pageID)
            if (index < 0) Reduced(state) else {
                val page = state.preview.pages[index]
                Reduced(state.withPage(index, page.copy(image = action.image ?: page.image,
                    placeholderSize = if (action.image != null) null else page.placeholderSize,
                    originalFailed = action.image == null && page.original != null,
                    loadFailed = action.image == null,
                    hasDecodedOriginal = action.image != null && page.original != null)))
            }
        }

        is Action.NeighbourPrepared -> {
            val selected = state.activePageIndex(state.selectedID)
            val index = state.preview.pages.indexOfFirst { it.id == action.pageID }
            val page = state.preview.pages.getOrNull(index)
            if (selected < 0 || page == null || kotlin.math.abs(index - selected) > 1 || (page.image != null && page.placeholderSize == null)) Reduced(state) else {
                Reduced(state.withPage(index, page.copy(image = action.image, placeholderSize = null, hasDecodedOriginal = !page.usesFileViewer && page.original != null)))
            }
        }

        Action.ImageTapped -> Reduced(state.copy(isShowingControls = !state.isShowingControls))

        Action.CloseTapped -> Reduced(state.copy(isDismissed = true, drawing = null, apkInstall = ApkInstallState.Idle),
            Effect.cancel(listOf(ExportSlot, PageLoadID(state.selectedID), ApkInstallSlot)))

        is Action.SaveTapped -> {
            val page = state.selectedPage
            val model = action.file
            val supported = page != null && !page.isUnavailable && !page.loadFailed && when {
                page.file != null -> {
                    val destination = page.file
                    model != null && model.reference == destination.reference && model.directory == destination.directory &&
                        (destination.reference.kind == Kind.Image || destination.reference.kind == Kind.Video)
                }
                page.videoURL != null -> true
                else -> !page.isVideo && page.image != null
            }
            if (state.isSaving || state.isDismissed || state.isDiscarded || !supported) {
                Reduced(state)
            } else {
                val photoSave = dependency(PhotoSaveClient)
                val policy = exportPolicy(action.original)
                val server = state.preview.server
                Reduced(
                    state.copy(isSaving = true, saveMessage = null),
                    Effect.run { send ->
                        val failure = try {
                            val item = MediaExportSupport.itemFor(page, server = server, fileModel = model)
                            if (item == null || item.kind == MediaExportKind.Document) {
                                MediaExportError.Failed(
                                    localized(R.string.media_save_failed_title),
                                    localized(R.string.media_export_failed_detail),
                                )
                            } else {
                                photoSave.save(item, policy)
                                null
                            }
                        } catch (cancellation: kotlinx.coroutines.CancellationException) {
                            throw cancellation
                        } catch (error: Throwable) {
                            AppLog.app.error { "Media save failed: ${error::class.java.name}" }
                            MediaExportError.from(error)
                        }
                        send(Action.SaveFinished(failure == null, failure))
                    },
                )
            }
        }

        is Action.SaveFinished -> {
            dependency(HapticsClient).play(if (action.saved) Haptic.success else Haptic.error)
            val failure = action.error ?: MediaExportError.Failed(
                localized(R.string.media_save_failed_title),
                localized(R.string.media_export_failed_detail),
            )
            Reduced(state.copy(
                isSaving = false,
                saveMessage = if (action.saved) SaveMessage.Saved else SaveMessage.Failed(failure),
            ))
        }

        Action.SaveMessageDismissed -> Reduced(state.copy(saveMessage = null))

        is Action.ShareFailed -> {
            dependency(HapticsClient).play(Haptic.error)
            Reduced(state.copy(shareError = action.error))
        }
        Action.ShareErrorDismissed -> Reduced(state.copy(shareError = null))
        is Action.ShareTapped -> {
            val page = state.selectedPage
            val model = action.file
            if (state.isDismissed || state.isDiscarded || page == null) Reduced(state)
            else {
                val share = dependency(MediaShareClient)
                val policy = exportPolicy(action.original)
                val server = state.preview.server
                Reduced(state, Effect.run<Action>(onError = { error, send ->
                    send(Action.ShareFailed(MediaExportError.from(error)))
                }) { send ->
                    val item = MediaExportSupport.itemFor(page, server = server, fileModel = model)
                    if (item != null) share.share(listOf(item), policy)
                    else send(Action.ShareFailed(MediaExportError.Failed(
                        localized(R.string.media_share_failed_title),
                        localized(R.string.media_export_failed_detail),
                    )))
                }.cancellable(ExportSlot, cancelInFlight = true))
            }
        }

        is Action.CopyImageTapped -> {
            val page = state.selectedPage
            val model = action.file
            if (state.isDismissed || state.isDiscarded || page == null) Reduced(state)
            else {
                val clipboard = dependency(MediaClipboardClient)
                val policy = exportPolicy(action.original)
                val server = state.preview.server
                Reduced(state, Effect.run<Action>(onError = { error, send ->
                    send(Action.ShareFailed(MediaExportError.from(error)))
                }) { send ->
                    val item = MediaExportSupport.itemFor(page, server = server, fileModel = model)
                    if (item != null && item.kind == MediaExportKind.Image) clipboard.copyImage(item, policy)
                    else send(Action.ShareFailed(MediaExportError.Failed(
                        localized(R.string.media_export_failed_title),
                        localized(R.string.media_export_failed_detail),
                    )))
                }.cancellable(ExportSlot, cancelInFlight = true))
            }
        }

        is Action.CopyPathTapped -> Reduced(state, Effect.run { _ ->
            runCatching { dependency(MediaClipboardClient).copyText(action.path) }
        })

        Action.RemoveTapped -> {
            val index = state.preview.pages.indexOfFirst { it.id == state.selectedID }
            if (!state.allowsRemove || state.filePath.isNotEmpty() || state.coveredDocument != null || state.isDiscarded || index < 0) {
                Reduced(state)
            } else {
                val pages = state.preview.pages.toMutableList()
                val removed = pages.removeAt(index)
                val removedEffect = Effect.send(Action.Delegate(Action.DelegateAction.Removed(removed.id)))
                if (pages.isEmpty()) {
                    Reduced(state.copy(isDiscarded = true, apkInstall = ApkInstallState.Idle),
                        Effect.merge(Effect.cancel(listOf(ExportSlot, PageLoadID(removed.id), ApkInstallSlot)), removedEffect))
                } else {
                    val next = loadSelection(state.copy(preview = state.preview.copy(pages = pages),
                        selectedID = pages[min(index, pages.lastIndex)].id, apkInstall = ApkInstallState.Idle))
                    Reduced(next.state, Effect.merge(Effect.cancel(listOf(ExportSlot, PageLoadID(removed.id), ApkInstallSlot)), Effect.concatenate(removedEffect, next.effect)))
                }
            }
        }

        is Action.DrawCapturedFrame -> {
            val page = state.selectedPage
            if (page?.id != action.pageID || !page.isVideo || page.isUnavailable || page.loadFailed || page.originalFailed || !state.allowsDrawing || state.drawing != null ||
                state.handOff != null || state.isDismissed || state.isDiscarded) Reduced(state)
            else Reduced(state.copy(drawing = ImageDrawingFeature.State(action.frame)))
        }

        Action.DrawTapped -> {
            val page = state.selectedPage
            val image = page?.image
            if (!state.allowsDrawing || state.handOff != null || state.isDismissed || state.isDiscarded || page == null || page.isVideo || page.originalPending || page.originalFailed || page.loadFailed || image == null) {
                Reduced(state)
            } else {
                Reduced(state.copy(drawing = ImageDrawingFeature.State(image)))
            }
        }

        is Action.Drawing -> {
            val presented = (action.action as? PresentationAction.Presented)?.action
            val delegate = (presented as? ImageDrawingFeature.Action.Delegate)?.action
            val drawing = state.drawing
            when {
                delegate is ImageDrawingFeature.Action.DelegateAction.Added && drawing != null ->
                    Reduced(state.copy(handOff = DrawingHandOff(delegate.target, drawing.image, drawing.drawing)))
                delegate == ImageDrawingFeature.Action.DelegateAction.Dismiss -> Reduced(state.copy(drawing = null))
                else -> Reduced(state)
            }
        }

        is Action.Delegate -> Reduced(state)
    }

    private fun startApkInstall(state: State, file: File): Reduced<State, Action> {
        val client = dependency(AgentFileInstallClient)
        client.takeOutcome()
        return if (!client.canRequestPackageInstalls()) {
            Reduced(
                state.copy(apkInstall = ApkInstallState.PermissionRequired(file)),
                Effect.run { _ -> client.openInstallPermissionSettings() },
            )
        } else {
            Reduced(
                state.copy(apkInstall = ApkInstallState.Installing(file)),
                Effect.run { send -> send(Action.ApkInstallFinished(client.install(file))) }
                    .cancellable(ApkInstallSlot, cancelInFlight = true),
            )
        }
    }

    private fun installOutcomeState(outcome: AgentFileInstallOutcome): ApkInstallState = when (outcome) {
        AgentFileInstallOutcome.Success -> ApkInstallState.Succeeded
        is AgentFileInstallOutcome.Failure -> ApkInstallState.Failed(outcome.reason, outcome.systemMessage)
    }

    private fun State.withSelectedFile(page: TranscriptImagePreview.Page): State = if (filePath.isEmpty()) {
        withPage(preview.pages.indexOfFirst { it.id == selectedID }, page)
    } else copy(filePath = filePath.dropLast(1) + page)

    private fun navigate(state: State, path: List<TranscriptImagePreview.Page>): Reduced<State, Action> = Reduced(
        state.copy(filePath = path, selectedID = path.lastOrNull()?.id ?: state.preview.id,
            drawing = null, documentStatus = null, apkInstall = ApkInstallState.Idle, shareError = null),
        Effect.cancel(listOf(ExportSlot, ApkInstallSlot)),
    )

    private fun State.activePageIndex(id: String): Int =
        if (isDismissed || isDiscarded || filePath.isNotEmpty() || selectedID != id) -1
        else preview.pages.indexOfFirst { it.id == id }

    /** The filmstrip picks a page as a swipe does, and ticks when the page changes. */
    private fun filmstripSelected(state: State, id: String): Reduced<State, Action> {
        val next = reduceViewer(state, Action.PageSelected(id))
        if (next.state.selectedID != state.selectedID) dependency(HapticsClient).play(Haptic.selection)
        return next
    }

    private fun loadSelection(state: State): Reduced<State, Action> {
        val selected = state.activePageIndex(state.selectedID)
        if (selected < 0) return Reduced(state)
        val server = state.preview.server
        val images = dependency(AgentImageCache)
        val previews = dependency(AgentImagePreviews)
        val pages = state.preview.pages.mapIndexed { index, page ->
            when {
                kotlin.math.abs(index - selected) > 1 -> page.evicted()
                page.image == null && page.videoURL == null && page.file?.reference?.kind == Kind.Image -> {
                    val key = fileImageKey(page.file, server)
                    val decoded = key?.let(images::image)
                    // The transcript preview's pixels, when they're the whole image: never a thumbnail scaled up.
                    val preview = if (decoded == null && server != null && page.file.reference.media == null) {
                        page.file.reference.target(page.file.directory)?.let { AgentImageCache.fullResolutionPreview(previews, AgentImageKey(server.persistenceID, it.absolutePath)) }
                    } else null
                    (decoded ?: preview)?.let { page.copy(image = it) }
                        ?: (if (index == selected) previewStandIn(page, server, previews) else null)
                        ?: page
                }
                else -> page
            }
        }
        val loaded = loadPageIfNeeded(state.selectedID, state.copy(preview = state.preview.copy(pages = pages)))
        val ahead = pages.withIndex().filter { (index, page) -> kotlin.math.abs(index - selected) == 1 && (page.image == null || page.placeholderSize != null) }
            .mapNotNull { (_, page) -> prepareNeighbour(page, server) }
        return if (ahead.isEmpty()) loaded else Reduced(loaded.state, Effect.merge(listOf(loaded.effect) + ahead))
    }

    /** Decodes a neighbour's pixels from what the device already holds; never reads the network. */
    private fun prepareNeighbour(page: TranscriptImagePreview.Page, server: OpenCodeServer?): Effect<Action>? {
        val id = page.id
        val decodeContext = dependency(VisualDecodeContext)
        val file = page.file
        val effect: Effect<Action> = when {
            file != null && page.videoURL == null && file.reference.kind == Kind.Image && server != null -> {
                val key = fileImageKey(file, server) ?: return null
                val images = dependency(AgentImageCache)
                Effect.run { send ->
                    val copy = withContext(decodeContext) { runCatching { AgentFileViewerModel.diskCopy(file, server) }.getOrNull() } ?: return@run
                    val image = images.decodeFile(key, copy) ?: return@run
                    send(Action.NeighbourPrepared(id, image))
                }
            }
            !page.usesFileViewer && page.original != null && !page.isUnavailable && !page.originalFailed -> {
                val original = page.original
                Effect.run { send ->
                    val image = withContext(decodeContext) { decodeBitmap(original) } ?: return@run
                    send(Action.NeighbourPrepared(id, image))
                }
            }
            else -> return null
        }
        return effect.cancellable(NeighbourLoadID(id), cancelInFlight = true)
    }

    private fun loadPageIfNeeded(id: String, state: State, forceRetry: Boolean = false): Reduced<State, Action> {
        val index = state.activePageIndex(id)
        if (index < 0) return Reduced(state)
        val page = state.preview.pages[index]
        if (page.usesFileViewer || page.isUnavailable || (!forceRetry && (page.loadFailed || page.originalFailed))) return Reduced(state)
        val original = page.original.takeIf { !page.hasDecodedOriginal }
        val source = page.imageSource.takeIf { page.image == null }
        val server = state.preview.server
        val decodeContext = dependency(VisualDecodeContext)
        val effect: Effect<Action> = if (original != null || source != null) {
            Effect.run { send ->
                val image = try {
                    withContext(decodeContext) {
                        if (original != null) decodeBitmap(original) else source?.load(server)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                send(Action.SourceLoaded(id, image))
            }
        } else {
            val hash = page.mediaHash ?: return Reduced(state)
            if (page.image != null) return Reduced(state)
            val references = dependency(MediaReferenceClient)
            Effect.run { send ->
                val loaded = withContext(decodeContext) {
                    val result = if (server != null) references.load(server, hash) else {
                        references.cachedData(hash)?.let(MediaReferenceLoadResult::Loaded) ?: MediaReferenceLoadResult.Unavailable
                    }
                    val image = (result as? MediaReferenceLoadResult.Loaded)?.let { CachedImage.decoded(id, it.data, hash) }
                    Action.MediaLoaded(id, image, unavailable = result == MediaReferenceLoadResult.Unavailable)
                }
                send(loaded)
            }
        }
        return Reduced(state.withPage(index, page.copy(loadFailed = false)), effect.cancellable(PageLoadID(id), cancelInFlight = true))
    }

    private fun State.withPage(index: Int, page: TranscriptImagePreview.Page): State =
        copy(preview = preview.copy(pages = preview.pages.toMutableList().also { it[index] = page }))

    private fun fileImageKey(file: AgentFileDestination, server: OpenCodeServer?): String? =
        server?.let { AgentImageCache.key(it, file.reference, file.directory) }


    private fun decodeBitmap(data: ByteArray): Bitmap? =
        if (data.isEmpty()) null else BitmapFactory.decodeByteArray(data, 0, data.size)
}

private fun exportPolicy(original: Boolean): ExportMetadataPolicy =
    if (original) ExportMetadataPolicy.OriginalWithMetadata else ExportMetadataPolicy.Sanitized

/**
 * [page] showing its file's shared preview (the transcript card's) at the file's own
 * size, when the preview holds the file as it is now but fewer pixels than it. Null otherwise.
 */
internal fun previewStandIn(
    page: TranscriptImagePreview.Page,
    server: OpenCodeServer?,
    previews: AgentImagePreviews,
): TranscriptImagePreview.Page? {
    if (page.image != null || page.videoURL != null || server == null) return null
    val file = page.file ?: return null
    if (file.reference.kind != Kind.Image || file.reference.media != null) return null
    val target = file.reference.target(file.directory) ?: return null
    val key = AgentImageKey(server.persistenceID, target.absolutePath)
    val entry = previews.entry(key)
    if (entry.phase != AgentImagePreviews.Phase.Loaded) return null
    val image = previews.image(key) ?: return null
    val size = entry.size ?: return null
    if (size.width <= 0 || size.height <= 0 || image.height <= 0) return null
    val aspect = image.width.toDouble() / image.height
    if (kotlin.math.abs(aspect / (size.width / size.height) - 1) > 0.02) return null
    return page.copy(image = image, placeholderSize = size)
}

/** The selected page standing on its shared preview from the first frame, when nothing better is resident. */
internal fun TranscriptImagePreview.withSelectedStandIn(): TranscriptImagePreview {
    val index = pages.indexOfFirst { it.id == id }
    val page = pages.getOrNull(index) ?: return this
    val file = page.file ?: return this
    val server = server ?: return this
    val images = dependency(AgentImageCache)
    val previews = dependency(AgentImagePreviews)
    val key = AgentImageCache.key(server, file.reference, file.directory) ?: return this
    if (images.image(key) != null) return this
    val target = file.reference.target(file.directory) ?: return this
    if (AgentImageCache.fullResolutionPreview(previews, AgentImageKey(server.persistenceID, target.absolutePath)) != null) return this
    val standIn = previewStandIn(page, server, previews) ?: return this
    return copy(pages = pages.toMutableList().also { it[index] = standIn })
}

/** The session supplies a snapshot for visual links, resolved relative to the open document. */
val LocalDocumentVisualGallery = staticCompositionLocalOf<(AgentFileDestination) -> TranscriptImagePreview?> { { null } }

private val TranscriptImagePreview.Page.isVisual: Boolean
    get() = file == null || file.reference.kind == Kind.Image || file.reference.kind == Kind.Video

private val TranscriptImagePreview.Page.isAudio: Boolean
    get() = file?.reference?.kind == Kind.Audio

/** A gallery pages through its images and video, and audio when it holds more than the one page. */
private fun TranscriptImagePreview.pagesThrough(page: TranscriptImagePreview.Page): Boolean =
    page.isVisual || (page.isAudio && pages.size > 1)

/**
 * The opener’s exact gallery or a single file. Linked documents scroll in their own page,
 * never inside the image pager. Both surfaces use the same selection, toolbar and editor.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@Composable
fun FullscreenViewer(
    store: StoreOf<FullscreenViewerFeature.State, FullscreenViewerFeature.Action>,
    viewer: MediaViewerState,
) {
    val state by store.collectState()
    val talkBack = rememberTalkBackEnabled()
    val page = state.selectedPage ?: return
    val root = state.filePath.isEmpty() && state.coveredDocument == null
    val gallery = state.filePath.isEmpty() && state.preview.pagesThrough(page)
    val tracksSource = root || state.coveredDocument != null
    val documentGallery = LocalDocumentVisualGallery.current
    val file = rememberSelectedFile(state)
    val ready = file?.phase as? AgentFileViewerModel.Phase.Ready
    val image = (ready?.content as? AgentFileViewerModel.Content.Image)?.image
    LaunchedEffect(file, image) {
        if (image != null && page.file != null) store.send(Action.FileImageLoaded(page.file, image))
    }
    OverlayBackHandler(enabled = !root && state.drawing == null) { store.send(Action.BackTapped) }
    // The system reports the result of a confirmed install through the receiver, not the viewer.
    val installClient = remember { dependency(AgentFileInstallClient) }
    LaunchedEffect(installClient) {
        installClient.outcomes.collect { store.send(Action.ApkInstallOutcomeReported(it)) }
    }
    // Coming back from the unknown-apps settings screen retries a waiting install.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, store) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) store.send(Action.ApkInstallResumed)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // The status bar and the image on screen, before the flight starts; again once a `media:<hash>`
    // page's image arrives.
    DisposableEffect(viewer, tracksSource, page.id, page.image) {
        if (tracksSource) {
            viewer.show(sourceID = page.id, image = page.image.takeUnless { page.isVideo }, isVideo = page.isVideo)
        } else {
            viewer.show(sourceID = viewer.sourceID, image = null)
        }
        onDispose { }
    }
    LaunchedEffect(store) { store.send(FullscreenViewerFeature.Action.Task) }
    val showing = state.isShowingControls || talkBack
    DisposableEffect(viewer, showing) {
        viewer.setStatusBarHidden(!showing)
        onDispose { }
    }
    LaunchedEffect(state.isDismissed) {
        if (state.isDismissed) viewer.dismiss()
    }
    LaunchedEffect(state.isDiscarded) {
        if (state.isDiscarded) viewer.discard()
    }
    val editorFrame = remember { mutableStateOf<Rect?>(null) }
    val handOff = state.handOff
    LaunchedEffect(handOff) {
        if (handOff != null) viewer.handOff(handOff, editorFrame.value)
    }

    val remote = ready?.content as? AgentFileViewerModel.Content.Player
    val movie = remote?.takeUnless { it.isAudio }?.player ?: page.videoURL?.takeIf { page.file == null }?.let { rememberLocalMoviePlayer(it) }
    // In a gallery the chrome carries audio's transport, as it does a video's.
    val audio = remote?.takeIf { it.isAudio && gallery }?.player
    // Audio has nothing to show but its controls: they come back as its page is reached.
    LaunchedEffect(audio) {
        if (audio != null && !store.state.isShowingControls) store.send(Action.ImageTapped)
    }
    val pip = movie?.let { rememberAgentFilePictureInPicture(it, false) }
    // Each registration belongs to this selection; an old surface's disposal cannot clear its successor.
    var capture by remember(page.id, movie) { mutableStateOf<(() -> Bitmap?)?>(null) }
    var captureFailed by remember(page.id, movie) { mutableStateOf(false) }
    val visualMovie: @Composable () -> Unit = {
        if (movie != null) MovieContentPage(movie, page.label, { store.send(Action.ImageTapped) }, { viewer.isZoomed = it },
            { frame -> if (tracksSource) viewer.mediaFrames[page.id] = frame; pip?.videoFrame = frame },
            { capture = it; if (tracksSource) viewer.videoRendered(page.id.takeIf { _ -> it != null }) },
            modifier = Modifier.testTag(if (pip?.isActive == true) "agent-file-pip" else if (remote?.isStreaming == true) "agent-file-player-streaming" else "agent-file-player"),
            isHidden = state.handOff != null || tracksSource && viewer.mediaHidden && viewer.image != null)
    }
    val wrapsLines by remember { shared(SharedKeys.fileViewerWrapsLines) }.flow.collectAsState()
    val carouselStored by remember { shared(experimental(ExperimentalFeature.mediaCarousel)) }.flow.collectAsState()
    val filmstrip = gallery && state.preview.pages.size > 1 && ExperimentalFeature.mediaCarousel.isActive(carouselStored)
    val visible = pip?.isActive != true && controlsAreVisible(state.isShowingControls, talkBack, viewer.chromeHidden) &&
        state.drawing == null && state.handOff == null
    val safe = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
    val reduceMotion = rememberReduceMotion()
    val enter = fadeIn(MotionRole.Swap.animation(MotionPhase.Enter, reduceMotion))
    val exit = fadeOut(MotionRole.Swap.animation(MotionPhase.Exit, reduceMotion))
    val actions: @Composable () -> Unit = {
        ViewerActions(state, file, wrapsLines, pip, movie != null, capture != null, onDraw = {
            if (!page.isVideo) store.send(Action.DrawTapped) else {
                val frame = capture?.invoke()
                if (frame != null) store.send(Action.DrawCapturedFrame(page.id, frame)) else captureFailed = true
            }
        }, send = store::send)
    }
    val body: @Composable () -> Unit = {
        val background = when {
            file == null -> Color.Transparent
            !file.reference.kind.isMedia -> OpenCodeTheme.colors.canvas
            root -> Color.Transparent
            else -> Color.Black
        }
        Box(Modifier.fillMaxSize().background(background).then(if (file != null) Modifier.testTag("agent-file-viewer") else Modifier)) {
            when {
                gallery -> VisualPager(state, viewer, store::send, flight = tracksSource,
                    selectedContent = when {
                        movie != null -> visualMovie
                        audio != null -> ({
                            Box(Modifier.fillMaxSize().clickable(interactionSource = null, indication = null) { store.send(Action.ImageTapped) }
                                .testTag("agent-file-audio")) {
                                // Above the chrome's centred play button.
                                Box(Modifier.fillMaxSize().padding(bottom = 320.dp)) { AudioArtwork(page.name ?: page.label) }
                            }
                        })
                        // The file's pixels before the page holds them (they reach it a frame later).
                        image != null && page.image == null -> ({
                            ViewerImage(page, image, viewer, selected = true, flight = tracksSource, handingOff = state.handOff != null, onTap = { store.send(Action.ImageTapped) })
                        })
                        file != null && image == null && page.image == null -> ({
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                AgentFilePage(file, wrapsLines, false, null, true, null, {}, {})
                            }
                        })
                        else -> null
                    })
                movie != null -> visualMovie()
                image != null -> ViewerImage(page, image, viewer, selected = true, flight = root, handingOff = state.handOff != null, onTap = { store.send(Action.ImageTapped) })
                file != null -> Box(
                    Modifier.fillMaxSize().padding(top = safe.asPaddingValues().calculateTopPadding() + OpenCodeTopBarDefaults.height),
                    contentAlignment = Alignment.Center,
                ) {
                    AgentFilePage(file, wrapsLines, page.showsSource, state.documentStatus, background == Color.Transparent, pip,
                        onOpen = { store.send(Action.OpenFile(it, documentGallery(it))) }, onExternalOpen = { store.send(Action.ExternalOpenTapped(it)) },
                        apkInstall = state.apkInstall, onInstallApk = { store.send(Action.InstallApkTapped(it)) })
                }
                else -> Unit
            }
            if (gallery || movie != null) {
                ViewerChrome(visible, viewer.chromeFadeSeconds.takeIf { viewer.chromeHidden }, ViewerChromeModel(
                    title = page.displayTitle,
                    detail = file?.locationLabel ?: page.detail,
                    index = state.preview.pages.indexOfFirst { it.id == page.id }.coerceAtLeast(0),
                    count = if (gallery) state.preview.pages.size else 1,
                    movie = movie ?: audio,
                    showsActions = file == null || ready != null || file.shareProgress != null,
                    removes = root && state.allowsRemove,
                    removeEnabled = !state.isDiscarded,
                    autoHides = !talkBack && audio == null,
                    onClose = { store.send(if (root) Action.CloseTapped else Action.BackTapped) },
                    onRemove = { store.send(Action.RemoveTapped) },
                    onToggle = { store.send(Action.ImageTapped) },
                    actions = actions,
                    filmstrip = if (filmstrip) ({
                        MediaFilmstrip(
                            pages = state.preview.pages,
                            selectedIndex = state.preview.pages.indexOfFirst { it.id == page.id }.coerceAtLeast(0),
                            onScrubBegan = { store.send(Action.FilmstripScrubBegan) },
                            onScrubbed = { store.send(Action.FilmstripScrubbed(it)) },
                            onTapped = { store.send(Action.FilmstripTapped(it)) },
                        )
                    }) else null,
                ))
            } else {
                AnimatedVisibility(visible, enter = enter, exit = exit, modifier = Modifier.align(Alignment.TopCenter)) {
                    OpenCodeTopBar(
                        containerColor = background, hairline = file != null && !file.reference.kind.isMedia, centerTitle = true,
                        title = { ViewerTitle(page, file) },
                        navigation = {
                            when {
                                !root -> OpenCodeTopBarBackButton(onClick = { store.send(Action.BackTapped) })
                                file != null -> TextButton(onClick = { store.send(Action.CloseTapped) }, modifier = Modifier.testTag("agent-file-done")) { Text(stringResource(CoreR.string.common_done)) }
                                else -> OpenCodeIconButton(SFSymbol.Xmark, stringResource(CoreR.string.common_close), { store.send(Action.CloseTapped) }, Modifier.testTag("image-gallery-close"))
                            }
                        },
                        actions = { actions() },
                    )
                }
            }
            state.saveMessage?.let { message ->
                val error = (message as? SaveMessage.Failed)?.error
                val saved = message is SaveMessage.Saved
                OpenCodeNotice(
                    title = if (saved) stringResource(R.string.media_save_succeeded) else error?.title ?: stringResource(R.string.media_save_failed_title),
                    detail = if (saved) null else error?.detail,
                    tone = if (saved) OpenCodeNoticeTone.attention else OpenCodeNoticeTone.failure,
                    symbol = if (saved) SFSymbol.CheckmarkCircleFill else SFSymbol.ExclamationmarkCircleFill,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 104.dp).testTag("media-save-feedback"),
                )
            }
        }
    }
    if (!root && file?.reference?.kind?.isMedia == true) {
        OpenCodeTheme(theme = rememberAppAppearance().theme, appearance = AppearanceColorScheme.Dark, content = body)
    } else body()

    LaunchedEffect(state.saveMessage) {
        if (state.saveMessage != null) {
            delay(3_000)
            store.send(Action.SaveMessageDismissed)
        }
    }
    if (captureFailed) {
        val dismiss = { captureFailed = false }
        OpenCodeAlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.media_video_capture_failed_title)) },
            confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(CoreR.string.common_ok)) } })
    }
    state.shareError?.let { error ->
        val dismiss = { store.send(Action.ShareErrorDismissed) }
        OpenCodeAlertDialog(onDismissRequest = dismiss, title = { Text(error.title) }, text = { Text(error.detail) },
            confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(CoreR.string.common_ok)) } })
    }

    // The editor stays over the viewer until the added image is ready to leave it.
    val editor = state.drawing
        ?: state.handOff?.takeIf { !viewer.handOffCovered }?.let { ImageDrawingFeature.State(it.image, it.drawing, isAdding = true) }
    editor?.let { first ->
        val drawing = remember(store) {
            // The last state, so the scope never reads `null` while its dismissal lands.
            var last = first
            store.scope<FullscreenViewerFeature.State, FullscreenViewerFeature.Action, ImageDrawingFeature.State, ImageDrawingFeature.Action>(
                state = { it.drawing?.also { current -> last = current } ?: last },
                action = { FullscreenViewerFeature.Action.Drawing(PresentationAction.Presented(it)) },
            )
        }
        val zoomedFrame = viewer.pageFrames[page.id]?.takeIf { viewer.isZoomed && !page.isVideo }
        ImageDrawingEditor(drawing, zoomedFrame, onImageFrame = { editorFrame.value = it })
    }
}

/** A link covers its document without dropping the download or PDF; popping releases just the link. */
@Composable
private fun rememberSelectedFile(state: FullscreenViewerFeature.State): AgentFileViewerModel? {
    val back = state.coveredDocument
    val preview = back?.preview ?: state.preview
    val links = back?.path ?: state.filePath
    val rootID = if (links.isEmpty()) back?.selectedID ?: state.selectedID else preview.id
    val path = listOfNotNull(preview.pages.firstOrNull { it.id == rootID }?.file) + links.mapNotNull { it.file } +
        listOfNotNull(state.selectedPage?.file.takeIf { back != null })
    val models = path.mapIndexed { index, file ->
        key(index, file) {
            val model = remember {
                val seed = state.selectedPage?.takeIf { index == 0 && it.file == file && it.placeholderSize == null }?.image
                AgentFileViewerModel(file.reference, requireNotNull(preview.server), file.directory, seed = seed).also { it.openResident() }
            }
            DisposableEffect(model) { onDispose { model.release() } }
            model
        }
    }
    val selected = models.lastOrNull()?.takeIf { state.selectedPage?.file != null } ?: return null
    DisposableEffect(selected) {
        selected.open()
        onDispose { selected.stop() }
    }
    return selected
}

@Composable
private fun ViewerTitle(page: TranscriptImagePreview.Page, file: AgentFileViewerModel?) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        page.displayTitle?.let { title ->
            Text(title, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                style = if (file != null) OpenCodeTextStyles.headline else OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.Medium),
                modifier = Modifier.testTag("image-gallery-title"))
        }
        (file?.locationLabel ?: page.detail)?.let { detail ->
            Text(detail, maxLines = 1, overflow = TextOverflow.StartEllipsis, style = OpenCodeTextStyles.caption1,
                color = if (file != null) OpenCodeTheme.colors.secondaryText else Color.White.copy(alpha = 0.6f),
                modifier = Modifier.testTag("image-gallery-detail"))
        }
    }
}

/** The same actions in the document title bar or the gallery's bottom toolbar. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@Composable
private fun ViewerActions(
    state: FullscreenViewerFeature.State,
    file: AgentFileViewerModel?,
    wrapsLines: Boolean,
    pip: AgentFilePictureInPicture?,
    hasMovie: Boolean,
    canCapture: Boolean,
    onDraw: () -> Unit,
    send: (Action) -> Unit,
) {
    val page = state.selectedPage ?: return
    val content = (file?.phase as? AgentFileViewerModel.Phase.Ready)?.content
    val markdown = content is AgentFileViewerModel.Content.Markdown && LocalAgentFileMarkdown.current != null
    if (markdown) {
        IconButton(onClick = { send(Action.SourceTapped) }, modifier = Modifier.testTag("agent-file-source-toggle")) {
            OpenCodeIcon(if (page.showsSource) "doc.richtext" else "chevron.left.forwardslash.chevron.right",
                contentDescription = if (page.showsSource) stringResource(R.string.media_file_show_preview_description) else stringResource(R.string.media_file_show_source_description))
        }
    }
    if (content is AgentFileViewerModel.Content.Text || (content is AgentFileViewerModel.Content.Markdown && (!markdown || page.showsSource))) {
        IconButton(onClick = { send(Action.WrapTapped) }) {
            OpenCodeIcon(if (wrapsLines) "arrow.left.and.right.text.vertical" else "text.word.spacing",
                contentDescription = if (wrapsLines) stringResource(R.string.media_file_unwrap_lines_description) else stringResource(R.string.media_file_wrap_lines_description))
        }
    }
    if (pip?.isSupported == true) {
        IconButton(onClick = pip::start, modifier = Modifier.testTag("agent-file-pip-start")) {
            OpenCodeIcon("pip.enter", contentDescription = stringResource(R.string.media_file_start_pip_description))
        }
    }
    val drawable = if (page.isVideo) hasMovie else file == null || content is AgentFileViewerModel.Content.Image
    if (state.allowsDrawing && drawable) {
        OpenCodeIconButton(SFSymbol.Pencil, stringResource(R.string.media_drawing_draw_on_image_description), onDraw, Modifier.testTag("image-gallery-draw"),
            style = OpenCodeIconButtonStyle.Standard, enabled = if (page.isVideo) canCapture else page.image != null && !page.originalPending && !page.originalFailed && !page.loadFailed)
    }
    val inlineImage = file == null && !page.isVideo
    val inlineVideo = file == null && page.videoURL != null
    val fileImage = file != null && content is AgentFileViewerModel.Content.Image
    val fileVideo = file != null && content is AgentFileViewerModel.Content.Player && !content.isAudio
    val showsSave = inlineImage || inlineVideo || fileImage || fileVideo
    val canSharePage = file != null || MediaExportSupport.canSharePage(page)
    val canSavePage = if (inlineImage) page.image != null else true
    if (showsSave) {
        OpenCodeIconButton(
            SFSymbol.SquareAndArrowDown,
            stringResource(R.string.media_viewer_save_to_photos_description),
            { send(Action.SaveTapped(file)) },
            Modifier.testTag(if (file == null) "image-gallery-save" else "agent-file-save"),
            style = OpenCodeIconButtonStyle.Standard,
            enabled = !state.isSaving && file?.shareProgress == null && canSavePage,
        )
    }
    val progress = file?.shareProgress
    if (progress != null) {
        val downloadingDescription = stringResource(R.string.media_file_share_downloading_description)
        Box(Modifier.size(48.dp).testTag("agent-file-share-progress"), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(20.dp).semantics {
                contentDescription = downloadingDescription
                stateDescription = progressText(progress.received, progress.expected)
            }, strokeWidth = 2.dp)
        }
    } else if (file == null || content != null) {
        OpenCodeIconButton(SFSymbol.SquareAndArrowUp, stringResource(CoreR.string.common_share), { send(Action.ShareTapped(file)) },
            Modifier.testTag(if (file == null) "image-gallery-share" else "agent-file-share"),
            style = OpenCodeIconButtonStyle.Standard, enabled = canSharePage)
    }
    val copyPath = MediaExportSupport.copyPathFor(page)
    val imagePage = !page.isVideo && (file == null || content is AgentFileViewerModel.Content.Image)
    val canCopyImage = imagePage && canSharePage
    val canShareOriginal = imagePage && canSharePage && (file == null || content != null)
    if (canCopyImage || copyPath != null || canShareOriginal) {
        var menuOpen by remember { mutableStateOf(false) }
        Box {
            OpenCodeIconButton(
                SFSymbol.Ellipsis,
                stringResource(R.string.media_more_actions_description),
                { menuOpen = true },
                Modifier.testTag(if (file == null) "image-gallery-more" else "agent-file-more"),
                style = OpenCodeIconButtonStyle.Standard,
            )
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (canCopyImage) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_copy_image)) },
                        leadingIcon = { OpenCodeIcon(SFSymbol.DocOnDoc, null) },
                        onClick = { menuOpen = false; send(Action.CopyImageTapped(file)) },
                        modifier = Modifier.testTag("media-copy-image"),
                    )
                }
                if (copyPath != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_copy_path)) },
                        leadingIcon = { OpenCodeIcon(SFSymbol.Link, null) },
                        onClick = { menuOpen = false; send(Action.CopyPathTapped(copyPath)) },
                        modifier = Modifier.testTag("media-copy-path"),
                    )
                }
                if (imagePage && showsSave) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_save_original_with_metadata)) },
                        leadingIcon = { OpenCodeIcon(SFSymbol.Photo, null) },
                        onClick = { menuOpen = false; send(Action.SaveTapped(file, original = true)) },
                        modifier = Modifier.testTag("media-save-original"),
                    )
                }
                if (canShareOriginal) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_share_original_with_metadata)) },
                        leadingIcon = { OpenCodeIcon(SFSymbol.SquareAndArrowUp, null) },
                        onClick = { menuOpen = false; send(Action.ShareTapped(file, original = true)) },
                        modifier = Modifier.testTag("media-share-original"),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VisualPager(state: FullscreenViewerFeature.State, viewer: MediaViewerState, send: (Action) -> Unit,
    flight: Boolean, selectedContent: (@Composable () -> Unit)?) {
    val pages = state.preview.pages
    val selectedID = rememberUpdatedState(state.selectedID)
    val initialPage = remember { pages.indexOfFirst { it.id == state.selectedID }.coerceAtLeast(0) }
    val pagerState = rememberPagerState(initialPage = initialPage) { pages.size }
    LaunchedEffect(pagerState, pages) {
        snapshotFlow { pagerState.settledPage }.distinctUntilChanged().collect { index ->
            val id = pages.getOrNull(index)?.id ?: return@collect
            if (id != selectedID.value) send(Action.PageSelected(id))
        }
    }
    // A removed page hands the selection on: the pager follows it.
    LaunchedEffect(pagerState, pages, state.selectedID) {
        val target = pages.indexOfFirst { it.id == state.selectedID }
        if (target >= 0 && target != pagerState.currentPage) pagerState.scrollToPage(target)
    }
    HorizontalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize().testTag("image-gallery"),
        pageSpacing = 16.dp,
        beyondViewportPageCount = 1,
        key = { pages[it].id },
    ) { index ->
        val page = pages[index]
        val selected = state.selectedID == page.id
        val image = page.image
        val tap = { send(Action.ImageTapped) }
        val placeholder = Modifier.fillMaxSize().background(Color.Black).clickable(
            interactionSource = null,
            indication = null,
            onClick = tap,
        )
        when {
            selected && selectedContent != null -> selectedContent()
            image != null -> ViewerImage(page, image, viewer, selected, flight = flight, handingOff = state.handOff != null, onTap = tap)
            page.file?.reference?.kind == Kind.Audio -> Box(placeholder) { AudioArtwork(page.name ?: page.label) }
            page.isUnavailable -> Box(placeholder) {
                MediaAttachmentUnavailableView(name = page.name ?: page.displayTitle)
            }
            page.loadFailed -> Box(placeholder) {
                MediaAttachmentUnavailableView(
                    name = page.name ?: page.displayTitle,
                    onRetry = { send(Action.RetryPageTapped(page.id)) },
                    isTransientFailure = true,
                )
            }
            else -> Box(placeholder, contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Color.White)
            }
        }
    }
}

@Composable
private fun ViewerImage(
    page: TranscriptImagePreview.Page,
    image: Bitmap,
    viewer: MediaViewerState,
    selected: Boolean,
    flight: Boolean = true,
    handingOff: Boolean = false,
    onTap: () -> Unit,
) {
    ZoomableImagePage(
        image = image, label = page.label, isSelected = selected, isHidden = handingOff || flight && viewer.mediaHidden && selected,
        pixelSize = page.placeholderSize?.let { androidx.compose.ui.geometry.Size(it.width.toFloat(), it.height.toFloat()) }
            ?: androidx.compose.ui.geometry.Size(image.width.toFloat(), image.height.toFloat()),
        modifier = if (page.file != null) Modifier.fillMaxSize().testTag("agent-file-image") else Modifier.fillMaxSize(),
        onSingleTap = onTap, onZoomChange = { if (selected) viewer.isZoomed = it },
        onFrame = {
            viewer.pageFrames[page.id] = it
            if (flight) viewer.mediaFrames[page.id] = it
        },
        placement = { if (flight && selected) viewer.placeImage(it) else null },
    )
}

fun controlsAreVisible(isShowingControls: Boolean, voiceOver: Boolean, chromeHidden: Boolean): Boolean =
    (isShowingControls || voiceOver) && !chromeHidden

/** TalkBack (touch exploration) is on. Live-updating. */
@Composable
internal fun rememberTalkBackEnabled(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var enabled by remember { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

/**
 * The media area's `FileProvider` (its own subclass so the manifest merger never clashes
 * with another module's provider). Serves only the share cache directory.
 */
class MediaFileProvider : FileProvider(R.xml.media_file_paths) {
    companion object {
        const val SHARE_DIRECTORY = "media-share"
        /** The old per-share movie cache, cleaned by TTL after the unified staging moved to [SHARE_DIRECTORY]. */
        const val LEGACY_SHARE_DIRECTORY = "movie-share"
        fun authority(context: Context): String = "${context.packageName}.media.files"
    }
}

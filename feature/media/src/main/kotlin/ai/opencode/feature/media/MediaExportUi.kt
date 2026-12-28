package ai.opencode.feature.media

import ai.opencode.core.strings.localized
import ai.opencode.core.ui.OpenCodeNotice
import ai.opencode.core.ui.OpenCodeNoticeTone
import ai.opencode.core.ui.SFSymbol
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException

/** The accessible notice shown after a save, share or copy export finishes. */
@Composable
fun MediaExportNotice(message: SaveMessage, modifier: Modifier = Modifier) {
    val saved = message is SaveMessage.Saved
    val error = (message as? SaveMessage.Failed)?.error
    OpenCodeNotice(
        title = if (saved) stringResource(R.string.media_save_succeeded) else error?.title ?: stringResource(R.string.media_save_failed_title),
        detail = if (saved) null else error?.detail,
        tone = if (saved) OpenCodeNoticeTone.attention else OpenCodeNoticeTone.failure,
        symbol = if (saved) SFSymbol.CheckmarkCircleFill else SFSymbol.ExclamationmarkCircleFill,
        modifier = modifier,
    )
}

/**
 * Runs the T1 export clients for one or more prepared items and turns what happened into a
 * [SaveMessage]: shared by the inline image menu and Session Media's selection actions. A
 * successful share returns null because the system Sharesheet is its own answer; failures always
 * carry the user-facing title and detail.
 */
object MediaExportRunner {
    suspend fun save(
        items: List<MediaExportItem>,
        photos: PhotoSaveClient,
        policy: ExportMetadataPolicy = ExportMetadataPolicy.Sanitized,
    ): SaveMessage {
        // Only images and video belong in Photos; other exportable items (audio, documents) are skipped.
        val savable = items.filter { it.kind != MediaExportKind.Document }
        if (savable.isEmpty()) return failure(R.string.media_save_failed_title)
        return try {
            for (item in savable) photos.save(item, policy)
            SaveMessage.Saved
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            SaveMessage.Failed(MediaExportError.from(error))
        }
    }

    suspend fun share(
        items: List<MediaExportItem>,
        share: MediaShareClient,
        policy: ExportMetadataPolicy = ExportMetadataPolicy.Sanitized,
    ): SaveMessage? {
        if (items.isEmpty()) return failure(R.string.media_share_failed_title)
        if (items.size > MAX_SHARE_ITEMS) return SaveMessage.Failed(MediaExportError.TooMany)
        return try {
            share.share(items, policy)
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            SaveMessage.Failed(MediaExportError.from(error))
        }
    }

    suspend fun copyImage(
        item: MediaExportItem?,
        clipboard: MediaClipboardClient,
        policy: ExportMetadataPolicy = ExportMetadataPolicy.Sanitized,
    ): SaveMessage? {
        if (item == null || item.kind != MediaExportKind.Image) return failure(R.string.media_export_failed_title)
        return try {
            clipboard.copyImage(item, policy)
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            SaveMessage.Failed(MediaExportError.from(error))
        }
    }

    private fun failure(title: Int): SaveMessage.Failed = SaveMessage.Failed(
        MediaExportError.Failed(localized(title), localized(R.string.media_export_failed_detail)),
    )
}

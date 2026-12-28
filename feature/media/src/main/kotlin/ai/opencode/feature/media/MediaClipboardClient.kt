package ai.opencode.feature.media

import ai.opencode.core.R as CoreR
import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Copies an image (as a `content://` URI with read access) or plain text (a workspace path) to
 * the clipboard. The image copy is staged under the share cache with the same TTL as shares so
 * the pasting app can read it after this screen is gone.
 */
class MediaClipboardClient(
    val copyImage: suspend (MediaExportItem, ExportMetadataPolicy) -> Unit = { _, _ -> },
    val copyText: (String) -> Unit = {},
) {
    companion object Key : DependencyKey<MediaClipboardClient> {
        override val liveValue: MediaClipboardClient by lazy {
            MediaClipboardClient(
                copyImage = { item, policy -> copyImageLive(dependency(AppContext), item, policy) },
                copyText = { text -> copyTextLive(dependency(AppContext), text) },
            )
        }
        override val testValue: MediaClipboardClient = MediaClipboardClient()
    }
}

/** A URI clip the system hands to the pasting app with read permission. */
internal fun imageClip(resolver: ContentResolver, label: String?, uri: Uri): ClipData =
    ClipData.newUri(resolver, label, uri)

private suspend fun copyImageLive(context: Context, item: MediaExportItem, policy: ExportMetadataPolicy) {
    val stager = MediaShareStager(
        root = File(context.cacheDir, MediaFileProvider.SHARE_DIRECTORY),
        uriForFile = { file -> FileProvider.getUriForFile(context, MediaFileProvider.authority(context), file) },
        openInput = { uri -> runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() },
        legacyRoot = File(context.cacheDir, MediaFileProvider.LEGACY_SHARE_DIRECTORY),
    )
    val staged = stager.stage(listOf(item), policy)
    val clip = imageClip(context.contentResolver, item.name, staged.uris.first())
    withContext(Dispatchers.Main.immediate) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    }
}

private fun copyTextLive(context: Context, text: String) {
    val clip = ClipData.newPlainText(context.getString(CoreR.string.core_clipboard_text_label), text)
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

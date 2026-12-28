package ai.opencode.feature.media

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.strings.localized
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Saves an image or video to the photo library through MediaStore. Android needs no storage
 * permission at this app's minimum SDK (33): `IS_PENDING` hides the row until its bytes land,
 * and a failed write removes it instead of leaving a broken entry.
 */
class PhotoSaveClient(
    val save: suspend (MediaExportItem, ExportMetadataPolicy) -> Unit = { _, _ -> },
) {
    companion object Key : DependencyKey<PhotoSaveClient> {
        override val liveValue: PhotoSaveClient by lazy {
            PhotoSaveClient { item, policy -> saveToPhotos(dependency(AppContext), item, policy) }
        }
        override val testValue: PhotoSaveClient = PhotoSaveClient()
    }
}

private suspend fun saveToPhotos(context: Context, item: MediaExportItem, policy: ExportMetadataPolicy) {
    if (item.kind == MediaExportKind.Document) {
        throw MediaExportError.Failed(localized(R.string.media_save_failed_title), localized(R.string.media_export_failed_detail))
    }
    val prepared = withContext(Dispatchers.IO) { MediaExportPreparer.prepare(item, policy) }
    val saver = MediaStoreSaver.live(context)
    withContext(Dispatchers.IO) { saver.save(prepared) }
}

/** Writes [PreparedExport] into `Pictures/OpenCode` or `Movies/OpenCode`, testable without MediaStore. */
internal class MediaStoreSaver(
    private val insert: (collection: Uri, values: ContentValues) -> Uri?,
    private val update: (Uri, ContentValues) -> Unit,
    private val delete: (Uri) -> Unit,
    private val openOutput: (Uri) -> OutputStream?,
    private val openInput: (Uri) -> InputStream?,
    private val exists: (collection: Uri, name: String, relativePath: String) -> Boolean,
) {
    suspend fun save(prepared: PreparedExport) {
        val isVideo = prepared.kind == MediaExportKind.Video
        val collection = if (isVideo) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = if (isVideo) "${Environment.DIRECTORY_MOVIES}/OpenCode" else "${Environment.DIRECTORY_PICTURES}/OpenCode"
        val name = MediaExportNaming.uniqueName(prepared.name) { candidate -> exists(collection, candidate, relativePath) }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, prepared.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            insert(collection, values)
        } catch (_: SecurityException) {
            throw MediaExportError.Denied
        } ?: throw MediaExportError.Denied
        try {
            val output = openOutput(uri) ?: throw IOException("no output stream")
            output.use { stream -> write(prepared, stream) }
            update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) })
        } catch (cancellation: CancellationException) {
            runCatching { delete(uri) }
            throw cancellation
        } catch (error: Throwable) {
            runCatching { delete(uri) }
            throw MediaExportError.from(error)
        }
    }

    private suspend fun write(prepared: PreparedExport, output: OutputStream) {
        when {
            prepared.bytes != null -> output.write(prepared.bytes)
            prepared.sourceFile != null -> prepared.sourceFile.inputStream().use { input -> copy(input, output) }
            prepared.sourceUri != null -> {
                val input = openInput(prepared.sourceUri) ?: throw IOException("no input stream")
                input.use { copy(it, output) }
            }
            else -> throw IOException("nothing to save")
        }
    }

    private suspend fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
    }

    companion object {
        fun live(context: Context): MediaStoreSaver {
            val resolver = context.contentResolver
            return MediaStoreSaver(
                insert = { collection, values -> resolver.insert(collection, values) },
                update = { uri, values -> resolver.update(uri, values, null, null) },
                delete = { uri -> resolver.delete(uri, null, null) },
                openOutput = { uri -> resolver.openOutputStream(uri) },
                openInput = { uri -> runCatching { resolver.openInputStream(uri) }.getOrNull() },
                exists = { collection, name, relativePath -> existing(resolver, collection, name, relativePath) },
            )
        }

        private fun existing(resolver: ContentResolver, collection: Uri, name: String, relativePath: String): Boolean {
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            return try {
                resolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    selection,
                    arrayOf(name, "$relativePath/"),
                    null,
                )?.use { it.moveToFirst() } ?: false
            } catch (_: Throwable) {
                false
            }
        }
    }
}

package ai.opencode.feature.media

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.files.AttachmentFileType
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.TransactionTooLargeException
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Shares one or more media items through the system Sharesheet, as originals when there are
 * originals and sanitized by default. A batch over [MAX_SHARE_ITEMS] is refused before any
 * Intent is built.
 */
class MediaShareClient(
    val share: suspend (List<MediaExportItem>, ExportMetadataPolicy) -> Unit = { _, _ -> },
) {
    companion object Key : DependencyKey<MediaShareClient> {
        override val liveValue: MediaShareClient by lazy {
            MediaShareClient { items, policy -> shareLive(dependency(AppContext), items, policy) }
        }
        override val testValue: MediaShareClient = MediaShareClient()
    }
}

private suspend fun shareLive(context: Context, items: List<MediaExportItem>, policy: ExportMetadataPolicy) {
    val sender = MediaShareSender(
        stager = MediaShareStager(
            root = File(context.cacheDir, MediaFileProvider.SHARE_DIRECTORY),
            uriForFile = { file -> FileProvider.getUriForFile(context, MediaFileProvider.authority(context), file) },
            openInput = { uri -> runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() },
            legacyRoot = File(context.cacheDir, MediaFileProvider.LEGACY_SHARE_DIRECTORY),
        ),
        start = { intent -> withContext(Dispatchers.Main.immediate) { context.startActivity(intent) } },
        resolver = context.contentResolver,
    )
    sender.share(items, policy)
}

internal data class StagedShare(val uris: List<Uri>, val mimes: List<String>, val directory: File)

/**
 * Stages prepared exports under a fresh `media-share/<uuid>/` directory per operation, so two
 * shares never delete each other's files. Old operation directories expire by TTL; a directory
 * from the aborted attempt is removed when the hand-off fails.
 */
internal class MediaShareStager(
    private val root: File,
    private val uriForFile: (File) -> Uri,
    private val openInput: (Uri) -> InputStream?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = TimeUnit.DAYS.toMillis(1),
    private val legacyRoot: File? = null,
) {
    suspend fun stage(items: List<MediaExportItem>, policy: ExportMetadataPolicy): StagedShare = withContext(Dispatchers.IO) {
        cleanup()
        if (!root.exists() && !root.mkdirs()) throw IOException("cannot create share cache")
        val directory = File(root, UUID.randomUUID().toString())
        if (!directory.mkdirs()) throw IOException("cannot create share directory")
        try {
            val names = LinkedHashSet<String>()
            val uris = ArrayList<Uri>(items.size)
            val mimes = ArrayList<String>(items.size)
            for (item in items) {
                val prepared = MediaExportPreparer.prepare(item, policy)
                val name = MediaExportNaming.uniqueName(AttachmentFileType.sanitizedName(prepared.name)) {
                    it in names || File(directory, it).isFile
                }
                names += name
                val file = File(directory, name)
                when {
                    prepared.bytes != null -> file.outputStream().use { it.write(prepared.bytes) }
                    prepared.sourceFile != null -> linkOrCopy(prepared.sourceFile, file)
                    prepared.sourceUri != null -> {
                        val input = openInput(prepared.sourceUri) ?: throw IOException("no input stream")
                        input.use { source -> file.outputStream().use { source.copyTo(it) } }
                    }
                    else -> throw IOException("nothing to share")
                }
                uris += uriForFile(file)
                mimes += prepared.mime
            }
            StagedShare(uris, mimes, directory)
        } catch (cancellation: CancellationException) {
            withContext(NonCancellable) { directory.deleteRecursively() }
            throw cancellation
        } catch (error: Throwable) {
            withContext(NonCancellable) { directory.deleteRecursively() }
            throw if (error is MediaExportError) error else MediaExportError.from(error)
        }
    }

    fun discard(directory: File) {
        directory.deleteRecursively()
    }

    private fun cleanup() {
        val cutoff = clock() - ttlMillis
        root.listFiles()?.forEach { entry ->
            if (entry.lastModified() < cutoff) entry.deleteRecursively()
        }
        legacyRoot?.takeIf { it.isDirectory }?.let { legacy ->
            legacy.listFiles()?.forEach { entry ->
                if (entry.lastModified() < cutoff) entry.deleteRecursively()
            }
            if (legacy.list()?.isEmpty() == true && legacy.lastModified() < cutoff) legacy.delete()
        }
    }

    private fun linkOrCopy(source: File, destination: File) {
        try {
            Files.createLink(destination.toPath(), source.toPath())
        } catch (_: IOException) {
            source.inputStream().use { input -> destination.outputStream().use { input.copyTo(it) } }
        } catch (_: UnsupportedOperationException) {
            source.inputStream().use { input -> destination.outputStream().use { input.copyTo(it) } }
        }
    }
}

internal object MediaShareIntents {
    fun build(uris: List<Uri>, mimes: List<String>, resolver: ContentResolver? = null): Intent {
        require(uris.isNotEmpty()) { "no share URIs" }
        require(uris.size == mimes.size) { "one MIME per URI" }
        if (uris.size > MAX_SHARE_ITEMS) throw MediaExportError.TooMany
        val distinctMimes = mimes.map { it.lowercase() }.distinct()
        val mime = when {
            distinctMimes.size == 1 -> distinctMimes.first()
            distinctMimes.all { it.startsWith("image/") } -> "image/*"
            distinctMimes.all { it.startsWith("video/") } -> "video/*"
            else -> "*/*"
        }
        val clip = if (resolver != null) {
            ClipData.newUri(resolver, null, uris.first())
        } else {
            ClipData.newRawUri(null, uris.first())
        }
        uris.drop(1).forEach { uri -> clip.addItem(ClipData.Item(uri)) }
        val action = if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE
        return Intent(action).apply {
            type = mime
            if (uris.size == 1) {
                putExtra(Intent.EXTRA_STREAM, uris.first())
            } else {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
            if (distinctMimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, distinctMimes.toTypedArray())
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}

/** AOSP wraps `startActivity` failures as `RuntimeException("Failure from system", cause)`. */
internal fun Throwable.hasCauseOfType(type: Class<out Throwable>): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 32) {
        if (type.isInstance(current)) return true
        current = current.cause
        depth++
    }
    return false
}

internal class MediaShareSender(
    private val stager: MediaShareStager,
    private val start: suspend (Intent) -> Unit,
    private val resolver: ContentResolver? = null,
) {
    suspend fun share(items: List<MediaExportItem>, policy: ExportMetadataPolicy) {
        if (items.isEmpty()) return
        if (items.size > MAX_SHARE_ITEMS) throw MediaExportError.TooMany
        val staged = stager.stage(items, policy)
        var handedOff = false
        try {
            val send = MediaShareIntents.build(staged.uris, staged.mimes, resolver)
            val chooser = Intent.createChooser(send, null)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                start(chooser)
                handedOff = true
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                when {
                    error is MediaExportError -> throw error
                    error.hasCauseOfType(ActivityNotFoundException::class.java) -> throw MediaExportError.NoApp
                    error.hasCauseOfType(TransactionTooLargeException::class.java) -> throw MediaExportError.TooLarge
                    else -> throw MediaExportError.from(error)
                }
            }
        } finally {
            if (!handedOff) withContext(NonCancellable + Dispatchers.IO) { stager.discard(staged.directory) }
        }
    }
}

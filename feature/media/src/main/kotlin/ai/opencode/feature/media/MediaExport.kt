package ai.opencode.feature.media

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.files.AttachmentFileType
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What kind of media an export carries. Only images and video can be saved to Photos. */
enum class MediaExportKind { Image, Video, Document }

/** Privacy default: sanitized (no GPS) unless the person explicitly asks for the original with metadata. */
enum class ExportMetadataPolicy { Sanitized, OriginalWithMetadata }

/** Where an export's original bytes live before staging. */
sealed interface MediaExportPayload {
    class Bytes(val data: ByteArray) : MediaExportPayload
    class LocalFile(val file: File) : MediaExportPayload
    class LocalUri(val uri: Uri) : MediaExportPayload
}

/**
 * One item ready to share, save or copy. [payload] is the original when there is one; [fallback] is
 * the decoded bitmap used only when no original exists (an inline image whose bytes were never kept).
 */
data class MediaExportItem(
    val name: String,
    val mime: String,
    val kind: MediaExportKind,
    val payload: MediaExportPayload? = null,
    val fallback: Bitmap? = null,
    /** A copyable workspace path or reference, null when the item has none. */
    val path: String? = null,
)

/** Why an export could not be handed off. User-facing copy is localized lazily, as [AgentFileError]. */
sealed class MediaExportError : Exception() {
    data object Denied : MediaExportError()
    data object NoApp : MediaExportError()
    data object TooMany : MediaExportError()
    data object TooLarge : MediaExportError()
    data object MetadataUnsupported : MediaExportError()
    data class Failed(val titleText: String, val detailText: String) : MediaExportError()

    val title: String
        get() = when (this) {
            Denied -> localized(R.string.media_save_failed_title)
            NoApp, TooMany, TooLarge -> localized(R.string.media_share_failed_title)
            MetadataUnsupported -> localized(R.string.media_export_metadata_unsupported_title)
            is Failed -> titleText
        }

    val detail: String
        get() = when (this) {
            Denied -> localized(R.string.media_export_denied_detail)
            NoApp -> localized(R.string.media_export_no_app_detail)
            TooMany -> localized(R.string.media_export_too_many_detail, MAX_SHARE_ITEMS)
            TooLarge -> localized(R.string.media_export_too_large_detail)
            MetadataUnsupported -> localized(R.string.media_export_metadata_unsupported_detail)
            is Failed -> detailText
        }

    companion object {
        fun from(error: Throwable): MediaExportError = when (error) {
            is MediaExportError -> error
            is AgentFileError -> Failed(error.title, error.detail)
            else -> Failed(localized(R.string.media_export_failed_title), localized(R.string.media_export_failed_detail))
        }
    }
}

/** The most items one share operation carries; beyond it the Sharesheet is refused with a notice. */
const val MAX_SHARE_ITEMS = 50

internal object MediaExportNaming {
    private val mimeExtensions = mapOf(
        "image/jpeg" to "jpg", "image/png" to "png", "image/gif" to "gif", "image/webp" to "webp",
        "image/heic" to "heic", "image/heif" to "heif", "image/avif" to "avif", "image/bmp" to "bmp",
        "image/svg+xml" to "svg", "image/tiff" to "tiff",
        "video/mp4" to "mp4", "video/webm" to "webm", "video/quicktime" to "mov", "video/x-matroska" to "mkv",
        "video/3gpp" to "3gp", "video/mpeg" to "mpg", "video/x-m4v" to "m4v", "video/avi" to "avi",
        "audio/mpeg" to "mp3", "audio/mp4" to "m4a", "audio/aac" to "aac", "audio/wav" to "wav",
        "audio/flac" to "flac", "audio/ogg" to "ogg", "application/pdf" to "pdf", "text/plain" to "txt",
    )

    fun extensionForMime(mime: String): String? = mimeExtensions[mime.lowercase(Locale.US)]

    fun fallbackMime(bitmap: Bitmap): String = if (bitmap.hasAlpha()) "image/png" else "image/jpeg"

    fun defaultBase(kind: MediaExportKind): String = when (kind) {
        MediaExportKind.Image -> "Image"
        MediaExportKind.Video -> "Video"
        MediaExportKind.Document -> "File"
    }

    /** A safe filename whose extension matches [mime]; [name] keeps its own extension when it fits. */
    fun withExtension(name: String, mime: String): String {
        val sanitized = AttachmentFileType.sanitizedName(name)
        val extension = AttachmentFileType.fileExtension(sanitized)
        val expected = extensionForMime(mime)
        if (extension.isEmpty()) return "$sanitized.${expected ?: "bin"}"
        if (expected == null || extension == expected) return sanitized
        val known = AgentFileReference.mimeForExtension(extension)
        if (known != null && known != mime.lowercase(Locale.US)) {
            return "${sanitized.substringBeforeLast('.')}.$expected"
        }
        return sanitized
    }

    /** Replaces the extension after a transcode changed the format. */
    fun replaceExtension(name: String, mime: String): String {
        val sanitized = AttachmentFileType.sanitizedName(name)
        val base = if (AttachmentFileType.fileExtension(sanitized).isEmpty()) sanitized else sanitized.substringBeforeLast('.')
        return "$base.${extensionForMime(mime) ?: "bin"}"
    }

    /** A readable filename from the page's real name, or a timestamped default (never a placeholder). */
    fun readableName(page: TranscriptImagePreview.Page, kind: MediaExportKind, mime: String, now: Long = System.currentTimeMillis()): String {
        val source = page.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: page.displayTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: "${defaultBase(kind)}_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))}"
        return withExtension(source, mime)
    }

    /** Appends " (2)", " (3)"… before the extension until [taken] accepts the name. */
    fun uniqueName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (true) {
            val candidate = "$base ($n)$extension"
            if (!taken(candidate)) return candidate
            n += 1
        }
    }
}

internal object MediaMimeSniff {
    /** A concrete MIME from the bytes' magic, else the name's extension; null when neither says. */
    fun sniff(data: ByteArray, name: String?): String? {
        if (startsWith(data, 0, byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))) return "image/png"
        if (startsWith(data, 0, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))) return "image/jpeg"
        if (startsWith(data, 0, byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0))) return "image/tiff"
        if (startsWith(data, 0, byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42))) return "image/tiff"
        if (startsWith(data, 0, "GIF87a".toByteArray(Charsets.US_ASCII)) || startsWith(data, 0, "GIF89a".toByteArray(Charsets.US_ASCII))) return "image/gif"
        if (data.size >= 12 && startsWith(data, 0, "RIFF".toByteArray(Charsets.US_ASCII)) && startsWith(data, 8, "WEBP".toByteArray(Charsets.US_ASCII))) return "image/webp"
        if (startsWith(data, 0, "BM".toByteArray(Charsets.US_ASCII))) return "image/bmp"
        if (data.size >= 12 && startsWith(data, 4, "ftyp".toByteArray(Charsets.US_ASCII))) {
            val brand = String(data, 8, 4, Charsets.US_ASCII).lowercase(Locale.US)
            if (brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")) return "image/heic"
            if (brand in setOf("avif", "avis")) return "image/avif"
            if (brand in setOf("isom", "iso2", "mp41", "mp42", "m4v ", "qt  ")) return if (brand == "qt  ") "video/quicktime" else "video/mp4"
        }
        if (startsWith(data, 0, "%PDF-".toByteArray(Charsets.US_ASCII))) return "application/pdf"
        val prefix = String(data, 0, minOf(data.size, 256), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (prefix.startsWith("<svg", ignoreCase = true) || (prefix.startsWith("<?xml", ignoreCase = true) && prefix.contains("<svg", ignoreCase = true))) {
            return "image/svg+xml"
        }
        val extension = name?.let { AttachmentFileType.fileExtension(it) }.orEmpty()
        return extension.takeIf { it.isNotEmpty() }?.let(AgentFileReference::mimeForExtension)
    }

    private fun startsWith(data: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset + prefix.size > data.size) return false
        for (i in prefix.indices) if (data[offset + i] != prefix[i]) return false
        return true
    }
}

/** Resolves transcript and Media pages into exports, preferring the original over a decoded bitmap. */
object MediaExportSupport {
    suspend fun itemFor(
        page: TranscriptImagePreview.Page,
        server: OpenCodeServer? = null,
        fileModel: AgentFileViewerModel? = null,
        context: Context? = null,
        now: Long = System.currentTimeMillis(),
    ): MediaExportItem? {
        page.file?.let { destination ->
            return fileItem(destination, server, fileModel, context, page, now)
        }
        val videoURI = page.videoURL
        if (videoURI != null) {
            val kind = MediaExportKind.Video
            val mime = uriMime(context, videoURI, page.name) ?: "video/mp4"
            val payload = if (videoURI.scheme == "file" && !videoURI.path.isNullOrEmpty()) {
                MediaExportPayload.LocalFile(File(videoURI.path!!))
            } else {
                MediaExportPayload.LocalUri(videoURI)
            }
            return MediaExportItem(
                name = MediaExportNaming.readableName(page, kind, mime, now),
                mime = mime,
                kind = kind,
                payload = payload,
                path = videoURI.toString(),
            )
        }
        val originalBytes = page.original?.takeIf { bytes ->
            bytes.isNotEmpty() && (!page.originalFailed || MediaMimeSniff.sniff(bytes, page.name) != null)
        }
        val bytes = originalBytes ?: page.mediaHash?.let { hash ->
            MediaReferenceResolver.cachedData(hash) ?: server?.let { loaded ->
                (MediaReferenceResolver.loadData(loaded, hash) as? MediaReferenceLoadResult.Loaded)?.data
            }
        }
        if (bytes != null) {
            val mime = MediaMimeSniff.sniff(bytes, page.name)
                ?: if (page.originalFailed && page.file == null && page.mediaHash == null) return null else "image/png"
            val kind = if (mime.startsWith("video/")) MediaExportKind.Video else MediaExportKind.Image
            return MediaExportItem(
                name = MediaExportNaming.readableName(page, kind, mime, now),
                mime = mime,
                kind = kind,
                payload = MediaExportPayload.Bytes(bytes),
                path = page.mediaHash?.let { "media:$it" },
            )
        }
        // A failed original with no recognizable bytes is not exported: it is not an original we can hand off.
        if (page.original != null && page.originalFailed) return null
        val image = page.image ?: return null
        val kind = if (page.isVideo) MediaExportKind.Video else MediaExportKind.Image
        val mime = if (kind == MediaExportKind.Image) MediaExportNaming.fallbackMime(image) else "video/mp4"
        return MediaExportItem(
            name = MediaExportNaming.readableName(page, kind, mime, now),
            mime = mime,
            kind = kind,
            payload = null,
            fallback = image.takeIf { kind == MediaExportKind.Image },
            path = null,
        )
    }

    /**
     * Whether the viewer offers Share and Copy Image for [page]. Unavailable or failed pages only
     * qualify with an exportable original, decodable pixels or a still-loadable reference; a page
     * that looks valid stays offered so a failing [itemFor] reports an error instead of a dead tap.
     */
    fun canSharePage(page: TranscriptImagePreview.Page): Boolean {
        if (page.file != null || page.videoURL != null) return true
        if (page.isVideo) return false
        val original = page.original
        val originalExportable = original != null && original.isNotEmpty() &&
            (!page.originalFailed || MediaMimeSniff.sniff(original, page.name) != null)
        val referenceLoadable = page.mediaHash != null && !page.isUnavailable && !page.loadFailed
        return page.image != null || originalExportable || referenceLoadable
    }

    /** "Copy Path": the workspace path or media reference, null when the page has neither. */
    fun copyPathFor(page: TranscriptImagePreview.Page): String? {
        page.file?.let { destination ->
            return destination.reference.target(destination.directory)?.absolutePath ?: destination.reference.path
        }
        page.videoURL?.let { return it.toString() }
        page.mediaHash?.let { return "media:$it" }
        return null
    }

    private suspend fun fileItem(
        destination: AgentFileDestination,
        server: OpenCodeServer?,
        fileModel: AgentFileViewerModel?,
        context: Context?,
        page: TranscriptImagePreview.Page,
        now: Long,
    ): MediaExportItem? {
        val reference = destination.reference
        val kind = when (reference.kind) {
            AgentFileReference.Kind.Image -> MediaExportKind.Image
            AgentFileReference.Kind.Video -> MediaExportKind.Video
            else -> MediaExportKind.Document
        }
        val mime = reference.mime
        val name = MediaExportNaming.withExtension(reference.name, mime)
        val path = reference.target(destination.directory)?.absolutePath ?: reference.path
        val original = if (fileModel != null && fileModel.reference == reference && fileModel.directory == destination.directory) {
            fileModel.exportFile()
        } else if (server != null) {
            cachedOrDownloaded(server, destination, context)
        } else null
        if (original != null && original.isFile) {
            return MediaExportItem(name, mime, kind, payload = MediaExportPayload.LocalFile(original), path = path)
        }
        if (kind == MediaExportKind.Image) {
            val decoded = page.image ?: return null
            val fallbackMime = MediaExportNaming.fallbackMime(decoded)
            return MediaExportItem(
                name = MediaExportNaming.readableName(page, kind, fallbackMime, now),
                mime = fallbackMime,
                kind = kind,
                payload = null,
                fallback = decoded,
                path = path,
            )
        }
        return null
    }

    private suspend fun cachedOrDownloaded(server: OpenCodeServer, destination: AgentFileDestination, context: Context?): File? {
        val original = AgentFileLoader.original(server, destination.reference, destination.directory) ?: return null
        val cacheDir = (context ?: dependency(AppContext)).cacheDir
        val file = AgentFileLoader.cacheURL(server, original.cacheKey, destination.reference.name, cacheDir)
        if (file.isFile) return file
        if ((destination.reference.media?.downloadSize(null) ?: 0L) > AgentFileLoader.confirmationBytes) throw AgentFileLoader.overLimit
        return AgentFileLoader.download(original.request, file, server, maxBytes = AgentFileLoader.confirmationBytes) { _, _ -> }
    }

    private fun uriMime(context: Context?, uri: Uri, name: String?): String? {
        val declared = runCatching { (context ?: dependency(AppContext)).contentResolver.getType(uri) }.getOrNull()
        if (!declared.isNullOrBlank()) return declared.substringBefore(';').trim().lowercase(Locale.US)
        val extension = name?.let { AttachmentFileType.fileExtension(it) }.orEmpty()
        if (extension.isNotEmpty()) return AgentFileReference.mimeForExtension(extension)
        val fromPath = AttachmentFileType.fileExtension(uri.lastPathSegment ?: "")
        return fromPath.takeIf { it.isNotEmpty() }?.let(AgentFileReference::mimeForExtension)
    }
}

/** The original bytes (or a sanitized copy) ready for a share, a save or the clipboard. */
internal data class PreparedExport(
    val bytes: ByteArray? = null,
    val sourceFile: File? = null,
    val sourceUri: Uri? = null,
    val name: String,
    val mime: String,
    val kind: MediaExportKind,
)

internal object MediaExportPreparer {
    suspend fun prepare(item: MediaExportItem, policy: ExportMetadataPolicy): PreparedExport {
        when (val payload = item.payload) {
            null -> {
                val bitmap = item.fallback ?: throw MediaExportError.Failed(
                    localized(R.string.media_export_failed_title),
                    localized(R.string.media_export_failed_detail),
                )
                val mime = MediaExportNaming.fallbackMime(bitmap)
                val out = ByteArrayOutputStream()
                val format = if (mime == "image/png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val ok = bitmap.compress(format, if (format == Bitmap.CompressFormat.JPEG) 95 else 100, out)
                if (!ok || out.size() == 0) throw MediaExportError.Failed(
                    localized(R.string.media_export_failed_title),
                    localized(R.string.media_export_failed_detail),
                )
                return PreparedExport(
                    bytes = out.toByteArray(),
                    name = MediaExportNaming.replaceExtension(item.name, mime),
                    mime = mime,
                    kind = item.kind,
                )
            }
            is MediaExportPayload.Bytes -> {
                val sanitized = MediaMetadataSanitizer.sanitize(payload.data, item.mime, policy)
                val mime = sanitized.mime
                return PreparedExport(
                    bytes = sanitized.bytes ?: payload.data,
                    name = if (mime != item.mime) MediaExportNaming.replaceExtension(item.name, mime) else item.name,
                    mime = mime,
                    kind = item.kind,
                )
            }
            is MediaExportPayload.LocalFile -> {
                if (item.kind == MediaExportKind.Image) {
                    val data = payload.file.readBytes()
                    val sanitized = MediaMetadataSanitizer.sanitize(data, item.mime, policy)
                    if (sanitized.changed) {
                        val mime = sanitized.mime
                        return PreparedExport(
                            bytes = sanitized.bytes,
                            name = if (mime != item.mime) MediaExportNaming.replaceExtension(item.name, mime) else item.name,
                            mime = mime,
                            kind = item.kind,
                        )
                    }
                }
                return PreparedExport(sourceFile = payload.file, name = item.name, mime = item.mime, kind = item.kind)
            }
            is MediaExportPayload.LocalUri -> {
                if (payload.uri.scheme == "file" && !payload.uri.path.isNullOrEmpty()) {
                    return PreparedExport(sourceFile = File(payload.uri.path!!), name = item.name, mime = item.mime, kind = item.kind)
                }
                return PreparedExport(sourceUri = payload.uri, name = item.name, mime = item.mime, kind = item.kind)
            }
        }
    }
}

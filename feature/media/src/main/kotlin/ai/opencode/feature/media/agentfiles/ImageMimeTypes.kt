package ai.opencode.feature.media

import ai.opencode.core.files.AttachmentFileType
import android.webkit.MimeTypeMap
import java.util.Locale

/**
 * The one table of image signatures and extensions for image sniffers. Callers keep their own
 * fallback explicitly: drag payloads use [PNG] (`image/png`), run-error rows use [JPEG]
 * (`image/jpeg`), and a caller that only knows the four common raster signatures composes
 * [signatureMime] with its fallback; code that knows HEIC and text SVG too uses [detect].
 */
object ImageMimeTypes {
    const val PNG = "image/png"
    const val JPEG = "image/jpeg"
    const val GIF = "image/gif"
    const val WEBP = "image/webp"
    const val HEIC = "image/heic"
    const val SVG = "image/svg+xml"

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val jpegSoi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val gif = byteArrayOf(0x47, 0x49, 0x46, 0x38)
    private val webpRiff = byteArrayOf(0x52, 0x49, 0x46, 0x46)
    private val webpTag = byteArrayOf(0x57, 0x45, 0x42, 0x50)
    private val heic = byteArrayOf(0x66, 0x74, 0x79, 0x70, 0x68, 0x65, 0x69)

    private val extensions = mapOf(
        "png" to PNG, "jpg" to JPEG, "jpeg" to JPEG, "gif" to GIF,
        "webp" to WEBP, "heic" to HEIC, "heif" to HEIC, "svg" to SVG,
    )

    private fun startsWith(data: ByteArray, signature: ByteArray, offset: Int = 0): Boolean {
        if (data.size < offset + signature.size) return false
        for (index in signature.indices) if (data[offset + index] != signature[index]) return false
        return true
    }

    /** Whether [data] starts with the PNG signature. */
    fun isPng(data: ByteArray): Boolean = startsWith(data, png)

    /** Whether [data] starts with JPEG's SOI marker; a header walk accepts these bytes before a marker. */
    fun isJpegStart(data: ByteArray): Boolean = startsWith(data, jpegSoi)

    /** Whether [data] starts with JPEG's SOI and marker prefix, as the sniffers ask. */
    fun isJpeg(data: ByteArray): Boolean = startsWith(data, jpeg)

    /** The MIME type of the four common raster signatures (PNG, JPEG, GIF, WebP), or null. */
    fun signatureMime(data: ByteArray): String? = when {
        isPng(data) -> PNG
        isJpeg(data) -> JPEG
        startsWith(data, gif) -> GIF
        data.size >= 12 && startsWith(data, webpRiff) && startsWith(data, webpTag, 8) -> WEBP
        else -> null
    }

    /** The MIME type of [data]'s magic signature (raster, HEIC or text SVG), or null. */
    fun sniff(data: ByteArray): String? = signatureMime(data) ?: when {
        data.size >= 11 && startsWith(data, heic, 4) -> HEIC
        else -> {
            val prefix = String(data.copyOfRange(0, minOf(64, data.size)), Charsets.UTF_8).trim().lowercase(Locale.ROOT)
            if (prefix.startsWith("<svg") || prefix.contains("<svg")) SVG else null
        }
    }

    /** The image MIME type for [fileName]'s extension, or null when it is not an image extension. */
    fun extensionMime(fileName: String?): String? {
        fileName ?: return null
        val ext = AttachmentFileType.fileExtension(fileName)
        if (ext.isEmpty()) return null
        extensions[ext]?.let { return it }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.takeIf { it.startsWith("image/") }
    }

    /**
     * [data]'s signature first, then [fileName]'s image extension, then [fallback]. Drag payloads
     * pass [PNG]; a run-error sniffer composes [signatureMime] with its own fallback instead.
     */
    fun detect(data: ByteArray, fileName: String? = null, fallback: String): String =
        sniff(data) ?: extensionMime(fileName) ?: fallback
}

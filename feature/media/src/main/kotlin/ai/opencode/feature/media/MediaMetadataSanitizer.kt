package ai.opencode.feature.media

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * Strips location metadata before an image leaves the app under the default privacy policy,
 * keeping orientation and the colour profile. Formats whose EXIF we can't rewrite in place
 * (HEIC/AVIF) are transcoded or refused instead of leaking the original.
 */
internal object MediaMetadataSanitizer {
    data class Result(val bytes: ByteArray?, val mime: String, val changed: Boolean)

    private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
    private val RIFF = "RIFF".toByteArray(Charsets.US_ASCII)
    private val WEBP = "WEBP".toByteArray(Charsets.US_ASCII)
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)

    fun sanitize(data: ByteArray, mime: String, policy: ExportMetadataPolicy): Result {
        if (policy == ExportMetadataPolicy.OriginalWithMetadata) return Result(null, mime, false)
        return when (mime.lowercase(Locale.US)) {
            "image/jpeg", "image/jpg" -> jpeg(data)
            "image/png" -> png(data)
            "image/webp" -> webp(data)
            "image/tiff", "image/tif" -> tiff(data, mime)
            "image/heic", "image/heif", "image/avif" -> heif(data, mime)
            else -> Result(null, mime, false)
        }
    }

    private fun jpeg(data: ByteArray): Result {
        if (data.size < 4 || data[0] != 0xFF.toByte() || data[1] != 0xD8.toByte()) return Result(null, "image/jpeg", false)
        val out = ByteArrayOutputStream(data.size)
        out.write(data, 0, 2)
        var pos = 2
        var changed = false
        var wroteMinimalExif = false
        while (pos < data.size) {
            if (data[pos] != 0xFF.toByte()) {
                out.write(data, pos, data.size - pos)
                break
            }
            var markerPos = pos
            while (markerPos < data.size && data[markerPos] == 0xFF.toByte()) markerPos++
            if (markerPos >= data.size) {
                out.write(data, pos, data.size - pos)
                break
            }
            val marker = data[markerPos].toInt() and 0xFF
            if (marker == 0x00) {
                out.write(data, pos, markerPos - pos + 1)
                pos = markerPos + 1
                continue
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                out.write(data, pos, markerPos - pos + 1)
                pos = markerPos + 1
                continue
            }
            if (marker == 0xDA || marker == 0xD9) {
                out.write(data, pos, data.size - pos)
                break
            }
            if (markerPos + 2 >= data.size) {
                out.write(data, pos, data.size - pos)
                break
            }
            val length = ((data[markerPos + 1].toInt() and 0xFF) shl 8) or (data[markerPos + 2].toInt() and 0xFF)
            if (length < 2 || markerPos + 1 + length > data.size) {
                out.write(data, pos, data.size - pos)
                break
            }
            val payloadStart = markerPos + 3
            val segmentEnd = markerPos + 1 + length
            val payloadLength = segmentEnd - payloadStart
            if (marker == 0xE1) {
                if (payloadLength >= EXIF_HEADER.size && startsWith(data, payloadStart, EXIF_HEADER)) {
                    val info = parseTiff(data, payloadStart + EXIF_HEADER.size, payloadLength - EXIF_HEADER.size)
                    if (info == null || info.hasGps) {
                        changed = true
                        if (!wroteMinimalExif) {
                            minimalExifSegment(info?.orientation)?.let { out.write(it) }
                            wroteMinimalExif = true
                        }
                    } else if (wroteMinimalExif) {
                        // A second Exif block could carry location; keep only the first rebuilt one.
                        changed = true
                    } else {
                        out.write(data, pos, segmentEnd - pos)
                    }
                    pos = segmentEnd
                    continue
                }
                if (isXmp(data, payloadStart, payloadLength)) {
                    val text = String(data, payloadStart, payloadLength, Charsets.UTF_8)
                    if (containsGps(text)) changed = true else out.write(data, pos, segmentEnd - pos)
                    pos = segmentEnd
                    continue
                }
            }
            out.write(data, pos, segmentEnd - pos)
            pos = segmentEnd
        }
        if (!changed) return Result(null, "image/jpeg", false)
        return Result(out.toByteArray(), "image/jpeg", true)
    }

    private fun png(data: ByteArray): Result {
        if (data.size < 8 || !startsWith(data, 0, PNG_SIGNATURE)) return Result(null, "image/png", false)
        val out = ByteArrayOutputStream(data.size)
        out.write(data, 0, 8)
        var pos = 8
        var changed = false
        var wroteMinimalExif = false
        while (pos + 12 <= data.size) {
            val length = readUInt32BE(data, pos)
            if (length > data.size - pos - 12) {
                out.write(data, pos, data.size - pos)
                break
            }
            val typeStart = pos + 4
            val payloadStart = pos + 8
            val payloadEnd = payloadStart + length.toInt()
            val chunkEnd = payloadEnd + 4
            val type = String(data, typeStart, 4, Charsets.US_ASCII)
            when (type) {
                "IEND" -> {
                    out.write(data, pos, data.size - pos)
                    return if (!changed) Result(null, "image/png", false) else Result(out.toByteArray(), "image/png", true)
                }
                "eXIf" -> {
                    val info = parseTiff(data, payloadStart, length.toInt())
                    if (info == null || info.hasGps) {
                        changed = true
                        if (!wroteMinimalExif) {
                            minimalExifChunk(info?.orientation)?.let { out.write(it) }
                            wroteMinimalExif = true
                        }
                    } else if (wroteMinimalExif) {
                        changed = true
                    } else {
                        out.write(data, pos, chunkEnd - pos)
                    }
                    pos = chunkEnd
                    continue
                }
                "iTXt", "tEXt", "zTXt" -> {
                    when (val text = inspectPngText(type, data, payloadStart, length.toInt())) {
                        PngTextResult.Clean -> out.write(data, pos, chunkEnd - pos)
                        is PngTextResult.Drop -> {
                            changed = true
                            val orientation = text.orientation
                            if (orientation != null && !wroteMinimalExif) {
                                minimalExifChunk(orientation)?.let { out.write(it) }
                                wroteMinimalExif = true
                            }
                        }
                    }
                    pos = chunkEnd
                    continue
                }
            }
            out.write(data, pos, chunkEnd - pos)
            pos = chunkEnd
        }
        if (pos < data.size) out.write(data, pos, data.size - pos)
        if (!changed) return Result(null, "image/png", false)
        return Result(out.toByteArray(), "image/png", true)
    }

    private class WebPChunk(val fourcc: String, val start: Int, val payloadStart: Int, val payloadLength: Int, val next: Int)

    private fun webp(data: ByteArray): Result {
        if (data.size < 12 || !startsWith(data, 0, RIFF) || !startsWith(data, 8, WEBP)) return Result(null, "image/webp", false)
        val chunks = ArrayList<WebPChunk>()
        var pos = 12
        while (pos + 8 <= data.size) {
            val fourcc = String(data, pos, 4, Charsets.US_ASCII)
            val length = readUInt32LE(data, pos + 4)
            if (length < 0 || length > data.size - pos - 8) break
            val payloadStart = pos + 8
            val payloadEnd = payloadStart + length
            val next = minOf(payloadEnd + (length and 1), data.size)
            chunks.add(WebPChunk(fourcc, pos, payloadStart, length, next))
            pos = next
        }
        val tail = if (pos < data.size) data.copyOfRange(pos, data.size) else ByteArray(0)
        val remove = BooleanArray(chunks.size)
        val replace = arrayOfNulls<ByteArray>(chunks.size)
        var changed = false
        var exifRemoved = false
        var xmpRemoved = false
        for ((index, chunk) in chunks.withIndex()) {
            when (chunk.fourcc) {
                "EXIF" -> {
                    val prefixed = chunk.payloadLength >= EXIF_HEADER.size && startsWith(data, chunk.payloadStart, EXIF_HEADER)
                    val offset = if (prefixed) EXIF_HEADER.size else 0
                    val info = parseTiff(data, chunk.payloadStart + offset, chunk.payloadLength - offset)
                    if (info == null || info.hasGps) {
                        changed = true
                        val tiff = info?.let { minimalTiff(it.orientation) }
                        if (tiff != null) {
                            replace[index] = (if (prefixed) EXIF_HEADER else ByteArray(0)) + tiff
                        } else {
                            remove[index] = true
                            exifRemoved = true
                        }
                    }
                }
                "XMP " -> {
                    val text = String(data, chunk.payloadStart, chunk.payloadLength, Charsets.UTF_8)
                    if (containsGps(text)) {
                        remove[index] = true
                        xmpRemoved = true
                        changed = true
                    }
                }
            }
        }
        if (!changed) return Result(null, "image/webp", false)
        val out = ByteArrayOutputStream(data.size)
        out.write(RIFF)
        out.write(0)
        out.write(0)
        out.write(0)
        out.write(0)
        out.write(WEBP)
        for ((index, chunk) in chunks.withIndex()) {
            if (remove[index]) continue
            var payload = replace[index] ?: data.copyOfRange(chunk.payloadStart, chunk.payloadStart + chunk.payloadLength)
            if (chunk.fourcc == "VP8X" && payload.isNotEmpty()) {
                var flags = payload[0].toInt() and 0xFF
                if (exifRemoved) flags = flags and 0x08.inv()
                if (xmpRemoved) flags = flags and 0x04.inv()
                payload[0] = flags.toByte()
            }
            out.write(chunk.fourcc.toByteArray(Charsets.US_ASCII))
            writeUInt32LE(out, payload.size)
            out.write(payload)
            if (payload.size % 2 == 1) out.write(0)
        }
        if (tail.isNotEmpty()) out.write(tail)
        val bytes = out.toByteArray()
        val riffSize = bytes.size - 8
        bytes[4] = (riffSize and 0xFF).toByte()
        bytes[5] = ((riffSize shr 8) and 0xFF).toByte()
        bytes[6] = ((riffSize shr 16) and 0xFF).toByte()
        bytes[7] = ((riffSize shr 24) and 0xFF).toByte()
        return Result(bytes, "image/webp", true)
    }

    private fun tiff(data: ByteArray, mime: String): Result {
        val info = parseTiff(data, 0, data.size)
        return if (info != null && !info.hasGps) Result(null, mime, false) else transcode(data)
    }

    private fun heif(data: ByteArray, mime: String): Result =
        if (inspectHeif(data)) Result(null, mime, false) else transcode(data)

    /** True only when the container is well-formed and carries no GPS-bearing Exif or XMP metadata. */
    private fun inspectHeif(data: ByteArray): Boolean {
        if (!isPlausibleHeif(data)) return false
        var exifFound = false
        var index = 0
        while (index + 6 <= data.size) {
            if (startsWith(data, index, EXIF_HEADER)) {
                val info = parseTiff(data, index + EXIF_HEADER.size, data.size - index - EXIF_HEADER.size)
                if (info == null || info.hasGps) return false
                exifFound = true
                index += EXIF_HEADER.size
                continue
            }
            if (isTiffHeader(data, index)) {
                val info = parseTiff(data, index, data.size - index)
                if (info != null) {
                    if (info.hasGps) return false
                    exifFound = true
                }
            }
            index++
        }
        if (!exifFound && indexOfBytes(data, "Exif".toByteArray(Charsets.US_ASCII)) >= 0) return false
        val xmpSignature = "http://ns.adobe.com/x".toByteArray(Charsets.US_ASCII)
        var xmp = 0
        while (xmp < data.size) {
            val found = indexOfBytes(data, xmpSignature, xmp)
            if (found < 0) break
            val end = minOf(data.size, found + 256 * 1024)
            if (containsGps(String(data, found, end - found, Charsets.ISO_8859_1))) return false
            xmp = found + xmpSignature.size
        }
        return true
    }

    private fun isPlausibleHeif(data: ByteArray): Boolean {
        if (data.size < 12) return false
        var pos = 0
        var firstType: String? = null
        var boxes = 0
        while (pos < data.size) {
            if (pos + 8 > data.size) return false
            val size32 = readUInt32BE(data, pos)
            val type = String(data, pos + 4, 4, Charsets.US_ASCII)
            if (type.any { it.code !in 0x20..0x7E }) return false
            val remaining = data.size - pos
            val size: Int = when {
                size32 == 0L -> remaining
                size32 == 1L -> {
                    if (pos + 16 > data.size) return false
                    val large = readUInt64BE(data, pos + 8)
                    if (large < 16 || large > remaining.toLong()) return false
                    large.toInt()
                }
                size32 < 8 || size32 > remaining.toLong() -> return false
                else -> size32.toInt()
            }
            if (firstType == null) firstType = type
            boxes++
            pos += size
        }
        return boxes > 0 && firstType == "ftyp"
    }

    private sealed interface PngTextResult {
        data object Clean : PngTextResult
        data class Drop(val orientation: Int?) : PngTextResult
    }

    private fun inspectPngText(type: String, data: ByteArray, start: Int, length: Int): PngTextResult {
        val end = start + length
        if (end > data.size) return PngTextResult.Drop(null)
        return when (type) {
            "tEXt" -> {
                val nul = indexOfByte(data, 0, start, end)
                if (nul < 0) return PngTextResult.Drop(null)
                val keyword = String(data, start, nul - start, Charsets.ISO_8859_1)
                val text = String(data, nul + 1, end - nul - 1, Charsets.ISO_8859_1)
                inspectPngTextContent(keyword, text)
            }
            "zTXt" -> {
                val nul = indexOfByte(data, 0, start, end)
                if (nul < 0 || nul + 1 >= end || data[nul + 1].toInt() != 0) return PngTextResult.Drop(null)
                val keyword = String(data, start, nul - start, Charsets.ISO_8859_1)
                val inflated = inflate(data, nul + 2, end - (nul + 2)) ?: return PngTextResult.Drop(null)
                inspectPngTextContent(keyword, String(inflated, Charsets.ISO_8859_1))
            }
            "iTXt" -> {
                val keywordEnd = indexOfByte(data, 0, start, end)
                if (keywordEnd < 0 || keywordEnd + 2 >= end) return PngTextResult.Drop(null)
                val keyword = String(data, start, keywordEnd - start, Charsets.ISO_8859_1)
                val compressed = data[keywordEnd + 1].toInt() != 0
                if (compressed && data[keywordEnd + 2].toInt() != 0) return PngTextResult.Drop(null)
                val languageEnd = indexOfByte(data, 0, keywordEnd + 3, end)
                if (languageEnd < 0) return PngTextResult.Drop(null)
                val translatedEnd = indexOfByte(data, 0, languageEnd + 1, end)
                if (translatedEnd < 0) return PngTextResult.Drop(null)
                val textStart = translatedEnd + 1
                val textBytes = if (compressed) {
                    inflate(data, textStart, end - textStart) ?: return PngTextResult.Drop(null)
                } else {
                    data.copyOfRange(textStart, end)
                }
                inspectPngTextContent(keyword, String(textBytes, Charsets.UTF_8))
            }
            else -> PngTextResult.Clean
        }
    }

    private fun inspectPngTextContent(keyword: String, text: String): PngTextResult {
        if (containsGps(text)) return PngTextResult.Drop(null)
        val lower = keyword.trim().lowercase(Locale.US)
        val rawProfile = lower.startsWith("raw profile") || lower.contains("exif") || lower.contains("xmp")
        if (!rawProfile) return PngTextResult.Clean
        val bytes = decodeRawProfile(text)
        if (bytes == null) {
            return if (lower.contains("exif")) PngTextResult.Drop(null) else PngTextResult.Clean
        }
        val info = findTiffInfo(bytes)
        if (info != null && info.hasGps) return PngTextResult.Drop(info.orientation)
        if (containsGps(String(bytes, Charsets.ISO_8859_1))) return PngTextResult.Drop(info?.orientation)
        if (lower.contains("exif") && info == null) return PngTextResult.Drop(null)
        return PngTextResult.Clean
    }

    private fun decodeRawProfile(text: String): ByteArray? {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size < 2) return null
        val hex = StringBuilder()
        var typeLine = true
        for (line in lines) {
            if (typeLine) {
                typeLine = false
                continue
            }
            if (hex.isEmpty() && line.all { it.isDigit() }) continue
            val cleaned = line.filter { !it.isWhitespace() }
            if (cleaned.isEmpty()) continue
            if (cleaned.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
            hex.append(cleaned)
        }
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { position -> hex.substring(position * 2, position * 2 + 2).toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun findTiffInfo(bytes: ByteArray): TiffInfo? {
        for (index in 0..(bytes.size - 4)) {
            if (isTiffHeader(bytes, index)) {
                val info = parseTiff(bytes, index, bytes.size - index)
                if (info != null) return info
            }
        }
        return null
    }

    private fun inflate(data: ByteArray, start: Int, length: Int): ByteArray? {
        if (start < 0 || length <= 0 || start + length > data.size) return null
        val inflater = Inflater()
        return try {
            inflater.setInput(data, start, length)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            var iterations = 0
            while (!inflater.finished() && iterations < 4096) {
                val count = inflater.inflate(buffer)
                if (count > 0) {
                    out.write(buffer, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    return null
                }
                iterations++
            }
            if (!inflater.finished()) null else out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun transcode(data: ByteArray): Result {
        try {
            val source = ImageDecoder.createSource(ByteBuffer.wrap(data))
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val mime = if (bitmap.hasAlpha()) "image/png" else "image/jpeg"
            val format = if (mime == "image/png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(format, if (format == Bitmap.CompressFormat.JPEG) 95 else 100, out)
            if (!ok || out.size() == 0) throw IllegalStateException("transcode failed")
            return Result(out.toByteArray(), mime, true)
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            throw MediaExportError.MetadataUnsupported
        }
    }

    private class TiffInfo(val orientation: Int?, val hasGps: Boolean)

    /** Reads the IFD0 orientation and whether the GPS IFD pointer is present and non-empty. */
    private fun parseTiff(data: ByteArray, start: Int, length: Int): TiffInfo? {
        if (length < 8 || start < 0 || start + length > data.size) return null
        val end = start + length
        val little = when {
            data[start] == 'I'.code.toByte() && data[start + 1] == 'I'.code.toByte() -> true
            data[start] == 'M'.code.toByte() && data[start + 1] == 'M'.code.toByte() -> false
            else -> return null
        }
        fun u16(offset: Int): Int = if (little) {
            (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
        } else {
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        }
        fun u32(offset: Int): Long = if (little) {
            (data[offset].toLong() and 0xFF) or ((data[offset + 1].toLong() and 0xFF) shl 8) or
                ((data[offset + 2].toLong() and 0xFF) shl 16) or ((data[offset + 3].toLong() and 0xFF) shl 24)
        } else {
            ((data[offset].toLong() and 0xFF) shl 24) or ((data[offset + 1].toLong() and 0xFF) shl 16) or
                ((data[offset + 2].toLong() and 0xFF) shl 8) or (data[offset + 3].toLong() and 0xFF)
        }
        if (u16(start + 2) != 42) return null
        val ifdOffset = u32(start + 4)
        if (ifdOffset < 8 || ifdOffset > length - 2) return null
        val ifd = start + ifdOffset.toInt()
        if (ifd + 2 > end) return null
        val count = u16(ifd)
        var orientation: Int? = null
        var hasGps = false
        var entry = ifd + 2
        for (index in 0 until count) {
            if (entry + 12 > end) break
            val tag = u16(entry)
            val type = u16(entry + 2)
            val valueCount = u32(entry + 4)
            when (tag) {
                0x0112 -> {
                    val value = when {
                        type == 3 && valueCount >= 1 -> u16(entry + 8)
                        type == 4 && valueCount >= 1 -> u32(entry + 8).toInt()
                        else -> null
                    }
                    if (value != null) orientation = value
                }
                0x8825 -> if (type == 4 && valueCount >= 1) {
                    val offset = u32(entry + 8)
                    if (offset > 0) {
                        val gps = start + offset.toInt()
                        // An empty GPS IFD carries no location; a pointer we can't follow is suspect.
                        hasGps = if (offset <= length.toLong() - 2 && gps + 2 <= end) u16(gps) > 0 else true
                    }
                }
            }
            entry += 12
        }
        return TiffInfo(orientation, hasGps)
    }

    private fun minimalTiff(orientation: Int?): ByteArray? {
        if (orientation == null || orientation !in 1..8) return null
        val tiff = ByteArray(26)
        // Little-endian TIFF, magic 42, first IFD at offset 8.
        tiff[0] = 'I'.code.toByte()
        tiff[1] = 'I'.code.toByte()
        tiff[2] = 42
        tiff[4] = 8
        // One IFD0 entry: orientation (0x0112), SHORT, count 1.
        tiff[8] = 1
        tiff[10] = 0x12
        tiff[11] = 0x01
        tiff[12] = 3
        tiff[14] = 1
        tiff[18] = (orientation and 0xFF).toByte()
        tiff[19] = ((orientation shr 8) and 0xFF).toByte()
        return tiff
    }

    private fun minimalExifSegment(orientation: Int?): ByteArray? {
        val tiff = minimalTiff(orientation) ?: return null
        val out = ByteArrayOutputStream(tiff.size + 10)
        out.write(0xFF)
        out.write(0xE1)
        val length = 2 + EXIF_HEADER.size + tiff.size
        out.write((length shr 8) and 0xFF)
        out.write(length and 0xFF)
        out.write(EXIF_HEADER)
        out.write(tiff)
        return out.toByteArray()
    }

    private fun minimalExifChunk(orientation: Int?): ByteArray? {
        val tiff = minimalTiff(orientation) ?: return null
        val type = "eXIf".toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream(tiff.size + 12)
        writeUInt32BE(out, tiff.size)
        out.write(type)
        out.write(tiff)
        val crc = CRC32().apply {
            update(type)
            update(tiff)
        }.value.toInt()
        writeUInt32BE(out, crc)
        return out.toByteArray()
    }

    private fun isXmp(data: ByteArray, start: Int, length: Int): Boolean {
        val prefix = "http://ns.adobe.com/x".toByteArray(Charsets.US_ASCII)
        return length >= prefix.size && startsWith(data, start, prefix)
    }

    private fun containsGps(text: String): Boolean {
        val lower = text.lowercase(Locale.US)
        return GPS_TERMS.any { it in lower }
    }

    private val GPS_TERMS = listOf(
        "gpslatitude", "gpslongitude", "gpsaltitude", "gpsposition", "gpscoordinate",
        "gpsdest", "gpsimgdir", "gpsdatestamp", "gpstimestamp", "gpsstatus", "gpsmeasuremode",
        "gpsspeed", "gpstrack", "gpsdop", "gpssatellites", "gpsprocessingmethod",
        "gpsmapdatum", "gpsareainformation", "gpsdifferential", "gpsversionid",
        "exif:gps", "exifEX:gps", "photoshop:gps",
    )

    private fun startsWith(data: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset < 0 || offset + prefix.size > data.size) return false
        for (index in prefix.indices) if (data[offset + index] != prefix[index]) return false
        return true
    }

    private fun isTiffHeader(data: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 4 > data.size) return false
        val b0 = data[offset]
        val b1 = data[offset + 1]
        val b2 = data[offset + 2]
        val b3 = data[offset + 3]
        return (b0 == 'I'.code.toByte() && b1 == 'I'.code.toByte() && b2 == 42.toByte() && b3 == 0.toByte()) ||
            (b0 == 'M'.code.toByte() && b1 == 'M'.code.toByte() && b2 == 0.toByte() && b3 == 42.toByte())
    }

    private fun indexOfByte(data: ByteArray, value: Int, start: Int, end: Int): Int {
        val target = value.toByte()
        for (index in maxOf(start, 0) until minOf(end, data.size)) {
            if (data[index] == target) return index
        }
        return -1
    }

    private fun indexOfBytes(data: ByteArray, pattern: ByteArray, from: Int = 0): Int {
        if (pattern.isEmpty()) return maxOf(from, 0)
        val last = data.size - pattern.size
        for (index in maxOf(from, 0)..last) {
            if (startsWith(data, index, pattern)) return index
        }
        return -1
    }

    private fun readUInt32BE(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or (data[offset + 3].toLong() and 0xFF)

    private fun readUInt64BE(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 56) or ((data[offset + 1].toLong() and 0xFF) shl 48) or
            ((data[offset + 2].toLong() and 0xFF) shl 40) or ((data[offset + 3].toLong() and 0xFF) shl 32) or
            ((data[offset + 4].toLong() and 0xFF) shl 24) or ((data[offset + 5].toLong() and 0xFF) shl 16) or
            ((data[offset + 6].toLong() and 0xFF) shl 8) or (data[offset + 7].toLong() and 0xFF)

    private fun readUInt32LE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeUInt32BE(out: ByteArrayOutputStream, value: Int) {
        out.write((value shr 24) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeUInt32LE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 24) and 0xFF)
    }
}

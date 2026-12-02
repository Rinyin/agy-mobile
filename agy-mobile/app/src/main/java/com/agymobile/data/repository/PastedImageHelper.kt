package com.agymobile.data.repository

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * Hint produced from [ClipDescription] MIME types so Android 12+ avoids calling
 * `ClipboardManager.primaryClip` (and showing a system clipboard toast) for plain text.
 */
enum class ClipboardInspectionHint {
    DEFINITE_IMAGE,
    MAYBE_IMAGE_URI,
    NOT_IMAGE
}

/**
 * Result of persisting a transient clipboard/IME image stream into app-private cache storage.
 */
data class CachedPastedImage(
    val file: File,
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long
)

/**
 * Utilities for safely receiving, filtering, sniffing, and caching images pasted from
 * Android IMEs (`Modifier.contentReceiver` / `OnReceiveContent`) and system clipboards
 * into durable app-private cache files (`cacheDir/pasted_attachments/`) wrapped with [FileProvider].
 */
object PastedImageHelper {

    const val PASTED_ATTACHMENTS_DIR = "pasted_attachments"
    const val MAX_PASTED_IMAGE_BYTES = 20L * 1024L * 1024L
    const val MAX_CACHED_PASTED_FILES = 60
    const val PASTED_FILE_TTL_MS = 24L * 60L * 60L * 1000L

    private val TIMESTAMP_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    private val GENERIC_BASENAMES = setOf(
        "",
        "image",
        "img",
        "photo",
        "picture",
        "clipboard",
        "clip",
        "paste",
        "pasted",
        "blob",
        "content",
        "file",
        "temp",
        "tmp",
        "attachment",
        "sticker",
        "gif"
    )

    private val EXTENSION_TO_MIME = mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "jpe" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "bmp" to "image/bmp",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif"
    )

    private val MIME_TO_EXTENSION = mapOf(
        "image/png" to "png",
        "image/x-png" to "png",
        "image/jpeg" to "jpg",
        "image/jpg" to "jpg",
        "image/pjpeg" to "jpg",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/bmp" to "bmp",
        "image/x-ms-bmp" to "bmp",
        "image/heic" to "heic",
        "image/heif" to "heif",
        "image/avif" to "avif"
    )

    fun isImageMimeType(rawMime: String?): Boolean {
        val clean = cleanMime(rawMime) ?: return false
        return clean.startsWith("image/") && clean != "image/svg+xml"
    }

    /**
     * Detects canonical image MIME type from magic header bytes (PNG, JPEG, GIF, WebP, BMP, HEIC/AVIF).
     */
    fun sniffImageMimeFromHeader(header: ByteArray?, length: Int = header?.size ?: 0): String? {
        if (header == null || length <= 0) return null
        val len = length.coerceAtMost(header.size)

        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (len >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }

        // JPEG: FF D8 FF
        if (len >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }

        // GIF: GIF87a or GIF89a
        if (len >= 6 &&
            header[0] == 'G'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == '8'.code.toByte() &&
            (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
            header[5] == 'a'.code.toByte()
        ) {
            return "image/gif"
        }

        // WebP: RIFF....WEBP
        if (len >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }

        // BMP: BM
        if (len >= 2 &&
            header[0] == 'B'.code.toByte() &&
            header[1] == 'M'.code.toByte()
        ) {
            return "image/bmp"
        }

        // ISO BMFF (HEIC / HEIF / AVIF): ....ftyp<brand>
        if (len >= 12 &&
            header[4] == 'f'.code.toByte() &&
            header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() &&
            header[7] == 'p'.code.toByte()
        ) {
            val brand = String(header, 8, 4, Charsets.US_ASCII).lowercase(Locale.US)
            return when {
                brand.startsWith("avi") -> "image/avif"
                brand in setOf("heic", "heix", "hevc", "hevx") -> "image/heic"
                brand in setOf("mif1", "msf1", "heif") -> "image/heif"
                else -> null
            }
        }

        return null
    }

    /**
     * Resolves a canonical concrete image MIME type (never a wildcard image MIME) from
     * magic bytes, declared MIME type, and filename extension. Returns `null` if none
     * indicate an image.
     */
    fun normalizeImageMimeType(
        rawMime: String?,
        filename: String? = null,
        headerBytes: ByteArray? = null,
        headerLength: Int = headerBytes?.size ?: 0
    ): String? {
        sniffImageMimeFromHeader(headerBytes, headerLength)?.let { return it }

        val clean = cleanMime(rawMime)
        if (clean != null) {
            when (clean) {
                "image/jpg", "image/pjpeg" -> return "image/jpeg"
                "image/x-png" -> return "image/png"
                "image/x-ms-bmp" -> return "image/bmp"
            }
            if (clean.startsWith("image/") && clean != "image/*" && clean != "image/svg+xml") {
                return clean
            }
        }

        val ext = filename
            ?.substringAfterLast('/', filename)
            ?.substringAfterLast('.', "")
            ?.trim()
            ?.lowercase(Locale.US)
            .orEmpty()
        EXTENSION_TO_MIME[ext]?.let { return it }

        if (clean == "image/*") {
            return "image/png"
        }
        return null
    }

    fun extensionForImageMime(mimeType: String?): String {
        val clean = cleanMime(mimeType) ?: return "png"
        MIME_TO_EXTENSION[clean]?.let { return it }
        val subtype = clean.substringAfter("image/", "").substringBefore('+').trim()
        if (subtype.matches(Regex("[a-z0-9]{2,5}")) && subtype != "svg") {
            return if (subtype == "jpeg") "jpg" else subtype
        }
        return "png"
    }

    /**
     * Determines whether a clipboard description warrants showing a quick-paste image chip
     * or inspecting `primaryClip` URIs, while guaranteeing plain text NEVER triggers clipboard reads.
     */
    fun shouldInspectClipboardForImage(clipMimeTypes: List<String>): ClipboardInspectionHint {
        val normalized = clipMimeTypes.mapNotNull { cleanMime(it) }
        if (normalized.isEmpty()) return ClipboardInspectionHint.NOT_IMAGE
        if (normalized.any { isImageMimeType(it) }) {
            return ClipboardInspectionHint.DEFINITE_IMAGE
        }
        val hasTextMime = normalized.any { it.startsWith("text/") && it != "text/uri-list" }
        val hasGenericUriMime = normalized.any {
            it == "text/uri-list" || it == "*/*" || it == "application/octet-stream"
        }
        return if (hasGenericUriMime && !hasTextMime) {
            ClipboardInspectionHint.MAYBE_IMAGE_URI
        } else {
            ClipboardInspectionHint.NOT_IMAGE
        }
    }

    /**
     * Filters a single `ClipData.Item` (from `ReceiveContent` or `ClipboardManager`) to decide
     * whether its URI represents an image that should be cached & staged as an attachment.
     */
    fun isImageClipCandidate(
        clipMimeTypes: List<String>,
        resolvedUriMime: String?,
        displayName: String? = null
    ): Boolean {
        val cleanResolved = cleanMime(resolvedUriMime)
        if (cleanResolved != null) {
            if (isImageMimeType(cleanResolved)) return true
            val isGeneric = cleanResolved == "*/*" || cleanResolved == "application/octet-stream"
            if (!isGeneric) return false
        }

        val normalizedClipMimes = clipMimeTypes.mapNotNull { cleanMime(it) }
        if (normalizedClipMimes.any { isImageMimeType(it) }) {
            return true
        }

        val ext = displayName
            ?.substringAfterLast('/', displayName)
            ?.substringAfterLast('.', "")
            ?.trim()
            ?.lowercase(Locale.US)
            .orEmpty()
        return ext in EXTENSION_TO_MIME
    }

    fun buildClipboardSignature(
        timestampMs: Long,
        label: CharSequence?,
        mimeTypes: List<String>,
        extraDiscriminator: String = ""
    ): String {
        val sortedMimes = mimeTypes.mapNotNull { cleanMime(it) }.distinct().sorted().joinToString(",")
        val safeLabel = label?.toString()?.trim().orEmpty().take(40)
        return "$timestampMs|$sortedMimes|$safeLabel|$extraDiscriminator"
    }

    /**
     * Builds a clean, collision-free filename with accurate image extension.
     * Generic or missing names become `pasted-image-YYYYMMDD-HHmmss-<4hex>.<ext>`.
     */
    fun buildPastedImageFilename(
        displayName: String?,
        resolvedMime: String,
        nowEpochMs: Long = System.currentTimeMillis(),
        uniqueSuffix: String = UUID.randomUUID().toString().replace("-", "").take(6),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        val ext = extensionForImageMime(resolvedMime)
        val rawLeaf = displayName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            .orEmpty()
        val rawBase = rawLeaf.substringBeforeLast('.', rawLeaf).trim()
        val sanitizedBase = AttachmentPreviewClassifier
            .sanitizeFilenameComponent(rawBase, fallback = "")
            .take(48)
        val isGeneric = sanitizedBase.isBlank() ||
            sanitizedBase.lowercase(Locale.US) in GENERIC_BASENAMES ||
            sanitizedBase.all { it.isDigit() }

        val cleanSuffix = AttachmentPreviewClassifier
            .sanitizeFilenameComponent(uniqueSuffix, fallback = "img")
            .take(8)
        return if (!isGeneric) {
            "${sanitizedBase}_${cleanSuffix}.$ext"
        } else {
            val stamp = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).format(TIMESTAMP_FORMATTER)
            "pasted-image-$stamp-$cleanSuffix.$ext"
        }
    }

    /**
     * Streams a transient image [InputStream] into `cacheDir/pasted_attachments/` with
     * magic-byte MIME normalization, atomic `.tmp` write, and strict [maxBytes] cap.
     * Always closes [input].
     */
    fun copyStreamToPastedCache(
        input: InputStream,
        cacheDir: File,
        hintedMime: String?,
        hintedDisplayName: String?,
        maxBytes: Long = MAX_PASTED_IMAGE_BYTES,
        nowEpochMs: Long = System.currentTimeMillis(),
        uniqueSuffix: String = UUID.randomUUID().toString().replace("-", "").take(6),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): CachedPastedImage {
        val dir = File(cacheDir, PASTED_ATTACHMENTS_DIR).apply { mkdirs() }
        prunePastedCacheDir(dir, nowEpochMs = nowEpochMs)

        val tempFile = File(dir, "paste_${UUID.randomUUID().toString().take(8)}.tmp")
        var totalBytes = 0L
        val header = ByteArray(32)
        var headerLen = 0

        try {
            input.use { stream ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = stream.read(buf)
                        if (read < 0) break
                        if (read == 0) continue

                        if (headerLen < header.size) {
                            val toCopy = minOf(read, header.size - headerLen)
                            System.arraycopy(buf, 0, header, headerLen, toCopy)
                            headerLen += toCopy
                        }

                        totalBytes += read
                        if (totalBytes > maxBytes) {
                            throw IllegalArgumentException("粘贴图片超过 20 MB 上限")
                        }
                        output.write(buf, 0, read)
                    }
                    output.flush()
                }
            }

            if (totalBytes <= 0L) {
                throw IllegalArgumentException("粘贴的图片内容为空")
            }

            val resolvedMime = normalizeImageMimeType(
                rawMime = hintedMime,
                filename = hintedDisplayName,
                headerBytes = header,
                headerLength = headerLen
            ) ?: throw IllegalArgumentException("剪贴板内容不是受支持的图片格式")

            val filename = buildPastedImageFilename(
                displayName = hintedDisplayName,
                resolvedMime = resolvedMime,
                nowEpochMs = nowEpochMs,
                uniqueSuffix = uniqueSuffix,
                zoneId = zoneId
            )
            val destFile = File(dir, filename)
            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }

            return CachedPastedImage(
                file = destFile,
                filename = filename,
                mimeType = resolvedMime,
                sizeBytes = totalBytes
            )
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    internal fun prunePastedCacheDir(
        dir: File,
        nowEpochMs: Long = System.currentTimeMillis(),
        maxFiles: Int = MAX_CACHED_PASTED_FILES,
        ttlMs: Long = PASTED_FILE_TTL_MS
    ) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        val cutoff = nowEpochMs - ttlMs
        val surviving = mutableListOf<File>()
        for (file in files) {
            if (file.name.endsWith(".tmp") || file.lastModified() in 1 until cutoff) {
                file.delete()
            } else {
                surviving.add(file)
            }
        }
        if (surviving.size > maxFiles) {
            surviving
                .sortedBy { it.lastModified() }
                .take(surviving.size - maxFiles)
                .forEach { it.delete() }
        }
    }

    // -------------------------------------------------------------------------
    // Android Platform Bridge Helpers
    // -------------------------------------------------------------------------

    fun extractClipMimeTypes(description: ClipDescription?): List<String> {
        if (description == null) return emptyList()
        return List(description.mimeTypeCount) { idx -> description.getMimeType(idx) }
    }

    fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
            } else {
                null
            }
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    fun cachePastedImageFromStream(
        context: Context,
        inputStream: InputStream,
        hintedMime: String?,
        hintedDisplayName: String?
    ): Result<Uri> = runCatching {
        val cached = copyStreamToPastedCache(
            input = inputStream,
            cacheDir = context.cacheDir,
            hintedMime = hintedMime,
            hintedDisplayName = hintedDisplayName
        )
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            cached.file
        )
    }

    fun cachePastedImageFromUri(
        context: Context,
        uri: Uri,
        hintedMime: String? = null
    ): Result<Uri> = runCatching {
        val resolver = context.contentResolver
        val resolvedMime = resolver.getType(uri) ?: hintedMime
        val displayName = queryDisplayName(context, uri)
        val stream = resolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取剪贴板图片内容")
        cachePastedImageFromStream(
            context = context,
            inputStream = stream,
            hintedMime = resolvedMime,
            hintedDisplayName = displayName
        ).getOrThrow()
    }

    /**
     * Safely detects whether the Android system clipboard currently holds an image, returning a
     * stable signature string for deduping/dismissal or `null` if no image is present.
     * On Android 12+ this relies on `primaryClipDescription` for image MIME clips without triggering
     * the system "pasted from clipboard" notification toast until the user taps the quick-paste chip.
     */
    fun detectClipboardImageSignature(context: Context): String? = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return@runCatching null
        if (!cm.hasPrimaryClip()) return@runCatching null
        val desc = cm.primaryClipDescription ?: return@runCatching null
        val mimes = extractClipMimeTypes(desc)
        val ts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) desc.timestamp else 0L

        when (shouldInspectClipboardForImage(mimes)) {
            ClipboardInspectionHint.NOT_IMAGE -> null
            ClipboardInspectionHint.DEFINITE_IMAGE ->
                buildClipboardSignature(timestampMs = ts, label = desc.label, mimeTypes = mimes)
            ClipboardInspectionHint.MAYBE_IMAGE_URI -> {
                val clip = cm.primaryClip ?: return@runCatching null
                for (i in 0 until clip.itemCount) {
                    val uri = clip.getItemAt(i)?.uri ?: continue
                    val resolvedMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                    val name = queryDisplayName(context, uri)
                    if (isImageClipCandidate(mimes, resolvedMime, name)) {
                        return@runCatching buildClipboardSignature(
                            timestampMs = ts,
                            label = desc.label,
                            mimeTypes = mimes,
                            extraDiscriminator = uri.toString().hashCode().toString()
                        )
                    }
                }
                null
            }
        }
    }.getOrNull()

    /**
     * Reads all image URIs from the active system clipboard and immediately copies their bytes into
     * `cacheDir/pasted_attachments/`, returning durable [FileProvider] URIs ready for staging.
     */
    fun extractAndCacheClipboardImages(context: Context): Result<List<Uri>> = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: throw IllegalStateException("系统剪贴板不可用")
        val clip = cm.primaryClip ?: return@runCatching emptyList()
        val mimes = extractClipMimeTypes(clip.description)
        val out = mutableListOf<Uri>()
        var lastError: Throwable? = null

        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i)?.uri ?: continue
            val resolvedMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            val displayName = queryDisplayName(context, uri)
            if (!isImageClipCandidate(mimes, resolvedMime, displayName)) continue

            val hinted = resolvedMime ?: mimes.firstOrNull { isImageMimeType(it) }
            val cached = cachePastedImageFromUri(context, uri, hintedMime = hinted)
            if (cached.isSuccess) {
                out.add(cached.getOrThrow())
            } else {
                lastError = cached.exceptionOrNull()
            }
        }

        if (out.isEmpty() && lastError != null) {
            throw lastError
        }
        out
    }

    private fun cleanMime(rawMime: String?): String? =
        rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.US)?.ifBlank { null }
}

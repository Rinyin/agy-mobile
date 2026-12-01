package com.agymobile.data.repository

import com.agymobile.model.AttachmentPreviewState
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin helper classifying downloaded or staged attachment files into
 * [AttachmentPreviewState.ImageReady], [AttachmentPreviewState.TextReady], or
 * [AttachmentPreviewState.BinaryReady] safely without OOM or binary garbling.
 */
object AttachmentPreviewClassifier {

    const val MAX_TEXT_PREVIEW_BYTES = 1 * 1024 * 1024 // 1 MiB

    private val IMAGE_EXTENSIONS = setOf(
        "png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif"
    )

    private val EXPLICIT_BINARY_MIMES = setOf(
        "application/pdf",
        "application/zip",
        "application/gzip",
        "application/x-gzip",
        "application/x-tar",
        "application/x-7z-compressed",
        "application/vnd.rar",
        "application/vnd.android.package-archive",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/wasm"
    )

    private val EXPLICIT_BINARY_EXTENSIONS = setOf(
        "pdf", "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
        "apk", "aab", "jar", "dex", "so", "dll", "exe", "bin", "wasm",
        "mp3", "wav", "ogg", "m4a", "flac", "mp4", "mkv", "mov", "webm", "avi",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "sqlite", "db"
    )

    private val TEXT_MIMES = setOf(
        "application/json",
        "application/xml",
        "application/javascript",
        "application/x-javascript",
        "application/typescript",
        "application/yaml",
        "application/x-yaml",
        "application/toml",
        "application/sql",
        "application/x-sh",
        "application/x-httpd-php"
    )

    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "log", "csv", "tsv",
        "json", "jsonl", "yaml", "yml", "toml", "xml", "html", "htm", "css", "scss",
        "kt", "kts", "java", "go", "py", "rs", "ts", "tsx", "js", "jsx", "mjs", "cjs",
        "c", "cc", "cpp", "cxx", "h", "hpp", "cs", "swift", "rb", "php", "lua",
        "sh", "bash", "zsh", "fish", "ps1", "bat", "sql", "graphql", "proto",
        "gradle", "properties", "ini", "cfg", "conf", "env", "gitignore", "dockerfile",
        "makefile", "cmake", "diff", "patch"
    )

    fun sanitizeFilenameComponent(raw: String, fallback: String = "file"): String {
        val cleaned = raw
            .replace('\\', '_')
            .replace('/', '_')
            .replace("..", "_")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_', '.')
            .take(80)
        return cleaned.ifEmpty { fallback }
    }

    fun isImageAttachment(kind: String, mimeType: String, filename: String): Boolean {
        if (kind.equals("image", ignoreCase = true)) return true
        val lowerMime = mimeType.substringBefore(';').trim().lowercase()
        if (lowerMime.startsWith("image/") && lowerMime != "image/svg+xml") return true
        val ext = filename.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    fun isExplicitBinary(mimeType: String, filename: String): Boolean {
        val lowerMime = mimeType.substringBefore(';').trim().lowercase()
        if (lowerMime in EXPLICIT_BINARY_MIMES ||
            lowerMime.startsWith("audio/") ||
            lowerMime.startsWith("video/")
        ) {
            return true
        }
        val ext = filename.substringAfterLast('.', "").lowercase()
        return ext in EXPLICIT_BINARY_EXTENSIONS
    }

    fun isLikelyTextAttachment(mimeType: String, filename: String): Boolean {
        val lowerMime = mimeType.substringBefore(';').trim().lowercase()
        if (lowerMime.startsWith("text/") || lowerMime in TEXT_MIMES || lowerMime == "image/svg+xml") {
            return true
        }
        val ext = filename.substringAfterLast('.', "").lowercase()
        val lowerName = filename.lowercase()
        return ext in TEXT_EXTENSIONS || lowerName == "dockerfile" || lowerName == "makefile"
    }

    /**
     * Checks whether [bytes] up to [length] look binary (NUL bytes or invalid UTF-8 sequences,
     * tolerating up to 3 trailing incomplete multi-byte bytes when [allowTrailingIncompleteUtf8] is true).
     */
    fun isProbablyBinary(
        bytes: ByteArray,
        length: Int = bytes.size,
        allowTrailingIncompleteUtf8: Boolean = false
    ): Boolean {
        val len = length.coerceAtMost(bytes.size)
        if (len <= 0) return false
        for (i in 0 until len) {
            if (bytes[i] == 0.toByte()) return true
        }
        val effectiveLen = if (allowTrailingIncompleteUtf8) {
            trimIncompleteUtf8Tail(bytes, len)
        } else {
            len
        }
        if (effectiveLen <= 0) return false
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching {
            decoder.decode(ByteBuffer.wrap(bytes, 0, effectiveLen))
            false
        }.getOrDefault(true)
    }

    fun classifyFileForPreview(
        file: File,
        filename: String,
        kind: String,
        mimeType: String,
        declaredSize: Long = -1L,
        localUri: String? = null,
        maxTextBytes: Int = MAX_TEXT_PREVIEW_BYTES
    ): AttachmentPreviewState {
        val displayName = filename.ifBlank { file.name }
        val actualSize = if (file.exists() && file.length() > 0L) file.length() else declaredSize.coerceAtLeast(0L)
        val cleanMime = mimeType.substringBefore(';').trim().ifBlank { "application/octet-stream" }

        if (isImageAttachment(kind, cleanMime, displayName)) {
            return AttachmentPreviewState.ImageReady(
                filename = displayName,
                mimeType = if (cleanMime.startsWith("image/")) cleanMime else "image/*",
                sizeBytes = actualSize,
                filePath = file.absolutePath,
                localUri = localUri
            )
        }

        if (isExplicitBinary(cleanMime, displayName)) {
            return AttachmentPreviewState.BinaryReady(
                filename = displayName,
                mimeType = cleanMime,
                sizeBytes = actualSize,
                filePath = file.absolutePath
            )
        }

        // Read a quick header sample first to avoid loading large non-text files
        val isKnownText = isLikelyTextAttachment(cleanMime, displayName)
        if (!isKnownText && actualSize > maxTextBytes.toLong()) {
            return AttachmentPreviewState.BinaryReady(
                filename = displayName,
                mimeType = cleanMime,
                sizeBytes = actualSize,
                filePath = file.absolutePath
            )
        }

        val probeLimit = maxTextBytes + 1
        val bufSize = minOf(probeLimit.toLong(), actualSize.coerceAtLeast(1L)).toInt()
        val buffer = ByteArray(bufSize)
        var totalRead = 0
        FileInputStream(file).use { input ->
            while (totalRead < buffer.size) {
                val n = input.read(buffer, totalRead, buffer.size - totalRead)
                if (n < 0) break
                totalRead += n
            }
        }

        val truncated = actualSize > maxTextBytes.toLong() || totalRead > maxTextBytes
        val sliceLen = totalRead.coerceAtMost(maxTextBytes)
        if (isProbablyBinary(buffer, sliceLen, allowTrailingIncompleteUtf8 = truncated)) {
            return AttachmentPreviewState.BinaryReady(
                filename = displayName,
                mimeType = cleanMime,
                sizeBytes = actualSize,
                filePath = file.absolutePath
            )
        }

        val safeLen = if (truncated) trimIncompleteUtf8Tail(buffer, sliceLen) else sliceLen
        val content = String(buffer, 0, safeLen, StandardCharsets.UTF_8)
        return AttachmentPreviewState.TextReady(
            filename = displayName,
            mimeType = cleanMime,
            sizeBytes = actualSize,
            content = content,
            truncated = truncated,
            filePath = file.absolutePath
        )
    }

    /**
     * Backs up by up to 3 bytes if [len] slices in the middle of a multi-byte UTF-8 sequence.
     */
    internal fun trimIncompleteUtf8Tail(bytes: ByteArray, len: Int): Int {
        if (len <= 0) return 0
        var idx = len - 1
        var continuationCount = 0
        while (idx >= 0 && continuationCount < 3 && (bytes[idx].toInt() and 0xC0) == 0x80) {
            idx--
            continuationCount++
        }
        if (idx < 0) return len
        val lead = bytes[idx].toInt() and 0xFF
        val expectedBytes = when {
            lead and 0x80 == 0 -> 1
            lead and 0xE0 == 0xC0 -> 2
            lead and 0xF0 == 0xE0 -> 3
            lead and 0xF8 == 0xF0 -> 4
            else -> return len
        }
        val actualBytes = len - idx
        return if (actualBytes < expectedBytes) idx else len
    }
}

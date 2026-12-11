package com.agymobile.ui.components

import androidx.compose.runtime.Immutable
import com.agymobile.model.ProjectSummary
import com.agymobile.model.SessionSummary
import com.agymobile.state.PROJECT_FILTER_NONE
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Resolution result for a tapped Markdown link inside `agy-mobile`.
 *
 * Security invariant: ONLY [ExternalUrl] may ever be passed to Android's `LocalUriHandler`.
 * `file://` URIs, local paths, blocked `.gemini` / `..` paths, and unknown schemes are NEVER
 * forwarded to `LocalUriHandler`.
 */
@Immutable
sealed interface FileLinkResolution {
    /** Standard external link (`http://`, `https://`, `mailto:`, `tel:`) safe for `LocalUriHandler`. */
    @Immutable
    data class ExternalUrl(val url: String) : FileLinkResolution

    /** Resolved file strictly inside a whitelisted server project root. */
    @Immutable
    data class ProjectFile(
        val projectId: String,
        val projectName: String,
        val relativePath: String,
        val startLine: Int? = null,
        val endLine: Int? = null,
        val rawLink: String
    ) : FileLinkResolution

    /** Rejected fail-closed by Google Antigravity ToS / path-security guards (`.gemini`, `..`, NUL). */
    @Immutable
    data class Blocked(
        val reason: String,
        val rawLink: String
    ) : FileLinkResolution

    /** Valid file link or relative path that is outside all authorized workspaces on this server. */
    @Immutable
    data class OutsideWorkspace(
        val message: String,
        val rawLink: String
    ) : FileLinkResolution

    /** Non-file or unsupported link target (e.g., `#anchor`, directory path, unsupported scheme). */
    @Immutable
    data class Unsupported(
        val message: String,
        val rawLink: String
    ) : FileLinkResolution
}

/**
 * Pure-Kotlin, Android-framework-independent resolver for Markdown file links (`file://` URIs and
 * workspace-relative paths) with strict Google Antigravity ToS compliance guards:
 * - Rejects any `.gemini` segment (case-insensitive, NTFS trailing dot/space & ADS variants)
 * - Rejects any `..` parent traversal segment and NUL bytes fail-closed
 * - Resolves absolute `file://` paths only against server-whitelisted [ProjectSummary.path] roots
 *   using longest-prefix matching with strict path-boundary checks
 * - Supports Windows (`file:///C:/...`, `file://C:/...`, `file:///c%3A/...`, `\\?\C:\...`, `\`),
 *   Unix (`file:///home/...`), UTF-8 percent-encoding (`%20`, Chinese filenames), and line anchors
 *   (`#L10`, `#L10-L20`, `#L10-20`, `:10`, `:10-20`, `:10:5`).
 */
object FileLinkResolver {

    private val externalSchemeRegex = Regex("""^(https?://|mailto:|tel:)""", RegexOption.IGNORE_CASE)
    private val fileSchemeRegex = Regex("""^file:""", RegexOption.IGNORE_CASE)
    private val explicitAuthoritySchemeRegex = Regex("""^[A-Za-z][A-Za-z0-9+.-]+://""")
    private val opaqueUnsupportedSchemeRegex = Regex(
        """^(javascript|data|blob|about|vbscript|content|intent|android-app|sms|geo|market|agybridge|vscode|cursor|obsidian|conversation|sidecar):""",
        RegexOption.IGNORE_CASE
    )
    private val windowsDrivePathRegex = Regex("""^[A-Za-z]:[/\\]""")
    private val windowsDriveOnlyPrefixRegex = Regex("""^/+([A-Za-z]:(?:/.*)?)$""")
    private val windowsDriveRelativeRegex = Regex("""^[A-Za-z]:(?!\d+(?:-\d+)?(?::\d+)?$)[^/\\]""")
    private val win32ExtendedPrefixRegex = Regex("""^/+\?/""")
    private val win32UncDeviceRegex = Regex("""^/+[?.]/UNC/(.*)$""", RegexOption.IGNORE_CASE)
    private val win32DevicePrefixRegex = Regex("""^/+[?.]/(.*)$""")
    private val hashLineAnchorRegex = Regex(
        """^[Ll]?(\d+)(?:[Cc]\d+|:\d+)?(?:\s*-\s*[Ll]?(\d+)(?:[Cc]\d+|:\d+)?)?$"""
    )
    private val colonLineRangeSuffixRegex = Regex("""^(.*):(\d+)-(\d+)$""")
    private val colonLineColSuffixRegex = Regex("""^(.*):(\d+):(\d+)$""")
    private val colonSingleLineSuffixRegex = Regex("""^(.*):(\d+)$""")

    /**
     * Resolves the active context project ID used as base for workspace-relative Markdown links:
     * - When an active session is open, strictly uses that session's `projectId` (or `null` if projectless).
     * - When in draft mode (`activeSession == null`), uses `effectiveDraftProjectId` unless it is [PROJECT_FILTER_NONE].
     */
    fun resolveContextProjectId(
        activeSession: SessionSummary?,
        effectiveDraftProjectId: String?
    ): String? {
        return if (activeSession != null) {
            activeSession.projectId.trim().ifBlank { null }
        } else {
            effectiveDraftProjectId?.trim()?.takeUnless {
                it.isEmpty() || it == PROJECT_FILTER_NONE
            }
        }
    }

    /**
     * Returns true ONLY for safe external web/communication URLs (`http://`, `https://`, `mailto:`, `tel:`).
     * Always returns false for `file://`, local paths, `javascript:`, `content:`, etc.
     */
    fun isSafeExternalUrl(rawLink: String): Boolean {
        val cleaned = unwrapAngleBrackets(rawLink.trim())
        if (cleaned.isEmpty() || cleaned.contains('\u0000')) return false
        return externalSchemeRegex.containsMatchIn(cleaned)
    }

    /**
     * Defense-in-depth check ensuring a relative path sent to Bridge's file endpoint never contains
     * `.gemini`, `..`, NUL bytes, leading slashes, or Windows drive prefixes.
     */
    fun isSafeRelativePath(relativePath: String): Boolean {
        val trimmed = relativePath.trim()
        if (trimmed.isEmpty() || trimmed.contains('\u0000')) return false
        if (trimmed.startsWith("/") || trimmed.startsWith("\\")) return false
        if (windowsDrivePathRegex.containsMatchIn(trimmed) || windowsDriveRelativeRegex.containsMatchIn(trimmed)) {
            return false
        }
        val normalized = trimmed.replace('\\', '/')
        return findSecurityBlockReason(normalized) == null
    }

    /**
     * Resolves a tapped Markdown link destination against the active server's whitelisted [projects]
     * and optional [activeProjectId] (for relative workspace links).
     */
    fun resolve(
        rawLink: String,
        projects: List<ProjectSummary>,
        activeProjectId: String? = null
    ): FileLinkResolution {
        val cleaned = unwrapAngleBrackets(rawLink.trim())
        if (cleaned.isEmpty()) {
            return FileLinkResolution.Unsupported("无效的空链接", rawLink)
        }
        if (containsNullByte(cleaned)) {
            return FileLinkResolution.Blocked("禁止访问包含非法字符的路径", rawLink)
        }

        // 1. Safe external links (`http://`, `https://`, `mailto:`, `tel:`)
        if (externalSchemeRegex.containsMatchIn(cleaned)) {
            return FileLinkResolution.ExternalUrl(cleaned)
        }

        // 2. Fragment-only anchor (`#section`)
        if (cleaned.startsWith("#")) {
            return FileLinkResolution.Unsupported("暂不支持页内锚点跳转", rawLink)
        }

        // 3. `file:` URI -> resolve strictly against whitelisted server projects
        if (fileSchemeRegex.containsMatchIn(cleaned)) {
            return resolveFileUri(cleaned, rawLink, projects)
        }

        // 4. Other explicit non-file schemes (`agybridge://`, `javascript:`, `content:`, etc.)
        if (explicitAuthoritySchemeRegex.containsMatchIn(cleaned) ||
            opaqueUnsupportedSchemeRegex.containsMatchIn(cleaned)
        ) {
            return FileLinkResolution.Unsupported("不支持打开该协议链接", rawLink)
        }

        // 5. Raw absolute paths (Windows `C:\...`, `C:/...`, `\\?\C:\...`, `\\server\...`, or Unix `/...`)
        if (looksLikeAbsoluteLocalPath(cleaned)) {
            return resolveAbsolutePath(cleaned, rawLink, projects)
        }

        // 6. Drive-relative Windows path like `C:foo.txt` (reject; never treat as relative workspace path)
        if (windowsDriveRelativeRegex.containsMatchIn(cleaned)) {
            return FileLinkResolution.OutsideWorkspace(
                message = "该文件不在已授权的工作区目录内，无法远程查看",
                rawLink = rawLink
            )
        }

        // 7. Workspace-relative file path (`AGENTS.md`, `./docs/README.md#L10-L20`, `src/Main.kt:42`)
        return resolveRelativePath(cleaned, rawLink, projects, activeProjectId)
    }

    private fun resolveFileUri(
        cleaned: String,
        rawLink: String,
        projects: List<ProjectSummary>
    ): FileLinkResolution {
        val withoutScheme = cleaned.substring(5) // strip "file:"
        val (pathAndQuery, fragment) = splitFragment(withoutScheme)
        val rawPathPart = stripQueryPreservingWin32Prefix(pathAndQuery)

        val rawAuthorityPath = extractFileUriRawPath(rawPathPart)
            ?: return FileLinkResolution.OutsideWorkspace(
                message = "该文件不在已授权的工作区目录内，无法远程查看",
                rawLink = rawLink
            )

        // Check raw segments BEFORE percent-decoding as defense in depth
        findSecurityBlockReason(rawAuthorityPath.replace('\\', '/'))?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        val decoded = percentDecodeUtf8(rawAuthorityPath)
        if (containsNullByte(decoded)) {
            return FileLinkResolution.Blocked("禁止访问包含非法字符的路径", rawLink)
        }
        findSecurityBlockReason(decoded.replace('\\', '/'))?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        return matchNormalizedAbsolutePath(
            decodedPathWithPossibleColonAnchor = decoded,
            rawFragment = fragment,
            rawLink = rawLink,
            projects = projects
        )
    }

    private fun resolveAbsolutePath(
        cleaned: String,
        rawLink: String,
        projects: List<ProjectSummary>
    ): FileLinkResolution {
        val (pathAndQuery, fragment) = splitFragment(cleaned)
        val rawPathPart = stripQueryPreservingWin32Prefix(pathAndQuery)

        findSecurityBlockReason(rawPathPart.replace('\\', '/'))?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        val decoded = percentDecodeUtf8(rawPathPart)
        if (containsNullByte(decoded)) {
            return FileLinkResolution.Blocked("禁止访问包含非法字符的路径", rawLink)
        }
        findSecurityBlockReason(decoded.replace('\\', '/'))?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        return matchNormalizedAbsolutePath(
            decodedPathWithPossibleColonAnchor = decoded,
            rawFragment = fragment,
            rawLink = rawLink,
            projects = projects
        )
    }

    private fun matchNormalizedAbsolutePath(
        decodedPathWithPossibleColonAnchor: String,
        rawFragment: String?,
        rawLink: String,
        projects: List<ProjectSummary>
    ): FileLinkResolution {
        val fragmentAnchor = parseHashLineAnchor(rawFragment)
        val (pathWithoutColonAnchor, colonAnchor) = if (fragmentAnchor != null) {
            decodedPathWithPossibleColonAnchor to null
        } else {
            stripColonLineAnchor(decodedPathWithPossibleColonAnchor)
        }
        val anchor = fragmentAnchor ?: colonAnchor

        val slashPath = pathWithoutColonAnchor.replace('\\', '/')
        findSecurityBlockReason(slashPath)?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        val normalizedTarget = normalizeAbsolutePath(slashPath)
            ?: return FileLinkResolution.OutsideWorkspace(
                message = "该文件不在已授权的工作区目录内，无法远程查看",
                rawLink = rawLink
            )

        // Re-check normalized path segments after prefix stripping (`\\?\`, leading `/`, etc.)
        findSecurityBlockReason(normalizedTarget.path)?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        // Longest-prefix match against server-whitelisted projects with strict boundary check
        var bestMatchProject: ProjectSummary? = null
        var bestNormalizedProjectPathLen = -1
        var bestRelativePath: String? = null
        var matchedDirectoryRoot = false

        for (project in projects) {
            val normalizedProject = normalizeAbsolutePath(project.path.replace('\\', '/')) ?: continue
            // Never match Windows drive paths against Unix paths or vice versa
            if (normalizedProject.isWindows != normalizedTarget.isWindows) continue

            val ignoreCase = normalizedProject.isWindows
            val projPath = normalizedProject.path
            val targetPath = normalizedTarget.path

            if (targetPath.equals(projPath, ignoreCase = ignoreCase)) {
                matchedDirectoryRoot = true
                continue
            }

            val prefix = if (projPath.endsWith("/")) projPath else "$projPath/"
            if (targetPath.startsWith(prefix, ignoreCase = ignoreCase)) {
                if (projPath.length > bestNormalizedProjectPathLen) {
                    val rel = targetPath.substring(prefix.length)
                    bestNormalizedProjectPathLen = projPath.length
                    bestMatchProject = project
                    bestRelativePath = rel
                }
            }
        }

        val matchedProject = bestMatchProject
        val matchedRel = bestRelativePath
        if (matchedProject == null || matchedRel == null) {
            return if (matchedDirectoryRoot) {
                FileLinkResolution.Unsupported("该链接指向工作区目录，请点击具体文件查看", rawLink)
            } else {
                FileLinkResolution.OutsideWorkspace(
                    message = "该文件不在已授权的工作区目录内，无法远程查看",
                    rawLink = rawLink
                )
            }
        }

        if (normalizedTarget.hadTrailingSlash || matchedRel.isEmpty()) {
            return FileLinkResolution.Unsupported("该链接指向目录，暂不支持预览目录", rawLink)
        }

        val cleanRel = collapseDotSegments(matchedRel)
        if (cleanRel.isEmpty()) {
            return FileLinkResolution.Unsupported("该链接指向目录，暂不支持预览目录", rawLink)
        }

        findSecurityBlockReason(cleanRel)?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        if (!isSafeRelativePath(cleanRel)) {
            return FileLinkResolution.Blocked("禁止访问不安全的文件路径", rawLink)
        }

        return FileLinkResolution.ProjectFile(
            projectId = matchedProject.id,
            projectName = matchedProject.name.ifBlank { matchedProject.id },
            relativePath = cleanRel,
            startLine = anchor?.startLine,
            endLine = anchor?.endLine,
            rawLink = rawLink
        )
    }

    private fun resolveRelativePath(
        cleaned: String,
        rawLink: String,
        projects: List<ProjectSummary>,
        activeProjectId: String?
    ): FileLinkResolution {
        val (pathAndQuery, fragment) = splitFragment(cleaned)
        val rawPathPart = pathAndQuery.substringBefore('?')

        val fragmentAnchor = parseHashLineAnchor(fragment)
        val (rawWithoutColonAnchor, colonAnchor) = if (fragmentAnchor != null) {
            rawPathPart to null
        } else {
            stripColonLineAnchor(rawPathPart)
        }
        val anchor = fragmentAnchor ?: colonAnchor

        // Check raw segments BEFORE decoding
        findSecurityBlockReason(rawWithoutColonAnchor.replace('\\', '/'))?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        val decoded = percentDecodeUtf8(rawWithoutColonAnchor)
        if (containsNullByte(decoded)) {
            return FileLinkResolution.Blocked("禁止访问包含非法字符的路径", rawLink)
        }

        val slashPath = decoded.replace('\\', '/')
        findSecurityBlockReason(slashPath)?.let { reason ->
            return FileLinkResolution.Blocked(reason, rawLink)
        }

        // Reject home-directory or env-var paths (`~/...`, `%USERPROFILE%/...`, `$HOME/...`)
        val firstSegment = slashPath.substringBefore('/')
        if (firstSegment == "~" ||
            firstSegment.equals("%USERPROFILE%", ignoreCase = true) ||
            firstSegment.equals("\$HOME", ignoreCase = true) ||
            firstSegment.equals("\${HOME}", ignoreCase = true)
        ) {
            return FileLinkResolution.OutsideWorkspace(
                message = "该文件不在已授权的工作区目录内，无法远程查看",
                rawLink = rawLink
            )
        }

        // If percent-decoding revealed an absolute path (e.g., `%2Fetc%2Fpasswd` or `C%3A%2F...`)
        if (looksLikeAbsoluteLocalPath(slashPath) || windowsDriveRelativeRegex.containsMatchIn(slashPath)) {
            return matchNormalizedAbsolutePath(
                decodedPathWithPossibleColonAnchor = percentDecodeUtf8(rawPathPart),
                rawFragment = fragment,
                rawLink = rawLink,
                projects = projects
            )
        }

        val hadTrailingSlash = slashPath.endsWith("/")
        val cleanRel = collapseDotSegments(slashPath)
        if (hadTrailingSlash || cleanRel.isEmpty()) {
            return FileLinkResolution.Unsupported("该链接指向目录，暂不支持预览目录", rawLink)
        }

        if (!isSafeRelativePath(cleanRel)) {
            return FileLinkResolution.Blocked("禁止访问不安全的文件路径", rawLink)
        }

        val contextId = activeProjectId?.trim()?.takeUnless {
            it.isEmpty() || it == PROJECT_FILTER_NONE
        } ?: return FileLinkResolution.OutsideWorkspace(
            message = "当前会话未绑定工作区，无法查看相对路径文件",
            rawLink = rawLink
        )

        val matchedProject = projects.firstOrNull { it.id == contextId }
            ?: return FileLinkResolution.OutsideWorkspace(
                message = "当前工作区不在已授权项目列表中，无法远程查看",
                rawLink = rawLink
            )

        return FileLinkResolution.ProjectFile(
            projectId = matchedProject.id,
            projectName = matchedProject.name.ifBlank { matchedProject.id },
            relativePath = cleanRel,
            startLine = anchor?.startLine,
            endLine = anchor?.endLine,
            rawLink = rawLink
        )
    }

    /**
     * Extracts the raw path component from the portion of a `file:` URI after `file:`.
     * Handles:
     * - `///C:/Users/...` (empty authority, standard Windows file URI)
     * - `///home/user/...` (empty authority, standard Unix file URI)
     * - `//localhost/C:/Users/...` or `//localhost/home/...` (localhost authority)
     * - `//C:/Users/...` or `//c%3A/Users/...` (LLM 2-slash Windows drive shorthand)
     * - `/C:/Users/...` or `C:/Users/...` (1-slash or bare Windows drive)
     * - `//server/share/...` (non-localhost authority -> preserved as UNC `//server/share/...`)
     */
    private fun extractFileUriRawPath(afterScheme: String): String? {
        if (afterScheme.isEmpty()) return null
        val normalizedSlashes = afterScheme.replace('\\', '/')
        if (!normalizedSlashes.startsWith("//")) {
            return normalizedSlashes
        }
        val afterDouble = normalizedSlashes.substring(2)
        if (afterDouble.isEmpty()) return null

        // `file:///...` -> empty authority, path starts at the third `/`
        if (afterDouble.startsWith("/")) {
            return afterDouble
        }

        // `file://localhost/...` -> strip localhost authority
        if (afterDouble.startsWith("localhost/", ignoreCase = true)) {
            return afterDouble.substring("localhost".length)
        }
        if (afterDouble.equals("localhost", ignoreCase = true)) {
            return null
        }

        // `file://C:/...` or `file://c%3A/...` -> Windows drive letter directly after `//`
        val decodedPrefix = percentDecodeUtf8(afterDouble.take(6))
        if (windowsDrivePathRegex.containsMatchIn(decodedPrefix)) {
            return afterDouble
        }

        // `file://?/C:/...` -> Win32 extended-length prefix directly after `file:`
        if (afterDouble.startsWith("?/")) {
            return "//$afterDouble"
        }

        // Non-localhost authority (UNC share): keep `//host/path` intact
        return "//$afterDouble"
    }

    private data class NormalizedAbsolutePath(
        val path: String,
        val isWindows: Boolean,
        val hadTrailingSlash: Boolean
    )

    private fun normalizeAbsolutePath(rawSlashPath: String): NormalizedAbsolutePath? {
        var path = rawSlashPath.trim().replace('\\', '/')
        if (path.isEmpty()) return null

        val hadTrailingSlash = path.endsWith("/") && path != "/" && !Regex("""^/*[A-Za-z]:/$""").matches(path)

        // Strip Win32 extended-length prefixes: `//?/C:/...`, `///?/C:/...`, `/////?/C:/...`, `//?/UNC/...`, `//./C:/...`
        val win32UncMatch = win32UncDeviceRegex.matchEntire(path)
        if (win32UncMatch != null) {
            path = "//" + win32UncMatch.groupValues[1]
        } else {
            val win32DeviceMatch = win32DevicePrefixRegex.matchEntire(path)
            if (win32DeviceMatch != null) {
                path = win32DeviceMatch.groupValues[1]
            }
        }

        // Convert `/C:/Users/...` or `///C:/Users/...` -> `C:/Users/...`
        val driveLeadingMatch = windowsDriveOnlyPrefixRegex.matchEntire(path)
        if (driveLeadingMatch != null) {
            path = driveLeadingMatch.groupValues[1]
        }

        // Windows drive path (`C:/...` or `C:`)
        if (path.length >= 2 && path[0].isLetter() && path[1] == ':') {
            if (path.length > 2 && path[2] != '/') {
                return null // drive-relative `C:foo` is not an absolute path
            }
            val drive = path[0].uppercaseChar()
            val rest = if (path.length > 2) path.substring(2) else "/"
            val segments = rest.split('/').filter { it.isNotEmpty() && it != "." }
            val rebuilt = if (segments.isEmpty()) {
                "$drive:/"
            } else {
                "$drive:/${segments.joinToString("/")}"
            }
            return NormalizedAbsolutePath(
                path = rebuilt,
                isWindows = true,
                hadTrailingSlash = hadTrailingSlash
            )
        }

        // UNC path (`//server/share/...`) — keep as Windows-style case-insensitive path
        if (path.startsWith("//")) {
            val segments = path.substring(2).split('/').filter { it.isNotEmpty() && it != "." }
            if (segments.size < 2) return null
            return NormalizedAbsolutePath(
                path = "//${segments.joinToString("/")}",
                isWindows = true,
                hadTrailingSlash = hadTrailingSlash
            )
        }

        // Standard Unix absolute path (`/home/user/...`)
        if (path.startsWith("/")) {
            val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
            val rebuilt = if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}"
            return NormalizedAbsolutePath(
                path = rebuilt,
                isWindows = false,
                hadTrailingSlash = hadTrailingSlash
            )
        }

        return null
    }

    private fun looksLikeAbsoluteLocalPath(value: String): Boolean {
        return value.startsWith("/") ||
            value.startsWith("\\") ||
            windowsDrivePathRegex.containsMatchIn(value)
    }

    private fun collapseDotSegments(slashPath: String): String {
        val segments = slashPath.split('/').filter { it.isNotEmpty() && it != "." }
        return segments.joinToString("/")
    }

    /**
     * Strict Google Antigravity ToS & path-security segment validator (fail-closed):
     * - Rejects any NUL byte (`\u0000`)
     * - Rejects any `.gemini` segment (case-insensitive, stripping NTFS trailing dots/spaces such as
     *   `.gemini.`, `.gemini. `, `.GEMINI..`, and NTFS ADS suffixes like `.gemini:$DATA`)
     * - Rejects any `..` parent traversal segment (including trailing-space Win32 variant `.. `)
     */
    internal fun findSecurityBlockReason(slashPath: String): String? {
        if (containsNullByte(slashPath)) {
            return "禁止访问包含非法字符的路径"
        }
        val segments = slashPath.split('/')
        for (rawSeg in segments) {
            if (rawSeg.isEmpty()) continue
            if (isForbiddenGeminiSegment(rawSeg)) {
                return "禁止访问受保护目录 (.gemini)"
            }
            if (isParentTraversalSegment(rawSeg)) {
                return "禁止访问包含上级目录跳转 (..) 的路径"
            }
        }
        return null
    }

    internal fun isForbiddenGeminiSegment(segment: String): Boolean {
        val baseWithoutAds = segment.substringBefore(':')
        val ntfsCleaned = baseWithoutAds.trimEnd('.', ' ')
        return ntfsCleaned.equals(".gemini", ignoreCase = true)
    }

    /**
     * Client-side pre-flight validation for project registration (`POST /api/v1/projects`),
     * enforcing Google Antigravity ToS Red Line #2 by rejecting `.gemini` segments (including
     * Windows device prefixes `\\?\` / `\\.\`, URL-encoded dots, trailing dot/space, and NTFS ADS).
     * Returns a user-facing error message if blocked, or `null` when allowed to submit to bridge.
     */
    fun validateProjectRegistrationPath(rawPath: String): String? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return "请输入服务器上的绝对目录路径"
        if (containsNullByte(trimmed)) return "路径包含非法字符"
        val slashPath = trimmed
            .replace('\\', '/')
            .removePrefix("//?/")
            .removePrefix("//./")
        val segments = slashPath.split('/')
        for (rawSeg in segments) {
            if (rawSeg.isEmpty()) continue
            val decoded = percentDecodeUtf8(rawSeg)
            if (isForbiddenGeminiSegment(rawSeg) || isForbiddenGeminiSegment(decoded)) {
                return "禁止添加受保护目录 (.gemini)，请改选普通工作区目录"
            }
        }
        return null
    }

    private fun isParentTraversalSegment(segment: String): Boolean {
        if (segment == "..") return true
        val trimmedSpaces = segment.trimEnd(' ')
        return trimmedSpaces == ".."
    }

    private fun containsNullByte(value: String): Boolean {
        return value.contains('\u0000') || value.contains("%00", ignoreCase = true)
    }

    private data class LineAnchor(
        val startLine: Int,
        val endLine: Int?
    )

    private fun parseHashLineAnchor(rawFragment: String?): LineAnchor? {
        val frag = rawFragment?.trim()?.ifBlank { null } ?: return null
        val match = hashLineAnchorRegex.matchEntire(frag) ?: return null
        val first = match.groupValues[1].toIntOrNull()?.takeIf { it >= 1 } ?: return null
        val secondRaw = match.groupValues[2].takeIf { it.isNotEmpty() }
            ?.toIntOrNull()
            ?.takeIf { it >= 1 }
        return if (secondRaw == null) {
            LineAnchor(startLine = first, endLine = null)
        } else {
            val lo = minOf(first, secondRaw)
            val hi = maxOf(first, secondRaw)
            LineAnchor(startLine = lo, endLine = hi)
        }
    }

    private fun stripColonLineAnchor(path: String): Pair<String, LineAnchor?> {
        // Guard against stripping the Windows drive colon (e.g., `C:`)
        colonLineRangeSuffixRegex.matchEntire(path)?.let { m ->
            val prefix = m.groupValues[1]
            val first = m.groupValues[2].toIntOrNull()?.takeIf { it >= 1 }
            val second = m.groupValues[3].toIntOrNull()?.takeIf { it >= 1 }
            if (prefix.isNotEmpty() && first != null && second != null && !isSingleDriveLetter(prefix)) {
                val lo = minOf(first, second)
                val hi = maxOf(first, second)
                return prefix to LineAnchor(startLine = lo, endLine = hi)
            }
        }
        colonLineColSuffixRegex.matchEntire(path)?.let { m ->
            val prefix = m.groupValues[1]
            val line = m.groupValues[2].toIntOrNull()?.takeIf { it >= 1 }
            if (prefix.isNotEmpty() && line != null && !isSingleDriveLetter(prefix)) {
                return prefix to LineAnchor(startLine = line, endLine = null)
            }
        }
        colonSingleLineSuffixRegex.matchEntire(path)?.let { m ->
            val prefix = m.groupValues[1]
            val line = m.groupValues[2].toIntOrNull()?.takeIf { it >= 1 }
            if (prefix.isNotEmpty() && line != null && !isSingleDriveLetter(prefix)) {
                return prefix to LineAnchor(startLine = line, endLine = null)
            }
        }
        return path to null
    }

    private fun isSingleDriveLetter(prefix: String): Boolean {
        val trimmed = prefix.trimStart('/', '\\')
        return trimmed.length == 1 && trimmed[0].isLetter()
    }

    private fun stripQueryPreservingWin32Prefix(pathAndQuery: String): String {
        val slash = pathAndQuery.replace('\\', '/')
        val prefixMatch = win32ExtendedPrefixRegex.find(slash)
        val searchFrom = prefixMatch?.range?.last?.plus(1) ?: 0
        val queryIdx = pathAndQuery.indexOf('?', startIndex = searchFrom)
        return if (queryIdx >= 0) pathAndQuery.substring(0, queryIdx) else pathAndQuery
    }

    private fun splitFragment(input: String): Pair<String, String?> {
        val idx = input.indexOf('#')
        return if (idx >= 0) {
            input.substring(0, idx) to input.substring(idx + 1)
        } else {
            input to null
        }
    }

    private fun unwrapAngleBrackets(value: String): String {
        return if (value.length >= 2 && value.startsWith('<') && value.endsWith('>')) {
            value.substring(1, value.length - 1).trim()
        } else {
            value
        }
    }

    /**
     * RFC 3986 UTF-8 percent-decoder that preserves literal `+` signs (unlike `URLDecoder`)
     * and runs identically on JVM unit tests without `android.net.Uri`.
     */
    internal fun percentDecodeUtf8(input: String): String {
        if (!input.contains('%')) return input
        val out = ByteArrayOutputStream(input.length)
        val len = input.length
        var i = 0
        while (i < len) {
            val ch = input[i]
            if (ch == '%' && i + 2 < len) {
                val hi = hexDigit(input[i + 1])
                val lo = hexDigit(input[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val bytes = ch.toString().toByteArray(StandardCharsets.UTF_8)
            out.write(bytes)
            i++
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}

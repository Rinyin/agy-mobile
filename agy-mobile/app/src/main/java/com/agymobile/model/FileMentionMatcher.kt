package com.agymobile.model

import androidx.compose.runtime.Immutable
import com.agymobile.ui.components.FileLinkResolver
import kotlin.math.min

/**
 * Pinned virtual `@` context mentions matching Desktop (`agy-desktop/src/lib/mentionSearch.ts`).
 */
@Immutable
enum class VirtualMentionKind(
    val trigger: String,
    val label: String,
    val description: String,
    val staged: Boolean
) {
    DIFF(
        trigger = "diff",
        label = "@diff",
        description = "未暂存改动",
        staged = false
    ),
    STAGED(
        trigger = "staged",
        label = "@staged",
        description = "已暂存改动",
        staged = true
    )
}

@Immutable
data class FilteredDiffResult(
    val diff: String,
    val filteredSectionCount: Int
)

@Immutable
data class FormattedDiffContext(
    val block: String,
    val truncated: Boolean,
    val omittedChars: Int,
    val omittedLines: Int,
    val filteredSectionCount: Int = 0
)

/**
 * Active `@` file mention span detected at the current caret position inside the composer.
 */
@Immutable
data class MentionTrigger(
    val startIndex: Int,
    val endIndex: Int,
    val query: String,
    val rawToken: String
)

enum class FuzzyBand {
    EXACT,
    PREFIX,
    SUBSTRING,
    FUZZY
}

@Immutable
data class FuzzyScore(
    val band: FuzzyBand,
    val score: Double,
    val matchedIndices: List<Int>
)

@Immutable
data class IndexedFileMatch(
    val file: IndexedFile,
    val matchedPathIndices: List<Int> = emptyList(),
    val matchedBasename: Boolean = false,
    val band: FuzzyBand = FuzzyBand.EXACT,
    val score: Double = 0.0
)

/**
 * Pure-Kotlin `@` file mention trigger parser, Emdash-inspired 5-band fuzzy matcher
 * prioritizing basename and path-boundary matches, and whitespace-aware `@path` insertion formatter.
 */
object FileMentionMatcher {

    private val boundaryChars = charArrayOf('/', '\\', '_', '-', '.', ' ')
    private val validTriggerPredecessors = charArrayOf('(', '[', '{', '"', '\'', '`', ',', ';', '：', '（')
    const val DIFF_CONTEXT_MAX_CHARS = 12_000
    const val DIFF_CONTEXT_MAX_LINES = 300

    /**
     * Filters pinned virtual `@diff` and `@staged` context entries for [rawQuery].
     */
    fun filterVirtualMentions(rawQuery: String): List<VirtualMentionKind> {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return VirtualMentionKind.entries
        return VirtualMentionKind.entries.filter { opt ->
            opt.trigger.startsWith(q) ||
                scoreFuzzyCandidate(q, opt.trigger) != null ||
                opt.description.contains(q)
        }
    }

    /**
     * Replaces [trigger] inside [text] with arbitrary formatted text (such as a fenced diff context block).
     */
    fun replaceMentionWithText(
        text: String,
        trigger: MentionTrigger,
        replacement: String
    ): Pair<String, Int> {
        val safeStart = trigger.startIndex.coerceIn(0, text.length)
        val safeEnd = trigger.endIndex.coerceIn(safeStart, text.length)
        val updated = buildString(text.length - (safeEnd - safeStart) + replacement.length) {
            append(text, 0, safeStart)
            append(replacement)
            append(text, safeEnd, text.length)
        }
        val nextCursor = (safeStart + replacement.length).coerceIn(0, updated.length)
        return updated to nextCursor
    }

    /**
     * Strips any file section from a unified diff touching a `.gemini` path segment
     * (reusing [FileLinkResolver.isForbiddenGeminiSegment] for NTFS trailing dot/space & ADS parity).
     */
    fun filterGeminiFromUnifiedDiff(rawDiff: String): FilteredDiffResult {
        if (rawDiff.isBlank()) return FilteredDiffResult(diff = "", filteredSectionCount = 0)
        val lines = rawDiff.replace("\r\n", "\n").lines()
        val sections = mutableListOf<MutableList<String>>()
        for (line in lines) {
            if (line.startsWith("diff --git ")) {
                sections.add(mutableListOf(line))
            } else {
                if (sections.isEmpty()) {
                    sections.add(mutableListOf())
                }
                sections.last().add(line)
            }
        }
        val kept = mutableListOf<String>()
        var filteredCount = 0
        for (section in sections) {
            if (sectionTouchesForbiddenGemini(section)) {
                filteredCount++
            } else {
                kept.addAll(section)
            }
        }
        return FilteredDiffResult(
            diff = kept.joinToString("\n"),
            filteredSectionCount = filteredCount
        )
    }

    /**
     * Formats a `.gemini`-filtered unified diff into a fenced Markdown context block capped at
     * [maxLines] (default 300) and [maxChars] (default 12,000), matching Desktop.
     */
    fun formatDiffContextBlock(
        kind: VirtualMentionKind,
        rawDiff: String,
        maxChars: Int = DIFF_CONTEXT_MAX_CHARS,
        maxLines: Int = DIFF_CONTEXT_MAX_LINES,
        bridgeTruncated: Boolean = false
    ): FormattedDiffContext? {
        val filtered = filterGeminiFromUnifiedDiff(rawDiff)
        val normalized = filtered.diff.trimEnd()
        if (normalized.isBlank()) return null

        val safeMaxLines = maxLines.coerceAtLeast(1)
        val safeMaxChars = maxChars.coerceAtLeast(1)
        val allLines = normalized.split('\n')
        var body = normalized
        var omittedLines = 0

        if (allLines.size > safeMaxLines) {
            body = allLines.take(safeMaxLines).joinToString("\n")
            omittedLines = allLines.size - safeMaxLines
        }
        if (body.length > safeMaxChars) {
            body = sliceUtf16Safe(body, safeMaxChars)
            val keptLines = body.split('\n').size
            omittedLines = (allLines.size - keptLines).coerceAtLeast(0)
        }

        val omittedChars = (normalized.length - body.length).coerceAtLeast(0)
        val truncated = omittedChars > 0 || omittedLines > 0 || bridgeTruncated
        val noteParts = buildList {
            if (omittedChars > 0) add("$omittedChars more chars")
            if (omittedLines > 0) add("$omittedLines more lines")
            if (isEmpty() && bridgeTruncated) add("bridge limit reached")
        }
        val note = if (truncated) "\n... (truncated, ${noteParts.joinToString(", ")})" else ""
        val fence = if (body.contains("```")) "````" else "```"
        val headerTag = if (kind.staged) "staged" else "working-tree"

        return FormattedDiffContext(
            block = "$fence" + "diff $headerTag\n$body$note\n$fence\n",
            truncated = truncated,
            omittedChars = omittedChars,
            omittedLines = omittedLines,
            filteredSectionCount = filtered.filteredSectionCount
        )
    }

    private fun sliceUtf16Safe(input: String, maxUnits: Int): String {
        if (input.length <= maxUnits) return input
        var end = maxUnits
        if (end > 0 && Character.isHighSurrogate(input[end - 1])) {
            end -= 1
        }
        return input.substring(0, end)
    }

    private fun sectionTouchesForbiddenGemini(section: List<String>): Boolean {
        for (line in section) {
            val candidates: List<String> = when {
                line.startsWith("diff --git ") -> extractDiffGitHeaderPaths(line.removePrefix("diff --git "))
                line.startsWith("rename from ") -> listOf(line.removePrefix("rename from "))
                line.startsWith("rename to ") -> listOf(line.removePrefix("rename to "))
                line.startsWith("copy from ") -> listOf(line.removePrefix("copy from "))
                line.startsWith("copy to ") -> listOf(line.removePrefix("copy to "))
                line.startsWith("--- ") -> listOf(line.removePrefix("--- ").substringBefore('\t'))
                line.startsWith("+++ ") -> listOf(line.removePrefix("+++ ").substringBefore('\t'))
                else -> emptyList()
            }
            for (rawCandidate in candidates) {
                if (pathHasForbiddenGeminiSegment(rawCandidate)) return true
            }
        }
        return false
    }

    private fun extractDiffGitHeaderPaths(rest: String): List<String> {
        val trimmed = rest.trim()
        val result = mutableListOf<String>()
        var i = 0
        while (i < trimmed.length) {
            while (i < trimmed.length && trimmed[i] == ' ') i++
            if (i >= trimmed.length) break
            if (trimmed[i] == '"') {
                val sb = StringBuilder()
                i++
                while (i < trimmed.length) {
                    val ch = trimmed[i]
                    if (ch == '\\' && i + 1 < trimmed.length) {
                        sb.append(trimmed[i + 1])
                        i += 2
                        continue
                    }
                    if (ch == '"') {
                        i++
                        break
                    }
                    sb.append(ch)
                    i++
                }
                result.add(sb.toString())
            } else {
                val start = i
                while (i < trimmed.length && trimmed[i] != ' ') i++
                result.add(trimmed.substring(start, i))
            }
        }
        // Also handle unquoted paths containing spaces via " b/" delimiter fallback.
        val bSplit = trimmed.indexOf(" b/")
        if (bSplit > 0) {
            result.add(trimmed.substring(0, bSplit))
            result.add(trimmed.substring(bSplit + 1))
        }
        return result
    }

    private fun pathHasForbiddenGeminiSegment(raw: String): Boolean {
        val unquoted = raw.trim().removeSurrounding("\"")
        if (unquoted.isEmpty() || unquoted == "/dev/null") return false
        val slashNormalized = unquoted.replace('\\', '/')
            .removePrefix("a/")
            .removePrefix("b/")
        if (slashNormalized.contains('\u0000') || slashNormalized.contains("%00", ignoreCase = true)) {
            return true
        }
        return slashNormalized.split('/').any { seg ->
            seg.isNotEmpty() && FileLinkResolver.isForbiddenGeminiSegment(seg)
        }
    }

    /**
     * Scans backwards from [cursorIndex] to detect an active `@query` mention token.
     * Rejects embedded `@` inside emails/identifiers (e.g. `user@example.com`).
     */
    fun detectMentionTrigger(text: String, cursorIndex: Int = text.length): MentionTrigger? {
        if (text.isEmpty()) return null
        val safeCursor = cursorIndex.coerceIn(0, text.length)
        if (safeCursor == 0) return null

        var i = safeCursor - 1
        while (i >= 0) {
            val ch = text[i]
            if (ch.isWhitespace()) {
                return null
            }
            if (ch == '@') {
                val validBoundary = i == 0 ||
                    text[i - 1].isWhitespace() ||
                    text[i - 1] in validTriggerPredecessors
                if (!validBoundary) return null
                val query = text.substring(i + 1, safeCursor)
                val rawToken = text.substring(i, safeCursor)
                return MentionTrigger(
                    startIndex = i,
                    endIndex = safeCursor,
                    query = query,
                    rawToken = rawToken
                )
            }
            i--
        }
        return null
    }

    /**
     * Normalizes slashes and quotes paths containing whitespace so inserted `@path` tokens parse cleanly.
     */
    fun formatMentionPath(rawPath: String, isDir: Boolean = false): String {
        var clean = rawPath.trim().replace('\\', '/').removePrefix("./")
        if (isDir && clean.isNotEmpty() && !clean.endsWith('/')) {
            clean = "$clean/"
        }
        if (clean.isEmpty()) return ""
        val needsQuotes = clean.any { it.isWhitespace() }
        return if (!needsQuotes) {
            "@$clean"
        } else {
            val quoted = when {
                '"' !in clean -> "\"$clean\""
                '\'' !in clean -> "'$clean'"
                '`' !in clean -> "`$clean`"
                else -> "\"${clean.replace("\"", "\\\"")}\""
            }
            "@$quoted"
        }
    }

    /**
     * Replaces [trigger] inside [text] with the formatted `@path` token and returns `(nextText, nextCursor)`.
     */
    fun applyMentionSelection(
        text: String,
        trigger: MentionTrigger,
        file: IndexedFile
    ): Pair<String, Int> {
        val rawPath = file.path.ifBlank { file.effectiveName }
        val token = formatMentionPath(rawPath, isDir = file.isDir)
        if (token.isEmpty()) return text to trigger.endIndex

        val safeStart = trigger.startIndex.coerceIn(0, text.length)
        val safeEnd = trigger.endIndex.coerceIn(safeStart, text.length)
        val hasTrailingSpace = safeEnd < text.length && text[safeEnd].isWhitespace()
        val insertion = if (hasTrailingSpace) token else "$token "
        val updated = buildString(text.length - (safeEnd - safeStart) + insertion.length) {
            append(text, 0, safeStart)
            append(insertion)
            append(text, safeEnd, text.length)
        }
        val nextCursor = safeStart + token.length + 1
        return updated to nextCursor.coerceIn(0, updated.length)
    }

    private fun isBoundary(target: String, index: Int): Boolean {
        if (index <= 0) return true
        val prev = target[index - 1]
        if (prev in boundaryChars) return true
        val cur = target[index]
        return prev.isLowerCase() && cur.isUpperCase()
    }

    /**
     * Scores [rawQuery] against [rawTarget] across exact -> prefix -> substring -> fuzzy subsequence bands.
     * Preserves original-case character boundaries (camelCase) while matching case-insensitively.
     */
    fun scoreFuzzyCandidate(rawQuery: String, rawTarget: String): FuzzyScore? {
        val q = rawQuery.trim().lowercase()
        val targetTrimmed = rawTarget.trim()
        val t = targetTrimmed.lowercase()
        if (q.isEmpty() || t.isEmpty()) return null

        if (t == q) {
            return FuzzyScore(
                band = FuzzyBand.EXACT,
                score = 1.0,
                matchedIndices = (0 until t.length).toList()
            )
        }

        if (t.startsWith(q)) {
            return FuzzyScore(
                band = FuzzyBand.PREFIX,
                score = 0.5 + q.length.toDouble() / (2.0 * t.length.toDouble()),
                matchedIndices = (0 until q.length).toList()
            )
        }

        val subIdx = t.indexOf(q)
        if (subIdx != -1) {
            val boundaryBonus = if (isBoundary(targetTrimmed, subIdx)) 0.1 else 0.0
            val score = min(1.0, 0.5 + q.length.toDouble() / (2.0 * t.length.toDouble()) + boundaryBonus)
            return FuzzyScore(
                band = FuzzyBand.SUBSTRING,
                score = score,
                matchedIndices = (subIdx until subIdx + q.length).toList()
            )
        }

        var cur = 0
        var prev = -1
        var boundaries = 0
        var consecutive = 0
        var gap = 0
        val matched = ArrayList<Int>(q.length)

        for (ch in q) {
            val idx = t.indexOf(ch, cur)
            if (idx == -1) return null
            matched.add(idx)
            if (isBoundary(targetTrimmed, idx)) boundaries++
            if (prev != -1) {
                val dist = idx - prev - 1
                if (dist == 0) consecutive++
                gap += dist
            }
            prev = idx
            cur = idx + 1
        }

        val boundaryRatio = boundaries.toDouble() / q.length.toDouble()
        val consecutiveRatio = if (q.length <= 1) 0.0 else consecutive.toDouble() / (q.length - 1).toDouble()
        val gapPenalty = (gap.toDouble() / t.length.toDouble()) * 0.1
        val lengthPenalty = ((t.length - q.length).toDouble() / t.length.toDouble()) * 0.1
        val score = (0.35 + boundaryRatio * 0.45 + consecutiveRatio * 0.25 - gapPenalty - lengthPenalty)
            .coerceIn(0.0, 1.0)

        return FuzzyScore(
            band = FuzzyBand.FUZZY,
            score = score,
            matchedIndices = matched
        )
    }

    /**
     * Ranks [files] against [rawQuery], prioritizing basename matches and path-boundary hits.
     * When [rawQuery] is blank, returns top files sorted cleanly by shallow path depth then path name.
     */
    fun rankFiles(
        files: List<IndexedFile>,
        rawQuery: String,
        limit: Int = 80
    ): List<IndexedFileMatch> {
        if (files.isEmpty() || limit <= 0) return emptyList()
        val q = rawQuery.trim()
        val seenPaths = HashSet<String>(files.size)

        if (q.isEmpty()) {
            return files.asSequence()
                .filter { it.path.isNotBlank() || it.name.isNotBlank() }
                .map { f ->
                    val normalizedPath = f.path.ifBlank { f.effectiveName }.replace('\\', '/')
                    f.copy(path = normalizedPath)
                }
                .filter { seenPaths.add(it.path) }
                .sortedWith(
                    compareBy<IndexedFile> { it.path.count { ch -> ch == '/' } }
                        .thenBy { it.path.lowercase() }
                        .thenBy { it.path }
                )
                .take(limit)
                .map { IndexedFileMatch(file = it) }
                .toList()
        }

        val hasSlash = '/' in q || '\\' in q
        val normalizedQuery = q.replace('\\', '/')
        val matches = ArrayList<IndexedFileMatch>(minOf(files.size, limit * 2))

        for (rawFile in files) {
            val normalizedPath = rawFile.path.ifBlank { rawFile.effectiveName }.replace('\\', '/')
            if (normalizedPath.isBlank() || !seenPaths.add(normalizedPath)) continue
            val file = if (normalizedPath == rawFile.path) rawFile else rawFile.copy(path = normalizedPath)

            val basename = file.effectiveName
            val nameMatch = if (!hasSlash) scoreFuzzyCandidate(normalizedQuery, basename) else null
            val pathMatch = scoreFuzzyCandidate(normalizedQuery, normalizedPath)

            val chosen = when {
                nameMatch != null -> {
                    val nameOffset = if (normalizedPath.endsWith(basename)) {
                        normalizedPath.length - basename.length
                    } else {
                        -1
                    }
                    val mappedIndices = if (nameOffset >= 0) {
                        nameMatch.matchedIndices.map { it + nameOffset }
                    } else {
                        pathMatch?.matchedIndices.orEmpty()
                    }
                    IndexedFileMatch(
                        file = file,
                        matchedPathIndices = mappedIndices,
                        matchedBasename = true,
                        band = nameMatch.band,
                        score = nameMatch.score
                    )
                }
                pathMatch != null -> {
                    IndexedFileMatch(
                        file = file,
                        matchedPathIndices = pathMatch.matchedIndices,
                        matchedBasename = false,
                        band = pathMatch.band,
                        score = pathMatch.score
                    )
                }
                else -> null
            }

            if (chosen != null) {
                matches.add(chosen)
            }
        }

        return matches.sortedWith(
            compareByDescending<IndexedFileMatch> { it.matchedBasename }
                .thenBy { it.band.ordinal }
                .thenByDescending { it.score }
                .thenBy { it.file.path.count { ch -> ch == '/' } }
                .thenBy { it.file.path.length }
                .thenBy { it.file.path.lowercase() }
        ).take(limit)
    }
}

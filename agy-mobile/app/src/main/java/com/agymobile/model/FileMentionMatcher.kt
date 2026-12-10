package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlin.math.min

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

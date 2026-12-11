package com.agymobile.ui.components

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.agymobile.model.DiffLine
import com.agymobile.model.DiffLineType

@Immutable
data class WordDiffSpan(
    val text: String,
    val changed: Boolean
)

@Immutable
data class WordDiffResult(
    val left: List<WordDiffSpan>,
    val right: List<WordDiffSpan>,
    val degraded: Boolean
)

/**
 * Pure-Kotlin bounded token-level intra-line diff highlighter for paired `-` / `+` lines.
 * - Skips lines exceeding [DEFAULT_MAX_CHARS] (400) chars or [DEFAULT_MAX_TOKENS] (120) tokens
 *   to keep frame times silky on minified bundles and long generated lines.
 * - Caches computed pairs in a synchronized 256-entry [LinkedHashMap] LRU so Compose recycles
 *   stay instantaneous and pure-JVM unit tests run with zero Android framework mocks.
 */
object WordDiff {
    const val DEFAULT_MAX_CHARS = 400
    const val DEFAULT_MAX_TOKENS = 120
    const val DEFAULT_MAX_CELLS = 14_400
    const val DEFAULT_MAX_PAIRED_LINES = 64
    private const val CACHE_CAPACITY = 256

    private val TOKEN_REGEX = Regex("""[\p{L}\p{N}_]+|\s+|[^\p{L}\p{N}_\s]""")

    private data class CacheKey(val oldLine: String, val newLine: String)

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<CacheKey, WordDiffResult>(CACHE_CAPACITY + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, WordDiffResult>?): Boolean =
            size > CACHE_CAPACITY
    }

    internal fun clearCacheForTests() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }

    internal fun cacheSizeForTests(): Int = synchronized(cacheLock) { cache.size }

    fun tokenizeDiffLine(line: String): List<String> {
        if (line.isEmpty()) return emptyList()
        return TOKEN_REGEX.findAll(line).map { it.value }.toList().ifEmpty { listOf(line) }
    }

    fun computeWordDiff(
        oldLine: String,
        newLine: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        maxCells: Int = DEFAULT_MAX_CELLS
    ): WordDiffResult {
        // Reject before constructing a cache key: degraded results must not retain huge lines
        // in the shared LRU or evict bounded pairs that are useful to the UI.
        if (oldLine.length > maxChars || newLine.length > maxChars) {
            return WordDiffResult(left = emptyList(), right = emptyList(), degraded = true)
        }
        val useDefaultCache = maxChars == DEFAULT_MAX_CHARS &&
            maxTokens == DEFAULT_MAX_TOKENS &&
            maxCells == DEFAULT_MAX_CELLS
        val key = if (useDefaultCache) CacheKey(oldLine, newLine) else null
        if (key != null) {
            synchronized(cacheLock) {
                cache[key]?.let { return it }
            }
        }
        val computed = computeUncached(
            oldLine = oldLine,
            newLine = newLine,
            maxChars = maxChars,
            maxTokens = maxTokens,
            maxCells = maxCells
        )
        if (key != null) {
            synchronized(cacheLock) {
                cache[key] = computed
            }
        }
        return computed
    }

    private fun computeUncached(
        oldLine: String,
        newLine: String,
        maxChars: Int,
        maxTokens: Int,
        maxCells: Int
    ): WordDiffResult {
        if (oldLine == newLine) {
            val spans = if (oldLine.isEmpty()) emptyList() else listOf(WordDiffSpan(oldLine, changed = false))
            return WordDiffResult(left = spans, right = spans, degraded = false)
        }
        if (oldLine.isEmpty()) {
            return WordDiffResult(
                left = emptyList(),
                right = listOf(WordDiffSpan(newLine, changed = true)),
                degraded = false
            )
        }
        if (newLine.isEmpty()) {
            return WordDiffResult(
                left = listOf(WordDiffSpan(oldLine, changed = true)),
                right = emptyList(),
                degraded = false
            )
        }
        if (oldLine.length > maxChars || newLine.length > maxChars) {
            return degradedResult(oldLine, newLine)
        }

        val a = tokenizeDiffLine(oldLine)
        val b = tokenizeDiffLine(newLine)
        if (a.size > maxTokens || b.size > maxTokens) {
            return degradedResult(oldLine, newLine)
        }

        var start = 0
        val minLen = minOf(a.size, b.size)
        while (start < minLen && a[start] == b[start]) {
            start++
        }

        var endA = a.size
        var endB = b.size
        while (endA > start && endB > start && a[endA - 1] == b[endB - 1]) {
            endA--
            endB--
        }

        val m = endA - start
        val n = endB - start
        val prefixText = if (start > 0) a.subList(0, start).joinToString("") else ""
        val suffixText = if (endA < a.size) a.subList(endA, a.size).joinToString("") else ""

        if (m == 0 || n == 0) {
            val left = mutableListOf<WordDiffSpan>()
            val right = mutableListOf<WordDiffSpan>()
            pushSpan(left, prefixText, changed = false)
            pushSpan(right, prefixText, changed = false)
            if (m > 0) pushSpan(left, a.subList(start, endA).joinToString(""), changed = true)
            if (n > 0) pushSpan(right, b.subList(start, endB).joinToString(""), changed = true)
            pushSpan(left, suffixText, changed = false)
            pushSpan(right, suffixText, changed = false)
            return WordDiffResult(left = left, right = right, degraded = false)
        }

        if (m.toLong() * n.toLong() > maxCells.toLong()) {
            return degradedResult(oldLine, newLine)
        }

        val cols = n + 1
        val dp = IntArray((m + 1) * cols)
        for (i in m - 1 downTo 0) {
            val tokA = a[start + i]
            val row = i * cols
            val nextRow = (i + 1) * cols
            for (j in n - 1 downTo 0) {
                if (tokA == b[start + j]) {
                    dp[row + j] = dp[nextRow + j + 1] + 1
                } else {
                    val down = dp[nextRow + j]
                    val rightCell = dp[row + j + 1]
                    dp[row + j] = if (down >= rightCell) down else rightCell
                }
            }
        }

        val left = mutableListOf<WordDiffSpan>()
        val right = mutableListOf<WordDiffSpan>()
        pushSpan(left, prefixText, changed = false)
        pushSpan(right, prefixText, changed = false)

        var i = 0
        var j = 0
        while (i < m && j < n) {
            val tokA = a[start + i]
            val tokB = b[start + j]
            when {
                tokA == tokB -> {
                    pushSpan(left, tokA, changed = false)
                    pushSpan(right, tokB, changed = false)
                    i++
                    j++
                }
                dp[(i + 1) * cols + j] >= dp[i * cols + j + 1] -> {
                    pushSpan(left, tokA, changed = true)
                    i++
                }
                else -> {
                    pushSpan(right, tokB, changed = true)
                    j++
                }
            }
        }
        while (i < m) {
            pushSpan(left, a[start + i], changed = true)
            i++
        }
        while (j < n) {
            pushSpan(right, b[start + j], changed = true)
            j++
        }

        pushSpan(left, suffixText, changed = false)
        pushSpan(right, suffixText, changed = false)
        return WordDiffResult(left = left, right = right, degraded = false)
    }

    /**
     * Pairs contiguous `DELETE` / `ADD` runs inside [lines] (`del[i]` <-> `add[i]`) and returns
     * non-degraded inline highlight spans keyed by each line's index inside [lines].
     */
    fun computeLineBlockWordDiffs(
        lines: List<DiffLine>,
        maxPairedLines: Int = DEFAULT_MAX_PAIRED_LINES
    ): Map<Int, List<WordDiffSpan>> {
        if (lines.isEmpty()) return emptyMap()
        val result = HashMap<Int, List<WordDiffSpan>>()
        val delIndices = mutableListOf<Int>()
        val addIndices = mutableListOf<Int>()

        fun flush() {
            val pairs = minOf(delIndices.size, addIndices.size)
            if (pairs in 1..maxPairedLines) {
                for (k in 0 until pairs) {
                    val leftIdx = delIndices[k]
                    val rightIdx = addIndices[k]
                    val diff = computeWordDiff(lines[leftIdx].content, lines[rightIdx].content)
                    if (!diff.degraded) {
                        result[leftIdx] = diff.left
                        result[rightIdx] = diff.right
                    }
                }
            }
            delIndices.clear()
            addIndices.clear()
        }

        lines.forEachIndexed { idx, line ->
            when (line.type) {
                DiffLineType.DELETE -> {
                    if (addIndices.isNotEmpty()) flush()
                    delIndices.add(idx)
                }
                DiffLineType.ADD -> {
                    addIndices.add(idx)
                }
                DiffLineType.CONTEXT, DiffLineType.HEADER -> {
                    flush()
                }
            }
        }
        flush()
        return result
    }

    fun buildHighlightedAnnotatedString(
        spans: List<WordDiffSpan>,
        highlightBackground: Color
    ): AnnotatedString = buildAnnotatedString {
        for (span in spans) {
            if (span.changed) {
                withStyle(SpanStyle(background = highlightBackground)) {
                    append(span.text)
                }
            } else {
                append(span.text)
            }
        }
    }

    private fun pushSpan(spans: MutableList<WordDiffSpan>, text: String, changed: Boolean) {
        if (text.isEmpty()) return
        val lastIdx = spans.lastIndex
        if (lastIdx >= 0 && spans[lastIdx].changed == changed) {
            spans[lastIdx] = spans[lastIdx].copy(text = spans[lastIdx].text + text)
        } else {
            spans.add(WordDiffSpan(text = text, changed = changed))
        }
    }

    private fun degradedResult(oldLine: String, newLine: String): WordDiffResult = WordDiffResult(
        left = if (oldLine.isEmpty()) emptyList() else listOf(WordDiffSpan(oldLine, changed = false)),
        right = if (newLine.isEmpty()) emptyList() else listOf(WordDiffSpan(newLine, changed = false)),
        degraded = true
    )
}

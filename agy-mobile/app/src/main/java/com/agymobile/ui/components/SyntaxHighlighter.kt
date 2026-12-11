package com.agymobile.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.agymobile.ui.theme.AgySemanticColors

/**
 * Lightweight, linear-time, streaming-safe syntax highlighter producing [AnnotatedString].
 * Handles unclosed quotes and block comments gracefully without backtracking.
 */
object SyntaxHighlighter {

    private val commonKeywords = setOf(
        "if", "else", "for", "while", "do", "switch", "case", "default", "break", "continue",
        "return", "try", "catch", "finally", "throw", "throws", "new", "true", "false", "null",
        "nil", "none", "None", "True", "False", "void", "import", "export", "from", "as",
        "package", "class", "interface", "struct", "enum", "trait", "impl", "extends",
        "implements", "public", "private", "protected", "internal", "static", "final", "const",
        "let", "var", "val", "fun", "func", "function", "def", "fn", "async", "await", "suspend",
        "yield", "in", "is", "not", "and", "or", "with", "pass", "lambda", "self", "this",
        "super", "override", "abstract", "open", "sealed", "data", "object", "companion",
        "type", "typealias", "typeof", "instanceof", "defer", "go", "chan", "select", "range",
        "map", "make", "len", "cap", "pub", "mut", "match", "use", "mod", "where", "ref",
        "when", "by", "init", "get", "set", "lateinit", "inline", "reified", "crossinline",
        "noinline", "tailrec", "operator", "infix", "external", "constructor", "enum",
        "SELECT", "FROM", "WHERE", "INSERT", "INTO", "VALUES", "UPDATE", "DELETE", "CREATE",
        "TABLE", "INDEX", "ALTER", "DROP", "JOIN", "LEFT", "RIGHT", "INNER", "ON", "GROUP",
        "ORDER", "BY", "LIMIT", "OFFSET", "AND", "OR", "NOT", "NULL", "PRIMARY", "KEY",
        "FOREIGN", "REFERENCES", "AS", "DISTINCT", "CASE", "WHEN", "THEN", "END",
        "echo", "fi", "then", "elif", "done", "esac", "local", "export", "source", "set",
        "FROM", "RUN", "CMD", "COPY", "ADD", "WORKDIR", "ENV", "EXPOSE", "ENTRYPOINT", "ARG"
    )

    private val hashCommentLangs = setOf(
        "py", "python", "sh", "bash", "zsh", "shell", "yaml", "yml", "toml",
        "rb", "ruby", "perl", "r", "dockerfile", "makefile", "ini", "conf", "properties"
    )

    private val sqlCommentLangs = setOf("sql", "sqlite", "postgres", "postgresql", "mysql")

    fun detectLanguageFromPath(path: String): String {
        val filename = path.substringAfterLast('/').lowercase()
        when (filename) {
            "dockerfile" -> return "dockerfile"
            "makefile" -> return "makefile"
            "go.mod", "go.sum" -> return "go"
            "cmakelists.txt" -> return "cmake"
        }
        return when (filename.substringAfterLast('.', "")) {
            "kt", "kts" -> "kotlin"
            "java" -> "java"
            "go" -> "go"
            "py" -> "python"
            "js", "mjs", "cjs" -> "javascript"
            "jsx" -> "jsx"
            "ts" -> "typescript"
            "tsx" -> "tsx"
            "rs" -> "rust"
            "c", "h" -> "c"
            "cc", "cpp", "cxx", "hpp" -> "cpp"
            "cs" -> "csharp"
            "swift" -> "swift"
            "rb" -> "ruby"
            "php" -> "php"
            "sh", "bash", "zsh" -> "bash"
            "json", "jsonl" -> "json"
            "yaml", "yml" -> "yaml"
            "toml" -> "toml"
            "xml", "html", "htm", "svg" -> "xml"
            "css", "scss", "less" -> "css"
            "sql" -> "sql"
            "md", "markdown" -> "markdown"
            "gradle" -> "groovy"
            "proto" -> "protobuf"
            "tf" -> "hcl"
            "ini", "cfg", "conf", "env", "properties" -> "ini"
            else -> ""
        }
    }

    const val MAX_SYNC_HIGHLIGHT_CHARS = 20_000
    private const val HIGHLIGHT_CACHE_MAX_ENTRIES = 128
    private const val HIGHLIGHT_CACHE_MAX_TOTAL_CHARS = 512_000

    private data class HighlightCacheKey(
        val code: String,
        val language: String,
        val keyword: Long,
        val string: Long,
        val comment: Long,
        val number: Long,
        val type: Long,
        val annotation: Long,
        val defaultText: Long
    )

    private val cacheLock = Any()
    private var cachedTotalChars = 0
    private val highlightCache = LinkedHashMap<HighlightCacheKey, AnnotatedString>(
        HIGHLIGHT_CACHE_MAX_ENTRIES + 1,
        0.75f,
        true
    )

    internal fun cacheSizeForTest(): Int = synchronized(cacheLock) { highlightCache.size }

    internal fun clearCacheForTest() {
        synchronized(cacheLock) {
            highlightCache.clear()
            cachedTotalChars = 0
        }
    }

    fun highlight(
        code: String,
        language: String,
        colors: AgySemanticColors,
        defaultTextColor: Color
    ): AnnotatedString {
        if (code.isEmpty()) return AnnotatedString("")
        if (code.length > MAX_SYNC_HIGHLIGHT_CHARS) return AnnotatedString(code)
        val lang = language.trim().lowercase()
        val cacheKey = HighlightCacheKey(
            code = code,
            language = lang,
            keyword = colors.syntaxKeyword.value.toLong(),
            string = colors.syntaxString.value.toLong(),
            comment = colors.syntaxComment.value.toLong(),
            number = colors.syntaxNumber.value.toLong(),
            type = colors.syntaxType.value.toLong(),
            annotation = colors.syntaxAnnotation.value.toLong(),
            defaultText = defaultTextColor.value.toLong()
        )
        synchronized(cacheLock) {
            highlightCache[cacheKey]?.let { return it }
        }
        val computed = computeHighlighted(code, lang, colors, defaultTextColor)
        synchronized(cacheLock) {
            val previous = highlightCache.put(cacheKey, computed)
            if (previous == null) {
                cachedTotalChars += code.length
            }
            val iterator = highlightCache.entries.iterator()
            while (
                (highlightCache.size > HIGHLIGHT_CACHE_MAX_ENTRIES ||
                    cachedTotalChars > HIGHLIGHT_CACHE_MAX_TOTAL_CHARS) &&
                iterator.hasNext()
            ) {
                val eldest = iterator.next()
                cachedTotalChars = (cachedTotalChars - eldest.key.code.length).coerceAtLeast(0)
                iterator.remove()
            }
        }
        return computed
    }

    private fun computeHighlighted(
        code: String,
        lang: String,
        colors: AgySemanticColors,
        defaultTextColor: Color
    ): AnnotatedString {
        val supportsHashComment = lang in hashCommentLangs || lang.isEmpty()
        val supportsSqlComment = lang in sqlCommentLangs
        val isJson = lang == "json" || lang == "jsonl"
        val isYaml = lang == "yaml" || lang == "yml"
        val isXml = lang == "xml" || lang == "html" || lang == "htm" || lang == "svg"

        return buildAnnotatedString {
            append(code)
            val len = code.length
            var i = 0

            while (i < len) {
                val ch = code[i]

                // Line comment: //
                if (ch == '/' && i + 1 < len && code[i + 1] == '/' && !isJson) {
                    val start = i
                    i += 2
                    while (i < len && code[i] != '\n') i++
                    addStyle(
                        SpanStyle(color = colors.syntaxComment, fontStyle = FontStyle.Italic),
                        start,
                        i
                    )
                    continue
                }

                // Block comment: /* ... */
                if (ch == '/' && i + 1 < len && code[i + 1] == '*' && !isJson) {
                    val start = i
                    i += 2
                    while (i < len) {
                        if (code[i] == '*' && i + 1 < len && code[i + 1] == '/') {
                            i += 2
                            break
                        }
                        i++
                    }
                    addStyle(
                        SpanStyle(color = colors.syntaxComment, fontStyle = FontStyle.Italic),
                        start,
                        i
                    )
                    continue
                }

                // SQL comment: --
                if (supportsSqlComment && ch == '-' && i + 1 < len && code[i + 1] == '-') {
                    val start = i
                    i += 2
                    while (i < len && code[i] != '\n') i++
                    addStyle(
                        SpanStyle(color = colors.syntaxComment, fontStyle = FontStyle.Italic),
                        start,
                        i
                    )
                    continue
                }

                // Hash comment: #
                if (supportsHashComment && ch == '#' && !isJson) {
                    val start = i
                    i++
                    while (i < len && code[i] != '\n') i++
                    addStyle(
                        SpanStyle(color = colors.syntaxComment, fontStyle = FontStyle.Italic),
                        start,
                        i
                    )
                    continue
                }

                // XML/HTML comment: <!-- ... -->
                if (isXml && ch == '<' && i + 3 < len && code.startsWith("<!--", i)) {
                    val start = i
                    i += 4
                    while (i < len) {
                        if (code[i] == '-' && i + 2 < len && code.startsWith("-->", i)) {
                            i += 3
                            break
                        }
                        i++
                    }
                    addStyle(
                        SpanStyle(color = colors.syntaxComment, fontStyle = FontStyle.Italic),
                        start,
                        i
                    )
                    continue
                }

                // Strings: "...", '...', `...`
                if (ch == '"' || ch == '\'' || ch == '`') {
                    val quote = ch
                    val start = i
                    // Triple-quoted string (Kotlin / Python)
                    val isTriple = quote != '`' &&
                        i + 2 < len && code[i + 1] == quote && code[i + 2] == quote
                    if (isTriple) {
                        i += 3
                        while (i < len) {
                            if (code[i] == quote && i + 2 < len &&
                                code[i + 1] == quote && code[i + 2] == quote
                            ) {
                                i += 3
                                break
                            }
                            i++
                        }
                    } else {
                        i++
                        while (i < len) {
                            val c = code[i]
                            if (c == '\\' && quote != '`' && i + 1 < len) {
                                i += 2
                                continue
                            }
                            if (c == quote) {
                                i++
                                break
                            }
                            if (c == '\n' && quote != '`') {
                                break
                            }
                            i++
                        }
                    }

                    // JSON key highlighting: string followed by optional spaces and ':'
                    var isJsonKey = false
                    if (isJson && quote == '"') {
                        var look = i
                        while (look < len && (code[look] == ' ' || code[look] == '\t')) look++
                        if (look < len && code[look] == ':') {
                            isJsonKey = true
                        }
                    }
                    addStyle(
                        SpanStyle(
                            color = if (isJsonKey) colors.syntaxType else colors.syntaxString
                        ),
                        start,
                        i
                    )
                    continue
                }

                // Annotations / decorators: @Identifier
                if (ch == '@' && i + 1 < len && (code[i + 1].isLetter() || code[i + 1] == '_')) {
                    val start = i
                    i++
                    while (i < len && (code[i].isLetterOrDigit() || code[i] == '_' || code[i] == '.')) {
                        i++
                    }
                    addStyle(SpanStyle(color = colors.syntaxAnnotation), start, i)
                    continue
                }

                // XML tag name: <Tag or </Tag
                if (isXml && ch == '<') {
                    val start = i
                    i++
                    if (i < len && (code[i] == '/' || code[i] == '?' || code[i] == '!')) i++
                    val tagStart = i
                    while (i < len && (code[i].isLetterOrDigit() || code[i] == ':' || code[i] == '-' || code[i] == '_')) {
                        i++
                    }
                    if (i > tagStart) {
                        addStyle(SpanStyle(color = colors.syntaxKeyword), tagStart, i)
                    } else {
                        i = start + 1
                    }
                    continue
                }

                // Numbers
                if (ch.isDigit() && (i == 0 || !(code[i - 1].isLetterOrDigit() || code[i - 1] == '_'))) {
                    val start = i
                    if (ch == '0' && i + 1 < len && (code[i + 1] == 'x' || code[i + 1] == 'X' || code[i + 1] == 'b' || code[i + 1] == 'B')) {
                        i += 2
                        while (i < len && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                    } else {
                        while (i < len && (code[i].isDigit() || code[i] == '.' || code[i] == '_')) i++
                        if (i < len && (code[i] == 'L' || code[i] == 'f' || code[i] == 'F' || code[i] == 'u' || code[i] == 'U')) {
                            i++
                        }
                    }
                    addStyle(SpanStyle(color = colors.syntaxNumber), start, i)
                    continue
                }

                // Identifiers, keywords, YAML keys, CamelCase types
                if (ch.isLetter() || ch == '_') {
                    val start = i
                    while (i < len && (code[i].isLetterOrDigit() || code[i] == '_' || (isYaml && code[i] == '-'))) {
                        i++
                    }
                    val token = code.substring(start, i)

                    if (isYaml) {
                        var look = i
                        while (look < len && (code[look] == ' ' || code[look] == '\t')) look++
                        if (look < len && code[look] == ':') {
                            addStyle(
                                SpanStyle(color = colors.syntaxType, fontWeight = FontWeight.Medium),
                                start,
                                i
                            )
                            continue
                        }
                    }

                    when {
                        token in commonKeywords -> {
                            addStyle(
                                SpanStyle(color = colors.syntaxKeyword, fontWeight = FontWeight.Medium),
                                start,
                                i
                            )
                        }
                        token.length >= 2 && token[0].isUpperCase() && token.any { it.isLowerCase() } -> {
                            addStyle(SpanStyle(color = colors.syntaxType), start, i)
                        }
                    }
                    continue
                }

                i++
            }
            // Ensure default text color is applied at root span only if caller didn't set Text color
            if (defaultTextColor != Color.Unspecified) {
                // Leave unstyled tokens inheriting Text(color = defaultTextColor)
            }
        }
    }
}

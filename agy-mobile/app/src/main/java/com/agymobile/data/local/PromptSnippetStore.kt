@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import com.agymobile.model.AgyJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonNames
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Reusable client-side prompt snippet persisted locally in SharedPreferences (`tern_prompt_snippets`).
 * Snippets complement—and never override or hardcode—dynamic ACP slash commands.
 */
@Immutable
@Serializable
data class PromptSnippet(
    @SerialName("id")
    val id: String,
    @SerialName("trigger")
    val trigger: String,
    @SerialName("title")
    val title: String,
    @SerialName("body")
    val body: String,
    @SerialName("built_in")
    @JsonNames("builtIn")
    val builtIn: Boolean = false,
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: Long = 0L
) {
    val slashTrigger: String
        get() = "/${trigger.removePrefix("/")}"
}

data class PromptSnippetContext(
    val branch: String? = null,
    val project: String? = null,
    val cwd: String? = null,
    val date: String? = null
)

interface PromptSnippetStore {
    fun loadAll(): List<PromptSnippet>
    fun saveAll(snippets: List<PromptSnippet>): List<PromptSnippet>
}

object PromptSnippetHelper {
    const val MAX_SNIPPETS = 64
    private const val MAX_TRIGGER_LENGTH = 32
    private val RESERVED_TRIGGERS = setOf("logout", "btw")
    private val PLACEHOLDER_REGEX = Regex("""\{\{\s*(branch|project|cwd|date)\s*\}\}""", RegexOption.IGNORE_CASE)
    private val INVALID_TRIGGER_CHARS = Regex("""[^a-z0-9_-]""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    val DEFAULT_SNIPPETS: List<PromptSnippet> = listOf(
        PromptSnippet(
            id = "builtin_review_diff",
            trigger = "review-diff",
            title = "审查当前变更",
            body = "请审查项目 {{project}}（分支 {{branch}}）当前的未提交变更，按严重程度列出潜在 Bug、边界条件、安全风险与缺失的测试，并给出最小可行修复建议。",
            builtIn = true,
            updatedAt = 0L
        ),
        PromptSnippet(
            id = "builtin_explain_diff",
            trigger = "explain-diff",
            title = "解释当前改动",
            body = "请简明总结项目 {{project}}（分支 {{branch}}）当前 diff 的核心意图、关键文件变更、行为影响以及需要重点验证的路径。",
            builtIn = true,
            updatedAt = 0L
        ),
        PromptSnippet(
            id = "builtin_fix_tests",
            trigger = "fix-tests",
            title = "修复失败测试",
            body = "请在工作目录 {{cwd}}（项目 {{project}}）定位最近失败的测试，先说明根因，再应用最小改动修复并重新运行相关测试验证。",
            builtIn = true,
            updatedAt = 0L
        )
    )

    fun normalizeTrigger(raw: String): String {
        val stripped = raw.trim().trimStart('/').lowercase()
        val hyphenated = WHITESPACE_REGEX.replace(stripped, "-")
        return INVALID_TRIGGER_CHARS.replace(hyphenated, "").take(MAX_TRIGGER_LENGTH)
    }

    fun isReservedTrigger(normalizedTrigger: String): Boolean =
        normalizedTrigger in RESERVED_TRIGGERS

    fun sanitizeList(snippets: List<PromptSnippet>): List<PromptSnippet> {
        val seenTriggers = hashSetOf<String>()
        val seenIds = hashSetOf<String>()
        val result = ArrayList<PromptSnippet>(snippets.size.coerceAtMost(MAX_SNIPPETS))
        for (item in snippets) {
            val trigger = normalizeTrigger(item.trigger)
            val title = item.title.trim()
            val body = item.body.trim()
            if (trigger.isEmpty() || isReservedTrigger(trigger) || trigger in seenTriggers) continue
            if (title.isEmpty() || body.isEmpty()) continue
            val id = item.id.trim().ifBlank { "snip_$trigger" }
            if (id in seenIds) continue
            seenTriggers.add(trigger)
            seenIds.add(id)
            result.add(
                PromptSnippet(
                    id = id,
                    trigger = trigger,
                    title = title,
                    body = body,
                    builtIn = item.builtIn,
                    updatedAt = item.updatedAt.coerceAtLeast(0L)
                )
            )
            if (result.size >= MAX_SNIPPETS) break
        }
        return result
    }

    /**
     * Validates and inserts/updates a snippet inside [existing], returning the updated list or
     * throwing [IllegalArgumentException] with an idiomatic Chinese validation message.
     */
    fun upsert(
        existing: List<PromptSnippet>,
        id: String? = null,
        trigger: String,
        title: String,
        body: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<PromptSnippet> {
        val cleanTrigger = normalizeTrigger(trigger)
        val cleanTitle = title.trim()
        val cleanBody = body.trim()
        require(cleanTrigger.isNotEmpty() && !isReservedTrigger(cleanTrigger)) {
            "触发词无效（仅支持字母、数字、连字符和下划线，且不能与保留指令冲突）"
        }
        require(cleanTitle.isNotEmpty()) { "请输入片段标题" }
        require(cleanBody.isNotEmpty()) { "请输入片段正文" }

        val mutable = existing.toMutableList()
        val cleanId = id?.trim()?.ifBlank { null }
        val editIndex = if (cleanId != null) mutable.indexOfFirst { it.id == cleanId } else -1
        val conflict = mutable.withIndex().firstOrNull { (idx, item) ->
            item.trigger.equals(cleanTrigger, ignoreCase = true) && idx != editIndex
        }
        require(conflict == null) { "触发词 /$cleanTrigger 已存在" }

        val nextItem = PromptSnippet(
            id = if (editIndex >= 0) mutable[editIndex].id else (cleanId ?: "snip_${UUID.randomUUID().toString().take(12)}"),
            trigger = cleanTrigger,
            title = cleanTitle,
            body = cleanBody,
            builtIn = false,
            updatedAt = nowMs
        )
        if (editIndex >= 0) {
            mutable[editIndex] = nextItem
        } else {
            mutable.add(0, nextItem)
        }
        return sanitizeList(mutable)
    }

    fun delete(existing: List<PromptSnippet>, id: String): List<PromptSnippet> =
        sanitizeList(existing.filterNot { it.id == id })

    /**
     * Matches snippets against a leading `/query` draft string, excluding any bare command names
     * already provided dynamically by the server so ACP commands always take precedence.
     */
    fun matchSlashQuery(
        snippets: List<PromptSnippet>,
        draftText: String,
        excludedBareNames: Set<String> = emptySet()
    ): List<PromptSnippet> {
        val prefix = com.agymobile.model.SlashCommandMatcher.extractPrefix(draftText) ?: return emptyList()
        val lowerExcluded = excludedBareNames.map { it.trim().removePrefix("/").lowercase() }.toSet()
        val candidates = snippets.filter { snippet ->
            snippet.trigger.isNotBlank() && snippet.trigger.lowercase() !in lowerExcluded
        }
        if (prefix.isEmpty()) return candidates
        val lower = prefix.lowercase()
        val startsWithMatches = mutableListOf<PromptSnippet>()
        val containsMatches = mutableListOf<PromptSnippet>()
        for (snippet in candidates) {
            val trig = snippet.trigger.lowercase()
            val title = snippet.title.lowercase()
            when {
                trig.startsWith(lower) -> startsWithMatches.add(snippet)
                trig.contains(lower) || title.contains(lower) -> containsMatches.add(snippet)
            }
        }
        return startsWithMatches + containsMatches
    }

    /**
     * Expands `{{branch}}`, `{{project}}`, `{{cwd}}`, and `{{date}}` placeholders in a single pass
     * so substituted values are never re-interpolated.
     */
    fun expandSnippet(
        body: String,
        context: PromptSnippetContext = PromptSnippetContext()
    ): String {
        val resolvedDate = context.date?.trim()?.ifBlank { null }
            ?: LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        val values = mapOf(
            "branch" to context.branch?.trim().orEmpty(),
            "project" to context.project?.trim().orEmpty(),
            "cwd" to context.cwd?.trim().orEmpty(),
            "date" to resolvedDate
        )
        return PLACEHOLDER_REGEX.replace(body) { match ->
            val key = match.groupValues[1].lowercase()
            values[key].orEmpty()
        }
    }
}

/**
 * SharedPreferences-backed prompt snippets store using file/key `tern_prompt_snippets`.
 * Pure-JVM unit-testable with any fake [SharedPreferences].
 */
class SharedPrefsPromptSnippetStore(
    private val prefs: SharedPreferences
) : PromptSnippetStore {

    @Synchronized
    override fun loadAll(): List<PromptSnippet> {
        val raw = runCatching { prefs.getString(KEY_SNIPPETS, null) }.getOrNull()
            ?: return PromptSnippetHelper.DEFAULT_SNIPPETS
        val decoded = runCatching {
            AgyJson.decodeFromString(ListSerializer(PromptSnippet.serializer()), raw)
        }.getOrNull() ?: return PromptSnippetHelper.DEFAULT_SNIPPETS
        return PromptSnippetHelper.sanitizeList(decoded)
    }

    @Synchronized
    override fun saveAll(snippets: List<PromptSnippet>): List<PromptSnippet> {
        val sanitized = PromptSnippetHelper.sanitizeList(snippets)
        val encoded = runCatching {
            AgyJson.encodeToString(ListSerializer(PromptSnippet.serializer()), sanitized)
        }.getOrNull() ?: return sanitized
        prefs.edit().putString(KEY_SNIPPETS, encoded).apply()
        return sanitized
    }

    @Synchronized
    fun upsert(
        id: String? = null,
        trigger: String,
        title: String,
        body: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<PromptSnippet> {
        val updated = PromptSnippetHelper.upsert(
            existing = loadAll(),
            id = id,
            trigger = trigger,
            title = title,
            body = body,
            nowMs = nowMs
        )
        return saveAll(updated)
    }

    @Synchronized
    fun delete(id: String): List<PromptSnippet> =
        saveAll(PromptSnippetHelper.delete(loadAll(), id))

    @Synchronized
    fun resetDefaults(): List<PromptSnippet> =
        saveAll(PromptSnippetHelper.DEFAULT_SNIPPETS)

    companion object {
        const val DEFAULT_PREFS_NAME = "tern_prompt_snippets"
        const val KEY_SNIPPETS = "tern_prompt_snippets"

        fun create(context: Context): SharedPrefsPromptSnippetStore {
            val prefs = context.applicationContext.getSharedPreferences(
                DEFAULT_PREFS_NAME,
                Context.MODE_PRIVATE
            )
            return SharedPrefsPromptSnippetStore(prefs = prefs)
        }
    }
}

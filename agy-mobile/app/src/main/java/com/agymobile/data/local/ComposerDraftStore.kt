package com.agymobile.data.local

import android.content.Context
import android.content.SharedPreferences
import com.agymobile.model.AgyJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Lightweight persistence contract for unsent per-server/session composer text drafts.
 * Stored separately from Room so `AgyDatabase` remains untouched and non-destructive.
 */
interface ComposerDraftStore {
    fun loadAll(): Map<String, String>
    fun put(key: String, text: String)
    fun remove(key: String)
    fun removeByPrefix(prefix: String)
    fun flush()
}

@Serializable
private data class PersistedDraftEntry(
    @SerialName("key")
    val key: String,
    @SerialName("text")
    val text: String
)

@Serializable
private data class PersistedDraftEnvelope(
    @SerialName("entries")
    val entries: List<PersistedDraftEntry> = emptyList()
)

/**
 * SharedPreferences-backed bounded LRU store (default max 50 entries) using dedicated file
 * `tern_composer_drafts`. Pure-JVM unit-testable with any fake [SharedPreferences].
 */
class SharedPrefsComposerDraftStore(
    private val prefs: SharedPreferences,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) : ComposerDraftStore {

    private val effectiveMaxEntries = maxEntries.coerceAtLeast(1)
    private val cache = LinkedHashMap<String, String>(effectiveMaxEntries + 1, 0.75f, true)
    private var loaded = false
    private var dirty = false

    @Synchronized
    override fun loadAll(): Map<String, String> {
        ensureLoadedLocked()
        return LinkedHashMap(cache)
    }

    @Synchronized
    override fun put(key: String, text: String) {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return
        ensureLoadedLocked()
        if (text.isEmpty()) {
            if (cache.remove(cleanKey) != null) {
                dirty = true
            }
            return
        }
        val prev = cache[cleanKey]
        cache[cleanKey] = text
        trimToMaxLocked()
        if (prev != text) {
            dirty = true
        }
    }

    @Synchronized
    override fun remove(key: String) {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return
        ensureLoadedLocked()
        if (cache.remove(cleanKey) != null) {
            dirty = true
        }
    }

    @Synchronized
    override fun removeByPrefix(prefix: String) {
        if (prefix.isEmpty()) return
        ensureLoadedLocked()
        val iterator = cache.entries.iterator()
        var changed = false
        while (iterator.hasNext()) {
            if (iterator.next().key.startsWith(prefix)) {
                iterator.remove()
                changed = true
            }
        }
        if (changed) {
            dirty = true
        }
    }

    @Synchronized
    override fun flush() {
        if (!loaded || !dirty) return
        val snapshot = cache.entries.map { (k, v) -> PersistedDraftEntry(key = k, text = v) }
        val encoded = runCatching {
            AgyJson.encodeToString(
                PersistedDraftEnvelope.serializer(),
                PersistedDraftEnvelope(entries = snapshot)
            )
        }.getOrNull() ?: return
        prefs.edit().putString(KEY_DRAFTS_V1, encoded).apply()
        dirty = false
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val raw = runCatching { prefs.getString(KEY_DRAFTS_V1, null) }.getOrNull()
        if (raw.isNullOrBlank()) return
        val decoded = runCatching {
            AgyJson.decodeFromString(PersistedDraftEnvelope.serializer(), raw)
        }.getOrNull() ?: return
        for (entry in decoded.entries) {
            val cleanKey = entry.key.trim()
            if (cleanKey.isNotEmpty() && entry.text.isNotEmpty()) {
                cache[cleanKey] = entry.text
            }
        }
        trimToMaxLocked()
    }

    private fun trimToMaxLocked() {
        val iterator = cache.entries.iterator()
        while (cache.size > effectiveMaxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "tern_composer_drafts"
        const val DEFAULT_MAX_ENTRIES = 50
        private const val KEY_DRAFTS_V1 = "drafts_v1"

        fun create(context: Context): SharedPrefsComposerDraftStore {
            val prefs = context.applicationContext.getSharedPreferences(
                DEFAULT_PREFS_NAME,
                Context.MODE_PRIVATE
            )
            return SharedPrefsComposerDraftStore(prefs = prefs)
        }
    }
}

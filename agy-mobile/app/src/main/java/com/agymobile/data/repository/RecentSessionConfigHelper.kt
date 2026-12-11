package com.agymobile.data.repository

import com.agymobile.model.ConfigOption
import com.agymobile.model.RecentSessionConfig
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary

/**
 * Pure, unit-testable helpers for:
 * 1. Startup server selection (most recently connected/active device with graceful fallbacks).
 * 2. Matching and auto-applying recently used model & thinking intensity to newly created sessions
 *    (model first, then thinking intensity against refreshed configOptions) without redundant RPCs.
 * 3. Overlaying persisted recent model/thinking defaults onto zero-session draft config state.
 */
object RecentSessionConfigHelper {

    private val THINKING_KEYS = setOf(
        "thought_level",
        "thinking_level",
        "thinking",
        "reasoning_effort",
        "thinking_budget"
    )

    /**
     * Resolves which server should be opened on app startup or after the active server is deleted:
     * 1. Persisted [preferredServerId], if still present in [servers]
     * 2. Server with the highest positive [ServerProfile.lastConnectedAt]
     * 3. First server in [servers]
     * 4. `null` when no servers exist.
     */
    fun resolveInitialServerId(
        servers: List<ServerProfile>,
        preferredServerId: String?
    ): String? {
        if (servers.isEmpty()) return null
        val cleanPreferred = preferredServerId?.trim()?.ifBlank { null }
        if (cleanPreferred != null && servers.any { it.id == cleanPreferred }) {
            return cleanPreferred
        }
        val mostRecentlyConnected = servers
            .filter { it.lastConnectedAt > 0L }
            .maxByOrNull { it.lastConnectedAt }
        return mostRecentlyConnected?.id ?: servers.first().id
    }

    /**
     * Finds the thinking-intensity ACP config option across all known category/id aliases
     * (`thought_level`, `thinking_level`, `thinking`, `reasoning_effort`, `thinking_budget`).
     */
    fun resolveThinkingOption(config: SessionConfigOptions): ConfigOption? =
        config.thinkingOption ?: config.findOptionByCategoryOrId("thinking_budget")

    /**
     * Resolves [desiredValue] against [option]'s advertised choices, preferring an exact match
     * and falling back to a trimmed case-insensitive match for parity with `agy-bridge`.
     */
    fun matchOptionValue(option: ConfigOption?, desiredValue: String?): String? {
        val cleanDesired = desiredValue?.trim()?.ifBlank { null } ?: return null
        val opt = option ?: return null
        opt.options.firstOrNull { it.value == cleanDesired }?.let { return it.value }
        return opt.options.firstOrNull {
            it.value.trim().equals(cleanDesired, ignoreCase = true)
        }?.value
    }

    /**
     * Returns `true` ONLY when [desiredValue] matches an explicitly offered choice in [option]
     * and differs from [option]'s current value (trimmed, case-insensitive).
     */
    fun shouldApplyOption(option: ConfigOption?, desiredValue: String?): Boolean {
        val matched = matchOptionValue(option, desiredValue) ?: return false
        return option?.currentValue?.trim()?.equals(matched.trim(), ignoreCase = true) != true
    }

    /**
     * Merges explicit non-blank [model] and/or [thinkingLevel] updates onto [existing],
     * leaving omitted fields unchanged.
     */
    fun mergePreference(
        existing: RecentSessionConfig?,
        model: String? = null,
        thinkingLevel: String? = null
    ): RecentSessionConfig {
        val nextModel = model?.trim()?.ifBlank { null } ?: existing?.normalizedModel.orEmpty()
        val nextThinking = thinkingLevel?.trim()?.ifBlank { null } ?: existing?.normalizedThinkingLevel.orEmpty()
        return RecentSessionConfig(
            model = nextModel,
            thinkingLevel = nextThinking
        )
    }

    data class AppliedNewSessionConfig(
        val config: SessionConfigOptions,
        val summary: SessionSummary?
    )

    /**
     * Applies persisted [preference] to a freshly created session:
     * 1. Model first (only if supported in [initialConfig] and different from `currentValue`),
     *    refreshing `configOptions` from the patch response because changing model can change
     *    the valid thinking-intensity choices.
     * 2. Thinking intensity second against the refreshed `configOptions` (only if supported and
     *    different from `currentValue`).
     *
     * Patch failures are gracefully absorbed so session creation never fails.
     */
    suspend fun applyRecentConfigToNewSession(
        initialConfig: SessionConfigOptions,
        initialSummary: SessionSummary?,
        preference: RecentSessionConfig?,
        applyPatch: suspend (model: String?, thinkingLevel: String?) -> Result<Pair<SessionConfigOptions, SessionSummary?>>
    ): AppliedNewSessionConfig {
        var currentCfg = initialConfig
        var currentSummary = initialSummary

        if (preference != null && preference.hasAny) {
            val matchedModel = matchOptionValue(currentCfg.modelOption, preference.normalizedModel)
            if (matchedModel != null && shouldApplyOption(currentCfg.modelOption, matchedModel)) {
                applyPatch(matchedModel, null).onSuccess { (patchedCfg, patchedSummary) ->
                    if (patchedCfg.hasAnyData()) {
                        currentCfg = patchedCfg
                    }
                    if (patchedSummary != null) {
                        currentSummary = patchedSummary
                    }
                }
            }

            val thinkingOpt = resolveThinkingOption(currentCfg)
            val matchedThinking = matchOptionValue(thinkingOpt, preference.normalizedThinkingLevel)
            if (matchedThinking != null && shouldApplyOption(thinkingOpt, matchedThinking)) {
                applyPatch(null, matchedThinking).onSuccess { (patchedCfg, patchedSummary) ->
                    if (patchedCfg.hasAnyData()) {
                        currentCfg = patchedCfg
                    }
                    if (patchedSummary != null) {
                        currentSummary = patchedSummary
                    }
                }
            }
        }

        val resolvedModel = currentCfg.modelOption?.currentValue?.ifBlank { null }
        val resolvedThinking = resolveThinkingOption(currentCfg)?.currentValue?.ifBlank { null }
        val resolvedMode = currentCfg.resolvedCurrentModeId?.ifBlank { null }
        val finalSummary = currentSummary?.let { s ->
            s.copy(
                model = resolvedModel ?: s.model,
                thinkingLevel = resolvedThinking ?: s.thinkingLevel,
                mode = resolvedMode ?: s.mode
            )
        }
        return AppliedNewSessionConfig(
            config = currentCfg,
            summary = finalSummary
        )
    }

    /**
     * Produces the zero-session draft [SessionConfigOptions] by overlaying persisted [preference]
     * onto the server's latest known ACP config [template].
     */
    fun buildDraftConfig(
        template: SessionConfigOptions,
        preference: RecentSessionConfig?
    ): SessionConfigOptions {
        if (preference == null || !preference.hasAny) return template

        val options = template.configOptions.toMutableList()
        val desiredModel = preference.normalizedModel
        var modelDiffersFromTemplate = false

        if (desiredModel != null) {
            val modelIdx = options.indexOfFirst { opt ->
                opt.category.equals("model", ignoreCase = true) ||
                    opt.id.equals("model", ignoreCase = true)
            }
            if (modelIdx >= 0) {
                val opt = options[modelIdx]
                val matchedModel = matchOptionValue(opt, desiredModel)
                if (opt.options.isEmpty() || matchedModel != null) {
                    val appliedModel = matchedModel ?: desiredModel
                    modelDiffersFromTemplate = opt.currentValue != appliedModel
                    options[modelIdx] = opt.copy(currentValue = appliedModel)
                }
            } else {
                modelDiffersFromTemplate = true
                options.add(
                    ConfigOption(
                        id = "model",
                        name = "Model",
                        category = "model",
                        currentValue = desiredModel
                    )
                )
            }
        }

        val desiredThinking = preference.normalizedThinkingLevel
        if (desiredThinking != null) {
            val thinkingIdx = options.indexOfFirst { opt ->
                opt.category.lowercase() in THINKING_KEYS ||
                    opt.id.lowercase() in THINKING_KEYS
            }
            if (thinkingIdx >= 0) {
                val opt = options[thinkingIdx]
                val matchedThinking = matchOptionValue(opt, desiredThinking)
                if (opt.options.isEmpty() || modelDiffersFromTemplate || matchedThinking != null) {
                    options[thinkingIdx] = opt.copy(currentValue = matchedThinking ?: desiredThinking)
                }
            } else {
                options.add(
                    ConfigOption(
                        id = "thought_level",
                        name = "Thinking Level",
                        category = "thought_level",
                        currentValue = desiredThinking
                    )
                )
            }
        }

        return template.copy(configOptions = options)
    }

    private fun SessionConfigOptions.hasAnyData(): Boolean =
        configOptions.isNotEmpty() || modes.isNotEmpty() || currentModeId != null
}

package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.model.ModelGroup
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.OpenAiServiceTier
import com.wangzan101.mika.core.model.usage.TokenBudgetLimits
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.DEFAULT_MODEL_READ_TIMEOUT_SECONDS
import com.wangzan101.mika.settings.ModelContextSettings
import com.wangzan101.mika.settings.Provider
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.ReasoningOptions
import com.wangzan101.mika.settings.RoleChoice
import com.wangzan101.mika.settings.configById
import com.wangzan101.mika.settings.configFor
import com.wangzan101.mika.settings.groupFor
import com.wangzan101.mika.settings.listedOf
import com.wangzan101.mika.settings.setDailyTokenBudget
import com.wangzan101.mika.settings.setModelContext
import com.wangzan101.mika.settings.setModelServiceTier
import com.wangzan101.mika.settings.setModelVision
import com.wangzan101.mika.settings.setReasoningEffort
import com.wangzan101.mika.settings.ui.models.ModelsCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal suspend fun MikaApp.modelRuntimeOperation(name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        synchronized(providers) {
            when (name) {
                "mika_model_runtime_settings" -> readModelRuntime(args)
                "mika_set_model_runtime_setting" -> changeModelRuntime(args)
                else -> runtimeFailure("unknown_operation")
            }
        }
    }

private fun MikaApp.readModelRuntime(args: JsonObject): JsonObject = when (args.runtimeText("view")) {
    "reasoning" -> args.runtimeRole()?.let { role -> providers.runtimeReasoning(role).record(role) }
        ?: runtimeFailure("invalid_role")
    "model" -> providers.runtimeModel(args.runtimeText("config_id"))?.record()
        ?: runtimeFailure("model_unavailable")
    "provider" -> args.runtimeText("provider_id")?.let(providers::provider)?.budgetRecord()
        ?: runtimeFailure("provider_unavailable")
    else -> runtimeFailure("invalid_view")
}

private fun MikaApp.changeModelRuntime(args: JsonObject): JsonObject {
    val setting = args.runtimeText("setting") ?: return runtimeFailure("invalid_setting")
    return when (setting) {
        "reasoning" -> changeRuntimeReasoning(args)
        "daily_token_budget" -> changeRuntimeBudget(args)
        "context", "service_tier", "vision" -> changeRuntimeModel(setting, args)
        else -> runtimeFailure("invalid_setting")
    }
}

private fun MikaApp.changeRuntimeReasoning(args: JsonObject): JsonObject {
    val role = args.runtimeRole() ?: return runtimeFailure("invalid_role")
    val desired = args.runtimeText("effort") ?: return runtimeFailure("missing_effort")
    val effort = desired.takeUnless { it == "default" }
    val before = providers.runtimeReasoning(role)
    if (!before.editable || effort != null && effort !in before.levels) return runtimeFailure("unsupported_reasoning_effort")
    val title = tr(R.string.model_reasoning_title, ModelsCopy.roleName(role))
    val detail = listOf(effort ?: tr(R.string.model_reasoning_default), tr(R.string.model_reasoning_note)).joinToString("\n")
    return confirmRuntime(title, detail, before.effort == effort, before.record(role), { providers.runtimeReasoning(role) == before }) {
        if (!providers.setReasoningEffort(role, effort)) return@confirmRuntime runtimeFailure("save_failed")
        val current = providers.runtimeReasoning(role)
        if (current.effort == effort) current.record(role, changed = true) else runtimeFailure("save_failed")
    }
}

private fun MikaApp.changeRuntimeBudget(args: JsonObject): JsonObject {
    val id = args.runtimeText("provider_id") ?: return runtimeFailure("missing_provider_id")
    val before = providers.provider(id) ?: return runtimeFailure("provider_unavailable")
    val requested = args.runtimeNumber("daily_tokens")?.longOrNull ?: return runtimeFailure("invalid_token_budget")
    val budget = requested.takeUnless { it == 0L }
    if (budget != null && !TokenBudgetLimits.valid(budget)) return runtimeFailure("invalid_token_budget")
    val title = tr(R.string.models_daily_token_budget)
    val detail = listOf(before.runtimeApprovalName(), budget?.toString() ?: tr(R.string.settings_token_budget_unlimited),
        tr(R.string.models_daily_token_budget_sub)).joinToString("\n")
    return confirmRuntime(title, detail, before.dailyTokenBudget == budget, before.budgetRecord(), { providers.provider(id) == before }) {
        if (!providers.setDailyTokenBudget(id, budget)) return@confirmRuntime runtimeFailure("save_failed")
        val current = providers.provider(id)
        if (current != null && current.dailyTokenBudget == budget) current.budgetRecord(changed = true) else runtimeFailure("save_failed")
    }
}

private fun MikaApp.changeRuntimeModel(setting: String, args: JsonObject): JsonObject {
    val id = args.runtimeText("config_id") ?: return runtimeFailure("missing_config_id")
    val before = providers.runtimeModel(id) ?: return runtimeFailure("model_unavailable")
    val cfg = before.config
    val provider = before.provider
    val name = "${provider.runtimeApprovalName()} · ${cfg.model.filterNot { it.isISOControl() }.take(120)}"
    val unchanged = { providers.runtimeModel(id) == before }
    return when (setting) {
        "context" -> {
            val after = args.runtimeContext(before.context) ?: return runtimeFailure("invalid_model_context")
            if (!after.validFor(cfg.capabilities.contextTokens)) return runtimeFailure("invalid_model_context")
            val auto = tr(R.string.model_reasoning_default)
            val detail = listOf(name, tr(R.string.model_context_note),
                "${tr(R.string.model_context_window)} · ${after.windowTokens ?: auto}",
                "${tr(R.string.model_context_trigger)} · ${after.triggerTokens ?: auto}",
                "${tr(R.string.model_context_read_timeout)} · ${after.readTimeoutSeconds ?: auto}").joinToString("\n")
            confirmRuntime(tr(R.string.model_context_title), detail, after == before.context, before.record(), unchanged) {
                saveRuntimeModel(id, { providers.setModelContext(id, after) }) { it.context == after }
            }
        }
        "service_tier" -> {
            if (!provider.supportsServiceTier(cfg.model)) return runtimeFailure("unsupported_service_tier")
            val value = args.runtimeText("service_tier") ?: return runtimeFailure("invalid_service_tier")
            val after = OpenAiServiceTier.entries.firstOrNull { it.requestValue == value }
            if (after == null && value != "default") return runtimeFailure("invalid_service_tier")
            val detail = listOf(name, after?.name ?: tr(R.string.model_reasoning_default), tr(R.string.models_response_speed_note)).joinToString("\n")
            confirmRuntime(tr(R.string.models_response_speed), detail, after == before.tier, before.record(), unchanged) {
                saveRuntimeModel(id, { providers.setModelServiceTier(provider.id, cfg.model, after) }) { it.tier == after }
            }
        }
        "vision" -> {
            val after = args.runtimeNumber("sees_images")?.booleanOrNull ?: return runtimeFailure("invalid_vision_setting")
            val detail = "$name\n${if (after) ModelsCopy.SEES_IMAGES else ModelsCopy.OFF}"
            confirmRuntime(tr(R.string.models_sees_images), detail, after == before.visionOverride, before.record(), unchanged) {
                saveRuntimeModel(id, { providers.setModelVision(provider.id, cfg.model, after) }) { it.visionOverride == after }
            }
        }
        else -> runtimeFailure("invalid_setting")
    }
}

private fun MikaApp.saveRuntimeModel(id: String, save: () -> Boolean, verify: (RuntimeModel) -> Boolean): JsonObject {
    if (!save()) return runtimeFailure("save_failed")
    return providers.runtimeModel(id)?.takeIf(verify)?.record(changed = true) ?: runtimeFailure("save_failed")
}

private fun MikaApp.confirmRuntime(
    title: String, detail: String, alreadySet: Boolean, current: JsonObject,
    sameTarget: () -> Boolean, save: () -> JsonObject,
): JsonObject {
    if (alreadySet) return current
    return confirmProductOperation(title, detail) {
        withContext(Dispatchers.IO) {
            synchronized(providers) { if (sameTarget()) save() else runtimeFailure("configuration_changed") }
        }
    }
}

private data class RuntimeReasoning(
    val choice: RoleChoice?, val group: ModelGroup?, val models: List<RuntimeModel>, val effort: String?, val levels: List<String>,
) {
    val editable get() = models.isNotEmpty() && (choice is RoleChoice.Model || choice is RoleChoice.Group)

    fun record(role: ModelRole, changed: Boolean = false) = runtimeRecord(changed) {
        put("role", role.name.lowercase())
        put("editable", editable)
        put("inherits_main", choice == RoleChoice.SameAsMain)
        put("effort", effort?.takeIf(runtimeLevel::matches))
        put("levels", JsonArray(levels.map(::JsonPrimitive)))
    }
}

private fun ProviderStore.runtimeReasoning(role: ModelRole): RuntimeReasoning {
    val roles = roles.value
    val group = groupFor(role)
    val configs = group?.enabledMembers?.mapNotNull { configById(it.configId) } ?: listOfNotNull(configFor(role))
    val levels = configs.flatMap { ReasoningOptions.of(it, listedOf(it))?.levels.orEmpty() }
        .filter { runtimeLevel.matches(it) && it != "default" }.distinct().take(30)
    return RuntimeReasoning(roles[role], group, configs.mapNotNull { runtimeModel(it.id) }, roles.reasoningEffort(role), levels)
}

private val runtimeLevel = Regex("[A-Za-z0-9_.-]{1,32}")

private data class RuntimeModel(val config: ProviderConfig, val provider: Provider) {
    val context get() = provider.contextSettings[config.model] ?: ModelContextSettings()
    val tier get() = provider.serviceTiers[config.model]
    val visionOverride get() = provider.visionOverrides[config.model]

    fun record(changed: Boolean = false) = runtimeRecord(changed) {
        val limits = context.limits(config.capabilities.contextTokens)
        put("config_id", config.id)
        put("provider_id", provider.id)
        put("model", Untrusted.wrapWithin(config.model, 160))
        put("window_tokens", context.windowTokens)
        put("trigger_tokens", context.triggerTokens)
        put("read_timeout_seconds", context.readTimeoutSeconds)
        put("effective_window_tokens", limits.window)
        put("effective_trigger_tokens", limits.trigger)
        put("effective_read_timeout_seconds", context.readTimeoutSeconds ?: DEFAULT_MODEL_READ_TIMEOUT_SECONDS)
        put("minimum_trigger_tokens", limits.minTrigger)
        put("maximum_trigger_tokens", limits.usable)
        put("service_tier_supported", provider.supportsServiceTier(config.model))
        put("service_tier", tier?.requestValue)
        put("vision_override", visionOverride?.let(::JsonPrimitive) ?: JsonNull)
        put("model_vision_capability", config.capabilities.vision)
    }
}

private fun ProviderStore.runtimeModel(id: String?): RuntimeModel? {
    val config = id?.let(::configById) ?: return null
    return provider(config.providerId)?.let { RuntimeModel(config, it) }
}

private fun Provider.budgetRecord(changed: Boolean = false) = runtimeRecord(changed) {
    put("provider_id", id)
    put("name", Untrusted.wrapWithin(name, 160))
    put("daily_token_budget", dailyTokenBudget)
    put("min_daily_token_budget", TokenBudgetLimits.MIN)
    put("max_daily_token_budget", TokenBudgetLimits.MAX)
}

private fun Provider.runtimeApprovalName() = name.filterNot { it.isISOControl() }.take(100)

private fun JsonObject.runtimeText(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.runtimeNumber(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }
private fun JsonObject.runtimeRole() = ModelRole.entries.firstOrNull { it.name.equals(runtimeText("role"), ignoreCase = true) }

private fun JsonObject.runtimeContext(before: ModelContextSettings): ModelContextSettings? {
    val keys = listOf("window_tokens", "trigger_tokens", "read_timeout_seconds")
    val provided = keys.filter(::containsKey)
    if (provided.isEmpty() || provided.any { runtimeNumber(it)?.intOrNull == null }) return null
    fun requested(key: String, current: Int?) = if (key in provided) runtimeNumber(key)?.intOrNull?.takeUnless { it == 0 } else current
    return ModelContextSettings(requested(keys[0], before.windowTokens), requested(keys[1], before.triggerTokens),
        requested(keys[2], before.readTimeoutSeconds))
}

private fun runtimeRecord(changed: Boolean = false, details: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
    put("ok", true)
    put("status", "verified")
    put("changed", changed)
    details()
}

private fun runtimeFailure(error: String) = buildJsonObject {
    put("ok", false)
    put("status", "rejected")
    put("error", error)
}

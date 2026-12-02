package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.model.usage.TokenBudgetLimits
import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str

internal val mikaModelRuntimeOperations = listOf(
    MikaProductOperation(
        name = "mika_model_runtime_settings",
        description = "Inspect a role's default thinking effort, a configured model's context and other runtime settings, or a provider's daily token budget. Use IDs from mika_model_catalog.",
        writes = false,
        properties = mapOf(
            "view" to str("Which settings to inspect.", listOf("reasoning", "model", "provider")),
            "role" to str("Required for reasoning.", listOf("main", "vision", "light")),
            "config_id" to str("Required for model."),
            "provider_id" to str("Required for provider."),
        ),
        required = listOf("view"),
    ),
    MikaProductOperation(
        name = "mika_set_model_runtime_setting",
        description = "Ask the user to confirm a change to global thinking effort, context, response speed, vision, or a provider's daily token budget. Each call changes one setting using the same validation as Settings.",
        writes = true,
        properties = mapOf(
            "setting" to str("Setting to change.", listOf("reasoning", "context", "service_tier", "vision", "daily_token_budget")),
            "role" to str("For reasoning.", listOf("main", "vision", "light")),
            "config_id" to str("For context, service_tier, or vision. Use a configured model ID."),
            "provider_id" to str("For daily_token_budget."),
            "effort" to str("For reasoning. Use a level returned by mika_model_runtime_settings, or default."),
            "window_tokens" to int("For context. Omit to keep the current setting, or use 0 for automatic.", 0),
            "trigger_tokens" to int("For context. Omit to keep the current setting, or use 0 for automatic.", 0),
            "read_timeout_seconds" to int("For context. Omit to keep the current setting, or use 0 for automatic.", 0, Int.MAX_VALUE / 1000),
            "service_tier" to str("For service_tier.", listOf("default", "priority", "ultrafast")),
            "sees_images" to bool("For vision. Whether the model can see images."),
            "daily_tokens" to int("For daily_token_budget. 0 removes the limit. Otherwise use ${TokenBudgetLimits.MIN}–${TokenBudgetLimits.MAX}.", 0, TokenBudgetLimits.MAX.toInt()),
        ),
        required = listOf("setting"),
    ),
)

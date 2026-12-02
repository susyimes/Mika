package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.objArray
import com.wangzan101.mika.core.tool.str

private val modelPage = mapOf(
    "offset" to int("Offset from the preceding page. Defaults to 0.", 0, 10_000),
    "limit" to int("Records per page. Defaults to 10.", 1, 20),
)

internal val mikaModelOperations = listOf(
    MikaProductOperation(
        name = "mika_model_catalog",
        description = "List configured providers, model choices, groups, roles and fallbacks, or this conversation's model choice. Open native provider and credential setup via mika_open_maintenance with section models and an optional target_id for a configured provider.",
        writes = false,
        properties = modelPage + mapOf(
            "view" to str("Catalog view. Defaults to models.", listOf("providers", "models", "groups", "roles", "conversation")),
            "provider_id" to str("Optional exact provider ID for the providers or models view."),
            "group_id" to str("Optional exact group ID for the groups view."),
            "member_offset" to int("Get the next page of members of an exact group; default 0.", 0, 10_000),
        ),
    ),
    MikaProductOperation(
        name = "mika_model_usage",
        description = "Read Mika's local model usage for up to 45 local dates. Returns daily totals and a page of provider totals, or model totals when filtered by provider or model.",
        writes = false,
        properties = modelPage + mapOf(
            "from" to str("First local date, YYYY-MM-DD. Give both dates or omit both for the last seven dates."),
            "to" to str("Last local date, inclusive, YYYY-MM-DD."),
            "provider_id" to str("Optional exact provider ID. Historical IDs from the usage report are valid."),
            "model" to str("Optional exact model name."),
        ),
    ),
    MikaProductOperation(
        name = "mika_select_conversation_model",
        description = "Ask the user to confirm the model or reasoning setting for the next run in this conversation. Use configured IDs from mika_model_catalog. Returns a confirmation request before making any change.",
        writes = true,
        properties = mapOf(
            "kind" to str("Choice kind. Omit to keep the model selection and change reasoning only.", listOf("model", "group", "global")),
            "id" to str("Model config ID or group ID from the catalog. Required for model or group."),
            "effort" to str("Optional reasoning level available for the selected model, or inherit. Omit to keep the saved level."),
        ),
    ),
    MikaProductOperation(
        name = "mika_select_model_role",
        description = "Ask the user to confirm changing a model role to a configured model or group, following the main model, or disabling the vision role. A different individual main model must pass the usual tool-call test.",
        writes = true,
        properties = mapOf(
            "role" to str("Role to change.", listOf("main", "vision", "light")),
            "kind" to str("Choice kind.", listOf("model", "group", "same_as_main", "off")),
            "id" to str("Model config ID or group ID from the catalog. Required for model or group."),
        ),
        required = listOf("role", "kind"),
    ),
    MikaProductOperation(
        name = "mika_manage_model_group",
        description = "Request confirmation to create, edit, or delete a model group. Edits and deletions require its current revision from mika_model_catalog. No changes occur until user approval.",
        writes = true,
        properties = mapOf(
            "action" to str("Group operation.", listOf("create", "edit", "delete")),
            "group_id" to str("Group ID for edit or delete."),
            "revision" to str("Current group revision for edit or delete."),
            "name" to str("Group name. Required for creating a group."),
            "strategy" to str("Model selection strategy.", listOf("failover", "weighted", "least-latency")),
            "sticky" to bool("Prefer keeping the same model per conversation."),
            "members" to objArray("Complete ordered list of members. Each object has config_id, optional enabled and optional integer weight from 1 to 100. Use existing model config IDs. Required on create. Omit on edit to keep members.", 100),
        ),
        required = listOf("action"),
    ),
    MikaProductOperation(
        name = "mika_manage_model_fallback",
        description = "Request confirmation to add, replace, remove, or reorder a role's backup models. Read the current ordered chain with mika_model_catalog view roles. Main fallback additions may run the native connectivity test after approval.",
        writes = true,
        properties = mapOf(
            "role" to str("Global role.", listOf("main", "vision", "light")),
            "action" to str("Fallback operation.", listOf("set", "remove", "move")),
            "slot" to int("Zero-based fallback position; source position when moving.", 0, 7),
            "to" to int("Zero-based destination for move.", 0, 7),
            "config_id" to str("Existing model config ID, required for set."),
        ),
        required = listOf("role", "action", "slot"),
    ),
) + mikaModelRuntimeOperations + mikaModelProviderOperations

package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.model.usage.TokenBudgetLimits
import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str

internal const val PROACTIVE_KNOWLEDGE_OPERATION = "mika_proactive_knowledge"

internal val mikaAttentionOperations = listOf(
    MikaProductOperation(
        "mika_discoveries",
        "List unread discoveries already surfaced by the Today Workbench, with IDs for handling them.",
        writes = false,
    ),
    MikaProductOperation(
        "mika_handle_discovery",
        "Mark an unread discovery as read or open its existing reminder-chat workflow. Opening requires self-operation permission and the app in the foreground.",
        writes = true,
        properties = mapOf(
            "action" to str("Operation on one unread discovery.", listOf("open", "mark_read")),
            "discovery_id" to str("ID from mika_discoveries or the Today Workbench tool."),
        ),
        required = listOf("action", "discovery_id"),
    ),
    MikaProductOperation(
        "mika_proactive_status",
        "Read notification listener authorization, proactive scope, learning settings, model-consent status, budget, and health counters without raw notification content.",
        writes = false,
    ),
    MikaProductOperation(
        "mika_configure_proactive",
        "Manage proactive reading and learning with the user's settings authorization. Changes that expand access, increase spend, or erase stored data are handed to the user in Settings.",
        writes = true,
        properties = mapOf(
            "action" to str("Proactive settings operation.", listOf(
                "set_enabled", "set_source", "set_learning_level", "set_budget", "set_digest", "set_sensitive",
                "retry", "request_listener_permission", "request_model_consent", "open_settings",
            )),
            "enabled" to bool("Required for set_enabled, set_digest or set_sensitive."),
            "package_name" to str("Android package, required for set_source."),
            "source_tier" to str("Required for set_source.", listOf("off", "low", "mid", "high")),
            "learning_level" to str("Required for set_learning_level.", listOf("conservative", "balanced", "aggressive")),
            "daily_token_budget" to int("Required for set_budget.", TokenBudgetLimits.MIN.toInt(), TokenBudgetLimits.MAX.toInt()),
        ),
        required = listOf("action"),
    ),
    MikaProductOperation(
        PROACTIVE_KNOWLEDGE_OPERATION,
        "List learned topics, contacts, or saved digest locations in the authorized task scope. Notification originals and withheld records are excluded. Use notices_read with days, weeks, or months for readable digest contents.",
        writes = false,
        properties = mapOf(
            "kind" to str("Record type.", listOf("topic", "contact", "day", "week", "month", "note")),
            "limit" to int("Maximum records, default 20.", 1, 50),
            "offset" to int("Record offset, default 0.", 0, 10_000),
        ),
        required = listOf("kind"),
    ),
    MikaProductOperation(
        "mika_manage_proactive_knowledge",
        "Request user confirmation to delete or merge topics, set or reset a learned contact's relationship, or generate, reorganize, or delete digests. Only the current day, week, or month can be generated or reorganized. Global clearing and permission restoration open the native Knowledge page for the user.",
        writes = true,
        properties = mapOf(
            "action" to str("Knowledge operation.", listOf(
                "delete_topic", "merge_topics", "set_contact_relation", "delete_contact", "generate_digest", "delete_digest",
                "open_knowledge", "clear_all", "clear_source", "allow_deleted_topics", "allow_deleted_contacts",
            )),
            "id" to str("Record ID from mika_proactive_knowledge for a topic, contact, or digest note."),
            "into_id" to str("Existing destination topic ID for merge_topics."),
            "relation" to str("Required for set_contact_relation.", listOf("family", "partner", "friend", "colleague", "classmate", "other", "unknown", "automatic")),
            "period" to str("Required for generate_digest or delete_digest.", listOf("day", "week", "month", "note")),
            "period_start" to str("ISO local date for a digest's start. Required to delete a day, week, or month."),
            "revision" to str("Current digest revision from mika_proactive_knowledge. Required for delete_digest."),
            "package_name" to str("Android source package for clear_source."),
        ),
        required = listOf("action"),
    ),
)

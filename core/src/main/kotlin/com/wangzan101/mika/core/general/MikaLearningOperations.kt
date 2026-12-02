package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str

internal val mikaLearningOperations = listOf(
    MikaProductOperation(
        "mika_learning_records",
        "Browse Mika's settings, saved memories, pending learning, installed skills and their revisions, or task memories. Pending items are candidates for human review.",
        false,
        mapOf(
            "section" to str("Which learning records to inspect.", listOf(
                "settings", "pending", "memories", "skills", "skill_revisions", "app_knowledge", "task_memory",
            )),
            "id" to str("Optional exact record ID or skill name. Required to list skill_revisions. Reading one record shows more detail."),
            "limit" to int("Number of records returned. Defaults to 10.", 1, 20),
            "offset" to int("Use the next_offset from the previous page.", 0, 10000),
        ),
        listOf("section"),
    ),
    MikaProductOperation(
        "mika_manage_learning",
        "Manage Mika's saved learning with user authorization. Read records and their revision first. Reviews, removal, rollback and edits may request approval. Clearing opens Memory & data for the user's two confirmation steps.",
        true,
        mapOf(
            "operation" to str("Learning action.", listOf(
                "set_memory_setting", "pin_memory", "undo_memory", "approve_memory", "reject_memory",
                "approve_skill", "reject_skill", "suspend_skill", "restore_skill", "restore_skill_revision",
                "edit_skill", "delete_skill", "approve_app_knowledge", "reject_app_knowledge", "delete_task_memory",
                "clear_learning",
            )),
            "id" to str("Exact record ID or skill name from mika_learning_records. Required for record changes."),
            "revision" to str("Current revision of the record being changed. Required for skill, memory review and App knowledge changes."),
            "revision_id" to str("Saved revision ID from the skill_revisions section, for restore_skill_revision."),
            "undo_token" to str("Existing token from a memory change receipt, required for undo_memory."),
            "text" to str("New Markdown for edit_skill."),
            "key" to str("Memory setting for set_memory_setting, as listed by mika_learning_records.", listOf(
                "use_memory", "auto_remember", "learn_skills", "remember_tasks", "infer_memories",
            )),
            "enabled" to bool("The new boolean value for set_memory_setting or the pinned state for pin_memory."),
        ),
        listOf("operation"),
    ),
) + mikaSkillMarketOperations

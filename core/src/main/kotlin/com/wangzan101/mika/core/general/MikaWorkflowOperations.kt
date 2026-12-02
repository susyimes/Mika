package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.obj
import com.wangzan101.mika.core.tool.objArray
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.tool.strArray

private val page = mapOf(
    "offset" to int("Record offset from next_offset.", 0, Int.MAX_VALUE),
    "limit" to int("Maximum records in one page.", 1, 20),
)

internal val mikaWorkflowOperations = listOf(
    MikaProductOperation(
        "mika_workflows",
        "List or read workflow templates and runs, inspect one step's attempts, or read one attempt's result.",
        writes = false,
        properties = page + mapOf(
            "op" to str("Workflow query.", listOf("list_templates", "read_template", "list_runs", "read_run", "read_attempt")),
            "id" to str("Exact template ID or workflow run ID, required for read operations."),
            "step_index" to int("Zero-based step index to inspect in read_run. Omit for a run overview.", 0, 7),
            "attempt_id" to str("Exact attempt ID for read_attempt."),
        ),
        required = listOf("op"),
    ),
    MikaProductOperation(
        "mika_manage_workflow",
        "Create, update, copy or delete a workflow template; start, pause, resume, retry, manually resolve or delete a run; retry saving completed results or put a finished result in the current composer. Settings write permission applies, and sensitive actions prompt for user confirmation.",
        writes = true,
        properties = mapOf(
            "op" to str("Workflow operation.", listOf(
                "create_template", "update_template", "copy_template", "delete_template", "start",
                "pause", "resume", "retry_step", "mark_done", "delete_run", "retry_save", "draft_result",
            )),
            "id" to str("Exact template or run ID from mika_workflows. Omit for creation and retry_save."),
            "expected_revision" to int("Template revision from mika_workflows. Required for update, copy, delete and start.", 1, Int.MAX_VALUE),
            "title" to str("Template title for create, update, or optional replacement title for copy."),
            "steps" to objArray("Complete ordered steps for create or update. Each has title, instruction, and optional id to retain an existing step.", 8),
            "input" to str("Optional workflow input for start."),
            "attempt_id" to str("Current pending attempt ID for retry_step or mark_done."),
            "result" to str("User's verified result for mark_done. Applies only after the in-app confirmation."),
        ),
        required = listOf("op"),
    ),
    MikaProductOperation(
        "mika_checklists",
        "List saved checklists, read a version, or list revision history.",
        writes = false,
        properties = page + mapOf(
            "op" to str("Checklist query.", listOf("list", "read", "history")),
            "id" to str("Exact checklist ID, required to read a checklist or its history."),
            "version" to int("Version to read. Omit for the latest.", 1, Int.MAX_VALUE),
            "include_source" to bool("Include the saved source message in read, when available."),
        ),
        required = listOf("op"),
    ),
    MikaProductOperation(
        "mika_manage_checklist",
        "Create, update or delete a saved checklist, or put the same reuse or revision prompt as the checklist screen in the current composer. Settings write permission applies. Deletion or replacing a user's draft needs in-app confirmation.",
        writes = true,
        properties = mapOf(
            "op" to str("Checklist operation.", listOf("create", "update", "delete", "draft_reuse", "draft_update")),
            "id" to str("Exact checklist ID from mika_checklists. Omit for create."),
            "expected_version" to int("Current version from mika_checklists. Required for update and delete.", 1, Int.MAX_VALUE),
            "title" to str("Checklist title for create or update."),
            "body" to str("Checklist text for create or update. Omit to use the exact plain text of the supplied source reply."),
            "source_run_id" to str("Optional exact run_id from mika_conversations read, identifying a saved Mika reply to attach as the checklist source."),
            "source_conversation_id" to str("Source conversation ID when using source_run_id. Defaults to the current conversation."),
            "notes" to str("New task details for draft_reuse or changes for draft_update."),
        ),
        required = listOf("op"),
    ),
    MikaProductOperation(
        "mika_recommended_tasks",
        "List or read saved recommended task templates, including editable placeholder names.",
        writes = false,
        properties = page + mapOf(
            "op" to str("Task template query.", listOf("list", "read")),
            "id" to str("Exact recommended task ID for read."),
        ),
        required = listOf("op"),
    ),
    MikaProductOperation(
        "mika_manage_recommended_task",
        "Create, edit, reorder or delete recommended task templates, fill one into the current composer, or request recovery of an unreadable list. Settings write permission applies. Deletion, recovery and replacing a user's draft need in-app confirmation.",
        writes = true,
        properties = mapOf(
            "op" to str("Task template operation.", listOf("create", "update", "reorder", "delete", "draft", "reset_unreadable")),
            "id" to str("Exact template ID for update, delete, or draft."),
            "expected_revision" to str("Revision from mika_recommended_tasks, required for update and delete."),
            "title" to str("Title for create or update."),
            "prompt" to str("Full task prompt for create or update."),
            "fill_in" to bool("Whether this template has user-fillable placeholders."),
            "ids" to strArray("Full list of task IDs in the desired order, required for reorder.", 50),
            "values" to obj("Values keyed by the exact placeholder names; used for draft when fill_in is enabled."),
        ),
        required = listOf("op"),
    ),
    MikaProductOperation(
        "mika_remembered_routes",
        "Inspect the count or metadata of remembered operation routes. Route replay remains guarded by the normal task runtime.",
        writes = false,
        properties = page + mapOf(
            "op" to str("Operation route query.", listOf("count", "list", "read")),
            "id" to str("Exact remembered route ID for read."),
        ),
        required = listOf("op"),
    ),
    MikaProductOperation(
        "mika_clear_remembered_routes",
        "Request user confirmation to clear the saved operation routes from Mika. Settings write permission applies.",
        writes = true,
    ),
)

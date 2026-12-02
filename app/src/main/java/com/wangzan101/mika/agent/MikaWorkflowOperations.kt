package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ChecklistRevision
import com.wangzan101.mika.chat.ChecklistSource
import com.wangzan101.mika.chat.SavedChecklist
import com.wangzan101.mika.chat.SavedChecklistStore
import com.wangzan101.mika.chat.ui.ChatCopy
import com.wangzan101.mika.chat.ui.ChatReduce
import com.wangzan101.mika.chat.ui.ExchangeStatus
import com.wangzan101.mika.core.learn.replay.Route
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.RecommendedTask
import com.wangzan101.mika.settings.RecommendedTaskStore
import com.wangzan101.mika.settings.TaskTemplate
import com.wangzan101.mika.task.ui.checklistDraftPrompt
import com.wangzan101.mika.ui.MarkdownModel
import com.wangzan101.mika.workflow.StepAttempt
import com.wangzan101.mika.workflow.WorkflowException
import com.wangzan101.mika.workflow.WorkflowPhase
import com.wangzan101.mika.workflow.WorkflowRun
import com.wangzan101.mika.workflow.WorkflowStep
import com.wangzan101.mika.workflow.WorkflowStore
import com.wangzan101.mika.workflow.WorkflowTemplate
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal suspend fun MikaApp.workflowOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        if (name in WORKFLOW_WRITES && !FeatureFlags.get(this@workflowOperation).selfConfig()) {
            return@withContext operationFailure("authorization_required") {
                put("message", "Enable permission for Mika to change its settings, or use the corresponding in-app control.")
            }
        }
        val input = OperationInput(args)
        try {
            when (name) {
                "mika_workflows" -> readWorkflows(input)
                "mika_manage_workflow" -> manageWorkflow(conversationId, input)
                "mika_checklists" -> readChecklists(input)
                "mika_manage_checklist" -> manageChecklist(conversationId, input)
                "mika_recommended_tasks" -> readRecommendations(input)
                "mika_manage_recommended_task" -> manageRecommendation(conversationId, input)
                "mika_remembered_routes" -> readRoutes(input)
                "mika_clear_remembered_routes" -> confirmClearRoutes()
                else -> operationFailure("unknown_operation")
            }
        } catch (e: InvalidOperationArgument) {
            operationFailure("invalid_arguments") { put("field", e.field) }
        } catch (e: WorkflowException) {
            operationFailure(e.problem.operationCode())
        }
    }

private fun MikaApp.readWorkflows(a: OperationInput): JsonObject {
    val runtime = workflows
    runtime.store.load()
    val data = runtime.store.data.value
    return when (a.op) {
        "list_templates" -> page("templates", data.templates, a) { templateRecord(it) }
        "list_runs" -> page("runs", data.runs, a) { runRecord(it) }
        "read_template" -> {
            val id = a.id()
            val template = data.templates.find { it.id == id } ?: return operationFailure("not_found")
            operationOk("read") { put("template", templateRecord(template, steps = true)) }
        }
        "read_run" -> {
            val id = a.id()
            val run = data.runs.find { it.id == id } ?: return operationFailure("not_found")
            val step = a.integer("step_index", 0, WorkflowStore.MAX_STEPS - 1)
            val attempts = step?.let { run.attempts.getOrNull(it) ?: return operationFailure("not_found") }
            operationOk("read") {
                put("run", runRecord(run, includeResult = true))
                put("result_save_failed", runtime.saveError.value)
                put("template", templateRecord(run.template, steps = true))
                put("input", Untrusted.wrap(run.input))
                if (step == null) {
                    putJsonArray("steps") {
                        for ((index, list) in run.attempts.withIndex()) addJsonObject {
                            put("step_index", index)
                            put("attempt_count", list.size)
                            list.lastOrNull()?.let { put("latest_attempt", attemptRecord(it)) }
                        }
                    }
                } else {
                    put("step_index", step)
                    putPage("attempts", checkNotNull(attempts), a) { attemptRecord(it) }
                }
            }
        }
        "read_attempt" -> {
            val id = a.id()
            val run = data.runs.find { it.id == id } ?: return operationFailure("not_found")
            val attemptId = a.id("attempt_id")
            val attempt = run.attempts.asSequence().flatten().firstOrNull { it.id == attemptId }
                ?: return operationFailure("not_found")
            operationOk("read") { put("attempt", attemptRecord(attempt, includeResult = true)) }
        }
        else -> operationFailure("unsupported")
    }
}

private suspend fun MikaApp.manageWorkflow(conversationId: String, a: OperationInput): JsonObject {
    val runtime = workflows
    val store = runtime.store
    store.load()
    return when (a.op) {
        "create_template", "update_template" -> {
            val id = if (a.op == "create_template") newOperationId() else a.id()
            val expected = if (a.op == "create_template") 0 else a.requiredInteger("expected_revision")
            val saved = store.saveTemplate(id, expected, a.requiredText("title", 100), a.steps())
            operationOk("saved", changed = true) { put("template", templateRecord(saved, steps = true)) }
        }
        "copy_template", "delete_template", "start" -> {
            val id = a.id()
            val expected = a.requiredInteger("expected_revision")
            val template = store.data.value.templates.find { it.id == id } ?: return operationFailure("not_found")
            if (template.revision != expected) return operationFailure("revision_conflict")
            when (a.op) {
                "copy_template" -> {
                    val title = a.text("title", 100) ?: template.title
                    val saved = store.saveTemplate(newOperationId(), 0, title, template.steps)
                    operationOk("saved", changed = true) { put("template", templateRecord(saved, steps = true)) }
                }
                "delete_template" -> confirmWorkflow(tr(R.string.workflow_delete_template), template.title) {
                    store.deleteTemplate(id, expected)
                    operationOk("deleted", changed = true) { put("id", id) }
                }
                else -> {
                    val input = a.text("input", WorkflowStore.MAX_INPUT).orEmpty()
                    confirmWorkflow(tr(R.string.workflow_start), templateDescription(template, input)) {
                        val runId = runtime.start(template, input)
                        queuedRun(store, runId)
                    }
                }
            }
        }
        "pause" -> {
            val id = a.id()
            synchronized(store) {
                val before = store.data.value.runs.find { it.id == id } ?: return operationFailure("not_found")
                store.pause(id)
                val after = store.data.value.runs.first { it.id == id }
                operationOk(after.phase.name.lowercase(), changed = before.phase != after.phase) {
                    put("run", runRecord(after))
                }
            }
        }
        "resume", "retry_step", "mark_done", "delete_run", "draft_result" -> {
            val id = a.id()
            val run = store.data.value.runs.find { it.id == id } ?: return operationFailure("not_found")
            when (a.op) {
                "resume" -> {
                    if (run.phase != WorkflowPhase.Paused) return operationFailure("invalid_state")
                    confirmWorkflow(tr(R.string.workflow_continue), templateDescription(run.template, run.input, run.completed)) {
                        runtime.resume(id, expected = run)
                        queuedRun(store, id)
                    }
                }
                "retry_step", "mark_done" -> {
                    val attempt = a.id("attempt_id")
                    if (run.phase != WorkflowPhase.Review || run.current?.id != attempt) return operationFailure("changed")
                    val result = if (a.op == "mark_done") a.requiredText("result", WorkflowStore.MAX_RESULT) else null
                    val title = tr(if (result == null) R.string.workflow_retry_step else R.string.workflow_mark_done)
                    val details = if (result == null) templateDescription(run.template, run.input, run.completed)
                        else "${run.template.title}\n\n${tr(R.string.workflow_result_label)}\n$result"
                    confirmWorkflow(title, details) {
                        runtime.resolve(id, attempt, result)
                        queuedRun(store, id)
                    }
                }
                "delete_run" -> {
                    if (run.phase == WorkflowPhase.Active || run.phase == WorkflowPhase.Pausing) return operationFailure("busy")
                    confirmWorkflow(tr(R.string.workflow_delete_record), run.template.title) {
                        synchronized(store) {
                            if (store.data.value.runs.find { it.id == id } != run) return@synchronized operationFailure("changed")
                            store.deleteRun(id)
                            operationOk("deleted", changed = true) { put("id", id) }
                        }
                    }
                }
                else -> {
                    if (run.phase != WorkflowPhase.Completed) return operationFailure("not_completed")
                    putWorkflowDraft(conversationId, run.result)
                }
            }
        }
        "retry_save" -> {
            if (!runtime.saveError.value) return operationOk("nothing_to_retry")
            confirmWorkflow(tr(R.string.retry), tr(R.string.workflow_result_save_failed)) {
                if (!runtime.saveError.value) return@confirmWorkflow operationOk("nothing_to_retry")
                runtime.retrySave()
                if (runtime.saveError.value) operationFailure("save_failed") else operationOk("retry_applied", changed = true)
            }
        }
        else -> operationFailure("unsupported")
    }
}

private fun queuedRun(store: WorkflowStore, id: String): JsonObject {
    val run = store.data.value.runs.find { it.id == id } ?: return operationFailure("not_found")
    val status = if (run.phase == WorkflowPhase.Active) "queued" else run.phase.name.lowercase()
    return operationOk(status, changed = true) { put("run", runRecord(run, includeResult = true)) }
}

private fun MikaApp.readChecklists(a: OperationInput): JsonObject {
    val store = savedChecklists
    if (!store.load()) return operationFailure("read_failed")
    val items = store.items.value
    if (a.op == "list") return page("checklists", items, a) { checklistRecord(it) }
    val id = a.id()
    val item = items.find { it.id == id } ?: return operationFailure("not_found")
    return when (a.op) {
        "history" -> operationOk("read") {
            put("checklist", checklistRecord(item))
            putPage("revisions", item.revisions, a) { revisionRecord(it) }
        }
        "read" -> {
            val version = a.integer("version", 1, Int.MAX_VALUE)
            val revision = if (version == null) item.current
                else item.revisions.find { it.version == version } ?: return operationFailure("not_found")
            operationOk("read") {
                put("checklist", checklistRecord(item))
                put("revision", revisionRecord(revision, includeContent = true, includeSource = a.boolean("include_source") == true))
            }
        }
        else -> operationFailure("unsupported")
    }
}

private suspend fun MikaApp.manageChecklist(conversationId: String, a: OperationInput): JsonObject {
    val store = savedChecklists
    if (!store.load()) return operationFailure("read_failed")
    return when (a.op) {
        "create", "update" -> {
            val id = if (a.op == "create") newOperationId() else a.id()
            val expected = if (a.op == "create") 0 else a.requiredInteger("expected_version")
            val title = a.requiredText("title", SavedChecklistStore.TITLE_MAX)
            val sourceRun = a.text("source_run_id", 160)
            val sourceChat = a.text("source_conversation_id", 128)
            if (sourceChat != null && sourceRun == null) throw InvalidOperationArgument("source_run_id")
            val source = sourceRun?.let { checklistReply(sourceChat ?: conversationId, it) ?: return operationFailure("reply_not_found") }
            val body = a.text("body", SavedChecklistStore.CONTENT_MAX) ?: source?.text ?: throw InvalidOperationArgument("body")
            synchronized(store) {
                val old = store.items.value.find { it.id == id }
                val error = store.save(id, expected, title, body, source ?: old?.current?.source)
                if (error != null) return operationFailure(error.operationCode())
                val saved = store.items.value.first { it.id == id }
                operationOk("saved", changed = saved.current.version != expected) { put("checklist", checklistRecord(saved)) }
            }
        }
        "delete" -> {
            val id = a.id()
            val expected = a.requiredInteger("expected_version")
            val saved = store.items.value.find { it.id == id } ?: return operationFailure("not_found")
            if (saved.current.version != expected) return operationFailure("revision_conflict")
            confirmWorkflow(tr(R.string.checklist_delete_question), saved.current.title) {
                val error = store.delete(id, expected)
                if (error != null) operationFailure(error.operationCode())
                else operationOk("deleted", changed = true) { put("id", id) }
            }
        }
        "draft_reuse", "draft_update" -> {
            val id = a.id()
            val saved = store.items.value.find { it.id == id } ?: return operationFailure("not_found")
            val notes = a.requiredText("notes", 4000)
            putWorkflowDraft(conversationId, checklistDraftPrompt(saved.current, notes, a.op == "draft_update"))
        }
        else -> operationFailure("unsupported")
    }
}

private fun MikaApp.checklistReply(conversationId: String, runId: String): ChecklistSource? {
    if (!CHECKLIST_CHAT_ID.matches(conversationId)) return null
    val store = conversations
    return synchronized(store) {
        if (conversationId in chat.deleted.value || !store.agentCanAccess(conversationId)) return@synchronized null
        val matches = store.turns(conversationId).withIndex().filter { (_, turn) -> turn.runId == runId }
        val (index, turn) = matches.singleOrNull() ?: return@synchronized null
        val exchange = ChatReduce.fromTurn(turn)
        val reply = exchange.deskReply ?: when (val status = exchange.status) {
            is ExchangeStatus.Done -> status.answer
            is ExchangeStatus.Cancelled -> status.summary
            else -> null
        }
        val text = reply?.let(MarkdownModel::toPlainText)?.takeIf { it.isNotBlank() } ?: return@synchronized null
        ChecklistSource(conversationId, "r$index", text)
    }
}

private fun MikaApp.openRecommendations(): RecommendedTaskStore {
    val store = recommendedTasks
    store.ensureLoaded(retired = { ChatCopy.retiredRecommendationSeeds(this) }, seed = ChatCopy::recommendationSeeds)
    return store
}

private fun MikaApp.readRecommendations(a: OperationInput): JsonObject {
    val store = openRecommendations()
    if (store.unreadable.value) return operationFailure("read_failed")
    val items = store.tasks.value
    return when (a.op) {
        "list" -> page("tasks", items, a) { recommendationRecord(it) }
        "read" -> {
            val id = a.id()
            val item = items.find { it.id == id } ?: return operationFailure("not_found")
            operationOk("read") { put("task", recommendationRecord(item, includePrompt = true)) }
        }
        else -> operationFailure("unsupported")
    }
}

private suspend fun MikaApp.manageRecommendation(conversationId: String, a: OperationInput): JsonObject {
    val store = openRecommendations()
    if (a.op == "reset_unreadable") {
        if (!store.unreadable.value) return operationOk("nothing_to_reset")
        return confirmWorkflow(tr(R.string.recommendations_reset), tr(R.string.recommendations_reset_body)) {
            synchronized(store) {
                if (!store.unreadable.value) return@synchronized operationOk("nothing_to_reset")
                val error = store.discardUnreadable()
                if (error != null) operationFailure(error.operationCode())
                else operationOk("reset", changed = true)
            }
        }
    }
    if (store.unreadable.value) return operationFailure("read_failed")
    return when (a.op) {
        "create" -> {
            val title = a.requiredText("title", RecommendedTaskStore.TITLE_MAX * 2)
            val prompt = a.requiredText("prompt", RecommendedTaskStore.PROMPT_MAX * 2)
            synchronized(store) {
                val error = store.add(title, prompt, a.boolean("fill_in") ?: false)
                if (error != null) return operationFailure(error.operationCode())
                operationOk("saved", changed = true) { put("task", recommendationRecord(store.tasks.value.last(), includePrompt = true)) }
            }
        }
        "update" -> {
            val id = a.id()
            val expected = a.requiredText("expected_revision", 64)
            val title = a.requiredText("title", RecommendedTaskStore.TITLE_MAX * 2)
            val prompt = a.requiredText("prompt", RecommendedTaskStore.PROMPT_MAX * 2)
            synchronized(store) {
                val old = store.tasks.value.find { it.id == id } ?: return operationFailure("not_found")
                if (recommendationRevision(old) != expected) return operationFailure("revision_conflict")
                val error = store.update(id, title, prompt, a.boolean("fill_in"))
                if (error != null) return operationFailure(error.operationCode())
                val saved = store.tasks.value.first { it.id == id }
                operationOk("saved", changed = old != saved) { put("task", recommendationRecord(saved, includePrompt = true)) }
            }
        }
        "reorder" -> synchronized(store) {
            val before = store.tasks.value.map { it.id }
            val order = a.ids()
            if (order.size != before.size || order.toSet() != before.toSet()) return operationFailure("revision_conflict")
            val error = store.reorder(order)
            if (error != null) operationFailure(error.operationCode())
            else operationOk("saved", changed = before != order) { put("count", order.size) }
        }
        "delete" -> {
            val id = a.id()
            val expected = a.requiredText("expected_revision", 64)
            val saved = store.tasks.value.find { it.id == id } ?: return operationFailure("not_found")
            if (recommendationRevision(saved) != expected) return operationFailure("revision_conflict")
            confirmWorkflow(tr(R.string.recommendations_delete_title), "${saved.title}\n\n${tr(R.string.recommendations_delete_body)}") {
                synchronized(store) {
                    val current = store.tasks.value.find { it.id == id } ?: return@synchronized operationFailure("not_found")
                    if (recommendationRevision(current) != expected) return@synchronized operationFailure("revision_conflict")
                    val error = store.delete(id)
                    if (error != null) operationFailure(error.operationCode())
                    else operationOk("deleted", changed = true) { put("id", id) }
                }
            }
        }
        "draft" -> {
            val id = a.id()
            val item = store.tasks.value.find { it.id == id } ?: return operationFailure("not_found")
            val text = if (!item.fillIn) item.prompt else {
                val fields = TaskTemplate.fields(item.prompt)
                val values = a.templateValues(fields)
                TaskTemplate.render(item.prompt, values) ?: return operationFailure("missing_fields") {
                    putJsonArray("fields") { fields.forEach { add(it) } }
                }
            }
            putWorkflowDraft(conversationId, text)
        }
        else -> operationFailure("unsupported")
    }
}

private fun MikaApp.readRoutes(a: OperationInput): JsonObject {
    if (a.op == "count") return operationOk("read") { put("count", routes.count()) }
    val all = routes.all().sortedByDescending { it.lastUsedMs }
    return when (a.op) {
        "list" -> page("routes", all, a) { routeRecord(it) }
        "read" -> {
            val id = a.id()
            val route = all.find { it.id == id } ?: return operationFailure("not_found")
            operationOk("read") { put("route", routeRecord(route, includeTools = true)) }
        }
        else -> operationFailure("unsupported")
    }
}

private fun MikaApp.confirmClearRoutes(): JsonObject {
    val original = routes.all()
    if (original.isEmpty()) return operationOk("already_empty")
    return confirmWorkflow(tr(R.string.routes_clear_title), tr(R.string.routes_clear_body)) {
        val status = routes.clearIfUnchanged(original)
        when (status) {
            null -> operationFailure("changed")
            false -> operationFailure("clear_failed")
            true -> operationOk("cleared", changed = true) { put("cleared_count", original.size) }
        }
    }
}

/** A pending receipt represents a user decision, never an executed operation. */
private fun MikaApp.confirmWorkflow(title: String, detail: String, action: () -> JsonObject): JsonObject =
    confirmProductOperation(title, detail) {
        withContext(Dispatchers.IO) {
            if (!FeatureFlags.get(this@confirmWorkflow).selfConfig()) return@withContext operationFailure("authorization_required")
            try {
                action()
            } catch (e: WorkflowException) {
                operationFailure(e.problem.operationCode())
            }
        }
    }

private suspend fun MikaApp.putWorkflowDraft(conversationId: String, text: String): JsonObject =
    withContext(Dispatchers.Main.immediate) {
        if (chat.ui.value.conversationId != conversationId) return@withContext operationFailure("conversation_not_open")
        if (text.isBlank() || text.length > 24_000) return@withContext operationFailure("draft_too_large")
        val before = chat.ui.value.input
        if (before == text) return@withContext operationOk("drafted")
        if (before.isEmpty()) {
            chat.input(text)
            return@withContext operationOk("drafted", changed = true)
        }
        confirmProductOperation(tr(R.string.chat_example_replace_title), tr(R.string.share_draft_replace_body) + "\n\n" + text) {
            withContext(Dispatchers.Main.immediate) {
                if (!FeatureFlags.get(this@putWorkflowDraft).selfConfig()) return@withContext operationFailure("authorization_required")
                val current = chat.ui.value
                if (current.conversationId != conversationId || current.input != before) return@withContext operationFailure("draft_changed")
                chat.input(text)
                operationOk("drafted", changed = true)
            }
        }
    }

private fun templateDescription(template: WorkflowTemplate, input: String, firstStep: Int = 0) =
    buildString {
        appendLine(template.title)
        if (input.isNotBlank()) {
            appendLine(tr(R.string.workflow_run_input))
            appendLine(input)
        }
        for ((index, step) in template.steps.withIndex()) {
            if (index < firstStep) continue
            appendLine()
            appendLine("${index + 1}. ${step.title}")
            appendLine(step.instruction)
        }
    }.trimEnd()

private fun templateRecord(template: WorkflowTemplate, steps: Boolean = false) = buildJsonObject {
    put("id", template.id)
    put("revision", template.revision)
    put("title", Untrusted.wrapWithin(template.title, 140))
    put("step_count", template.steps.size)
    if (steps) putJsonArray("steps") {
        template.steps.forEach { step ->
            addJsonObject {
                put("id", step.id)
                put("title", Untrusted.wrapWithin(step.title, 140))
                put("instruction", Untrusted.wrapWithin(step.instruction, 2200))
            }
        }
    }
}

private fun runRecord(run: WorkflowRun, includeResult: Boolean = false) = buildJsonObject {
    put("id", run.id)
    put("template_id", run.template.id)
    put("template_revision", run.template.revision)
    put("title", Untrusted.wrapWithin(run.template.title, 140))
    put("phase", run.phase.name.lowercase())
    put("created_at_ms", run.createdAt)
    put("completed", run.completed)
    put("step_count", run.template.steps.size)
    run.current?.let { put("current_attempt", attemptRecord(it)) }
    if (includeResult && run.phase == WorkflowPhase.Completed) put("result", Untrusted.wrap(run.result))
}

private fun attemptRecord(attempt: StepAttempt, includeResult: Boolean = false) = buildJsonObject {
    put("id", attempt.id)
    put("conversation_id", attempt.conversationId)
    put("conversation_url", MikaResourceLink.Chat(attempt.conversationId).url())
    put("phase", attempt.phase.name.lowercase())
    put("manual", attempt.manual)
    if (attempt.problem.isNotBlank()) put("problem", Untrusted.wrapWithin(attempt.problem, 150))
    put("has_result", attempt.result.isNotBlank())
    if (includeResult) put("result", Untrusted.wrap(attempt.result))
}

private fun checklistRecord(item: SavedChecklist) = buildJsonObject {
    put("id", item.id)
    put("version", item.current.version)
    put("title", Untrusted.wrapWithin(item.current.title, 140))
    put("saved_at_ms", item.current.savedAt)
    put("revision_count", item.revisions.size)
}

private fun revisionRecord(revision: ChecklistRevision, includeContent: Boolean = false, includeSource: Boolean = false) = buildJsonObject {
    put("version", revision.version)
    put("title", Untrusted.wrapWithin(revision.title, 140))
    put("saved_at_ms", revision.savedAt)
    if (includeContent) {
        put("body", Untrusted.wrap(revision.body))
        revision.source?.let {
            put("source_conversation_id", it.conversationId)
            put("source_message_key", it.messageKey)
            if (includeSource) put("source_text", Untrusted.wrap(it.text))
        }
    }
}

private fun recommendationRecord(item: RecommendedTask, includePrompt: Boolean = false) = buildJsonObject {
    put("id", item.id)
    put("revision", recommendationRevision(item))
    put("title", Untrusted.wrapWithin(item.title, 560))
    put("fill_in", item.fillIn)
    if (includePrompt) {
        put("prompt", Untrusted.wrap(item.prompt))
        if (item.fillIn) putJsonArray("fields") { TaskTemplate.fields(item.prompt).forEach { add(it) } }
    }
}

private fun recommendationRevision(item: RecommendedTask): String {
    val encoded = buildJsonObject { put("title", item.title); put("prompt", item.prompt); put("fill_in", item.fillIn) }.toString()
    return MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

private fun routeRecord(route: Route, includeTools: Boolean = false) = buildJsonObject {
    put("id", route.id)
    put("template", Untrusted.wrapWithin(route.template, 260))
    put("slots", route.slots)
    put("step_count", route.steps.size)
    put("disabled", route.disabled)
    put("successes", route.successes)
    put("last_used_ms", route.lastUsedMs)
    putJsonArray("packages") { route.packages.take(16).forEach { add(it) } }
    if (includeTools) {
        put("consecutive_misses", route.consecutiveMisses)
        put("miss_step", route.missStep)
        putJsonArray("tools") { route.steps.forEach { add(it.tool) } }
    }
}

private fun <T> page(name: String, all: List<T>, input: OperationInput, encode: (T) -> JsonObject): JsonObject =
    operationOk("read") { putPage(name, all, input, encode) }

private fun <T> JsonObjectBuilder.putPage(name: String, all: List<T>, input: OperationInput, encode: (T) -> JsonObject) {
    val offset = input.integer("offset", 0, Int.MAX_VALUE) ?: 0
    val limit = input.integer("limit", 1, 20) ?: 8
    val page = all.drop(offset).take(limit)
    put("total", all.size)
    put("next_offset", (offset + page.size).takeIf { it < all.size })
    putJsonArray(name) { page.forEach { add(encode(it)) } }
}

private fun operationOk(status: String, changed: Boolean = false, fields: JsonObjectBuilder.() -> Unit = {}) =
    buildJsonObject { put("ok", true); put("status", status); put("changed", changed); fields() }

private fun operationFailure(error: String, fields: JsonObjectBuilder.() -> Unit = {}) =
    buildJsonObject { put("ok", false); put("status", error); put("error", error); fields() }

private class InvalidOperationArgument(val field: String) : Exception()

private class OperationInput(private val args: JsonObject) {
    val op get() = requiredText("op", 40)

    fun text(key: String, max: Int): String? {
        val raw = args[key]?.takeUnless { it is JsonNull } ?: return null
        val value = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw InvalidOperationArgument(key)
        if (value.length > max) throw InvalidOperationArgument(key)
        return value
    }

    fun requiredText(key: String, max: Int): String =
        text(key, max)?.takeIf { it.isNotBlank() } ?: throw InvalidOperationArgument(key)

    fun id(key: String = "id"): String = requiredText(key, 128)

    fun integer(key: String, min: Int, max: Int): Int? {
        val raw = args[key]?.takeUnless { it is JsonNull } ?: return null
        return (raw as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in min..max }
            ?: throw InvalidOperationArgument(key)
    }

    fun requiredInteger(key: String): Int = integer(key, 1, Int.MAX_VALUE) ?: throw InvalidOperationArgument(key)

    fun boolean(key: String): Boolean? {
        val raw = args[key]?.takeUnless { it is JsonNull } ?: return null
        return (raw as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: throw InvalidOperationArgument(key)
    }

    fun steps(): List<WorkflowStep> {
        val entries = args["steps"] as? JsonArray ?: throw InvalidOperationArgument("steps")
        if (entries.size !in 2..WorkflowStore.MAX_STEPS) throw InvalidOperationArgument("steps")
        return entries.map { raw ->
            val step = (raw as? JsonObject)?.takeIf { it.keys.all(STEP_FIELDS::contains) }
                ?: throw InvalidOperationArgument("steps")
            val input = OperationInput(step)
            val id = if ("id" in step) input.id() else newOperationId()
            WorkflowStep(id, input.requiredText("title", 100), input.requiredText("instruction", 2000))
        }
    }

    fun ids(): List<String> {
        val ids = args["ids"] as? JsonArray ?: throw InvalidOperationArgument("ids")
        if (ids.size > RecommendedTaskStore.MAX_TASKS) throw InvalidOperationArgument("ids")
        return ids.map { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 128 }
                ?: throw InvalidOperationArgument("ids")
        }
    }

    fun templateValues(fields: List<String>): Map<String, String> {
        val raw = args["values"]?.takeUnless { it is JsonNull } ?: return emptyMap()
        val values = raw as? JsonObject ?: throw InvalidOperationArgument("values")
        if (values.keys.any { it !in fields }) throw InvalidOperationArgument("values")
        val input = OperationInput(values)
        return values.keys.associateWith { input.requiredText(it, 4000) }
    }
}

private val STEP_FIELDS = setOf("id", "title", "instruction")
private val CHECKLIST_CHAT_ID = Regex("[A-Za-z0-9_-]{1,128}")
private val WORKFLOW_WRITES = setOf("mika_manage_workflow", "mika_manage_checklist", "mika_manage_recommended_task", "mika_clear_remembered_routes")
private val CODE_BOUNDARY = Regex("(?<=[a-z])(?=[A-Z])")
private fun Enum<*>.operationCode(): String = name.replace(CODE_BOUNDARY, "_").lowercase()
private fun newOperationId(): String = UUID.randomUUID().toString()

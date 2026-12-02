package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.general.executeProductPlanChange
import com.wangzan101.mika.core.run.Attendance
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.trigger.PlanValidationException
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.core.trigger.TriggerWindowState
import com.wangzan101.mika.core.trigger.editedTrigger
import com.wangzan101.mika.core.trigger.toCopyPlanDraft
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.takeover.Takeover
import com.wangzan101.mika.task.LocalScheduleAdmin
import com.wangzan101.mika.task.QueuedFollowUp
import com.wangzan101.mika.task.TaskRun
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.task.TriggerRuntime
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal suspend fun MikaApp.taskOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        when (name) {
            "mika_plan_history" -> planHistory(args)
            "mika_manage_plan" -> managePlan(conversationId, args)
            "mika_run_details" -> readProductRunDetails(args)
            "mika_task_report", "mika_run_replay" -> productRunHandoff(name, args)
            "mika_local_tasks" -> localTasks(conversationId, args)
            "mika_manage_task" -> manageTask(conversationId, args)
            else -> taskFailure("unknown_operation")
        }
    }

private fun MikaApp.planHistory(args: JsonObject): JsonObject {
    val id = args.taskText("plan_id") ?: return taskFailure("missing_plan_id")
    val page = args.taskPage() ?: return taskFailure("invalid_pagination")
    val snapshot = TriggerRuntime.snapshot(this)
    val plan = snapshot.triggers.firstOrNull { it.id == id } ?: return taskFailure("plan_not_found")
    val windows = snapshot.recentWindows(id, page.offset + page.limit + 1).drop(page.offset)
    return buildJsonObject {
        put("ok", true)
        put("plan_id", id)
        put("conversation_id", plan.threadId)
        put("enabled", plan.enabled)
        put("next_at_ms", plan.nextAtMs)
        put("url", MikaResourceLink.Plan(id).url())
        put("windows", buildJsonArray {
            for (window in windows.take(page.limit)) add(buildJsonObject {
                put("key", window.key)
                put("due_at_ms", window.dueAtMs)
                put("claimed_at_ms", window.claimedAtMs)
                put("missed_intervals", window.missedIntervals)
                put("state", if (window.state == TriggerWindowState.ActionDispatched) "action_dispatched" else window.state.name.lowercase(Locale.ROOT))
                window.reason?.let { put("reason", taskData(it, 300)) }
            })
        })
        if (windows.size > page.limit) put("next_offset", page.offset + page.limit)
    }
}

private fun MikaApp.managePlan(conversationId: String, args: JsonObject): JsonObject {
    val operation = args.taskText("op") ?: return taskFailure("invalid_op")
    val title = when (operation) {
        "create" -> "创建计划"
        "edit" -> "修改计划"
        "clone" -> "复制计划"
        "pause" -> "暂停计划"
        "resume" -> "恢复计划"
        "delete" -> "删除计划"
        "run_now" -> "立即运行计划"
        "reschedule" -> "调整计划时间"
        else -> return taskFailure("invalid_op")
    }
    if (operation == "run_now" && MikaPause.get(this).paused()) return taskFailure("mika_paused")
    val id = args.taskText("triggerId")
    val plan = if (operation == "create") {
        if (args.taskText("goal").isNullOrBlank()) return taskFailure("missing_goal")
        null
    } else {
        if (id == null) return taskFailure("missing_trigger_id")
        TriggerRuntime.snapshot(this).triggers.firstOrNull { it.id == id } ?: return taskFailure("plan_not_found")
    }
    if (operation == "clone" || operation == "pause") {
        return applyPlanChange(conversationId, operation, args, plan)
    }
    val changes = args.filterKeys { it != "op" && it != "triggerId" && it != "reason" }
    val detail = buildString {
        plan?.let { appendLine(Redactor.text(it.reminderText ?: it.goal).take(320)) }
        for ((field, value) in changes) {
            appendLine(field + "  " + Redactor.text(value.toString()).take(520))
        }
    }.trim()
    return confirmProductOperation(title, detail) {
        withContext(Dispatchers.IO) { applyPlanChange(conversationId, operation, args, plan) }
    }
}

private fun MikaApp.applyPlanChange(
    conversationId: String, operation: String, args: JsonObject, expected: TriggerDefinition?,
): JsonObject = synchronized(TriggerRuntime) {
    if (operation == "run_now" && MikaPause.get(this).paused()) return@synchronized taskFailure("mika_paused")
    if (expected != null && TriggerRuntime.snapshot(this).triggers.firstOrNull { it.id == expected.id } != expected) {
        return@synchronized taskFailure("plan_changed")
    }
    if (operation == "clone" && expected != null) return@synchronized clonePlan(expected)
    if (expected != null && (operation == "pause" && !expected.enabled || operation == "resume" && expected.enabled)) {
        return@synchronized buildJsonObject {
            put("ok", true)
            put("changed", false)
            put("status", "unchanged")
            put("plan_id", expected.id)
            put("url", MikaResourceLink.Plan(expected.id).url())
        }
    }
    val result = try {
        executeProductPlanChange(args, conversationId, LocalScheduleAdmin(this)) { TriggerRuntime.schedule(this, it) }
    } catch (_: IllegalStateException) {
        return@synchronized taskFailure(if (operation == "run_now") "plan_not_dispatched" else "plan_change_failed")
    }
    if (result["ok"] != JsonPrimitive(true)) return@synchronized result
    val id = expected?.id ?: result.taskText("triggerId") ?: return@synchronized result
    buildJsonObject {
        result.forEach { (key, value) -> put(key, value) }
        put("plan_id", id)
        if (operation != "delete") put("url", MikaResourceLink.Plan(id).url())
    }
}

private fun MikaApp.clonePlan(original: TriggerDefinition): JsonObject {
    if (original.miniappId != null) return taskFailure("managed_by_miniapp")
    val now = System.currentTimeMillis()
    val id = UUID.randomUUID().toString()
    val cloned = try {
        val draft = original.toCopyPlanDraft(now).copy(preauthorizedCallNumber = "")
        editedTrigger(draft, null, id, original.threadId, now)
    } catch (e: PlanValidationException) {
        return buildJsonObject { put("ok", false); put("error", "invalid_plan"); put("detail", e.reason.name) }
    }
    val alarm = TriggerRuntime.schedule(this, cloned)
    return buildJsonObject {
        put("ok", true)
        put("changed", true)
        put("status", "applied")
        put("plan_id", id)
        put("conversation_id", cloned.threadId)
        put("enabled", cloned.enabled)
        put("next_at_ms", cloned.nextAtMs)
        put("exact_alarm", alarm.onTime)
        put("user_notified", alarm.userNotified)
        put("url", MikaResourceLink.Plan(id).url())
    }
}

private fun MikaApp.localTasks(currentConversation: String, args: JsonObject): JsonObject {
    val conversation = args.taskText("conversation_id") ?: currentConversation
    if (!canAccessTaskChat(conversation, currentConversation)) return taskFailure("conversation_not_found")
    val page = args.taskPage() ?: return taskFailure("invalid_pagination")
    val runs = taskState.runs.value.filter { it.conversationId == conversation && it.provenance.isLocalTask() }
    val pending = followUpQueue.pendingFor(conversation).filter { it.isLocalTask() }.drop(page.offset)
    return buildJsonObject {
        put("ok", true)
        put("conversation_id", conversation)
        put("tasks", JsonArray(runs.map(TaskRun::asTaskRecord)))
        put("pending", JsonArray(pending.take(page.limit).map(QueuedFollowUp::asTaskRecord)))
        if (pending.size > page.limit) put("next_offset", page.offset + page.limit)
    }
}

private fun MikaApp.manageTask(currentConversation: String, args: JsonObject): JsonObject {
    val conversation = args.taskText("conversation_id") ?: currentConversation
    if (!canAccessTaskChat(conversation, currentConversation)) return taskFailure("conversation_not_found")
    val operation = args.taskText("op") ?: return taskFailure("invalid_op")
    if (operation == "cancel_queued" || operation == "start_next") {
        return managePendingTask(conversation, operation, args.taskText("message_id"))
    }
    val title = when (operation) {
        "cancel" -> "停止任务"
        "resume" -> "继续任务"
        "take_over" -> "接管任务"
        "hand_back" -> "交还任务"
        "skip" -> "跳过等待步骤"
        "finished_myself" -> "核查已经手动处理的任务"
        "put_aside" -> "搁置任务等待步骤"
        else -> return taskFailure("invalid_op")
    }
    val id = args.taskText("task_id") ?: return taskFailure("missing_task_id")
    val run = taskState.runs.value.firstOrNull {
        it.key == id && it.conversationId == conversation && it.provenance.isLocalTask()
    } ?: return taskFailure("task_not_found")
    val state = run.state.value
    val waitKey = run.takeover?.waitKey
    if (!run.allowsControl(operation)) return taskFailure("task_state_changed")
    return confirmProductOperation(title, Redactor.text(run.shownGoal).take(650)) {
        if (!canAccessTaskChat(conversation, currentConversation) || run !in taskState.runs.value ||
            !run.allowsControl(operation) || operation != "cancel" && run.state.value !== state ||
            run.takeover?.waitKey != waitKey
        ) return@confirmProductOperation taskFailure("task_state_changed")
        when (operation) {
            "cancel" -> TaskService.cancel(this, run.key)
            "resume" -> TaskService.resume(this, run.key)
            "take_over" -> TaskService.takeOver(this, waitKey, run.key)
            "hand_back" -> TaskService.handBack(this, waitKey, run.key)
            "skip" -> TaskService.skip(this, waitKey, run.key)
            "finished_myself" -> TaskService.finishedMyself(this, waitKey, run.key)
            "put_aside" -> TaskService.putAside(this, waitKey, run.key)
        }
        taskRequested(conversation)
    }
}

private fun MikaApp.managePendingTask(conversation: String, operation: String, id: String?): JsonObject {
    if (id == null) return taskFailure("missing_message_id")
    val pending = followUpQueue.pendingFor(conversation)
    val item = pending.firstOrNull { it.id == id && it.isLocalTask() } ?: return taskFailure("message_not_found")
    val starts = operation == "start_next"
    if (starts && pending.firstOrNull() != item) return taskFailure("message_is_not_next")
    val title = if (starts) "开始队列中的下一条任务" else "取消排队消息"
    return confirmProductOperation(title, Redactor.text(item.text).take(650)) {
        withContext(Dispatchers.IO) {
            synchronized(followUpQueue) {
                val current = followUpQueue.pendingFor(conversation)
                if (item !in current) return@synchronized taskFailure("message_changed")
                if (starts) {
                    if (current.firstOrNull() != item) return@synchronized taskFailure("message_is_not_next")
                    if (MikaPause.get(this@managePendingTask).paused() || FeatureFlags.get(this@managePendingTask).quitRequested()) {
                        return@synchronized taskFailure("mika_paused")
                    }
                    if (taskState.run(conversation) != null) return@synchronized taskFailure("conversation_busy")
                    return@synchronized if (TaskService.requestFollowUpStart(this@managePendingTask, conversation, id)) {
                        taskRequested(conversation)
                    } else taskFailure("queue_start_not_dispatched")
                }
                if (followUpQueue.cancel(id) == null) return@synchronized taskFailure("message_cancel_failed")
                buildJsonObject {
                    put("ok", true)
                    put("changed", true)
                    put("status", "applied")
                    put("conversation_id", conversation)
                    put("message_id", id)
                }
            }
        }
    }
}

private fun MikaApp.canAccessTaskChat(conversation: String, current: String): Boolean =
    conversation == current || conversations.agentCanAccess(conversation)

private fun RunProvenance.isLocalTask() = origin == RunOrigin.Ui && attendance != Attendance.Unattended

private fun QueuedFollowUp.isLocalTask() = channelPeer == null && provenance.isLocalTask()

private fun TaskRun.allowsControl(operation: String): Boolean = when (operation) {
    "cancel" -> state.value.let { it !is TaskState.Terminal && it != TaskState.Idle }
    "resume" -> (state.value as? TaskState.Held)?.reason?.resumable == true
    "take_over", "put_aside" -> takeoverStage.value == Takeover.Stage.Waiting
    "hand_back", "finished_myself" -> takeoverStage.value == Takeover.Stage.HandedOver
    "skip" -> takeoverStage.value != Takeover.Stage.None
    else -> false
}

private fun TaskRun.asTaskRecord() = buildJsonObject {
    val current = state.value
    val stateName = when (current) {
        TaskState.Idle -> "idle"
        is TaskState.Running -> "running"
        is TaskState.Held -> if (current.reason.queued) "queued" else "held"
        is TaskState.WaitingTakeover -> "waiting_takeover"
        is TaskState.WaitingInput -> "waiting_input"
        is TaskState.WaitingConfirmation -> "waiting_confirmation"
        is TaskState.Succeeded -> "succeeded"
        is TaskState.Failed -> "failed"
        TaskState.Cancelled -> "cancelled"
    }
    put("task_id", key)
    put("state", stateName)
    put("goal", taskData(shownGoal, 500))
    put("controls", buildJsonArray {
        for (control in listOf("cancel", "resume", "take_over", "hand_back", "skip", "finished_myself", "put_aside")) {
            if (allowsControl(control)) add(JsonPrimitive(control))
        }
    })
    val recordedRun = runId.value
    recordedRun?.let { put("run_id", it) }
    put("url", MikaResourceLink.Task(conversationId, recordedRun).url())
}

private fun QueuedFollowUp.asTaskRecord() = buildJsonObject {
    put("message_id", id)
    put("message", taskData(text, 500))
    put("created_at_ms", createdAt)
}

private data class TaskPage(val offset: Int, val limit: Int)

private fun JsonObject.taskPage(): TaskPage? {
    val offset = if ("offset" in this) (get("offset") as? JsonPrimitive)?.intOrNull else 0
    val limit = if ("limit" in this) (get("limit") as? JsonPrimitive)?.intOrNull else 10
    if (offset == null || offset !in 0..100_000 || limit == null || limit !in 1..25) return null
    return TaskPage(offset, limit)
}

private fun JsonObject.taskText(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun taskData(text: String, max: Int) = Untrusted.wrapWithin(Redactor.text(text), max)

private fun taskFailure(error: String) = buildJsonObject { put("ok", false); put("error", error) }

private fun taskRequested(conversation: String) = buildJsonObject {
    put("ok", true)
    put("changed", false)
    put("status", "requested")
    put("conversation_id", conversation)
    put("url", MikaResourceLink.Task(conversation).url())
}

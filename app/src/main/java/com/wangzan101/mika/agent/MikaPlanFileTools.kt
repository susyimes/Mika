package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.task.LocalScheduleAdmin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.Instant

/** Local plans and recorded files, backed by the stores used by the corresponding screens. */
internal class MikaPlanFileTools(private val app: MikaApp, private val conversationId: String) {
    private val plans = LocalScheduleAdmin(app)
    private val library = MikaLibraryCatalog(app)

    suspend fun call(name: String, arguments: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val query = arguments.string("query").orEmpty()
        val limit = ((arguments["limit"] as? JsonPrimitive)?.intOrNull ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        when (name) {
            "mika_list_plans" -> listPlans(query, limit)
            "mika_pause_plan" -> setPlanEnabled(arguments.string("plan_id"), enabled = false)
            "mika_resume_plan" -> setPlanEnabled(arguments.string("plan_id"), enabled = true)
            "mika_find_files" -> library.findFiles(query, limit)
            else -> failure("unknown_tool")
        }
    }

    private fun listPlans(query: String, limit: Int): JsonObject {
        val matches = plans.list(conversationId).filter {
            it.id == query || it.goal.contains(query, ignoreCase = true) || it.reminderText?.contains(query, ignoreCase = true) == true
        }.sortedWith(compareByDescending<TriggerDefinition> { it.enabled }.thenBy { it.nextAtMs }.thenBy { it.id })
        return buildJsonObject {
            put("ok", true)
            put("plans", JsonArray(matches.take(limit).map(::planRecord)))
            put("has_more", matches.size > limit)
        }
    }

    private fun setPlanEnabled(id: String?, enabled: Boolean): JsonObject {
        if (id.isNullOrBlank()) return failure("invalid_arguments")
        val before = plans.list(conversationId).firstOrNull { it.id == id } ?: return failure("plan_not_found")
        val changed = before.enabled != enabled && plans.setEnabled(conversationId, id, enabled)
        val saved = plans.list(conversationId).firstOrNull { it.id == id } ?: return failure("plan_not_found")
        if (saved.enabled != enabled) return failure(if (enabled && !changed) "plan_not_resumable" else "plan_not_saved")
        return buildJsonObject {
            put("ok", true)
            put("changed", changed)
            put("plan", planRecord(saved))
        }
    }

    private fun planRecord(plan: TriggerDefinition) = buildJsonObject {
        put("plan_id", plan.id)
        put("conversation_id", plan.threadId)
        put("goal", Untrusted.wrapWithin(plan.goal, TEXT_LIMIT))
        plan.reminderText?.let { put("reminder", Untrusted.wrapWithin(it, TEXT_LIMIT)) }
        put("enabled", plan.enabled)
        put("next_at", Instant.ofEpochMilli(plan.nextAtMs).toString())
        plan.intervalMs?.let { put("interval_ms", it) }
        plan.calendarZone?.let { put("calendar_zone", it) }
        plan.calendarClocks().takeIf { it.isNotEmpty() }?.let { times ->
            put("calendar_times", JsonArray(times.map(::JsonPrimitive)))
        }
        plan.calendarDays.takeIf { it.isNotEmpty() }?.let { days ->
            put("calendar_days", JsonArray(days.map(::JsonPrimitive)))
        }
        plan.conditionGoal?.let { put("condition", Untrusted.wrapWithin(it, TEXT_LIMIT)) }
        put("url", MikaResourceLink.Plan(plan.id).url())
        put("target", buildJsonObject {
            put("route", "plans")
            put("plan_id", plan.id)
        })
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

    private fun failure(error: String) = buildJsonObject { put("ok", false); put("error", error) }

    private companion object {
        const val DEFAULT_LIMIT = 10
        const val MAX_LIMIT = 25
        const val TEXT_LIMIT = 400
    }
}

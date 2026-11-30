package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ui.TodayWorkbenchRow
import com.wangzan101.mika.chat.ui.TodayWorkbenchTarget
import com.wangzan101.mika.chat.ui.readTodayWorkbench
import com.wangzan101.mika.core.general.MikaAppToolPort
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.miniapp.revision
import com.wangzan101.mika.miniapp.testMiniApp
import com.wangzan101.mika.record.RunStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** The same device records a person can access from the workbench and management screens. */
internal fun MikaApp.appToolPort(conversationId: String, allowWrites: Boolean): MikaAppToolPort {
    val plansAndFiles = MikaPlanFileTools(this, conversationId)
    val projects = MikaProjectTools(this)
    return MikaAppToolPort { name, arguments ->
        when (name) {
            "mika_attention" -> attention()
            "mika_find_runs" -> findRuns(arguments)
            "mika_list_plans", "mika_find_files" -> plansAndFiles.call(name, arguments)
            "mika_pause_plan", "mika_resume_plan" -> if (allowWrites) plansAndFiles.call(name, arguments) else failure("permission_denied")
            "mika_list_projects" -> projects.call(name, arguments)
            "mika_create_project", "mika_rename_project", "mika_start_project_chat" ->
                if (allowWrites) projects.call(name, arguments) else failure("permission_denied")
            "mika_list_apps", "mika_read_app" -> miniApps.call(name, arguments)
            "mika_test_app" -> testSavedMiniApp(arguments)
            "mika_create_app", "mika_update_app", "mika_delete_app" ->
                if (allowWrites) miniApps.call(name, arguments) else failure("permission_denied")
            else -> failure("unknown_tool")
        }
    }
}

private suspend fun MikaApp.testSavedMiniApp(arguments: JsonObject): JsonObject {
    val id = (arguments["app_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return failure("invalid_arguments")
    val (app, revision) = withContext(Dispatchers.IO) { miniApps.get(id)?.let { it to it.revision() } }
        ?: return failure("app_not_found")
    val result = testMiniApp(this, app, arguments)
    return JsonObject(result + mapOf("app_id" to JsonPrimitive(app.id), "revision" to JsonPrimitive(revision)))
}

private suspend fun MikaApp.attention(): JsonObject {
    val snapshot = readTodayWorkbench(this)
    return buildJsonObject {
        put("ok", true)
        put("needs_you", JsonArray(snapshot.pending.map(::attentionRecord)))
        put("important_results", JsonArray(snapshot.recent.map(::attentionRecord)))
        put("relevant_plans", JsonArray(snapshot.plans.map(::attentionRecord)))
        put("discoveries", JsonArray(snapshot.discoveries.map { discovery -> buildJsonObject {
            put("title", Untrusted.wrapWithin(discovery.title, 300))
            put("source", Untrusted.wrapWithin(discovery.source, 160))
            put("time", discovery.time)
            put("reason", Untrusted.wrapWithin(discovery.reason, 400))
        } }))
    }
}

private fun attentionRecord(row: TodayWorkbenchRow): JsonObject = buildJsonObject {
    put("id", row.id)
    put("title", Untrusted.wrapWithin(row.title, 400))
    put("status", row.status)
    put("detail", Untrusted.wrapWithin(row.subtitle, 400))
    row.atMs?.let { put("at_ms", it) }
    val link = when (val target = row.target) {
        is TodayWorkbenchTarget.Task -> MikaResourceLink.Task(target.conversationId, target.runId)
        is TodayWorkbenchTarget.Run -> MikaResourceLink.Run(target.runId)
        is TodayWorkbenchTarget.Plan -> MikaResourceLink.Plan(target.triggerId)
        is TodayWorkbenchTarget.Discovery -> null
    }
    link?.let { put("url", it.url()) }
}

private suspend fun MikaApp.findRuns(arguments: JsonObject): JsonObject = withContext(Dispatchers.IO) {
    val query = (arguments["query"] as? JsonPrimitive)?.content.orEmpty()
    val limit = ((arguments["limit"] as? JsonPrimitive)?.intOrNull ?: 10).coerceIn(1, 25)
    val matches = RunStore(this@findRuns).list().asSequence()
        .filter { it.endedAtMs != null && it.outcome != null }
        .filter { it.id == query || it.goal.contains(query, ignoreCase = true) || it.answerOrReason?.contains(query, ignoreCase = true) == true }
        .take(limit + 1).toList()
    buildJsonObject {
        put("ok", true)
        put("runs", JsonArray(matches.take(limit).map { run -> buildJsonObject {
            put("run_id", run.id)
            put("goal", Untrusted.wrapWithin(run.goal, 400))
            put("outcome", run.outcome)
            put("ended_at_ms", run.endedAtMs)
            run.answerOrReason?.let { put("result", Untrusted.wrapWithin(it, 1400)) }
            run.judged?.let { put("judged_outcome", it) }
            put("url", MikaResourceLink.Run(run.id).url())
        } }))
        put("has_more", matches.size > limit)
    }
}

private fun failure(reason: String) = buildJsonObject { put("ok", false); put("error", reason) }

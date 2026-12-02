package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.house.CoreFileDocument
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal suspend fun MikaApp.houseTool(name: String, args: JsonObject): JsonObject = withContext(Dispatchers.IO) {
    when (name) {
        "mika_list_core_files" -> buildJsonObject {
            put("ok", true)
            putJsonArray("files") {
                coreFiles.list().forEach { entry ->
                    addJsonObject {
                        put("name", entry.name)
                        put("editable", entry.editable)
                        put("revision", entry.revision)
                    }
                }
            }
        }
        "mika_read_core_file" -> {
            val file = args.string("name") ?: return@withContext houseFailure("invalid_arguments")
            val doc = coreFiles.read(file) ?: return@withContext houseFailure("not_found")
            buildJsonObject {
                put("ok", true)
                put("file", doc.forTool(includeText = true))
            }
        }
        "mika_save_core_file" -> {
            val file = args.string("name") ?: return@withContext houseFailure("invalid_arguments")
            val revision = args.string("revision") ?: return@withContext houseFailure("invalid_arguments")
            val text = args.string("text") ?: return@withContext houseFailure("invalid_arguments")
            if (!FeatureFlags.get(this@houseTool).selfConfig() && coreFiles.read(file)?.editable != false) {
                return@withContext configurationAuthorizationRequired()
            }
            val write = coreFiles.save(file, revision, text)
            buildJsonObject {
                val ok = write.status == "saved" || write.status == "unchanged"
                put("ok", ok)
                put("status", write.status)
                if (!ok) put("error", write.status)
                write.document?.let { put("file", it.forTool(includeText = false)) }
            }
        }
        "mika_dream_status", "mika_set_dream" -> {
            val requested = if (name == "mika_set_dream") {
                val enabled = args.boolean("enabled") ?: return@withContext houseFailure("invalid_arguments")
                if (enabled && !FeatureFlags.get(this@houseTool).selfConfig()) {
                    return@withContext configurationAuthorizationRequired()
                }
                enabled
            } else null
            val state = if (requested == null) dream.state() else dream.setEnabled(requested)
            val error = when {
                requested == null -> null
                state.lastResult == "schedule_unavailable" -> state.lastResult
                requested && (state.lastResult == "model_unavailable" || state.lastResult == "model_changed") -> state.lastResult
                requested != state.enabled -> "setting_not_applied"
                else -> null
            }
            val offset = if (requested == null) (args.integer("offset") ?: 0).coerceIn(0, 30) else 0
            val limit = if (requested == null) (args.integer("limit") ?: 5).coerceIn(1, 10) else 5
            val reports = state.reports.drop(offset).take(limit)
            val next = (offset + reports.size).takeIf { it < state.reports.size }
            buildJsonObject {
                put("ok", error == null)
                error?.let { put("error", it) }
                if (requested != null) put("status", error ?: when {
                    state.active -> "active"
                    state.enabled -> "enabled_inactive"
                    else -> "disabled"
                })
                put("enabled", state.enabled)
                put("active", state.active)
                put("next_run_at_ms", state.nextRunAtMs)
                put("last_result", state.lastResult)
                put("reports_total", state.reports.size)
                put("next_offset", next)
                putJsonArray("reports") {
                    reports.forEach { report ->
                        addJsonObject {
                            put("report_id", report.id)
                            put("created_at_ms", report.createdAtMs)
                            put("review", report.review)
                            put("summary", Untrusted.wrap(report.insight.summary))
                            report.insight.hypothesis?.let { put("hypothesis", Untrusted.wrap(it)) }
                            report.insight.experience?.let { put("experience", Untrusted.wrap(it)) }
                            putJsonArray("evidence_ids") { report.insight.evidenceIds.forEach { add(it) } }
                        }
                    }
                }
            }
        }
        "mika_run_dream" -> {
            val status = dream.requestRun()
            dreamReceipt(status, status == "queued" || status == "already_queued")
        }
        "mika_review_dream" -> {
            val id = args.string("report_id") ?: return@withContext houseFailure("invalid_arguments")
            val approve = args.boolean("approve") ?: return@withContext houseFailure("invalid_arguments")
            if (approve && !FeatureFlags.get(this@houseTool).selfConfig()) {
                return@withContext configurationAuthorizationRequired()
            }
            val status = dream.review(id, approve)
            dreamReceipt(status, status == "accepted" || status == "dismissed", id)
        }
        else -> houseFailure("unknown_tool")
    }
}

private fun CoreFileDocument.forTool(includeText: Boolean) = buildJsonObject {
    put("name", name)
    put("editable", editable)
    put("revision", revision)
    if (includeText) put("text", Untrusted.wrap(text))
}

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.boolean(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun JsonObject.integer(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull

private fun dreamReceipt(status: String, ok: Boolean, id: String? = null) = buildJsonObject {
    put("ok", ok)
    put("status", status)
    id?.let { put("report_id", it) }
    if (!ok) put("error", status)
}

private fun houseFailure(reason: String) = buildJsonObject { put("ok", false); put("error", reason) }

private fun configurationAuthorizationRequired() = buildJsonObject {
    put("ok", false)
    put("error", "authorization_required")
    put("message", "The user can authorize this in Settings by enabling Let Mika change its own settings.")
}

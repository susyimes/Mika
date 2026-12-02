package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.remote.RunRecordExport
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.ui.TaskReportExport
import com.wangzan101.mika.task.ui.TaskReportViewModel
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Validate the exact run and prepare a user-facing native handoff on the task operation's IO dispatcher. */
internal fun MikaApp.productRunHandoff(name: String, args: JsonObject): JsonObject {
    val id = args.runHandoffText("run_id")?.takeIf(RunRecordExport.RUN_ID::matches)
        ?: return handoffFailure("invalid_run_id")
    val store = RunStore(this)
    val summary = store.summary(id)?.takeIf { it.id == id } ?: return handoffFailure("run_not_found")
    val report = TaskReportViewModel(store, id).load() ?: return handoffFailure("report_unavailable")
    return when (name) {
        "mika_task_report" -> {
            val export = when (args.runHandoffText("op")) {
                "open" -> if (args["format"] == null || args["format"] == JsonNull) null
                    else return handoffFailure("format_requires_export")
                "export" -> TaskReportExport.Format.entries.find { it.extension == args.runHandoffText("format") }
                    ?: return handoffFailure("invalid_report_format")
                else -> return handoffFailure("invalid_op")
            }
            handoffReceipt(id, MikaResourceLink.Report(id, export), if (export == null) "open_report" else "choose_save_location") {
                put("partial", summary.endedAtMs == null)
                export?.let { put("format", it.extension); put("mime_type", it.mime) }
            }
        }
        "mika_run_replay" -> {
            if (!FeatureFlags.get(this).keepRunScreens()) return handoffFailure("screenshots_disabled")
            if (report.frames.isEmpty()) return handoffFailure("replay_unavailable")
            val input = args["screenshot_id"]
            val screenshotId = if (input == null || input == JsonNull) null else {
                (input as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
                    ?: return handoffFailure("invalid_screenshot_id")
            }
            if (screenshotId != null && report.frames.none { it.frame.screenshotId == screenshotId }) {
                return handoffFailure("screenshot_not_found")
            }
            handoffReceipt(id, MikaResourceLink.Replay(id, screenshotId), "open_replay") {
                put("frame_count", report.frames.size)
                screenshotId?.let { put("screenshot_id", it) }
            }
        }
        else -> handoffFailure("unknown_operation")
    }
}

private fun JsonObject.runHandoffText(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun handoffReceipt(
    runId: String, link: MikaResourceLink, userAction: String, describe: JsonObjectBuilder.() -> Unit,
) = buildJsonObject {
    put("ok", true)
    put("status", "awaiting_user")
    put("user_action", userAction)
    put("run_id", runId)
    put("url", link.url())
    put("includes_screenshots", false)
    describe()
}

private fun handoffFailure(error: String) = buildJsonObject { put("ok", false); put("error", error) }

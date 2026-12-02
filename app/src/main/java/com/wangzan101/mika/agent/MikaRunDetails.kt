package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.remote.RunExportRecord
import com.wangzan101.mika.core.remote.RunRecordExport
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.record.RunStore
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

private const val DEFAULT_RUN_PAGE_SIZE = 10
private const val MAX_RUN_PAGE_SIZE = 25
private const val RUN_SUMMARY_LIMIT = 2400
private const val RUN_EVENT_LIMIT = 1200
private val inlineAttachment = Regex("""(?i)data:[^,\s"']{0,100};base64,[a-z0-9+/=_-]+""")

internal suspend fun MikaApp.readProductRunDetails(args: JsonObject): JsonObject {
    val runId = (args["run_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (runId == null || !RunRecordExport.RUN_ID.matches(runId)) {
        return runDetailsFailure("invalid_arguments", "Supply a valid run_id from mika_find_runs.")
    }
    val offset = args.runPageInt("offset", 0)
    val limit = args.runPageInt("limit", DEFAULT_RUN_PAGE_SIZE)
    if (offset == null || offset < 0 || limit == null || limit !in 1..MAX_RUN_PAGE_SIZE) {
        return runDetailsFailure(
            "invalid_arguments",
            "Use a nonnegative integer offset and an integer limit between 1 and $MAX_RUN_PAGE_SIZE.",
        )
    }

    return withContext(Dispatchers.IO) {
        try {
            val store = RunStore(this@readProductRunDetails)
            val summary = store.summary(runId)
                ?: return@withContext runDetailsFailure("run_not_found", "This run is no longer available.")
            val events = store.events(runId)
            val start = offset.coerceAtMost(events.size)
            val end = start + limit.coerceAtMost(events.size - start)
            val export = RunRecordExport.of(
                RunExportRecord(
                    taskId = null,
                    conversationId = null,
                    runId = runId,
                    summary = summary,
                    events = events.subList(start, end),
                ),
            ).json
            val exportedEvents = export["events"] as JsonArray
            buildJsonObject {
                put("ok", true)
                put("status", "found")
                put("run_id", runId)
                put("partial", summary.endedAtMs == null && events.none { it is RunEvent.TaskEnded })
                put("url", MikaResourceLink.Run(runId).url())
                put("includes_screenshots", false)
                putRecordText("summary", export.getValue("run"), RUN_SUMMARY_LIMIT)
                put("event_count", events.size)
                put(
                    "events",
                    buildJsonArray {
                        exportedEvents.forEachIndexed { index, value ->
                            val event = value as JsonObject
                            add(
                                buildJsonObject {
                                    put("index", start + index)
                                    put("type", event.getValue("type"))
                                    put("at_ms", event.getValue("atMs"))
                                    event["step"]?.let { put("step", it) }
                                    putRecordText("details", event, RUN_EVENT_LIMIT)
                                },
                            )
                        }
                    },
                )
                put("next_offset", if (end < events.size) JsonPrimitive(end) else JsonNull)
            }
        } catch (_: IOException) {
            runDetailsFailure("run_read_failed", "Could not read the local run record.")
        }
    }
}

private fun JsonObject.runPageInt(key: String, default: Int): Int? {
    val value = get(key) ?: return default
    if (value == JsonNull) return default
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
}

private fun JsonObjectBuilder.putRecordText(key: String, value: JsonElement, limit: Int) {
    val text = redactRunDetails(value).toString()
    put(key, Untrusted.wrapWithin(text, limit))
    val escapedLength = text.replace(Untrusted.CLOSE, "<\\/untrusted>").length
    put("${key}_truncated", escapedLength + Untrusted.OVERHEAD > limit)
}

private fun redactRunDetails(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.mapValues { (_, item) -> redactRunDetails(item) })
    is JsonArray -> JsonArray(value.map(::redactRunDetails))
    is JsonPrimitive -> if (value.isString) {
        JsonPrimitive(Redactor.evidence(Redactor.pageData(inlineAttachment.replace(value.content, "[attachment]"))))
    } else value
}

private fun runDetailsFailure(status: String, message: String): JsonObject = buildJsonObject {
    put("ok", false)
    put("status", status)
    put("message", message)
}

package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.FileLibrary
import com.wangzan101.mika.chat.FileSource
import com.wangzan101.mika.chat.LibraryFile
import com.wangzan101.mika.chat.ui.ChatTarget
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.files.ui.LibraryFileActions
import com.wangzan101.mika.files.ui.LibraryFileHandle
import com.wangzan101.mika.files.ui.LibrarySelection
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.DeviceImportStore
import com.wangzan101.mika.task.LocalScheduleAdmin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/** Local plans and recorded files, backed by the stores used by the corresponding screens. */
internal class MikaPlanFileTools(private val app: MikaApp, private val conversationId: String) {
    private val plans = LocalScheduleAdmin(app)
    private val library = FileLibrary(app.conversations)

    suspend fun call(name: String, arguments: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val query = arguments.string("query").orEmpty()
        val limit = ((arguments["limit"] as? JsonPrimitive)?.intOrNull ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        when (name) {
            "mika_list_plans" -> listPlans(query, limit)
            "mika_pause_plan" -> setPlanEnabled(arguments.string("plan_id"), enabled = false)
            "mika_resume_plan" -> setPlanEnabled(arguments.string("plan_id"), enabled = true)
            "mika_find_files" -> findFiles(query, limit)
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

    private suspend fun findFiles(query: String, limit: Int): JsonObject {
        val snapshot = library.snapshot()
        var partial = snapshot.hasReadFailures
        val deviceImportsEnabled = FeatureFlags.get(app).deviceFiles()
        val imports = if (deviceImportsEnabled) {
            try {
                DeviceImportStore.get(app).allRecords()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                partial = true
                emptyList()
            }
        } else emptyList()
        val rows = snapshot.files.mapNotNull(::libraryMatch) + imports.map { record ->
            FileMatch("device-import:${record.id}", record.workspacePath.substringAfterLast('/'), "device_import", record.importedAt,
                LibraryFileHandle.Workspace(record.conversationId, record.workspacePath), sizeBytes = record.size)
        }
        val matches = rows.filter { it.name.contains(query, ignoreCase = true) }
            .sortedWith(compareByDescending<FileMatch> { it.atMs }.thenBy { it.key })
        val files = matches.take(limit).map { fileRecord(it) }
        return buildJsonObject {
            put("ok", true)
            put("files", JsonArray(files))
            put("has_more", matches.size > limit)
            put("partial", partial)
            put("includes_device_imports", deviceImportsEnabled)
        }
    }

    private data class FileMatch(
        val key: String,
        val name: String,
        val kind: String,
        val atMs: Long?,
        val handle: LibraryFileHandle,
        val source: FileSource? = null,
        val sizeBytes: Long? = null,
        val sizeLabel: String? = null,
    )

    private fun libraryMatch(file: LibraryFile): FileMatch? = when (file) {
        is LibraryFile.Input -> file.sources.maxByOrNull { it.source.atMs ?: Long.MIN_VALUE }?.let { latest ->
            val source = latest.source
            FileMatch(LibrarySelection.inputKey(source.conversationId, file.path), file.name, "input", file.latestAtMs,
                LibraryFileHandle.Workspace(source.conversationId, file.path), source, sizeLabel = latest.sizeLabel)
        }
        is LibraryFile.Output -> file.sources.maxByOrNull { it.source.atMs ?: Long.MIN_VALUE }?.let { latest ->
            FileMatch(LibrarySelection.outputKey(latest.file, latest.source), latest.file.name, "output", file.latestAtMs,
                LibraryFileHandle.Exported(latest.file), latest.source, sizeBytes = latest.file.size)
        }
    }

    private suspend fun fileRecord(file: FileMatch): JsonObject {
        val available = LibraryFileActions.isAvailable(app, file.handle)
        val id = UUID.nameUUIDFromBytes("mika:file:${file.key}".toByteArray(Charsets.UTF_8)).toString()
        val source = file.source
        val fileConversation = source?.conversationId ?: checkNotNull((file.handle as? LibraryFileHandle.Workspace)?.conversationId)
        val chatTarget = source?.takeIf { app.conversations.deskParent(fileConversation) == null }?.let {
            if (file.kind == "output") ChatTarget.Files(it.turnIndex) else ChatTarget.Message(it.turnIndex, it.steerIndex)
        }
        val link = if (chatTarget == null) MikaResourceLink.Files(fileConversation)
        else MikaResourceLink.Chat(fileConversation, chatTarget)
        return buildJsonObject {
            put("file_id", id)
            put("name", Untrusted.wrapWithin(file.name, TEXT_LIMIT))
            put("kind", file.kind)
            put("available", available)
            file.sizeBytes?.let { put("size_bytes", it) }
            file.sizeLabel?.let { put("size_label", Untrusted.wrapWithin(it, TEXT_LIMIT)) }
            file.atMs?.let { put("recorded_at_ms", it) }
            put("url", link.url())
            put("target", buildJsonObject {
                put("conversation_id", fileConversation)
                if (source == null || chatTarget == null) {
                    put("route", "files")
                } else {
                    put("route", "chat")
                    put("anchor", if (file.kind == "output") "files" else "message")
                    put("turn_index", source.turnIndex)
                    source.steerIndex?.let { put("steer_index", it) }
                    source.runId?.let { put("run_id", it) }
                }
            })
        }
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

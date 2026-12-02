package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.ConversationSummary
import com.wangzan101.mika.chat.ProjectRemovalResult
import com.wangzan101.mika.chat.ProjectStore
import com.wangzan101.mika.chat.ui.ChatCopy
import com.wangzan101.mika.chat.ui.ChatTarget
import com.wangzan101.mika.chat.ui.SearchArchiveFilter
import com.wangzan101.mika.chat.ui.drawerSearchCandidates
import com.wangzan101.mika.chat.ui.retryText
import com.wangzan101.mika.core.agent.NoticeTurn
import com.wangzan101.mika.core.export.ExportContent
import com.wangzan101.mika.core.export.ExportIds
import com.wangzan101.mika.core.export.ExportSelection
import com.wangzan101.mika.core.export.RedactionLevel
import com.wangzan101.mika.core.miniapp.PageValues
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.export.ConversationExportSource
import com.wangzan101.mika.export.ExportRuntime
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.i18n.trPlural
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private val chatIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val requestIdPattern = Regex("[A-Za-z0-9_-]{1,80}")
private const val maxOffset = 100_000

internal suspend fun MikaApp.conversationOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        when (name) {
            "mika_conversations" -> queryConversations(conversationId, args)
            "mika_manage_conversation" -> manageConversation(args)
            "mika_batch_conversations" -> batchConversations(args)
            "mika_export_conversation" -> requestConversationExport(args)
            "mika_remove_project" -> requestProjectRemoval(args)
            else -> conversationFailure("unknown_operation")
        }
    }

private suspend fun MikaApp.queryConversations(currentId: String, args: JsonObject): JsonObject {
    val offset = args.integer("offset", 0..maxOffset, 0) ?: return conversationFailure("invalid_offset")
    val limit = args.integer("limit", 1..25, 10) ?: return conversationFailure("invalid_limit")
    val operation = args.chatString("op")
    if (operation == "read") {
        val id = if ("conversation_id" in args) args.chatString("conversation_id") else currentId
        if (id == null || !chatIdPattern.matches(id)) return conversationFailure("invalid_conversation_id")
        if (!accessibleChat(id)) return conversationFailure("conversation_not_found")
        return readConversation(id, args, limit.coerceAtMost(8))
    }
    if (operation != "list" && operation != "search") return conversationFailure("invalid_operation")
    val filter = when (args.chatString("archive")) {
        "all" -> SearchArchiveFilter.All
        null -> if ("archive" in args) return conversationFailure("invalid_archive") else SearchArchiveFilter.All
        "active" -> SearchArchiveFilter.Active
        "archived" -> SearchArchiveFilter.Archived
        else -> return conversationFailure("invalid_archive")
    }
    val candidates = drawerSearchCandidates(conversations.list(includeArchived = true), chat.deleted.value, filter)
        .filter { chatIdPattern.matches(it.id) && conversations.agentCanAccess(it.id) }
    if (operation == "list") {
        val items = candidates.sortedByDescending { it.pinnedAt ?: Long.MIN_VALUE }
        return buildJsonObject {
            put("ok", true)
            put("next_offset", (offset + limit).takeIf { it < items.size && it <= maxOffset })
            putJsonArray("conversations") { items.drop(offset).take(limit).forEach { add(it.toolRecord()) } }
        }
    }
    val query = args.chatString("query")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 240 }
        ?: return conversationFailure("invalid_query")
    val result = conversations.search.search(query, candidates)
    val byId = candidates.associateBy { it.id }
    val hits = result.hits.filter { accessibleChat(it.id) }
    return buildJsonObject {
        put("ok", true)
        put("truncated", result.truncated)
        put("next_offset", (offset + limit).takeIf { it < hits.size && it <= maxOffset })
        putJsonArray("hits") {
            hits.drop(offset).take(limit).forEach { hit ->
                addJsonObject {
                    put("conversation", byId.getValue(hit.id).toolRecord())
                    put("in_title", hit.inTitle)
                    hit.snippet?.let { put("snippet", Untrusted.wrapWithin(it, 320)) }
                    val target = when (val position = hit.target) {
                        is ChatTarget.Message -> position
                        is ChatTarget.Reply -> ChatTarget.Message(position.turnIndex, position.steerIndex)
                        is ChatTarget.Status -> ChatTarget.Message(position.turnIndex, null)
                        else -> null
                    }
                    target?.let { put("turn_index", it.turnIndex) }
                    put("url", MikaResourceLink.Chat(hit.id, target).url())
                }
            }
        }
    }
}

private fun MikaApp.readConversation(id: String, args: JsonObject, limit: Int): JsonObject {
    val records = conversations.records(id)
    if (records.any { NoticeTurn.isNotice(it.first) } || !accessibleChat(id)) return conversationFailure("conversation_not_found")
    val index = if ("turn_index" in args) args.integer("turn_index", 0..maxOffset, 0)
        ?: return conversationFailure("invalid_turn_index") else null
    if (index != null && index !in records.indices) return conversationFailure("turn_not_found")
    val offset = index ?: args.integer("offset", 0..maxOffset, (records.size - limit).coerceAtLeast(0))
        ?: return conversationFailure("invalid_offset")
    val end = (offset + if (index != null) 1 else limit).coerceAtMost(records.size)
    return buildJsonObject {
        put("ok", true)
        put("conversation_id", id)
        put("main", id == ConversationStore.MAIN_ID)
        put("title", conversationTitle(id)?.let { Untrusted.wrapWithin(it, 160) })
        put("archived", conversations.archivedAt(id) != null)
        put("total_turns", records.size)
        put("offset", offset)
        put("previous_offset", (offset - limit).coerceAtLeast(0).takeIf { offset > 0 && offset <= records.size })
        put("next_offset", end.takeIf { it < records.size && it <= maxOffset })
        put("url", MikaResourceLink.Chat(id).url())
        putJsonArray("turns") {
            (offset until end).forEach { n ->
                val (turn, files) = records[n]
                addJsonObject {
                    put("turn_index", n)
                    put("run_id", turn.runId)
                    put("at_ms", turn.atMs)
                    put("status", turn.status)
                    put("user_text", Untrusted.wrapWithin(retryText(turn.userText), 800))
                    put("reply", Untrusted.wrapWithin(PageValues.plain(turn.outcome), 1400))
                    turn.note?.let { put("note", Untrusted.wrapWithin(it, 280)) }
                    put("steer_count", turn.steers.size)
                    put("file_count", files.size)
                    if (files.isNotEmpty()) put("files_url", MikaResourceLink.Chat(id, ChatTarget.Files(n)).url())
                    putJsonArray("steers") {
                        turn.steers.take(3).forEach { add(JsonPrimitive(Untrusted.wrapWithin(retryText(it), 230))) }
                    }
                    put("url", MikaResourceLink.Chat(id, ChatTarget.Message(n, null)).url())
                }
            }
        }
    }
}

private suspend fun MikaApp.manageConversation(args: JsonObject): JsonObject {
    val id = args.chatString("conversation_id")?.takeIf(chatIdPattern::matches)
        ?: return conversationFailure("invalid_conversation_id")
    if (!accessibleChat(id)) return conversationFailure("conversation_not_found")
    val operation = args.chatString("op")
    if (operation == "branch" || operation == "retry_from") return branchConversation(id, operation, args)
    if (id == ConversationStore.MAIN_ID) return conversationFailure("main_conversation_protected")
    return when (operation) {
        "rename" -> {
            val title = args.chatString("title")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 80 && '\n' !in it && '\r' !in it }
                ?: return conversationFailure("invalid_title")
            if (conversations.title(id) == title) return conversationSaved(id, "unchanged")
            withContext(Dispatchers.Main.immediate) { if (accessibleChat(id)) chat.renameConversation(id, title) }
            if (conversations.title(id) == title && accessibleChat(id)) conversationSaved(id) else conversationFailure("rename_failed")
        }
        "pin" -> {
            val value = (args["pinned"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: return conversationFailure("invalid_pinned")
            if (conversations.archivedAt(id) != null) return conversationFailure("conversation_archived")
            if ((conversations.pinnedAt(id) != null) == value) return conversationSaved(id, "unchanged")
            withContext(Dispatchers.Main.immediate) {
                if (accessibleChat(id) && conversations.archivedAt(id) == null) chat.setPinned(id, value)
            }
            if ((conversations.pinnedAt(id) != null) == value && accessibleChat(id)) conversationSaved(id)
            else conversationFailure("pin_failed")
        }
        "archive", "restore" -> {
            val archive = operation == "archive"
            if ((conversations.archivedAt(id) != null) == archive) return conversationSaved(id, "unchanged")
            val attempted = withContext(Dispatchers.Main.immediate) {
                if (!accessibleChat(id)) false
                else if (archive) chat.archiveConversation(id)
                else {
                    chat.unarchiveConversation(id)
                    true
                }
            }
            if (attempted && accessibleChat(id) && (conversations.archivedAt(id) != null) == archive) conversationSaved(id)
            else conversationFailure(if (archive) "archive_blocked_or_failed" else "restore_failed")
        }
        "append" -> {
            val message = args.chatString("message")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 4000 }
                ?: return conversationFailure("invalid_message")
            val requestId = args.chatString("request_id")?.takeIf(requestIdPattern::matches)
                ?: return conversationFailure("invalid_request_id")
            val result = conversations.appendSideChatMessage(id, message, requestId)
            val index = result.turnIndex ?: return conversationFailure(result.status)
            buildJsonObject {
                put("ok", true)
                put("status", result.status)
                put("changed", result.status == "saved")
                put("conversation_id", id)
                put("run_id", result.runId)
                put("turn_index", index)
                put("url", MikaResourceLink.Chat(id, ChatTarget.Message(index, null)).url())
            }
        }
        "delete" -> requestConversationDeletion(id)
        else -> conversationFailure("invalid_operation")
    }
}

private suspend fun MikaApp.branchConversation(id: String, operation: String, args: JsonObject): JsonObject {
    val index = (args["turn_index"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 0..maxOffset }
        ?: return conversationFailure("invalid_turn_index")
    val expected = args.chatString("run_id")
    if ("run_id" in args && expected == null) return conversationFailure("invalid_run_id")
    val sourceTurn = conversations.turns(id).getOrNull(index) ?: return conversationFailure("turn_not_found")
    if (expected != null && sourceTurn.runId != expected) return conversationFailure("stale_turn")
    return withContext(Dispatchers.Main.immediate) {
        if (!accessibleChat(id)) return@withContext conversationFailure("conversation_not_found")
        if (operation == "branch") {
            val targetId = chat.branchSavedFrom(id, index, sourceTurn.runId)
                ?: return@withContext conversationFailure("branch_blocked_or_failed")
            conversationSaved(targetId)
        } else {
            val retry = chat.branchSavedBefore(id, index, sourceTurn.runId)
                ?: return@withContext conversationFailure("retry_blocked_or_failed")
            buildJsonObject {
                put("ok", true)
                put("status", "draft_prepared")
                put("changed", true)
                put("conversation_id", retry.conversationId)
                put("needs_reattach", retry.needsReattach)
                put("url", MikaResourceLink.Chat(retry.conversationId).url())
            }
        }
    }
}

private suspend fun MikaApp.requestConversationDeletion(id: String): JsonObject {
    val title = conversationTitle(id) ?: return conversationFailure("conversation_not_found")
    val impact = conversationDeleter.impact(id)
    val detail = listOfNotNull(
        tr(R.string.drawer_delete_body, title.take(300)),
        tr(R.string.drawer_delete_running).takeIf { impact.runningTask },
        if (impact.schedules > 0) trPlural(R.plurals.drawer_delete_schedules, impact.schedules, impact.schedules) else null,
        if (impact.keptChildren > 0) trPlural(R.plurals.drawer_delete_children, impact.keptChildren, impact.keptChildren) else null,
    ).joinToString("\n")
    return confirmProductOperation(tr(R.string.drawer_delete_title), detail) {
        val unchanged = withContext(Dispatchers.IO) {
            accessibleChat(id) && conversationTitle(id) == title && conversationDeleter.impact(id) == impact
        }
        if (!unchanged) return@confirmProductOperation conversationFailure("stale_target")
        val deleted = withContext(Dispatchers.Main.immediate) { accessibleChat(id) && chat.deleteConfirmedConversation(id) }
        if (deleted && withContext(Dispatchers.IO) { !conversations.exists(id) }) buildJsonObject {
            put("ok", true)
            put("status", "deleted")
            put("changed", true)
            put("conversation_id", id)
        } else conversationFailure("delete_failed")
    }
}

private suspend fun MikaApp.batchConversations(args: JsonObject): JsonObject {
    val operation = args.chatString("op") ?: return conversationFailure("invalid_operation")
    val ids = (args["conversation_ids"] as? JsonArray)?.takeIf { it.size in 1..12 }?.map {
        (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(chatIdPattern::matches)
            ?: return conversationFailure("invalid_conversation_id")
    }?.distinct() ?: return conversationFailure("invalid_conversation_ids")
    if (ConversationStore.MAIN_ID in ids) return conversationFailure("main_conversation_protected")
    if (ids.any { !accessibleChat(it) }) return conversationFailure("conversation_not_found")
    if (operation == "delete") return requestBatchDeletion(ids)
    if (operation != "archive" && operation != "restore") return conversationFailure("invalid_operation")
    val archived = operation == "archive"
    val attempted = withContext(Dispatchers.Main.immediate) {
        ids.filter { accessibleChat(it) && (conversations.archivedAt(it) != null) != archived }.also { targets ->
            if (archived) chat.archiveConversations(targets) else chat.unarchiveConversations(targets)
        }
    }
    val inRequestedState = ids.filter { accessibleChat(it) && (conversations.archivedAt(it) != null) == archived }
    return batchResult(inRequestedState.intersect(attempted.toSet()), inRequestedState - attempted.toSet(), ids - inRequestedState.toSet())
}

private fun MikaApp.requestBatchDeletion(ids: List<String>): JsonObject {
    val targets = ids.map { id ->
        val title = conversationTitle(id) ?: return conversationFailure("conversation_not_found")
        Triple(id, title, conversationDeleter.impact(id))
    }
    val count = targets.size
    val running = targets.count { it.third.runningTask }
    val plans = targets.sumOf { it.third.schedules }
    val children = targets.sumOf { it.third.keptChildren }
    val detail = buildList {
        add(trPlural(R.plurals.drawer_delete_many_body, count, count))
        addAll(targets.map { (_, title) -> "• ${title.lineSequence().firstOrNull().orEmpty().take(45)}" })
        if (running > 0) add(trPlural(R.plurals.drawer_delete_many_running, running, running))
        if (plans > 0) add(trPlural(R.plurals.drawer_delete_many_schedules, plans, plans))
        if (children > 0) add(trPlural(R.plurals.drawer_delete_many_children, children, children))
    }.joinToString("\n")
    return confirmProductOperation(tr(R.string.drawer_delete_many_title), detail) {
        val unchanged = withContext(Dispatchers.IO) {
            targets.all { (id, title, impact) -> accessibleChat(id) && conversationTitle(id) == title && conversationDeleter.impact(id) == impact }
        }
        if (!unchanged) return@confirmProductOperation conversationFailure("stale_target")
        val performed = withContext(Dispatchers.Main.immediate) {
            if (ids.all { accessibleChat(it) }) chat.deleteConfirmedConversations(ids) else null
        }
        if (performed == null) return@confirmProductOperation conversationFailure("delete_failed")
        val (remaining, deleted) = withContext(Dispatchers.IO) { ids.partition(conversations::exists) }
        batchResult(deleted, emptyList(), remaining, "deleted")
    }
}

private fun batchResult(changed: Collection<String>, unchanged: Collection<String>, blocked: Collection<String>, status: String = "saved") =
    buildJsonObject {
        put("ok", changed.isNotEmpty() || unchanged.isNotEmpty())
        put("changed", changed.isNotEmpty())
        put("status", when {
            blocked.isEmpty() && changed.isEmpty() -> "unchanged"
            blocked.isEmpty() -> status
            changed.isNotEmpty() || unchanged.isNotEmpty() -> "partial"
            else -> "blocked"
        })
        putJsonArray("changed_ids") { changed.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("unchanged_ids") { unchanged.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("blocked_ids") { blocked.forEach { add(JsonPrimitive(it)) } }
    }

private fun MikaApp.requestConversationExport(args: JsonObject): JsonObject {
    val id = args.chatString("conversation_id")?.takeIf(chatIdPattern::matches)
        ?: return conversationFailure("invalid_conversation_id")
    if (!accessibleChat(id)) return conversationFailure("conversation_not_found")
    val format = if ("format" in args) args.chatString("format") else "markdown"
    val formatLabel = when (format) {
        "markdown" -> R.string.export_format_markdown
        "json" -> R.string.export_format_json
        "html" -> R.string.export_format_html
        else -> return conversationFailure("invalid_format")
    }
    val index = if ("turn_index" in args) args.integer("turn_index", 0..maxOffset, 0)
        ?: return conversationFailure("invalid_turn_index") else null
    val records = conversations.records(id)
    if (records.isEmpty() || records.any { NoticeTurn.isNotice(it.first) }) return conversationFailure("conversation_not_found")
    val selection = if (index == null) ExportSelection(id) else {
        val turn = records.getOrNull(index)?.first ?: return conversationFailure("turn_not_found")
        val blocks = buildSet {
            add(ExportIds.user(index))
            add(ExportIds.answer(index))
            add(ExportIds.files(index))
            turn.steers.indices.forEach { add(ExportIds.steer(index, it)) }
        }
        ExportSelection(id, blocks, allSelected = false)
    }
    val content = ExportContent(
        includeToolSteps = args.chatBoolean("tool_steps", false) ?: return conversationFailure("invalid_tool_steps"),
        includeAttachments = args.chatBoolean("attachments", false) ?: return conversationFailure("invalid_attachments"),
        includeScreens = args.chatBoolean("screenshots", false) ?: return conversationFailure("invalid_screenshots"),
        includeTimestamps = args.chatBoolean("timestamps", false) ?: return conversationFailure("invalid_timestamps"),
        includeModel = args.chatBoolean("model_name", false) ?: return conversationFailure("invalid_model_name"),
        redaction = if (args.chatBoolean("redact_pii", true) ?: return conversationFailure("invalid_redact_pii"))
            RedactionLevel.SecretsAndPii else RedactionLevel.Secrets,
    )
    val title = conversationTitle(id)?.ifBlank { null } ?: tr(R.string.export_filename_fallback)
    val detail = buildList {
        add(tr(R.string.export_agent_destination, title.take(180), tr(formatLabel)))
        if (index != null) add(tr(R.string.export_agent_turn, index + 1))
        if (content.includeAttachments) add(tr(R.string.export_include_attachments))
        if (content.includeScreens) add(tr(R.string.export_include_screens))
        if (content.includeToolSteps) add(tr(R.string.export_include_tool_steps))
        if (content.redaction == RedactionLevel.Secrets) add(tr(R.string.export_agent_includes_pii))
    }.joinToString("\n")
    val source = ConversationExportSource(this, id, records)
    return confirmProductOperation(tr(R.string.export_title), detail) {
        if (!withContext(Dispatchers.IO) { accessibleChat(id) }) return@confirmProductOperation conversationFailure("stale_target")
        val (outcome, saved) = ExportRuntime(this).exportToDownloads(source, title, selection, content, checkNotNull(format))
        buildJsonObject {
            put("ok", true)
            put("status", "exported")
            put("changed", true)
            put("conversation_id", id)
            put("saved_as", saved.savedAs)
            put("bytes", outcome.bytes)
            put("entry_count", outcome.entryCount)
            put("warning_count", outcome.warnings.size)
        }
    }
}

private fun MikaApp.requestProjectRemoval(args: JsonObject): JsonObject {
    val id = args.chatString("project_id")?.takeIf { ProjectStore.isValidId(it) }
        ?: return conversationFailure("invalid_project_id")
    if (args.chatString("scope") != "project_and_chats") return conversationFailure("invalid_scope")
    val snapshot = projectDeleter.removalSnapshot(id) ?: return conversationFailure("project_not_found")
    val running = snapshot.activeIds.size
    val plans = snapshot.scheduleIds.values.flatten().distinct().size
    val children = snapshot.keptChildIds.size
    val detail = buildList {
        add(tr(R.string.drawer_project_delete_body, snapshot.project.name))
        if (running > 0) add(trPlural(R.plurals.drawer_delete_many_running, running, running))
        if (plans > 0) add(trPlural(R.plurals.drawer_delete_many_schedules, plans, plans))
        if (children > 0) add(trPlural(R.plurals.drawer_delete_many_children, children, children))
    }.joinToString("\n")
    return confirmProductOperation(tr(R.string.drawer_project_delete_title), detail) {
        val result = projectDeleter.deleteApproved(snapshot) { members -> members.forEach(followUpQueue::dropConversation) }
        when (result) {
            ProjectRemovalResult.StaleScope -> return@confirmProductOperation conversationFailure("stale_target")
            ProjectRemovalResult.TasksStillRunning -> return@confirmProductOperation conversationFailure("project_tasks_still_running")
            ProjectRemovalResult.DeleteFailed -> return@confirmProductOperation conversationFailure("project_delete_failed")
            ProjectRemovalResult.CleanupFailed, ProjectRemovalResult.Deleted -> withContext(Dispatchers.Main.immediate) {
                chat.finishConfirmedProjectRemoval(id, snapshot.memberIds)
            }
        }
        val verified = result == ProjectRemovalResult.Deleted && withContext(Dispatchers.IO) {
            val workspace = SandboxDirs(this@requestProjectRemoval).workspace(WorkspaceKey.Project(id))
            projects.get(id) == null && snapshot.memberIds.none { conversations.exists(it) } &&
                Files.notExists(workspace.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
        buildJsonObject {
            put("ok", verified)
            put("changed", true)
            put("status", if (verified) "deleted" else "cleanup_failed")
            put("project_id", id)
            put("scope", "project_and_chats")
            put("affected_chat_count", snapshot.memberIds.size)
        }
    }
}

private fun MikaApp.accessibleChat(id: String): Boolean = id !in chat.deleted.value && conversations.agentCanAccess(id)

private fun MikaApp.conversationTitle(id: String): String? =
    (conversations.title(id) ?: conversations.turns(id).firstOrNull()?.userText)?.let(ChatCopy::plainTitle)

private fun ConversationSummary.toolRecord(): JsonObject = buildJsonObject {
    put("conversation_id", id)
    put("title", Untrusted.wrapWithin(title, 160))
    put("main", id == ConversationStore.MAIN_ID)
    put("updated_at_ms", updatedAt)
    put("archived", archivedAt != null)
    put("pinned", pinnedAt != null)
    put("url", MikaResourceLink.Chat(id).url())
}

private fun conversationSaved(id: String, status: String = "saved"): JsonObject = buildJsonObject {
    put("ok", true)
    put("status", status)
    put("changed", status == "saved")
    put("conversation_id", id)
    put("url", MikaResourceLink.Chat(id).url())
}

private fun conversationFailure(error: String): JsonObject = buildJsonObject {
    put("ok", false)
    put("error", error)
}

private fun JsonObject.chatString(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.integer(key: String, bounds: IntRange, default: Int): Int? =
    if (key !in this) default else (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in bounds }

private fun JsonObject.chatBoolean(key: String, default: Boolean): Boolean? =
    if (key !in this) default else (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

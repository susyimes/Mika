package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.ConversationSummary
import com.wangzan101.mika.chat.Project
import com.wangzan101.mika.chat.ProjectStore
import com.wangzan101.mika.core.screen.observation.Untrusted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal class MikaProjectTools(
    private val projects: ProjectStore,
    private val conversations: ConversationStore,
) {
    constructor(app: MikaApp) : this(app.projects, app.conversations)

    suspend fun call(name: String, arguments: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val projectId = arguments.string("project_id")
        when (name) {
            "mika_list_projects" -> list(projectId, arguments)
            "mika_create_project" -> create(arguments.string("name"))
            "mika_rename_project" -> rename(projectId, arguments.string("name"))
            "mika_start_project_chat" -> startChat(projectId, arguments.string("title"), arguments.string("message"))
            else -> failure("unknown_tool")
        }
    }

    private fun list(projectId: String?, arguments: JsonObject): JsonObject {
        val query = arguments.string("query").orEmpty()
        val limit = ((arguments["limit"] as? JsonPrimitive)?.intOrNull ?: 10).coerceIn(1, 25)
        if (projectId != null) {
            if (!ProjectStore.isValidId(projectId)) return failure("invalid_arguments")
            val project = projects.get(projectId) ?: return failure("project_not_found")
            val members = conversations.list(includeArchived = true).asSequence()
                .filter { it.projectId == projectId && (it.id == query || it.title.contains(query, ignoreCase = true)) }
                .take(limit + 1).toList()
            return buildJsonObject {
                put("ok", true)
                put("project", project.record())
                put("conversations", JsonArray(members.take(limit).map { it.record() }))
                put("has_more", members.size > limit)
            }
        }
        val matching = projects.projects.value.asSequence()
            .filter { it.id == query || it.name.contains(query, ignoreCase = true) }
            .sortedWith(compareByDescending<Project> { it.updatedAt }.thenBy { it.id })
            .take(limit + 1).toList()
        return buildJsonObject {
            put("ok", true)
            put("projects", JsonArray(matching.take(limit).map { it.record() }))
            put("has_more", matching.size > limit)
        }
    }

    private fun create(name: String?): JsonObject {
        if (name.isNullOrBlank() || name.length > ProjectStore.MAX_NAME) return failure("invalid_arguments")
        val project = projects.create(name).getOrNull() ?: return failure("project_not_saved")
        return projectResponse(project)
    }

    private fun rename(projectId: String?, name: String?): JsonObject {
        if (projectId == null || !ProjectStore.isValidId(projectId) || name.isNullOrBlank() || name.length > ProjectStore.MAX_NAME) {
            return failure("invalid_arguments")
        }
        val current = projects.get(projectId) ?: return failure("project_not_found")
        val saved = if (current.name == name) current else projects.rename(projectId, name).getOrNull()
            ?: return failure("project_not_saved")
        return projectResponse(saved)
    }

    private fun startChat(projectId: String?, title: String?, message: String?): JsonObject {
        if (projectId == null || !ProjectStore.isValidId(projectId) || message.isNullOrBlank() || message.length > 4000 ||
            (title != null && title.length > 80)) return failure("invalid_arguments")
        val project = projects.get(projectId) ?: return failure("project_not_found")
        val id = conversations.startSideChat(title, message, project.id) ?: return failure("side_chat_not_saved")
        return buildJsonObject {
            put("ok", true)
            put("project_id", project.id)
            put("conversation_id", id)
            put("url", MikaResourceLink.Chat(id).url())
        }
    }

    private fun projectResponse(project: Project): JsonObject = buildJsonObject {
        put("ok", true)
        put("project", project.record())
    }

    private fun Project.record() = buildJsonObject {
        put("project_id", id)
        put("name", Untrusted.wrapWithin(name, 400))
        put("created_at_ms", createdAt)
        put("updated_at_ms", updatedAt)
    }

    private fun ConversationSummary.record() = buildJsonObject {
        put("conversation_id", id)
        put("title", Untrusted.wrapWithin(title, 400))
        put("updated_at_ms", updatedAt)
        put("archived", archivedAt != null)
        put("url", MikaResourceLink.Chat(id).url())
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

    private fun failure(error: String) = buildJsonObject { put("ok", false); put("error", error) }
}

package com.wangzan101.mika.agent

import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.CurrentChat
import com.wangzan101.mika.chat.ProjectStore
import com.wangzan101.mika.chat.WorkspaceResolver
import com.wangzan101.mika.core.agent.DeskTurn
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MikaProjectToolsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun createsAndRenamesProjectThenLinksDurableSideChat() = runBlocking {
        val projectsDir = tmp.newFolder("projects")
        val chatsDir = tmp.newFolder("chats")
        val chats = ConversationStore(chatsDir)
        val projects = ProjectStore(projectsDir)
        val tools = MikaProjectTools(projects, chats)
        val main = CurrentChat.Open(ConversationStore.MAIN_ID)
        chats.setCurrent(main)

        val created = tools.call("mika_create_project", args("name" to "出行"))
        val projectId = created.getValue("project").jsonObject.string("project_id")
        tools.call("mika_rename_project", args("project_id" to projectId, "name" to "周末出行"))
        val opened = tools.call("mika_start_project_chat", args(
            "project_id" to projectId, "title" to "公园", "message" to "已整理两个路线。",
        ))
        val chatId = opened.string("conversation_id")
        val link = MikaResourceLink.Chat(chatId).url()
        assertEquals(link, opened.string("url"))

        val reopenedProjects = ProjectStore(projectsDir)
        val reopenedChats = ConversationStore(chatsDir)
        val reopenedTools = MikaProjectTools(reopenedProjects, reopenedChats)
        assertEquals("周末出行", reopenedProjects.get(projectId)?.name)
        assertEquals(main, reopenedChats.currentChat())
        assertEquals(WorkspaceKey.Project(projectId), WorkspaceResolver(reopenedChats, reopenedProjects).resolve(chatId))
        val saved = reopenedChats.turns(chatId).single()
        assertEquals("已整理两个路线。", saved.outcome)
        assertTrue(saved.runId.orEmpty().startsWith(DeskTurn.SIDE_CHAT_RUN_PREFIX))

        val found = reopenedTools.call("mika_list_projects", args("query" to "周末"))
        assertEquals(projectId, found.getValue("projects").jsonArray.single().jsonObject.string("project_id"))
        val inspected = reopenedTools.call("mika_list_projects", args("project_id" to projectId))
        val member = inspected.getValue("conversations").jsonArray.single().jsonObject
        assertEquals(chatId, member.string("conversation_id"))
        assertEquals(link, member.string("url"))
    }

    @Test fun rejectsMissingProjectBeforePublishingConversation() = runBlocking {
        val chats = ConversationStore(tmp.newFolder("chats"))
        val projects = ProjectStore(tmp.newFolder("projects"))
        val tools = MikaProjectTools(projects, chats)
        val result = tools.call("mika_start_project_chat", args("project_id" to "missing-project", "message" to "开场"))
        assertEquals("project_not_found", result.string("error"))
        assertTrue(chats.list().isEmpty())
    }

    private fun args(vararg fields: Pair<String, String>): JsonObject = JsonObject(fields.associate { (key, value) -> key to JsonPrimitive(value) })

    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
}

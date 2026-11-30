package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.chat.ui.ChatTarget
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.task.TriggerRuntime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MikaPlanFileToolsDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp

    @Test fun pausesAndResumesAnExistingPlanAndRereadsItsSavedState() = runBlocking {
        val conversationId = app.conversations.newConversation()
        val id = UUID.randomUUID().toString()
        val nextAt = System.currentTimeMillis() + 86_400_000
        val plan = TriggerDefinition(id, conversationId, "Test plan $id", nextAt, intervalMs = 86_400_000)
        val tool = MikaPlanFileTools(app, app.conversations.newConversation())
        val args = buildJsonObject { put("plan_id", id) }
        try {
            TriggerRuntime.schedule(app, plan)
            val listed = tool.call("mika_list_plans", buildJsonObject { put("query", id) })
            val record = listed.getValue("plans").jsonArray.single().jsonObject
            assertEquals(id, record.getValue("plan_id").jsonPrimitive.content)
            assertEquals(MikaResourceLink.Plan(id).url(), record.getValue("url").jsonPrimitive.content)

            val pause = tool.call("mika_pause_plan", args)
            assertTrue(pause.flag("ok"))
            assertTrue(pause.flag("changed"))
            assertFalse(pause.getValue("plan").jsonObject.flag("enabled"))
            assertFalse(TriggerRuntime.list(app).single { it.id == id }.enabled)

            val repeat = tool.call("mika_pause_plan", args)
            assertTrue(repeat.flag("ok"))
            assertFalse(repeat.flag("changed"))

            val resume = tool.call("mika_resume_plan", args)
            assertTrue(resume.flag("ok"))
            assertTrue(resume.flag("changed"))
            assertTrue(resume.getValue("plan").jsonObject.flag("enabled"))
            assertEquals(plan, TriggerRuntime.list(app).single { it.id == id })
            assertTrue(TriggerRuntime.snapshot(app).windows.none { it.triggerId == id })
        } finally {
            TriggerRuntime.remove(app, id)
        }
    }

    @Test fun reportsARecordedFileWithStableIdentityAndCurrentAvailability() = runBlocking {
        val conversationId = app.conversations.newConversation()
        val name = "test-agent-file-${UUID.randomUUID()}.txt"
        val workspace = SandboxDirs(app).workspace(WorkspaceKey.Conversation(conversationId))
        val file = File(workspace, "inbox/$name")
        val args = buildJsonObject { put("query", name) }
        val tool = MikaPlanFileTools(app, app.conversations.newConversation())
        try {
            file.parentFile!!.mkdirs()
            file.writeText("test file")
            val message = AttachmentLines.compose("Inspect saved file", listOf("/workspace/inbox/$name" to "9 B"))
            app.conversations.append(conversationId, Turn(message, "Done", "succeeded", atMs = System.currentTimeMillis()))

            val found = tool.call("mika_find_files", args).getValue("files").jsonArray.single().jsonObject
            assertTrue(found.flag("available"))
            assertEquals(MikaResourceLink.Chat(conversationId, ChatTarget.Message(0, null)).url(),
                found.getValue("url").jsonPrimitive.content)

            assertTrue(file.delete())
            val removed = tool.call("mika_find_files", args).getValue("files").jsonArray.single().jsonObject
            assertFalse(removed.flag("available"))
            assertEquals(found["file_id"], removed["file_id"])
        } finally {
            app.conversations.delete(conversationId)
            workspace.deleteRecursively()
        }
    }

    private fun JsonObject.flag(name: String): Boolean = getValue(name).jsonPrimitive.boolean
}

package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.chat.ui.ChatTarget
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.general.MikaProductOperations
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.settings.DeviceDirectoryStore
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.TriggerRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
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

    @Test fun fileIdReadsTheOriginalRecordedFileWithPermissionAndUnicodePaging() = runBlocking {
        val conversationId = app.conversations.newConversation()
        val name = "test-library-file-$conversationId.txt"
        val workspace = SandboxDirs(app).workspace(WorkspaceKey.Conversation(conversationId))
        val file = File(workspace, "inbox/$name")
        val flags = FeatureFlags.get(app)
        val priorPermission = flags.selfOperate()
        val tool = app.appToolPort(conversationId, allowWrites = false)
        try {
            file.parentFile!!.mkdirs()
            file.writeText("a😀bc")
            val message = AttachmentLines.compose("Inspect saved file", listOf("/workspace/inbox/$name" to "7 B"))
            app.conversations.append(conversationId, Turn(message, "Done", "succeeded", atMs = System.currentTimeMillis()))
            val found = tool.call("mika_find_files", buildJsonObject { put("query", name) })
                .getValue("files").jsonArray.single().jsonObject
            val id = found.getValue("file_id").jsonPrimitive.content
            suspend fun read(offset: Int) = tool.call("mika_read_library_file", buildJsonObject {
                put("file_id", id)
                put("offset", offset)
                put("limit", 2)
            })

            flags.setSelfOperate(false)
            assertEquals("self_operate_required", read(0).getValue("error").jsonPrimitive.content)
            flags.setSelfOperate(true)
            val first = read(0)
            assertEquals(Untrusted.wrap("a"), first.getValue("text").jsonPrimitive.content)
            val next = first.getValue("next_offset").jsonPrimitive.int
            assertEquals(1, next)
            val second = read(next)
            assertEquals(Untrusted.wrap("😀"), second.getValue("text").jsonPrimitive.content)
            assertEquals("invalid_offset", read(2).getValue("error").jsonPrimitive.content)

            assertTrue(file.delete())
            assertEquals("file_unavailable", read(0).getValue("error").jsonPrimitive.content)
        } finally {
            flags.setSelfOperate(priorPermission)
            app.conversations.delete(conversationId)
            workspace.deleteRecursively()
        }
    }

    @Test fun directoryHintToolRequiresUserApprovalAndDoesNotAuthorizeTheNewPath() = runBlocking {
        val app = app
        val conversation = app.conversations.newConversation()
        val flags = FeatureFlags.get(app)
        val oldOperate = flags.selfOperate()
        val oldConfig = flags.selfConfig()
        val oldFiles = flags.deviceFiles()
        val path = "/sdcard/Mika-directory-tool-${UUID.randomUUID()}"
        val store = DeviceDirectoryStore.get(app)
        val port = app.appToolPort(conversation, allowWrites = true)
        val addArgs = buildJsonObject {
            put("path", "$path/")
            put("name", "Temporary test hint")
        }
        suspend fun approve(request: JsonObject): JsonObject {
            assertEquals("awaiting_user", request.str("status"))
            val id = request.str("approval_id")
            app.productApprovals.resolveFromUi(id, true)
            val args = buildJsonObject { put("approval_id", id) }
            return withTimeout(10_000) {
                var response = port.call(MikaProductOperations.RECEIPT, args)
                while (response.str("status") == "running") {
                    delay(10)
                    response = port.call(MikaProductOperations.RECEIPT, args)
                }
                assertEquals("finished", response.str("status"))
                response.getValue("result").jsonObject
            }
        }
        try {
            assertEquals("file_library", MikaProductOperations.domainFor("mika_add_directory_hint"))
            assertTrue(MikaProductOperations.requiresWrite("mika_add_directory_hint"))
            assertTrue(MikaProductOperations.requiresWrite("mika_change_folder_scope"))
            flags.setSelfOperate(true)
            flags.setSelfConfig(false)
            flags.setDeviceFiles(true)
            assertEquals("self_config_required", port.call("mika_add_directory_hint", addArgs).str("error"))
            flags.setSelfConfig(true)

            val pending = port.call("mika_add_directory_hint", addArgs)
            assertTrue(store.directories().none { it.path == path })
            val added = approve(pending)
            val saved = added.getValue("directory").jsonObject
            val hintId = saved.str("hint_id")
            assertEquals(path, saved.str("path"))
            assertFalse(saved.flag("authorized"))
            assertFalse(store.directories().single { it.path == path }.allowed)

            val listed = port.call("mika_device_directories", buildJsonObject {})
                .getValue("directories").jsonArray.map { it.jsonObject }.single { it.str("path") == path }
            assertEquals(hintId, listed.str("hint_id"))
            val deleteByPath = port.call("mika_delete_directory_hint", buildJsonObject { put("hint_id", path) })
            assertEquals("directory_hint_not_found", deleteByPath.str("error"))
            val deleted = approve(port.call("mika_delete_directory_hint", buildJsonObject { put("hint_id", hintId) }))
            assertEquals("directory_hint_deleted", deleted.str("status"))
            assertTrue(store.directories().none { it.path == path })
        } finally {
            store.remove(path)
            flags.setDeviceFiles(oldFiles)
            flags.setSelfConfig(oldConfig)
            flags.setSelfOperate(oldOperate)
            app.conversations.delete(conversation)
        }
    }

    private fun JsonObject.flag(name: String): Boolean = getValue(name).jsonPrimitive.boolean
    private fun JsonObject.str(name: String): String = getValue(name).jsonPrimitive.content
}

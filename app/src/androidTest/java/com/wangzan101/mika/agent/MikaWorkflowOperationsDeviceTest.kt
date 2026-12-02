package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.SavedChecklistStore
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.KeystoreKeyCipher
import com.wangzan101.mika.settings.RecommendedTaskStore
import com.wangzan101.mika.workflow.WorkflowStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaWorkflowOperationsDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp

    @Test fun workflowToolsUseSharedTemplatesAndRespectWritePermissions() = runBlocking {
        val store = app.workflows.store
        withContext(Dispatchers.IO) { store.load() }
        assumeTrue("A free workflow template slot is required", store.data.value.templates.size < WorkflowStore.MAX_TEMPLATES)
        val title = "Agent workflow ${UUID.randomUUID()}"
        val conversationId = app.conversations.newConversation()
        val readOnly = app.appToolPort(conversationId, allowWrites = false)
        val writable = app.appToolPort(conversationId, allowWrites = true)
        val flags = FeatureFlags.get(app)
        val originalPermission = flags.selfConfig()
        val list = buildJsonObject { put("op", "list_templates") }
        val create = buildJsonObject {
            put("op", "create_template")
            put("title", title)
            putJsonArray("steps") {
                addJsonObject {
                    put("title", "Read the note")
                    put("instruction", "Summarize the first paragraph.")
                }
                addJsonObject {
                    put("title", "Make a checklist")
                    put("instruction", "Convert the summary into a checklist.")
                }
            }
        }
        try {
            flags.setSelfConfig(false)
            assertEquals(JsonPrimitive(true), readOnly.call("mika_workflows", list)["ok"])
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_manage_workflow", create)["error"])
            assertEquals(JsonPrimitive("authorization_required"), writable.call("mika_manage_workflow", create)["error"])
            assertTrue(store.data.value.templates.none { it.title == title })

            flags.setSelfConfig(true)
            val created = writable.call("mika_manage_workflow", create)
            assertEquals(created.toString(), JsonPrimitive(true), created["ok"])
            val saved = store.data.value.templates.single { it.title == title }
            val receipt = created.getValue("template").jsonObject
            assertEquals(JsonPrimitive(saved.id), receipt["id"])
            assertEquals(JsonPrimitive(saved.revision), receipt["revision"])
            assertEquals(listOf("Read the note", "Make a checklist"), saved.steps.map { it.title })
            val templates = readOnly.call("mika_workflows", list).getValue("templates").jsonArray
            assertTrue(templates.any { it.jsonObject["id"] == JsonPrimitive(saved.id) })
        } finally {
            flags.setSelfConfig(originalPermission)
            withContext(Dispatchers.IO) {
                store.data.value.templates.filter { it.title == title }.forEach { store.deleteTemplate(it.id, it.revision) }
            }
        }
    }

    @Test fun savedChecklistToolsPublishARevisionToTheUiStore() = runBlocking {
        val store = app.savedChecklists
        assumeTrue("The checklist store must be readable", withContext(Dispatchers.IO) { store.load() })
        assumeTrue("A free checklist slot is required", store.items.value.size < SavedChecklistStore.MAX_LISTS)
        val title = "Agent checklist ${UUID.randomUUID()}"
        val body = "- Check the notes\n- Save the summary"
        val conversationId = app.conversations.newConversation()
        val sourceRunId = UUID.randomUUID().toString()
        val port = app.appToolPort(conversationId, allowWrites = true)
        val flags = FeatureFlags.get(app)
        val originalPermission = flags.selfConfig()
        val create = buildJsonObject {
            put("op", "create")
            put("title", title)
            put("body", body)
        }
        try {
            flags.setSelfConfig(true)
            val created = port.call("mika_manage_checklist", create)
            assertEquals(created.toString(), JsonPrimitive(true), created["ok"])
            val saved = store.items.value.single { it.current.title == title }
            val receipt = created.getValue("checklist").jsonObject
            assertEquals(JsonPrimitive(saved.id), receipt["id"])
            assertEquals(JsonPrimitive(saved.current.version), receipt["version"])
            assertEquals(body, saved.current.body)
            val items = port.call("mika_checklists", buildJsonObject { put("op", "list") }).getValue("checklists").jsonArray
            assertTrue(items.any { it.jsonObject["id"] == JsonPrimitive(saved.id) })

            val changedBody = "$body\n- Review the result"
            withContext(Dispatchers.IO) {
                app.conversations.append(conversationId, Turn("Add a review step", changedBody, "succeeded", runId = sourceRunId))
            }
            val update = buildJsonObject {
                put("op", "update")
                put("id", saved.id)
                put("expected_version", saved.current.version)
                put("title", title)
                put("body", changedBody)
                put("source_run_id", sourceRunId)
            }
            assertEquals(JsonPrimitive(true), port.call("mika_manage_checklist", update)["ok"])
            assertEquals(JsonPrimitive(false), port.call("mika_manage_checklist", update)["ok"])
            val read = port.call("mika_checklists", buildJsonObject {
                put("op", "read")
                put("id", saved.id)
                put("include_source", true)
            }).getValue("revision").jsonObject
            assertEquals(JsonPrimitive(conversationId), read["source_conversation_id"])
            assertEquals(JsonPrimitive("r0"), read["source_message_key"])

            withContext(Dispatchers.IO) {
                val reopened = SavedChecklistStore(
                    File(app.filesDir, SavedChecklistStore.FILE),
                    KeystoreKeyCipher("mika-saved-checklists"),
                )
                assertTrue(reopened.load())
                val revisions = reopened.items.value.single { it.id == saved.id }.revisions
                assertEquals(listOf(changedBody, body), revisions.map { it.body })
                assertEquals(JsonPrimitive(Untrusted.wrap(checkNotNull(revisions.first().source).text)), read["source_text"])
            }
        } finally {
            flags.setSelfConfig(originalPermission)
            withContext(Dispatchers.IO) {
                store.items.value.filter { it.current.title == title }.forEach { assertNull(store.delete(it.id, it.current.version)) }
                app.conversations.delete(conversationId)
            }
        }
    }

    @Test fun recommendedTaskToolsReadTheTemplateTheySave() = runBlocking {
        val store = app.recommendedTasks
        val title = "Agent recommendation ${UUID.randomUUID()}"
        val prompt = "Summarize the notes without sending them."
        val port = app.appToolPort(app.conversations.newConversation(), allowWrites = true)
        val list = port.call("mika_recommended_tasks", buildJsonObject { put("op", "list") })
        assertEquals(JsonPrimitive(true), list["ok"])
        assertFalse(store.unreadable.value)
        assumeTrue("A free recommendation slot is required", store.tasks.value.size < RecommendedTaskStore.MAX_TASKS)
        val flags = FeatureFlags.get(app)
        val originalPermission = flags.selfConfig()
        try {
            flags.setSelfConfig(true)
            val args = buildJsonObject {
                put("op", "create")
                put("title", title)
                put("prompt", prompt)
            }
            val created = port.call("mika_manage_recommended_task", args)
            assertEquals(created.toString(), JsonPrimitive(true), created["ok"])
            val saved = store.tasks.value.single { it.title == title }
            assertEquals(prompt, saved.prompt)
            val receipt = created.getValue("task").jsonObject
            assertEquals(JsonPrimitive(saved.id), receipt["id"])
            val read = port.call("mika_recommended_tasks", buildJsonObject {
                put("op", "read")
                put("id", saved.id)
            })
            assertEquals(receipt, read.getValue("task").jsonObject)
        } finally {
            flags.setSelfConfig(originalPermission)
            withContext(Dispatchers.IO) {
                store.tasks.value.filter { it.title == title }.forEach { assertNull(store.delete(it.id)) }
            }
        }
    }
}

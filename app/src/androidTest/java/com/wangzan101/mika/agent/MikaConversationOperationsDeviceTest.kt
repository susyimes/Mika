package com.wangzan101.mika.agent

import android.content.ContentUris
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.core.agent.NoticeTurn
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.general.MikaProductOperations
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaConversationOperationsDeviceTest {
    @Test fun savedChatOperationsUseSharedStateAndRespectTranscriptAuthority() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val token = UUID.randomUUID().toString()
        val keyword = "Fixture${token.take(8)}"
        val id = app.conversations.newConversation()
        val notice = app.conversations.newConversation()
        val opened = withContext(Dispatchers.Main.immediate) { app.chat.ui.value.conversationId }
        val editable = app.appToolPort(id, allowWrites = true)
        val reader = app.appToolPort(id, allowWrites = false)
        val fixtures = mutableSetOf(id, notice)
        try {
            withContext(Dispatchers.IO) {
                app.conversations.append(id, Turn("Check the $keyword", "Initial answer", "succeeded", runId = token))
                app.conversations.append(id, Turn("Follow up", "Second answer", "succeeded", runId = "$token-next"))
                app.conversations.append(notice, Turn("", "Private $keyword", "succeeded", runId = NoticeTurn.RUN_PREFIX + token))
                app.conversations.append(notice, Turn("Quote of $keyword", "Notice discussion", "succeeded"))
            }
            assertEquals("conversations", MikaProductOperations.domainFor("mika_conversations"))
            assertTrue(MikaProductOperations.requiresWrite("mika_manage_conversation"))
            val search = reader.call("mika_conversations", input("search", "query" to keyword))
            val hits = search.getValue("hits").jsonArray.map { it.jsonObject }
            assertEquals(listOf(JsonPrimitive(id)), hits.map { it.getValue("conversation").jsonObject["conversation_id"] })
            assertEquals(MikaResourceLink.Chat(id).url(), hits.single().getValue("conversation").jsonObject["url"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive("conversation_not_found"), reader.call("mika_conversations", input("read", "conversation_id" to notice))["error"])
            val anchored = reader.call("mika_conversations", JsonObject(input("read") + ("turn_index" to JsonPrimitive(1))))
            assertEquals(JsonPrimitive("$token-next"), anchored.getValue("turns").jsonArray.single().jsonObject["run_id"])

            val append = input("append", "conversation_id" to id, "message" to "Agent fixture reply", "request_id" to token)
            assertEquals(JsonPrimitive("permission_denied"), reader.call("mika_manage_conversation", append)["error"])
            assertEquals(JsonPrimitive("saved"), editable.call("mika_manage_conversation", append)["status"])
            assertEquals(JsonPrimitive("unchanged"), editable.call("mika_manage_conversation", append)["status"])
            assertEquals(JsonPrimitive("request_conflict"), editable.call("mika_manage_conversation",
                JsonObject(append + ("message" to JsonPrimitive("Different reply"))))["error"])
            assertEquals(1, app.conversations.turns(id).count { it.outcome == "Agent fixture reply" && it.userText.isEmpty() })

            val title = "Fixture title $keyword"
            val rename = input("rename", "conversation_id" to id, "title" to title)
            assertEquals(JsonPrimitive(true), editable.call("mika_manage_conversation", rename)["changed"])
            assertEquals(title, app.conversations.title(id))
            val pin = JsonObject(input("pin", "conversation_id" to id) + ("pinned" to JsonPrimitive(true)))
            assertEquals(JsonPrimitive(true), editable.call("mika_manage_conversation", pin)["changed"])
            assertNotNull(app.conversations.pinnedAt(id))
            assertEquals(JsonPrimitive(true), editable.call("mika_manage_conversation", input("archive", "conversation_id" to id))["changed"])
            assertNotNull(app.conversations.archivedAt(id))
            val archivedAppend = JsonObject(append + ("request_id" to JsonPrimitive("$token-archived")))
            assertEquals(JsonPrimitive("conversation_archived"), editable.call("mika_manage_conversation", archivedAppend)["error"])
            assertEquals(JsonPrimitive(true), editable.call("mika_manage_conversation", input("restore", "conversation_id" to id))["changed"])
            assertNull(app.conversations.archivedAt(id))
            assertNotNull(app.conversations.pinnedAt(id))

            val branch = JsonObject(input("branch", "conversation_id" to id, "run_id" to token) + ("turn_index" to JsonPrimitive(0)))
            assertEquals(JsonPrimitive("stale_turn"), editable.call("mika_manage_conversation",
                JsonObject(branch + ("run_id" to JsonPrimitive("old-id"))))["error"])
            val child = editable.call("mika_manage_conversation", branch).getValue("conversation_id").jsonPrimitive.content
            fixtures += child
            assertEquals(id, app.conversations.branchOrigin(child)?.parentId)
            assertEquals(1, app.conversations.turns(child).size)
            assertEquals(opened, withContext(Dispatchers.Main.immediate) { app.chat.ui.value.conversationId })
            val retry = JsonObject(input("retry_from", "conversation_id" to id, "run_id" to "$token-next") + ("turn_index" to JsonPrimitive(1)))
            val draft = editable.call("mika_manage_conversation", retry)
            assertEquals(JsonPrimitive("draft_prepared"), draft["status"])
            val prepared = draft.getValue("conversation_id").jsonPrimitive.content
            fixtures += prepared
            assertEquals(false, app.conversations.branchOrigin(prepared)?.afterTurn)
            assertEquals(1, app.conversations.turns(prepared).size)

            val batch = JsonArray(listOf(JsonPrimitive(child), JsonPrimitive(prepared)))
            assertEquals(batch, editable.call("mika_batch_conversations",
                JsonObject(input("archive") + ("conversation_ids" to batch)))["changed_ids"])
            assertNotNull(app.conversations.archivedAt(child))
            assertNotNull(app.conversations.archivedAt(prepared))
            assertEquals(batch, editable.call("mika_batch_conversations",
                JsonObject(input("restore") + ("conversation_ids" to batch)))["changed_ids"])
        } finally {
            withContext(Dispatchers.IO + NonCancellable) { fixtures.forEach(app.conversations::delete) }
        }
    }

    @Test fun approvedExportUsesTheNativeExporterAndWritesDownloads() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val id = app.conversations.newConversation()
        val filename = "Mika-chat-${id.take(12)}.json"
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val nameColumn = MediaStore.Downloads.DISPLAY_NAME
        val idColumn = MediaStore.Downloads._ID
        val port = app.appToolPort(id, allowWrites = true)
        var pending: String? = null
        fun fixtureUri() = app.contentResolver.query(collection, arrayOf(idColumn), "$nameColumn=?", arrayOf(filename), null)?.use {
            if (it.moveToFirst()) ContentUris.withAppendedId(collection, it.getLong(0)) else null
        }
        try {
            withContext(Dispatchers.IO) {
                app.conversations.append(id, Turn("Export sample", "Exported fixture answer", "succeeded"))
            }
            val args = JsonObject(mapOf("conversation_id" to JsonPrimitive(id), "format" to JsonPrimitive("json")))
            val request = port.call("mika_export_conversation", args)
            assertEquals(JsonPrimitive("awaiting_user"), request["status"])
            val approvalId = request.getValue("approval_id").jsonPrimitive.content
            pending = approvalId
            assertNull(withContext(Dispatchers.IO) { fixtureUri() })
            app.productApprovals.resolveFromUi(approvalId, true)
            val result = withTimeout(10_000) {
                var value: JsonObject
                do {
                    delay(20)
                    value = port.call(MikaProductOperations.RECEIPT, JsonObject(mapOf("approval_id" to JsonPrimitive(approvalId))))
                } while (value["status"] == JsonPrimitive("running"))
                value
            }
            assertEquals(JsonPrimitive("finished"), result["status"])
            assertEquals(JsonPrimitive("Download/Mika/$filename"), result["result"]?.jsonObject?.get("saved_as"))
            val rendered = withContext(Dispatchers.IO) {
                fixtureUri()?.let { app.contentResolver.openInputStream(it)?.bufferedReader()?.use { reader -> reader.readText() } }
            }
            assertTrue(rendered.orEmpty().contains("Exported fixture answer"))
        } finally {
            pending?.let { app.productApprovals.resolveFromUi(it, false) }
            withContext(Dispatchers.IO + NonCancellable) {
                fixtureUri()?.let { app.contentResolver.delete(it, null, null) }
                app.conversations.delete(id)
            }
        }
    }

    @Test fun projectRemovalRequiresApprovalOfItsExactMembership() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val token = UUID.randomUUID().toString()
        val (project, other) = withContext(Dispatchers.IO) {
            app.projects.create("Removal fixture $token").getOrThrow() to
                app.projects.create("Unaffected fixture $token").getOrThrow()
        }
        val contextId = app.conversations.newConversation()
        val writable = app.appToolPort(contextId, allowWrites = true)
        val readOnly = app.appToolPort(contextId, allowWrites = false)
        val args = JsonObject(mapOf("project_id" to JsonPrimitive(project.id), "scope" to JsonPrimitive("project_and_chats")))
        val workspace = SandboxDirs(app).workspace(WorkspaceKey.Project(project.id))
        var pending: String? = null
        try {
            val (member, unaffected) = withContext(Dispatchers.IO) {
                workspace.mkdirs()
                File(workspace, "fixture.txt").writeText("Project fixture")
                checkNotNull(app.conversations.startSideChat("Member fixture", "Project message", project.id)) to
                    checkNotNull(app.conversations.startSideChat("Unchanged fixture", "Other project message", other.id))
            }
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_remove_project", args)["error"])
            assertEquals(JsonPrimitive("invalid_scope"), writable.call("mika_remove_project", JsonObject(args - "scope"))["error"])
            suspend fun request(): String {
                val output = writable.call("mika_remove_project", args)
                assertEquals(JsonPrimitive("awaiting_user"), output["status"])
                return output.getValue("approval_id").jsonPrimitive.content.also { pending = it }
            }
            suspend fun complete(id: String): JsonObject {
                app.productApprovals.resolveFromUi(id, true)
                val receipt = JsonObject(mapOf("approval_id" to JsonPrimitive(id)))
                return withTimeout(10_000) {
                    var value = writable.call(MikaProductOperations.RECEIPT, receipt)
                    while (value["status"] == JsonPrimitive("running")) {
                        delay(20)
                        value = writable.call(MikaProductOperations.RECEIPT, receipt)
                    }
                    value.getValue("result").jsonObject
                }
            }

            val staleApproval = request()
            assertTrue(app.conversations.exists(member))
            val added = withContext(Dispatchers.IO) {
                checkNotNull(app.conversations.startSideChat("New member fixture", "Added during approval", project.id))
            }
            assertEquals(JsonPrimitive("stale_target"), complete(staleApproval)["error"])
            assertNotNull(app.projects.get(project.id))
            assertTrue(app.conversations.exists(member))
            assertTrue(app.conversations.exists(added))
            assertTrue(workspace.isDirectory)

            val result = complete(request())
            assertEquals(JsonPrimitive("deleted"), result["status"])
            assertEquals(JsonPrimitive(2), result["affected_chat_count"])
            assertNull(app.projects.get(project.id))
            assertFalse(app.conversations.exists(member))
            assertFalse(app.conversations.exists(added))
            assertFalse(workspace.exists())
            assertNotNull(app.projects.get(other.id))
            assertTrue(app.conversations.exists(unaffected))
        } finally {
            pending?.let { app.productApprovals.resolveFromUi(it, false) }
            withContext(Dispatchers.IO + NonCancellable) {
                if (app.projects.get(project.id) != null) app.projectDeleter.delete(project.id)
                app.projectDeleter.delete(other.id)
            }
        }
    }

    @Test fun deletionWaitsForHumanApprovalAndReportsVerifiedResult() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val id = app.conversations.newConversation()
        val port = app.appToolPort(id, allowWrites = true)
        val delete = input("delete", "conversation_id" to id)
        var pending: String? = null
        try {
            withContext(Dispatchers.IO) { app.conversations.append(id, Turn("Delete confirmation fixture", "Test", "succeeded")) }
            suspend fun request(): String {
                val receipt = port.call("mika_manage_conversation", delete)
                assertEquals(JsonPrimitive("awaiting_user"), receipt["status"])
                assertEquals(JsonPrimitive(false), receipt["changed"])
                assertTrue(app.conversations.exists(id))
                return receipt.getValue("approval_id").jsonPrimitive.content.also { pending = it }
            }
            suspend fun receipt(approvalId: String) = port.call(MikaProductOperations.RECEIPT,
                JsonObject(mapOf("approval_id" to JsonPrimitive(approvalId))))
            val decline = request()
            app.productApprovals.resolveFromUi(decline, false)
            assertEquals(JsonPrimitive("declined"), receipt(decline)["status"])
            assertTrue(app.conversations.exists(id))
            val approve = request()
            app.productApprovals.resolveFromUi(approve, true)
            val result = withTimeout(10_000) {
                var snapshot = receipt(approve)
                while (snapshot["status"] == JsonPrimitive("running")) {
                    delay(20)
                    snapshot = receipt(approve)
                }
                snapshot
            }
            assertEquals(JsonPrimitive("finished"), result["status"])
            assertEquals(JsonPrimitive("deleted"), result["result"]?.jsonObject?.get("status"))
            assertFalse(app.conversations.exists(id))
        } finally {
            pending?.let { app.productApprovals.resolveFromUi(it, false) }
            withContext(Dispatchers.IO + NonCancellable) { if (app.conversations.exists(id)) app.conversations.delete(id) }
        }
    }

    private fun input(operation: String, vararg extra: Pair<String, String>) =
        JsonObject((listOf("op" to operation) + extra).associate { (key, value) -> key to JsonPrimitive(value) })
}

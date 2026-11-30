package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.Attendance
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MikaAppToolsTest {
    private val pause = Part.ToolCall("pause", "mika_pause_plan", """{"plan_id":"local-plan"}""")
    private val runs = Part.ToolCall("search", "mika_find_runs", """{"query":"  next delivery  ","limit":4}""")
    private val run = RunSpec(RunId("run"), "goal", "thread")

    @Test fun attendedTaskCanReadAndPauseThroughTheSamePort() = runTest {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val tools = toolDispatcher(FakeScreen(), runSpec = run, mikaAppTools = MikaAppToolPort { name, args ->
            calls += name to args
            buildJsonObject { put("ok", true); put("receipt", name) }
        }, mikaAppWrites = true)

        assertEquals(JsonPrimitive(true), tools.execute(runs, ActionPass()).content["ok"])
        assertEquals(JsonPrimitive("mika_pause_plan"), tools.execute(pause, ActionPass()).content["receipt"])
        assertEquals(listOf(
            runs.name to buildJsonObject { put("query", "next delivery"); put("limit", 4) },
            pause.name to buildJsonObject { put("plan_id", "local-plan") },
        ), calls)
    }

    @Test fun readOnlyAndNonLocalRunsNeverReachTheWritePort() = runTest {
        val port = MikaAppToolPort { _, _ -> error("disabled tool reached host") }
        val spec = run.copy(readOnly = true)
        val tools = toolDispatcher(FakeScreen(), runSpec = spec, mikaAppTools = port, mikaAppWrites = true)
        assertTrue(tools.definitions().any { it.name == runs.name })
        assertFalse(tools.definitions().any { it.name == pause.name })
        assertEquals(JsonPrimitive(false), tools.execute(pause, ActionPass()).content["ok"])
        val catalog = tools.execute(Part.ToolCall("catalog", "mika_capabilities", "{}"), ActionPass()).content
        assertTrue(JsonPrimitive(runs.name) in catalog["current_tools"] as JsonArray)
        assertFalse(JsonPrimitive(pause.name) in catalog["current_tools"] as JsonArray)
        assertTrue(JsonPrimitive("mika_list_projects") in catalog["current_tools"] as JsonArray)
        assertFalse(JsonPrimitive("mika_create_project") in catalog["current_tools"] as JsonArray)
        assertFalse(JsonPrimitive("mika_start_project_chat") in catalog["current_tools"] as JsonArray)
        assertTrue(JsonPrimitive("mika_list_apps") in catalog["current_tools"] as JsonArray)
        assertTrue(JsonPrimitive("mika_read_app") in catalog["current_tools"] as JsonArray)
        assertTrue(JsonPrimitive("mika_test_app") in catalog["current_tools"] as JsonArray)
        assertFalse(JsonPrimitive("mika_create_app") in catalog["current_tools"] as JsonArray)
        assertFalse(JsonPrimitive("mika_update_app") in catalog["current_tools"] as JsonArray)
        assertFalse(JsonPrimitive("mika_delete_app") in catalog["current_tools"] as JsonArray)

        val otherContexts = listOf(RunProvenance(RunOrigin.Ui, Attendance.Unattended), RunProvenance(RunOrigin.Mcp))
        for (provenance in otherContexts) {
            val remote = toolDispatcher(FakeScreen(), runSpec = run.copy(provenance = provenance), mikaAppTools = port, mikaAppWrites = true)
            assertFalse(remote.definitions().any { it.name == runs.name || it.name == pause.name })
            assertEquals(JsonPrimitive(false), remote.execute(runs, ActionPass()).content["ok"])
        }
    }

    @Test fun directDeskValidationAndAuthorizationUseTheSameDefinitions() = runTest {
        val port = MikaAppToolPort { _, _ -> error("invalid or forbidden tool reached host") }
        val invalid = MikaAppTools.fromDesk(runs.name, JsonObject(mapOf("limit" to JsonPrimitive(26))), port, false, false)
        val denied = MikaAppTools.fromDesk(pause.name, JsonObject(mapOf("plan_id" to JsonPrimitive("local-plan"))), port, false, false)
        val automatic = MikaAppTools.fromDesk(runs.name, JsonObject(emptyMap()), null, false, false)

        assertEquals(JsonPrimitive("invalid_arguments"), invalid?.content?.get("error"))
        assertEquals(JsonPrimitive("mika_tool_unavailable"), denied?.content?.get("error"))
        assertEquals(JsonPrimitive("mika_tool_unavailable"), automatic?.content?.get("error"))
    }

    @Test fun projectToolsKeepTheMemberScopeAndValidateOpeningMessages() = runTest {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val port = MikaAppToolPort { name, args ->
            calls += name to args
            buildJsonObject { put("ok", true) }
        }
        val members = buildJsonObject { put("project_id", " local-project "); put("query", " notes "); put("limit", 3) }
        val read = MikaAppTools.fromDesk("mika_list_projects", members, port, writes = false, sideChats = false)
        val open = buildJsonObject { put("project_id", "local-project"); put("message", " Opening details ") }
        val start = MikaAppTools.fromDesk("mika_start_project_chat", open, port, writes = true, sideChats = false)
        val denied = MikaAppTools.fromDesk("mika_start_project_chat", open, port, writes = false, sideChats = false)
        val invalid = MikaAppTools.fromDesk("mika_list_projects", buildJsonObject { put("project_id", "../other") }, port, writes = true, sideChats = false)
        val missingOpening = MikaAppTools.fromDesk("mika_start_project_chat", buildJsonObject { put("project_id", "local-project") }, port, writes = true, sideChats = false)

        assertEquals(JsonPrimitive(true), read?.content?.get("ok"))
        assertEquals(JsonPrimitive(true), start?.content?.get("ok"))
        assertEquals(JsonPrimitive("mika_tool_unavailable"), denied?.content?.get("error"))
        assertEquals(JsonPrimitive("invalid_arguments"), invalid?.content?.get("error"))
        assertEquals(JsonPrimitive("invalid_arguments"), missingOpening?.content?.get("error"))
        assertEquals(listOf(
            "mika_list_projects" to buildJsonObject { put("project_id", "local-project"); put("query", "notes"); put("limit", 3) },
            "mika_start_project_chat" to buildJsonObject { put("project_id", "local-project"); put("message", "Opening details") },
        ), calls)
    }

    @Test fun miniAppSourcesKeepTheirExactDocumentAndAreBounded() = runTest {
        val html = "\n<!doctype html><html><body>Start</body></html>\n"
        val create = buildJsonObject {
            put("title", " Draft app ")
            put("html", html)
            put("description", " Quick test ")
            put("emoji", " 🧪 ")
        }
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val receipt = "mika://local/miniapp/app-id"
        val port = MikaAppToolPort { name, args ->
            calls += name to args
            buildJsonObject { put("ok", true); put("url", receipt) }
        }
        val accepted = MikaAppTools.fromDesk("mika_create_app", create, port, writes = true, sideChats = false)
        val denied = MikaAppTools.fromDesk("mika_create_app", create, port, writes = false, sideChats = false)
        val tooLarge = JsonObject(create + ("html" to JsonPrimitive("A".repeat(131073))))
        val invalid = MikaAppTools.fromDesk("mika_create_app", tooLarge, port, writes = true, sideChats = false)

        assertEquals(JsonPrimitive(receipt), accepted?.content?.get("url"))
        assertEquals(JsonPrimitive("mika_tool_unavailable"), denied?.content?.get("error"))
        assertEquals(JsonPrimitive("invalid_arguments"), invalid?.content?.get("error"))
        assertEquals(listOf("mika_create_app" to buildJsonObject {
            put("title", "Draft app")
            put("html", html)
            put("description", "Quick test")
            put("emoji", "🧪")
        }), calls)
    }

    @Test fun miniAppTitlesAndEmojiCanChangeIndependentlyOfSource() = runTest {
        val name = "mika_update_app"
        val identity = buildJsonObject {
            put("app_id", "0d260bc9-3dfb-4bf4-963c-a7b14d6edca4")
            put("revision", "a".repeat(64))
        }
        val calls = mutableListOf<JsonObject>()
        val port = MikaAppToolPort { operation, args ->
            assertEquals(name, operation)
            calls += args
            buildJsonObject { put("ok", true) }
        }
        val spec = MikaAppTools.specs(port, writes = true).single { it.name == name }
        val schema = Json.parseToJsonElement(spec.parametersJsonSchema).jsonObject
        assertEquals(JsonArray(listOf(JsonPrimitive("app_id"), JsonPrimitive("revision"))), schema["required"])
        assertTrue("emoji" in schema.getValue("properties").jsonObject)

        suspend fun update(field: String, value: JsonElement, writes: Boolean = true) =
            MikaAppTools.fromDesk(name, JsonObject(identity + (field to value)), port, writes, sideChats = false)?.content

        assertEquals(JsonPrimitive("mika_tool_unavailable"), update("title", JsonPrimitive("New title"), writes = false)?.get("error"))
        assertEquals(JsonPrimitive("invalid_arguments"), update("emoji", JsonNull)?.get("error"))
        assertEquals(JsonPrimitive("invalid_arguments"), update("emoji", JsonPrimitive("A".repeat(33)))?.get("error"))
        assertEquals(JsonPrimitive(true), update("title", JsonPrimitive(" New title "))?.get("ok"))
        assertEquals(JsonPrimitive(true), update("emoji", JsonPrimitive(" 🧭 "))?.get("ok"))
        assertEquals(JsonPrimitive(true), update("emoji", JsonPrimitive(""))?.get("ok"))
        assertEquals(listOf(
            JsonObject(identity + ("title" to JsonPrimitive("New title"))),
            JsonObject(identity + ("emoji" to JsonPrimitive("🧭"))),
            JsonObject(identity + ("emoji" to JsonPrimitive(""))),
        ), calls)
    }

    @Test fun miniAppDebugUsesBoundedReadAndTestWithWriteAuthorizationForUpdates() = runTest {
        val appId = "0d260bc9-3dfb-4bf4-963c-a7b14d6edca4"
        val revision = "a".repeat(64)
        val app = mapOf("app_id" to JsonPrimitive(appId))
        val read = JsonObject(app + mapOf("offset" to JsonPrimitive(8000), "limit" to JsonPrimitive(16000), "revision" to JsonPrimitive(revision)))
        val action = buildJsonObject { put("action", "click"); put("selector", "#spin") }
        val test = JsonObject(app + ("actions" to JsonArray(listOf(action))))
        val html = "\n<!doctype html><title>Spin</title>\n"
        val update = JsonObject(app + mapOf("revision" to JsonPrimitive(revision), "html" to JsonPrimitive(html), "description" to JsonPrimitive("")))
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val port = MikaAppToolPort { name, args ->
            calls += name to args
            buildJsonObject { put("ok", true) }
        }
        suspend fun call(name: String, args: JsonObject, writes: Boolean = false) =
            MikaAppTools.fromDesk(name, args, port, writes, sideChats = false)?.content

        assertEquals(JsonPrimitive(true), call("mika_read_app", read)?.get("ok"))
        assertEquals(JsonPrimitive(true), call("mika_test_app", test)?.get("ok"))
        assertEquals(JsonPrimitive("mika_tool_unavailable"), call("mika_update_app", update)?.get("error"))
        assertEquals(JsonPrimitive(true), call("mika_update_app", update, writes = true)?.get("ok"))
        assertEquals(JsonPrimitive("invalid_arguments"), call("mika_update_app", JsonObject(update - "revision"), writes = true)?.get("error"))
        assertEquals(JsonPrimitive("invalid_arguments"), call("mika_read_app", JsonObject(read + ("limit" to JsonPrimitive(16001))))?.get("error"))
        assertEquals(JsonPrimitive("invalid_arguments"), call("mika_test_app", JsonObject(test + ("actions" to JsonArray(List(13) { action }))))?.get("error"))
        assertEquals(listOf("mika_read_app" to read, "mika_test_app" to test, "mika_update_app" to update), calls)
    }

    @Test fun miniAppDeletionRequiresWriteAuthorizationAndTheCurrentRevision() = runTest {
        val name = "mika_delete_app"
        val appId = "0d260bc9-3dfb-4bf4-963c-a7b14d6edca4"
        val revision = "a".repeat(64)
        val arguments = buildJsonObject { put("app_id", appId); put("revision", revision) }
        val calls = mutableListOf<JsonObject>()
        val port = MikaAppToolPort { operation, args ->
            assertEquals(name, operation)
            calls += args
            buildJsonObject { put("ok", true) }
        }

        val catalog = MikaAppTools.fromDesk("mika_capabilities", JsonObject(emptyMap()), port, writes = true, sideChats = false)
        assertTrue(JsonPrimitive(name) in catalog?.content?.get("current_tools") as JsonArray)
        val denied = MikaAppTools.fromDesk(name, arguments, port, writes = false, sideChats = false)
        assertEquals(JsonPrimitive("mika_tool_unavailable"), denied?.content?.get("error"))
        val missingRevision = MikaAppTools.fromDesk(name, JsonObject(arguments - "revision"), port, writes = true, sideChats = false)
        assertEquals(JsonPrimitive("invalid_arguments"), missingRevision?.content?.get("error"))
        val valid = MikaAppTools.fromDesk(name, arguments, port, writes = true, sideChats = false)
        assertEquals(JsonPrimitive(true), valid?.content?.get("ok"))
        assertEquals(listOf(arguments), calls)
    }
}

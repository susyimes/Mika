package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaHouseToolsDeviceTest {
    @Test fun exposesRuntimeStatusAndKeepsProtectedFilesReadOnly() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val readOnly = app.appToolPort("house-tools-test", allowWrites = false)
        val writable = app.appToolPort("house-tools-test", allowWrites = true)
        val empty = JsonObject(emptyMap())
        val files = readOnly.call("mika_list_core_files", empty).getValue("files").jsonArray
        val entry = files.map { it.jsonObject }.single { it["name"] == JsonPrimitive("BIBLE.md") }
        assertEquals(JsonPrimitive(false), entry["editable"])
        val bible = buildJsonObject { put("name", "BIBLE.md") }
        val doc = readOnly.call("mika_read_core_file", bible).getValue("file").jsonObject
        assertEquals(entry["revision"], doc["revision"])
        assertTrue(doc.getValue("text").jsonPrimitive.content.startsWith(Untrusted.OPEN))

        val edit = buildJsonObject {
            put("name", "BIBLE.md")
            put("revision", doc.getValue("revision"))
            put("text", "Device test protected edit")
        }
        assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_save_core_file", edit)["error"])
        assertEquals(JsonPrimitive("read_only"), writable.call("mika_save_core_file", edit)["error"])
        assertEquals(doc, readOnly.call("mika_read_core_file", bible).getValue("file"))

        val current = app.dream.state()
        val state = readOnly.call("mika_dream_status", empty)
        assertEquals(JsonPrimitive(true), state["ok"])
        assertEquals(JsonPrimitive(current.enabled), state["enabled"])
        assertTrue(state.getValue("reports").jsonArray.size <= 5)
        val finalPage = readOnly.call("mika_dream_status", buildJsonObject { put("offset", 30) })
        assertTrue(finalPage.getValue("reports_total").jsonPrimitive.int in 0..30)
        assertTrue(finalPage.getValue("reports").jsonArray.isEmpty())
        assertEquals(JsonNull, finalPage["next_offset"])
        assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_run_dream", empty)["error"])
    }

    @Test fun requiresUserAuthorizationForCoreEditsAndPersistentDreamChanges() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val port = app.appToolPort("house-authorization-test", allowWrites = true)
        val flags = FeatureFlags.get(app)
        val restore = flags.selfConfig()
        val original = withContext(Dispatchers.IO) { checkNotNull(app.coreFiles.read("PERSONA.md")) }
        val edit = buildJsonObject {
            put("name", original.name)
            put("revision", original.revision)
            put("text", original.text)
        }
        val approval = buildJsonObject {
            put("report_id", "0d260bc9-3dfb-4bf4-963c-a7b14d6edca4")
            put("approve", true)
        }
        val enable = buildJsonObject { put("enabled", true) }
        try {
            flags.setSelfConfig(false)
            val protectedEdit = JsonObject(edit + ("name" to JsonPrimitive("BIBLE.md")))
            assertEquals(JsonPrimitive("read_only"), port.call("mika_save_core_file", protectedEdit)["error"])
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_save_core_file", edit)["error"])
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_set_dream", enable)["error"])
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_review_dream", approval)["error"])
            val dismiss = JsonObject(approval + ("approve" to JsonPrimitive(false)))
            assertEquals(JsonPrimitive("not_found"), port.call("mika_review_dream", dismiss)["error"])

            flags.setSelfConfig(true)
            val receipt = port.call("mika_save_core_file", edit)
            assertEquals(JsonPrimitive(true), receipt["ok"])
            assertEquals(JsonPrimitive(original.revision), receipt.getValue("file").jsonObject["revision"])
        } finally {
            flags.setSelfConfig(restore)
        }
    }
}

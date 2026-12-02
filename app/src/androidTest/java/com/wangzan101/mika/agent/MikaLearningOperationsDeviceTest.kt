package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.learn.memory.MemoryKind
import com.wangzan101.mika.core.learn.memory.MemorySource
import com.wangzan101.mika.core.learn.memory.MemoryStatus
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaLearningOperationsDeviceTest {
    @Test fun discoversPendingMemoryAndAppliesOnlyTheConfirmedRevision() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val flags = FeatureFlags.get(app)
        val oldPermission = flags.selfConfig()
        val settings = app.memory.settings()
        val oldMemorySetting = settings.switches.value.useMemory
        val store = withContext(Dispatchers.IO) { app.memory.store() }
        val pending = withContext(Dispatchers.IO) {
            store.add(MemoryKind.procedure, "Check the draft before publishing", emptyList(),
                MemorySource(type = "manual", atMs = store.clock())).getOrThrow().item
        }
        val write = app.appToolPort("learning-tool-test", allowWrites = true)
        val readOnly = app.appToolPort("learning-tool-test", allowWrites = false)
        val query = buildJsonObject { put("section", "pending"); put("id", pending.id) }
        val pin = buildJsonObject { put("operation", "pin_memory"); put("id", pending.id); put("enabled", true) }
        var approvalId: String? = null
        try {
            settings.update { it.copy(useMemory = true) }
            flags.setSelfConfig(false)
            val initial = readOnly.call("mika_learning_records", query).getValue("records").jsonArray.single().jsonObject
            val oldRevision = initial.getValue("revision").jsonPrimitive.content
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_manage_learning", pin)["error"])
            assertEquals(JsonPrimitive("authorization_required"), write.call("mika_manage_learning", pin)["error"])

            flags.setSelfConfig(true)
            val pinned = write.call("mika_manage_learning", pin)
            assertEquals(JsonPrimitive(true), pinned["changed"])
            val latest = pinned.getValue("record").jsonObject
            assertEquals(JsonPrimitive(true), latest["pinned"])
            assertEquals(JsonPrimitive("revision_conflict"),
                write.call("mika_manage_learning", review(pending.id, oldRevision))["error"])

            val request = write.call("mika_manage_learning", review(pending.id, latest.getValue("revision").jsonPrimitive.content))
            assertEquals(JsonPrimitive("awaiting_user"), request["status"])
            assertEquals(JsonPrimitive(false), request["changed"])
            val id = request.getValue("approval_id").jsonPrimitive.content
            approvalId = id
            assertEquals(MemoryStatus.pending, store.items.value.single { it.id == pending.id }.status)
            withContext(Dispatchers.Main) { app.productApprovals.resolveFromUi(id, true) }

            val receipt = withTimeout(5_000L) {
                var current = app.productApprovals.receipt(id)
                while (current["status"] == JsonPrimitive("running")) {
                    delay(20)
                    current = app.productApprovals.receipt(id)
                }
                current
            }
            assertEquals(JsonPrimitive("finished"), receipt["status"])
            assertEquals(JsonPrimitive("approved"), receipt.getValue("result").jsonObject["status"])
            assertEquals(MemoryStatus.active, store.items.value.single { it.id == pending.id }.status)
            assertTrue(readOnly.call("mika_learning_records", query).getValue("records").jsonArray.isEmpty())
        } finally {
            approvalId?.let { withContext(Dispatchers.Main) { app.productApprovals.resolveFromUi(it, false) } }
            flags.setSelfConfig(oldPermission)
            withContext(Dispatchers.IO) {
                settings.update { it.copy(useMemory = oldMemorySetting) }
                store.forget(pending.id)
            }
        }
    }

    private fun review(id: String, revision: String) = buildJsonObject {
        put("operation", "approve_memory")
        put("id", id)
        put("revision", revision)
    }
}

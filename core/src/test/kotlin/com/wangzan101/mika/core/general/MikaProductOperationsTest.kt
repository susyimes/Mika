package com.wangzan101.mika.core.general

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MikaProductOperationsTest {
    @Test fun catalogAndInvocationShareTheSameTypedOperation() = runTest {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val port = MikaAppToolPort { name, args ->
            calls += name to args
            json("""{"ok":true,"changed":true}""")
        }
        suspend fun call(tool: String, args: String, writes: Boolean = true) =
            checkNotNull(MikaAppTools.fromDesk(tool, json(args), port, writes, sideChats = false))

        val catalog = call("mika_product_actions", """{"query":"mika_conversations"}""").content
        val entry = (catalog["operations"] as JsonArray).single().jsonObject
        assertEquals(JsonPrimitive("mika_product_read"), entry["call_with"])
        assertTrue("op" in (entry["properties"] as JsonObject))

        val invocation = """{"operation":"mika_conversations","arguments":{"op":"list","limit":2}}"""
        assertEquals(JsonPrimitive(true), call("mika_product_read", invocation).content["ok"])
        assertEquals(listOf("mika_conversations" to json("""{"op":"list","limit":2}""")), calls)
        assertEquals(JsonPrimitive(false), call("mika_product_read", invocation.replace("2", "26")).content["ok"])
        assertEquals(JsonPrimitive(false), call("mika_product_read", invocation.replace("2", "2.0")).content["ok"])
        assertEquals(JsonPrimitive(false), call("mika_product_read", invocation.replace("limit", "unknown")).content["ok"])
        assertEquals(1, calls.size)

        val update = """{"operation":"mika_manage_conversation","arguments":{"conversation_id":"saved","op":"pin","pinned":true}}"""
        assertEquals(JsonPrimitive(false), call("mika_product_change", update, writes = false).content["ok"])
        assertEquals(JsonPrimitive(false), call("mika_product_read", update).content["ok"])
        assertEquals(JsonPrimitive(false), call("mika_product_change", update.replace("true", "\"true\"")).content["ok"])
        assertEquals(1, calls.size)
        assertTrue(call("mika_product_change", update).committed)
    }

    @Test fun readOnlyCatalogDoesNotAdvertiseWriteOperations() = runTest {
        val port = MikaAppToolPort { _, _ -> error("A catalog must not call the host") }
        val catalog = checkNotNull(MikaAppTools.fromDesk("mika_product_actions",
            json("""{"query":"conversations"}"""), port, writes = false, sideChats = false)).content
        assertTrue((catalog["operations"] as JsonArray).isNotEmpty())
        assertFalse((catalog["operations"] as JsonArray).any {
            it.jsonObject["call_with"] == JsonPrimitive("mika_product_change")
        })
    }

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
}

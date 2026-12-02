package com.wangzan101.mika.agent

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.settings.EnvVarStore
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.McpServerConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaConnectionOperationsDeviceTest {
    @Test
    fun configuredServerUsesSettingsPermissionAndNeverReturnsCredentials() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val flags = FeatureFlags.get(app)
        val selfConfig = flags.selfConfig()
        val port = app.appToolPort("connection-test", allowWrites = true)
        val readOnly = app.appToolPort("connection-test", allowWrites = false)
        val url = "https://mika-test.invalid/mcp"
        val token = "test-token-that-must-not-be-returned"
        val server = McpServerConfig(name = "Instrumented connection", url = url, enabled = false)
        val offset = app.mcpServers.servers.value.size
        try {
            app.mcpServers.add(server, token).getOrThrow()
            val list = buildJsonObject { put("section", "mcp_servers"); put("offset", offset) }
            val view = readOnly.call("mika_connections", list)
            val item = view.getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(server.id), item["id"])
            assertEquals(JsonPrimitive(false), item["enabled"])
            assertFalse(view.toString().contains(url))
            assertFalse(view.toString().contains(token))

            val toggle = buildJsonObject {
                put("action", "set_mcp_server")
                put("id", server.id)
                put("enabled", true)
            }
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_manage_connections", toggle)["error"])
            flags.setSelfConfig(false)
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_manage_connections", toggle)["error"])
            flags.setSelfConfig(true)
            val result = port.call("mika_manage_connections", toggle)
            assertEquals(JsonPrimitive(true), result["changed"])
            assertTrue(app.mcpServers.servers.value.single { it.id == server.id }.enabled)
            assertEquals(JsonPrimitive(false), port.call("mika_manage_connections", toggle)["changed"])
        } finally {
            try {
                app.mcpServers.remove(server.id)
            } finally {
                flags.setSelfConfig(selfConfig)
            }
        }
    }

    @Test
    fun backupReturnsAvailabilityWithoutExportingData() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val port = app.appToolPort("connection-test", allowWrites = false)
        val result = port.call("mika_connections", buildJsonObject { put("section", "backup") })
        assertEquals(JsonPrimitive(true), result["ok"])
        assertEquals(JsonPrimitive(true), result["native_confirmation_required"])
        assertTrue("has_existing_data" in result)
    }

    @Test
    fun environmentStatusReturnsCountWithoutVariableNamesAndValues() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val env = EnvVarStore.get(app)
        val name = "MIKA_CONNECTION_OPERATIONS_TEST_PRIVATE_NAME"
        val fakeSecret = "fixture-secret-with-no-provider-access"
        val previous = env.all()[name]
        val port = app.appToolPort("connection-test", allowWrites = false)
        try {
            env.set(name, fakeSecret)
            val result = port.call("mika_connections", buildJsonObject { put("section", "env_vars") })
            assertEquals(JsonPrimitive(true), result["ok"])
            assertEquals(JsonPrimitive(env.all().size), result["configured_count"])
            assertFalse(result.toString().contains(name))
            assertFalse(result.toString().contains(fakeSecret))
        } finally {
            if (previous == null) env.remove(name) else env.set(name, previous)
        }
    }
}

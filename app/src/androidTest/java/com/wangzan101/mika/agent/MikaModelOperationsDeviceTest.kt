package com.wangzan101.mika.agent

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.general.MikaAppToolPort
import com.wangzan101.mika.core.general.MikaProductOperations
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.settings.MAX_FALLBACKS
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.connect
import com.wangzan101.mika.settings.deleteGroup
import com.wangzan101.mika.settings.ensureConfig
import com.wangzan101.mika.settings.group
import com.wangzan101.mika.settings.removeProvider
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaModelOperationsDeviceTest {
    @Test fun catalogShowsEffectiveRoleChoicesWithoutProviderCredentials() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val port = app.appToolPort(ConversationStore.MAIN_ID, allowWrites = false)
        assertEquals("models_and_usage", MikaProductOperations.domainFor("mika_model_catalog"))
        val roles = port.call("mika_model_catalog", buildJsonObject { put("view", "roles") })
        assertEquals("verified", roles.field("status"))
        val records = roles.getValue("items").jsonArray.map { it.jsonObject }
        assertEquals(ModelRole.entries.map { it.name.lowercase() }, records.map { it.field("role") })
        val providerRecords = port.call("mika_model_catalog", buildJsonObject { put("view", "providers") })
        for (record in providerRecords.getValue("items").jsonArray.map { it.jsonObject }) {
            val allowed = setOf("provider_id", "name", "nickname", "kind", "configured_model_count", "listed_model_count",
                "saved_untested", "daily_token_budget")
            assertEquals(emptySet<String>(), record.keys - allowed)
        }
    }

    @Test fun usageHasDailyTotalsAndReadOnlyContextCannotSwitchRoles() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val port = app.appToolPort(ConversationStore.MAIN_ID, allowWrites = false)
        val sameDay = buildJsonObject {
            put("from", "2000-01-01")
            put("to", "2000-01-01")
        }
        val report = port.call("mika_model_usage", sameDay)
        assertEquals("verified", report.field("status"))
        assertEquals("2000-01-01", report.getValue("daily").jsonArray.single().jsonObject.field("date"))
        val incomplete = port.call("mika_model_usage", buildJsonObject { put("from", "2000-01-01") })
        assertEquals("invalid_date_range", incomplete.field("error"))
        val denied = port.call("mika_select_model_role", buildJsonObject {
            put("role", "vision")
            put("kind", "off")
        })
        assertEquals("permission_denied", denied.field("error"))
    }

    @Test fun modelGroupAndFallbackUseApprovalAndCurrentStoreState() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val store = app.providers
        val port = app.appToolPort(ConversationStore.MAIN_ID, allowWrites = true)
        val name = "Routing test ${UUID.randomUUID()}"
        val provider = withContext(Dispatchers.IO) {
            store.connect(name, ProviderConfig.Kind.OpenAiCompat, "https://example.invalid/v1", apiKey = null,
                models = listOf(ListedModel("test-member", toolCalls = true)))
        }
        var groupId: String? = null
        try {
            val config = withContext(Dispatchers.IO) {
                val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
                checkNotNull(store.ensureConfig(provider.id, "test-member", caps))
            }
            val create = port.call("mika_manage_model_group", buildJsonObject {
                put("action", "create")
                put("name", name)
                put("members", JsonArray(listOf(buildJsonObject { put("config_id", config) })))
            })
            assertEquals("awaiting_user", create.field("status"))
            assertEquals(false, store.groups.value.any { it.name == name })
            val created = approve(app, port, create)
            val id = created.field("group_id")
            groupId = id
            val groups = port.call("mika_model_catalog", buildJsonObject { put("view", "groups"); put("group_id", id) })
            val revision = groups.getValue("items").jsonArray.single().jsonObject.field("revision")
            val edit = port.call("mika_manage_model_group", buildJsonObject {
                put("action", "edit"); put("group_id", id); put("revision", revision); put("name", "$name edited")
            })
            assertEquals("verified", approve(app, port, edit).field("status"))
            assertEquals("$name edited", store.group(id)?.name)
            val stale = port.call("mika_manage_model_group", buildJsonObject {
                put("action", "delete"); put("group_id", id); put("revision", revision)
            })
            assertEquals("configuration_changed", stale.field("error"))
            val role = ModelRole.entries.firstOrNull { store.roles.value.fallbacks(it).size < MAX_FALLBACKS }
            if (role != null) {
                val before = store.roles.value.fallbacks(role)
                val set = port.call("mika_manage_model_fallback", buildJsonObject {
                    put("role", role.name.lowercase()); put("action", "set"); put("slot", before.size); put("config_id", config)
                })
                assertEquals(before, store.roles.value.fallbacks(role))
                assertEquals("verified", approve(app, port, set).field("status"))
                assertEquals(before + config, store.roles.value.fallbacks(role))
                val remove = port.call("mika_manage_model_fallback", buildJsonObject {
                    put("role", role.name.lowercase()); put("action", "remove"); put("slot", before.size)
                })
                assertEquals("verified", approve(app, port, remove).field("status"))
                assertEquals(before, store.roles.value.fallbacks(role))
            }
            val currentRevision = readGroup(port, id).field("revision")
            val delete = port.call("mika_manage_model_group", buildJsonObject {
                put("action", "delete"); put("group_id", id); put("revision", currentRevision)
            })
            assertEquals("verified", approve(app, port, delete).field("status"))
            assertNull(store.group(id))
        } finally {
            val pending = app.productApprovals.pending.value
            if (pending != null && (pending.title.contains(name) || pending.detail.contains(name))) {
                withContext(Dispatchers.Main) { app.productApprovals.resolveFromUi(pending.id, approve = false) }
            }
            withContext(Dispatchers.IO) {
                groupId?.let { if (store.group(it) != null) store.deleteGroup(it) }
                store.removeProvider(provider.id)
            }
        }
    }

    private suspend fun readGroup(port: MikaAppToolPort, id: String): JsonObject =
        port.call("mika_model_catalog", buildJsonObject { put("view", "groups"); put("group_id", id) })
            .getValue("items").jsonArray.single().jsonObject

    private suspend fun approve(app: MikaApp, port: MikaAppToolPort, request: JsonObject): JsonObject {
        assertEquals("awaiting_user", request.field("status"))
        val id = request.field("approval_id")
        withContext(Dispatchers.Main) { app.productApprovals.resolveFromUi(id, approve = true) }
        val receipt = withTimeout(5_000) {
            var current: JsonObject
            do {
                delay(25)
                current = port.call(MikaProductOperations.RECEIPT, buildJsonObject { put("approval_id", id) })
            } while (current.field("status") in setOf("awaiting_user", "running"))
            current
        }
        assertEquals("finished", receipt.field("status"))
        return receipt.getValue("result").jsonObject
    }

    private fun JsonObject.field(key: String) = getValue(key).jsonPrimitive.content
}

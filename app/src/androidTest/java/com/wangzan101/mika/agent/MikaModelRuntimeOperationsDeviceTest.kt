package com.wangzan101.mika.agent

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.general.MikaProductOperations
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.connect
import com.wangzan101.mika.settings.removeProvider
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaModelRuntimeOperationsDeviceTest {
    @Test fun budgetUsesNativeApprovalAndReadsBackTheSharedProviderStore() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val store = app.providers
        val provider = withContext(Dispatchers.IO) {
            store.connect("Runtime test ${UUID.randomUUID()}", ProviderConfig.Kind.OpenAiCompat,
                "https://example.invalid/v1", apiKey = null, models = emptyList())
        }
        val port = app.appToolPort(ConversationStore.MAIN_ID, allowWrites = true)
        var approvalId: String? = null
        try {
            assertEquals("models_and_usage", MikaProductOperations.domainFor("mika_set_model_runtime_setting"))
            val change = buildJsonObject {
                put("setting", "daily_token_budget")
                put("provider_id", provider.id)
                put("daily_tokens", 20_000)
            }
            val request = port.call("mika_set_model_runtime_setting", change)
            assertEquals("awaiting_user", request.text("status"))
            val id = request.text("approval_id")
            approvalId = id
            assertNull(store.provider(provider.id)?.dailyTokenBudget)
            val receiptArgs = buildJsonObject { put("approval_id", id) }
            withContext(Dispatchers.Main) { app.productApprovals.resolveFromUi(id, approve = true) }
            val completed = withTimeout(5_000) {
                var receipt = port.call(MikaProductOperations.RECEIPT, receiptArgs)
                while (receipt.text("status") in setOf("awaiting_user", "running")) {
                    delay(25)
                    receipt = port.call(MikaProductOperations.RECEIPT, receiptArgs)
                }
                receipt
            }
            assertEquals("finished", completed.text("status"))
            assertEquals("verified", completed.getValue("result").jsonObject.text("status"))
            assertEquals(20_000L, store.provider(provider.id)?.dailyTokenBudget)
            val read = port.call("mika_model_runtime_settings", buildJsonObject {
                put("view", "provider")
                put("provider_id", provider.id)
            })
            assertEquals("20000", read.text("daily_token_budget"))
        } finally {
            approvalId?.let { id -> withContext(Dispatchers.Main) { app.productApprovals.resolveFromUi(id, approve = false) } }
            withContext(Dispatchers.IO) { store.removeProvider(provider.id) }
        }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
}

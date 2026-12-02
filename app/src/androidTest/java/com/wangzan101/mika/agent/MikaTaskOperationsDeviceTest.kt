package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.general.MikaProductOperations
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.task.TriggerRuntime
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaTaskOperationsDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp

    @Test fun plansUseTheSharedStoreAndDeletionWaitsForHumanConfirmation() = runBlocking {
        val original = TriggerDefinition(
            UUID.randomUUID().toString(), ConversationStore.MAIN_ID, "Test a future reminder",
            System.currentTimeMillis() + 3_600_000, enabled = false, preauthorizedCallNumber = "+15555550123",
        )
        val writable = app.appToolPort(ConversationStore.MAIN_ID, allowWrites = true)
        val readOnly = app.appToolPort(ConversationStore.MAIN_ID, allowWrites = false)
        val clones = mutableListOf<String>()
        var pending: String? = null
        try {
            TriggerRuntime.schedule(app, original)
            val cloneArgs = buildJsonObject { put("op", "clone"); put("triggerId", original.id) }
            assertEquals("tasks_and_plans", MikaProductOperations.domainFor("mika_manage_plan"))
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_manage_plan", cloneArgs)["error"])

            val cloned = writable.call("mika_manage_plan", cloneArgs)
            assertEquals(cloned.toString(), JsonPrimitive("applied"), cloned["status"])
            val cloneId = cloned.getValue("plan_id").jsonPrimitive.content
            clones.add(cloneId)
            val persisted = TriggerRuntime.snapshot(app).triggers.single { it.id == cloneId }
            assertEquals(original.threadId, persisted.threadId)
            assertFalse(persisted.enabled)
            assertNull(persisted.preauthorizedCallNumber)
            val history = readOnly.call("mika_plan_history", buildJsonObject { put("plan_id", cloneId) })
            assertEquals(JsonPrimitive(true), history["ok"])
            assertEquals(0, history.getValue("windows").jsonArray.size)

            val deletion = writable.call("mika_manage_plan", buildJsonObject { put("op", "delete"); put("triggerId", cloneId) })
            assertEquals(deletion.toString(), JsonPrimitive("awaiting_user"), deletion["status"])
            val approval = deletion.getValue("approval_id").jsonPrimitive.content
            pending = approval
            assertNotNull(TriggerRuntime.snapshot(app).triggers.firstOrNull { it.id == cloneId })
            app.productApprovals.resolveFromUi(approval, approve = true)
            withTimeout(5_000) {
                while (app.productApprovals.receipt(approval)["status"] == JsonPrimitive("running")) delay(20)
            }
            pending = null
            assertEquals(JsonPrimitive("finished"), app.productApprovals.receipt(approval)["status"])
            assertNull(TriggerRuntime.snapshot(app).triggers.firstOrNull { it.id == cloneId })
        } finally {
            pending?.let { app.productApprovals.resolveFromUi(it, approve = false) }
            (clones + original.id).forEach { TriggerRuntime.remove(app, it) }
        }
    }
}

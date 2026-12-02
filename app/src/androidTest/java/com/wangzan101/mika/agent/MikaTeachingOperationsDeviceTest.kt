package com.wangzan101.mika.agent

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.general.MikaProductOperations
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaTeachingOperationsDeviceTest {
    @Test fun catalogAndStatusUseTheRealTeachingRuntimeWithoutStartingCapture() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val flags = FeatureFlags.get(app)
        val oldOperate = flags.selfOperate()
        val oldConfig = flags.selfConfig()
        val port = app.appToolPort("teaching-tool-test", allowWrites = true)
        val empty = JsonObject(emptyMap())
        val session = app.teach.ui.value.session
        try {
            assertEquals("teaching", MikaProductOperations.domainFor("mika_teach_status"))
            assertFalse(MikaProductOperations.requiresWrite("mika_teach_status"))
            assertTrue(MikaProductOperations.requiresWrite("mika_open_teach"))

            flags.setSelfOperate(false)
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_teach_status", empty)["error"])
            flags.setSelfOperate(true)
            flags.setSelfConfig(false)
            val status = port.call("mika_teach_status", empty)
            assertEquals(JsonPrimitive(session?.phase?.name?.lowercase() ?: "idle"), status["status"])
            assertFalse("goal" in status)
            assertFalse("steps" in status)

            val open = buildJsonObject { put("goal", "a".repeat(201)) }
            assertEquals(JsonPrimitive("invalid_goal"), port.call("mika_open_teach", open)["error"])
            assertEquals(session, app.teach.ui.value.session)
        } finally {
            flags.setSelfOperate(oldOperate)
            flags.setSelfConfig(oldConfig)
        }
    }
}

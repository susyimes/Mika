package com.wangzan101.mika.agent

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.selfcheck.CheckStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaDiagnosticsOperationsDeviceTest {
    @Test fun statusChecksTheActualDeviceWithoutOpeningMaintenance() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val before = app.selfUi.request.value
        val outcomes = CheckStatus.entries.filter { it.final }.map { it.name.lowercase() }.toSet()
        for (allowWrites in listOf(false, true)) {
            val port = app.appToolPort("self-check-status-test", allowWrites = allowWrites)
            val status = port.call("mika_self_check_status", JsonObject(emptyMap()))

            assertEquals(JsonPrimitive(true), status["ok"])
            assertEquals(JsonPrimitive("read"), status["status"])
            val device = status.getValue("device").jsonObject
            assertEquals(JsonPrimitive(Build.VERSION.SDK_INT), device["android_sdk"])
            val checks = status.getValue("checks").jsonArray.map { it.jsonObject }
            assertEquals(listOf("device", "permissions"), checks.map { it.getValue("check").jsonPrimitive.content })
            assertTrue(checks.all { it.getValue("outcome").jsonPrimitive.content in outcomes })

            val additional = status.getValue("additional_checks").jsonObject
            assertEquals(JsonPrimitive("not_run"), additional["status"])
            assertEquals(JsonPrimitive(true), additional["requires_user"])
            assertEquals(JsonPrimitive("mika_open_maintenance"), additional["operation"])
            assertEquals(JsonPrimitive("self_check"), additional["section"])
            assertEquals(before, app.selfUi.request.value)
        }
    }
}

package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.capsule.CapsuleLauncher
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.ScheduledQuietHours
import java.time.LocalTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaPreferenceOperationsDeviceTest {
    @Test fun authorizesWritesAndReadsBackTheSharedNotificationPreferences() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val flags = FeatureFlags.get(app)
        val authorized = flags.selfConfig()
        val alerts = flags.taskResultAlerts()
        val quiet = flags.scheduledQuietHours()
        val port = app.appToolPort("preference-tool-test", allowWrites = true)
        val readOnly = app.appToolPort("preference-read-only-test", allowWrites = false)
        val enabled = if (alerts) "off" else "on"
        val change = preferenceEdit("task_result_alerts", enabled)

        try {
            flags.setSelfConfig(false)
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_set_preference", change)["error"])
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_preferences", JsonObject(emptyMap()))["error"])
            assertEquals(alerts, flags.taskResultAlerts())

            flags.setSelfConfig(true)
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_set_preference", change)["error"])
            val before = flags.autoArchiveDays()
            assertEquals(JsonPrimitive("invalid_value"),
                port.call("mika_set_preference", preferenceEdit("auto_archive_days", "3"))["error"])
            assertEquals(before, flags.autoArchiveDays())

            val receipt = port.call("mika_set_preference", change)
            assertEquals(JsonPrimitive(true), receipt["ok"])
            assertEquals(JsonPrimitive(true), receipt["changed"])
            assertEquals(!alerts, flags.taskResultAlerts())
            assertEquals(JsonPrimitive(enabled), receipt.getValue("setting").jsonObject["value"])
            assertEquals(JsonPrimitive(false), port.call("mika_set_preference", change)["changed"])

            val hours = "on,22:30,06:15"
            assertEquals(JsonPrimitive(true), port.call("mika_set_preference", preferenceEdit("scheduled_quiet_hours", hours))["ok"])
            assertEquals(ScheduledQuietHours(true, LocalTime.of(22, 30), LocalTime.of(6, 15)), flags.scheduledQuietHours())
            val read = readOnly.call("mika_preferences", buildJsonObject { put("key", "scheduled_quiet_hours") })
            assertEquals(JsonPrimitive(hours), read.getValue("settings").jsonArray.single().jsonObject["value"])
            assertEquals(JsonPrimitive("invalid_value"),
                port.call("mika_set_preference", preferenceEdit("scheduled_quiet_hours", "on,24:00,06:15"))["error"])
        } finally {
            flags.setTaskResultAlerts(alerts)
            flags.setScheduledQuietHours(quiet)
            flags.setSelfConfig(authorized)
        }
    }

    @Test fun reportsOwnerHandoffsAndAppliesOnlyTighterRuntimeLimits() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val flags = FeatureFlags.get(app)
        val authorized = flags.selfConfig()
        val budget = flags.taskTokenBudget()
        val workspace = flags.workspaceMaxGb()
        val port = app.appToolPort("preference-runtime-test", allowWrites = true)

        try {
            flags.setSelfConfig(true)
            flags.setTaskTokenBudget(null)
            flags.setWorkspaceMaxGb(4)
            val added = port.call("mika_set_preference", preferenceEdit("task_token_budget", "500000"))
            assertEquals(JsonPrimitive("updated"), added["status"])
            assertEquals(JsonPrimitive("reduce_only"), added.getValue("setting").jsonObject["change_policy"])
            assertEquals(500_000L, flags.taskTokenBudget())

            for ((key, value) in listOf("task_token_budget" to "0", "task_token_budget" to "500001", "workspace_limit_gb" to "8")) {
                val result = port.call("mika_set_preference", preferenceEdit(key, value))
                assertEquals(JsonPrimitive("native_user_required"), result["error"])
                assertEquals(JsonPrimitive("during_work"), result.getValue("setting").jsonObject
                    .getValue("native_handoff").jsonObject["section"])
            }
            assertEquals(500_000L, flags.taskTokenBudget())
            assertEquals(4, flags.workspaceMaxGb())
            assertEquals(JsonPrimitive("invalid_value"), port.call("mika_set_preference",
                preferenceEdit("task_token_budget", "9999"))["error"])

            val retained = flags.keepRunScreens()
            val result = port.call("mika_set_preference", preferenceEdit("keep_run_screenshots", if (retained) "off" else "on"))
            assertEquals(JsonPrimitive("native_user_required"), result["error"])
            assertEquals(JsonPrimitive("run_screenshots"), result.getValue("setting").jsonObject
                .getValue("native_handoff").jsonObject["section"])
            assertEquals(retained, flags.keepRunScreens())

            val sms = port.call("mika_sms_login_status", JsonObject(emptyMap()))
            assertEquals(setOf("ok", "enabled", "receive_sms_permission", "profile_count", "native_handoff"), sms.keys)
            assertEquals(JsonPrimitive("sms_login"), sms.getValue("native_handoff").jsonObject["section"])
        } finally {
            flags.setTaskTokenBudget(budget)
            flags.setWorkspaceMaxGb(workspace)
            flags.setSelfConfig(authorized)
        }
    }

    @Test fun updatesTheSharedCapsuleLayoutAndRejectsStaleOrUnpinnedEntries() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val flags = FeatureFlags.get(app)
        val authorized = flags.selfConfig()
        val original = flags.capsuleSlots()
        val port = app.appToolPort("capsule-layout-test", allowWrites = true)
        val readOnly = app.appToolPort("capsule-layout-read-only-test", allowWrites = false)

        try {
            flags.setSelfConfig(true)
            flags.setCapsuleSlots(CapsuleLauncher.DEFAULT)
            val read = readOnly.call("mika_capsule_shortcuts", JsonObject(emptyMap()))
            val before = read.getValue("slots").jsonArray
            val candidate = read.getValue("available_replacements").jsonArray.first { it == JsonPrimitive("OpenMika") }
            val after = JsonArray(before.reversed().dropLast(1) + candidate)
            fun edit(expected: JsonArray, desired: JsonArray) = buildJsonObject {
                put("expected_slots", expected)
                put("slots", desired)
            }

            val modified = port.call("mika_set_capsule_shortcuts", edit(before, after))
            assertEquals(JsonPrimitive("updated"), modified["status"])
            assertEquals(after, modified["slots"])
            assertEquals(after.map { it.jsonPrimitive.content }, flags.capsuleSlots().map(CapsuleLauncher::key))
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_set_capsule_shortcuts", edit(after, before))["error"])
            assertEquals(JsonPrimitive("stale_shortcuts"), port.call("mika_set_capsule_shortcuts", edit(before, before))["error"])
            val unpinned = JsonArray(after.dropLast(1) + JsonPrimitive("MiniApp:unpinned-app"))
            assertEquals(JsonPrimitive("invalid_shortcut"), port.call("mika_set_capsule_shortcuts", edit(after, unpinned))["error"])
            assertEquals(JsonPrimitive("updated"), port.call("mika_set_capsule_shortcuts", edit(after, JsonArray(after.reversed())))["status"])
        } finally {
            flags.setCapsuleSlots(original)
            flags.setSelfConfig(authorized)
        }
    }

    private fun preferenceEdit(key: String, value: String) = buildJsonObject {
        put("key", key)
        put("value", value)
    }
}

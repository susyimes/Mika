package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ConversationCall
import com.wangzan101.mika.settings.FeatureFlags
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaVoiceOperationsDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp

    @Test fun voiceHistoryRequiresPermissionAndIsBoundToTheConversation() = runBlocking {
        val flags = FeatureFlags.get(app)
        val original = flags.selfOperate()
        val conversationId = app.conversations.newConversation()
        val recordId = UUID.randomUUID().toString()
        val port = app.appToolPort(conversationId, allowWrites = false)
        val anotherConversation = app.appToolPort(app.conversations.newConversation(), allowWrites = false)
        val args = buildJsonObject { put("kind", "app_voice"); put("record_id", recordId) }
        try {
            withContext(Dispatchers.IO) {
                app.conversations.recordCall(conversationId, ConversationCall(recordId, 100L, 1000L, spoke = true))
            }
            flags.setSelfOperate(false)
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_call_history", args)["error"])

            flags.setSelfOperate(true)
            val response = port.call("mika_call_history", args)
            val row = response.getValue("records").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(recordId), row["record_id"])
            assertEquals(JsonPrimitive(900), row["duration_ms"])
            assertEquals(JsonPrimitive("record_not_found"), anotherConversation.call("mika_call_history", args)["error"])
        } finally {
            flags.setSelfOperate(original)
            withContext(Dispatchers.IO) { app.conversations.delete(conversationId) }
        }
    }

    @Test fun reversibleVoicePreferencesUseTheSharedSettingAndVerifyTheirResult() = runBlocking {
        val flags = FeatureFlags.get(app)
        val enabled = flags.selfConfig()
        val stored = app.voiceSettings.state.value.maxCharsPerSpeak
        val next = if (stored == 1000) 1001 else 1000
        val readOnly = app.appToolPort("voice-tool-test", allowWrites = false)
        val writable = app.appToolPort("voice-tool-test", allowWrites = true)
        val args = buildJsonObject { put("key", "voice_max_chars"); put("value", next.toString()) }
        try {
            flags.setSelfConfig(false)
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_set_voice_media_settings", args)["error"])
            assertEquals(JsonPrimitive("authorization_required"), writable.call("mika_set_voice_media_settings", args)["error"])
            assertEquals(stored, app.voiceSettings.state.value.maxCharsPerSpeak)

            flags.setSelfConfig(true)
            assertEquals(JsonPrimitive(true), writable.call("mika_set_voice_media_settings", args)["changed"])
            assertEquals(next, app.voiceSettings.state.value.maxCharsPerSpeak)
            val response = readOnly.call("mika_voice_media_settings", JsonObject(emptyMap()))
            assertEquals(JsonPrimitive(next), response.getValue("voice").jsonObject["max_chars"])
            assertEquals(JsonPrimitive(false), writable.call("mika_set_voice_media_settings", args)["changed"])
        } finally {
            app.voiceSettings.setMaxChars(stored)
            flags.setSelfConfig(enabled)
        }
    }

    @Test fun callCleanupAndPlaybackRespectExistingAppPermission() = runBlocking {
        val flags = FeatureFlags.get(app)
        val prior = flags.selfOperate()
        val readOnly = app.appToolPort("call-controls-test", allowWrites = false)
        val writable = app.appToolPort("call-controls-test", allowWrites = true)
        val empty = JsonObject(emptyMap())
        val playback = buildJsonObject { put("record_id", UUID.randomUUID().toString()); put("action", "play_recording") }
        val handoff = buildJsonObject { put("section", "recording") }
        try {
            flags.setSelfOperate(false)
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_clear_call_history", empty)["error"])
            assertEquals(JsonPrimitive("authorization_required"), writable.call("mika_clear_call_history", empty)["error"])
            assertEquals(JsonPrimitive("authorization_required"), writable.call("mika_manage_call_record", playback)["error"])
            assertEquals(JsonPrimitive("authorization_required"), writable.call("mika_open_phone_settings", handoff)["error"])
            flags.setSelfOperate(true)
            assertEquals(JsonPrimitive("record_not_found"), writable.call("mika_manage_call_record", playback)["error"])
        } finally {
            flags.setSelfOperate(prior)
        }
    }
}

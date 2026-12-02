package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.calls.CallActionResult
import com.wangzan101.mika.calls.CallConfig
import com.wangzan101.mika.calls.CallHistory
import com.wangzan101.mika.calls.CallPhase
import com.wangzan101.mika.calls.CallPolicy
import com.wangzan101.mika.calls.CallRecord
import com.wangzan101.mika.calls.CallSettings
import com.wangzan101.mika.calls.deleteHistory
import com.wangzan101.mika.calls.retrySummary
import com.wangzan101.mika.calls.saveFollowUpDraft
import com.wangzan101.mika.calls.setHistoryHandled
import com.wangzan101.mika.calls.ui.CallRecordingPlaybackHost
import com.wangzan101.mika.calls.ui.CallSettingsHandoff
import com.wangzan101.mika.calls.ui.CallSettingsTarget
import com.wangzan101.mika.chat.ConversationCall
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.ImageModelSettings
import com.wangzan101.mika.settings.ImageSettingsState
import com.wangzan101.mika.settings.VideoProviders
import com.wangzan101.mika.settings.VideoSelection
import com.wangzan101.mika.settings.VideoSettings
import com.wangzan101.mika.settings.VideoSettingsState
import com.wangzan101.mika.settings.VoiceSettingsState
import com.wangzan101.mika.voicecall.RouteDevice
import com.wangzan101.mika.voicecall.VoiceCallState
import com.wangzan101.mika.voicecall.ui.VoiceCallControlHost
import com.wangzan101.mika.voicecall.ui.VoiceCallGateStage
import com.wangzan101.mika.voicecall.ui.VoiceCallHolder
import com.wangzan101.mika.voicecall.ui.VoiceCallStage
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal suspend fun MikaApp.voiceOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        when (name) {
            "mika_call_history" -> readCallHistory(conversationId, args)
            "mika_manage_call_record" -> changeCallRecord(args)
            "mika_clear_call_history" -> clearSavedPhoneCalls()
            "mika_open_phone_settings" -> openPhoneSettings(args)
            "mika_voice_media_settings" -> voiceMediaSettings()
            "mika_set_voice_media_settings" -> changeVoiceMediaSetting(args)
            "mika_voice_session", "mika_manage_voice_session" -> inAppVoiceSession(conversationId, name, args)
            "mika_start_voice_session" -> startVoiceSession(conversationId)
            else -> voiceFailure("unknown_tool")
        }
    }

private val callRecordId = Regex("[A-Za-z0-9_-]{1,128}")

private suspend fun MikaApp.readCallHistory(conversationId: String, args: JsonObject): JsonObject {
    if (!FeatureFlags.get(this).selfOperate()) return voiceFailure("authorization_required", "Allow Mika to operate its interface.")
    val offset = args.number("offset") ?: 0
    val limit = args.number("limit") ?: 10
    val id = args.text("record_id")
    val detail = args.text("detail")
    val direction = args.text("direction")
    val handled = args.text("handled")
    if (offset !in 0..500 || limit !in 1..25 || (id != null && !callRecordId.matches(id)) ||
        detail !in setOf(null, "summary") ||
        direction !in setOf(null, "incoming", "outgoing") || handled !in setOf(null, "open", "done")
    ) return voiceFailure("invalid_arguments")
    return when (args.text("kind") ?: "phone") {
        "app_voice" -> {
            if (detail != null || direction != null || handled != null) return voiceFailure("invalid_arguments")
            val rows = conversations.calls(conversationId).asReversed().filter { id == null || it.id == id }
            if (id != null && rows.isEmpty()) return voiceFailure("record_not_found")
            pagedCalls(rows, offset, limit, ::voiceCallRecord)
        }
        "phone" -> {
            if (detail != null && id == null) return voiceFailure("invalid_arguments")
            val runtime = calls
            runtime.records.load()
            val history = runtime.history.value
            if (history.isEmpty() && runtime.records.writeFailed.value) return voiceFailure("history_unavailable")
            val rows = history.filter {
                (id == null || it.id == id) &&
                    (direction == null || it.direction.name.lowercase() == direction) &&
                    (handled == null || it.handled == (handled == "done"))
            }
            if (id != null && rows.isEmpty()) return voiceFailure("record_not_found")
            pagedCalls(rows, offset, limit) {
                phoneCallRecord(it, callRecordId.matches(it.id) && runtime.recordings.exists(it.id), detail == "summary")
            }
        }
        else -> voiceFailure("invalid_arguments")
    }
}

private fun <T> pagedCalls(rows: List<T>, offset: Int, limit: Int, toJson: (T) -> JsonObject) = buildJsonObject {
    put("ok", true)
    putJsonArray("records") { rows.drop(offset).take(limit).forEach { add(toJson(it)) } }
    put("total", rows.size)
    if (offset + limit < rows.size) put("next_offset", offset + limit)
}

private fun phoneCallRecord(record: CallRecord, hasRecording: Boolean, includeSummary: Boolean) = buildJsonObject {
    put("record_id", record.id)
    put("kind", "phone")
    put("direction", record.direction.name.lowercase())
    put("started_at_ms", record.startedAtMs)
    put("ended_at_ms", record.endedAtMs)
    put("duration_ms", (record.endedAtMs - record.startedAtMs).coerceAtLeast(0))
    put("handled", record.handled)
    put("summary_status", record.summaryStatus.name.lowercase())
    put("has_transcript", record.transcript.isNotEmpty())
    put("has_recording", hasRecording)
    put("has_follow_up_draft", !record.summary?.followUpDraft.isNullOrBlank())
    if (includeSummary) record.summary?.let { summary ->
        put("summary", buildJsonObject {
            summary.purpose?.let { put("purpose", Untrusted.wrapWithin(it, 400)) }
            summary.conclusion?.let { put("conclusion", Untrusted.wrapWithin(it, 800)) }
            summary.followUpDraft?.let { put("follow_up_draft", Untrusted.wrapWithin(it, 1200)) }
            putJsonArray("highlights") { summary.highlights.take(8).forEach { add(Untrusted.wrapWithin(it, 350)) } }
            putJsonArray("actions") {
                summary.actions.take(8).forEach { action ->
                    add(buildJsonObject {
                        put("text", Untrusted.wrapWithin(action.text, 350))
                        put("status", action.status.name.lowercase())
                    })
                }
            }
            putJsonArray("uncertainties") { summary.uncertainties.take(6).forEach { add(Untrusted.wrapWithin(it, 300)) } }
        })
    }
}

private fun voiceCallRecord(record: ConversationCall) = buildJsonObject {
    put("record_id", record.id)
    put("kind", "app_voice")
    put("started_at_ms", record.startMs)
    put("ended_at_ms", record.endMs)
    put("duration_ms", record.durationMs)
    put("spoke", record.spoke)
}

private suspend fun MikaApp.changeCallRecord(args: JsonObject): JsonObject {
    val flags = FeatureFlags.get(this)
    if (!flags.selfOperate()) return voiceFailure("authorization_required", "Allow Mika to operate its interface.")
    val action = args.text("action") ?: return voiceFailure("invalid_arguments")
    if (callRecordChangesData(action) && !flags.selfConfig()) {
        return voiceFailure("authorization_required", "Allow Mika to modify its settings.")
    }
    val id = args.text("record_id")?.takeIf(callRecordId::matches) ?: return voiceFailure("invalid_arguments")
    val runtime = calls
    runtime.records.load()
    val before = runtime.history.value.firstOrNull { it.id == id } ?: return voiceFailure("record_not_found")
    val result = when (action) {
        "mark_handled" -> runtime.setHistoryHandled(id, true)
        "mark_open" -> runtime.setHistoryHandled(id, false)
        "save_draft" -> {
            val text = args.text("text")?.takeIf { it.length <= CallHistory.MAX_DRAFT_LENGTH }
                ?: return voiceFailure("invalid_arguments")
            runtime.saveFollowUpDraft(id, text)
        }
        "retry_summary" -> {
            if (!runtime.settings.state.value.summaryEnabled) return voiceFailure("summary_authorization_required")
            runtime.retrySummary(id)
        }
        "delete_record", "delete_recording", "read_transcript", "play_recording" ->
            return confirmCallRecordChange(before, action, args)
        "stop_recording" -> return stopCallRecording(id)
        else -> return voiceFailure("invalid_arguments")
    }
    val after = runtime.history.value.firstOrNull { it.id == id }
    return callOperationReceipt(id, result, after != null && before != after)
}

private fun callRecordChangesData(action: String): Boolean =
    action !in setOf("read_transcript", "play_recording", "stop_recording")

private suspend fun MikaApp.clearSavedPhoneCalls(): JsonObject {
    val flags = FeatureFlags.get(this)
    if (!flags.selfOperate() || !flags.selfConfig()) return voiceFailure("authorization_required")
    val runtime = calls
    if (!runtime.records.load() || runtime.records.writeFailed.value) return voiceFailure("history_unavailable")
    val snapshot = runtime.history.value.toList()
    if (snapshot.isEmpty()) return buildJsonObject {
        put("ok", true)
        put("status", "unchanged")
        put("changed", false)
        put("removed_count", 0)
    }
    if (snapshot.any { !callRecordId.matches(it.id) }) return voiceFailure("history_unavailable")
    return confirmProductOperation(
        getString(R.string.calls_history_clear), getString(R.string.calls_history_clear_confirm) + "\n\n" + snapshot.size,
    ) {
        if (!flags.selfOperate() || !flags.selfConfig()) return@confirmProductOperation voiceFailure("authorization_required")
        when (runtime.records.clear(snapshot)) {
            CallHistory.Result.CHANGED -> voiceFailure("history_changed")
            CallHistory.Result.NOT_FOUND, CallHistory.Result.WRITE_FAILED -> voiceFailure("history_clear_failed")
            CallHistory.Result.SAVED -> {
                val recordingCount = withContext(Dispatchers.IO) { snapshot.count { runtime.recordings.exists(it.id) } }
                buildJsonObject {
                    put("ok", recordingCount == 0)
                    put("status", if (recordingCount == 0) "cleared" else "history_cleared_with_recordings_remaining")
                    put("changed", true)
                    put("removed_count", snapshot.size)
                    if (recordingCount > 0) {
                        put("error", "recording_delete_failed")
                        put("recordings_remaining", recordingCount)
                    }
                }
            }
        }
    }
}

private suspend fun MikaApp.openPhoneSettings(args: JsonObject): JsonObject = withContext(Dispatchers.Main.immediate) {
    if (!FeatureFlags.get(this@openPhoneSettings).selfOperate()) return@withContext voiceFailure("authorization_required")
    val controller = VoiceCallControlHost.current(this@openPhoneSettings)
        ?: return@withContext voiceFailure("call_view_unavailable")
    if (controller.live != null || calls.state.value.phase != CallPhase.IDLE) return@withContext voiceFailure("call_in_progress")
    val target = when (args.text("section")) {
        "auto_answer" -> CallSettingsTarget.AUTO_ANSWER
        "recording" -> CallSettingsTarget.RECORDING
        "summary" -> CallSettingsTarget.SUMMARY
        "history" -> CallSettingsTarget.HISTORY
        else -> return@withContext voiceFailure("invalid_arguments")
    }
    if (!CallSettingsHandoff.open(this@openPhoneSettings, target)) return@withContext voiceFailure("call_view_unavailable")
    buildJsonObject {
        put("ok", true)
        put("status", "opened_for_user")
        put("section", target.name.lowercase())
        put("changed", false)
    }
}

private fun MikaApp.confirmCallRecordChange(record: CallRecord, action: String, args: JsonObject): JsonObject {
    val id = record.id
    val offset = args.number("offset") ?: 0
    val limit = args.number("limit") ?: 12
    if (offset !in 0..1000 || limit !in 1..20) return voiceFailure("invalid_arguments")
    if (action == "read_transcript" && record.transcript.isEmpty()) return voiceFailure("transcript_not_found")
    if (action in setOf("delete_recording", "play_recording") && !calls.recordings.exists(id)) {
        return voiceFailure("recording_not_found")
    }
    val (title, question) = when (action) {
        "delete_record" -> R.string.calls_history_delete to R.string.calls_history_delete_confirm
        "delete_recording" -> R.string.calls_recording_delete to R.string.calls_recording_delete_by_mika
        "play_recording" -> R.string.calls_recording_play to R.string.calls_recording_play
        else -> R.string.calls_original_transcript to R.string.calls_transcript_share_with_mika
    }
    val locale = baseContext.resources.configuration.locales[0]
    val started = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(Date(record.startedAtMs))
    val number = record.number?.let { "\u2066$it\u2069" } ?: getString(R.string.calls_unknown_number)
    val detail = if (title == question) "$number · $started" else "$number · $started\n\n${getString(question)}"
    return confirmProductOperation(getString(title), detail) {
        withContext(Dispatchers.IO) {
            val flags = FeatureFlags.get(this@confirmCallRecordChange)
            if (!flags.selfOperate() || (callRecordChangesData(action) && !flags.selfConfig())) {
                return@withContext voiceFailure("authorization_required")
            }
            val runtime = calls
            val current = runtime.history.value.firstOrNull { it.id == id && it.startedAtMs == record.startedAtMs }
                ?: return@withContext voiceFailure("record_not_found")
            when (action) {
                "delete_record" -> {
                    val result = runtime.deleteHistory(id)
                    val gone = runtime.history.value.none { it.id == id }
                    if (result.ok && gone && runtime.recordings.exists(id)) voiceFailure("recording_delete_failed")
                    else callOperationReceipt(id, result, gone)
                }
                "delete_recording" -> {
                    if (!runtime.recordings.exists(id)) return@withContext voiceFailure("recording_not_found")
                    val deletedFromUi = withContext(Dispatchers.Main.immediate) deleteFromRow@{
                        val row = CallRecordingPlaybackHost.current(id) ?: return@deleteFromRow false
                        row.delete()
                        true
                    }
                    if (!deletedFromUi) runtime.records.deleteRecording(id)
                    if (runtime.recordings.exists(id)) voiceFailure("recording_delete_failed")
                    else callOperationReceipt(id, CallActionResult(true, getString(R.string.calls_recording_delete)), true)
                }
                "play_recording" -> playCallRecording(current)
                else -> readCallTranscript(current, offset, limit)
            }
        }
    }
}

private suspend fun MikaApp.playCallRecording(record: CallRecord): JsonObject = withContext(Dispatchers.Main.immediate) {
    val flags = FeatureFlags.get(this@playCallRecording)
    val runtime = calls
    fun mayPlay(): Boolean {
        val controller = VoiceCallControlHost.current(this@playCallRecording) ?: return false
        return flags.selfOperate() && controller.live == null && runtime.state.value.phase == CallPhase.IDLE &&
            runtime.history.value.any { it.id == record.id && it.startedAtMs == record.startedAtMs }
    }
    if (!mayPlay()) return@withContext voiceFailure("call_view_unavailable")
    var playback = CallRecordingPlaybackHost.current(record.id)
    if (playback == null) {
        if (!CallSettingsHandoff.open(this@playCallRecording, CallSettingsTarget.HISTORY, record.id)) {
            return@withContext voiceFailure("call_view_unavailable")
        }
        playback = withTimeoutOrNull(4000L) { CallRecordingPlaybackHost.await(record.id) }
            ?: return@withContext voiceFailure("call_view_unavailable")
    }
    val alreadyPlaying = playback.playing
    if (!playback.play(::mayPlay)) return@withContext voiceFailure("recording_play_failed")
    recordingPlaybackReceipt(record.id, "playing", !alreadyPlaying)
}

private suspend fun MikaApp.stopCallRecording(id: String): JsonObject = withContext(Dispatchers.Main.immediate) {
    if (VoiceCallControlHost.current(this@stopCallRecording) == null) return@withContext voiceFailure("call_view_unavailable")
    val changed = CallRecordingPlaybackHost.current(id)?.stop() == true
    recordingPlaybackReceipt(id, "stopped", changed)
}

private fun recordingPlaybackReceipt(id: String, status: String, changed: Boolean) = buildJsonObject {
    put("ok", true)
    put("record_id", id)
    put("status", status)
    put("changed", changed)
}

private fun readCallTranscript(record: CallRecord, offset: Int, limit: Int) = buildJsonObject {
    put("ok", true)
    put("record_id", record.id)
    putJsonArray("transcript") {
        record.transcript.drop(offset).take(limit).forEach { line ->
            add(buildJsonObject {
                put("speaker", Untrusted.wrapWithin(line.role, 100))
                put("text", Untrusted.wrapWithin(line.text, 500))
            })
        }
    }
    put("total", record.transcript.size)
    if (offset + limit < record.transcript.size) put("next_offset", offset + limit)
}

private fun callOperationReceipt(id: String, result: CallActionResult, changed: Boolean) = buildJsonObject {
    put("ok", result.ok)
    put("record_id", id)
    put("changed", result.ok && changed)
    put("status", if (!result.ok) "not_applied" else if (changed) "updated" else "unchanged")
    if (!result.ok) put("error", "call_operation_failed")
    put("message", Untrusted.wrapWithin(result.message, 250))
}

private fun MikaApp.voiceMediaSettings() = buildJsonObject {
    val voice = voiceSettings.state.value
    val image = ImageModelSettings.get(this@voiceMediaSettings).state.value
    val video = VideoSettings.get(this@voiceMediaSettings).state.value
    val phone = (runningCalls?.settings ?: CallSettings.create(this@voiceMediaSettings)).state.value
    put("ok", true)
    put("voice", buildJsonObject {
        put("enabled", voice.enabled)
        put("auto_read", voice.autoRead)
        put("speed", voice.speed)
        put("can_speak", voice.speakTool)
        put("max_chars", voice.maxCharsPerSpeak)
        put("save_allowed", voice.saveEnabled)
    })
    put("phone", buildJsonObject {
        put("enabled", phone.enabled)
        put("auto_answer", phone.autoAnswer)
        put("max_call_seconds", phone.maxCallSeconds)
        put("auto_answer_delay_seconds", phone.autoAnswerDelaySeconds)
        put("audio_mode", phone.audioMode.name.lowercase())
        put("audio_verified", phone.audioVerified)
        put("summary_enabled", phone.summaryEnabled)
        put("recording_enabled", phone.recordAudio)
    })
    put("image", buildJsonObject {
        put("enabled", image.enabled)
        put("configured", image.choice != null)
        put("max_per_task", image.maxPerTask)
        put("save_allowed", image.saveEnabled)
        put("ask_before_save", image.askBeforeSave)
        put("ask_before_generate", image.askBeforeGenerate)
        put("supports_edit", image.supportsEdit)
    })
    put("video", buildJsonObject {
        put("enabled", video.enabled)
        put("configured", video.choice != null)
        put("max_per_task", video.maxPerTask)
        put("duration_seconds", video.durationSec)
        put("aspect", video.aspect)
        put("resolution", video.resolution)
        val capabilities = (VideoProviders.resolve(video.choice, providers.providers.value) as? VideoSelection.Ready)?.capabilities
        capabilities?.let {
            putJsonArray("available_aspects") { it.aspects.forEach { value -> add(value) } }
            putJsonArray("available_resolutions") { it.resolutions.forEach { value -> add(value) } }
        }
    })
    put("can_change_settings", FeatureFlags.get(this@voiceMediaSettings).selfConfig())
    putJsonArray("editable_keys") {
        listOf("auto_read", "voice_speed", "voice_max_chars", "image_max_per_task", "video_max_per_task",
            "video_duration_seconds", "video_aspect", "video_resolution", "phone_max_call_seconds",
            "phone_auto_answer_delay_seconds").forEach { add(it) }
    }
}

private fun MikaApp.changeVoiceMediaSetting(args: JsonObject): JsonObject {
    if (!FeatureFlags.get(this).selfConfig()) return voiceFailure("authorization_required", "Allow Mika to modify its settings.")
    val key = args.text("key") ?: return voiceFailure("invalid_arguments")
    val value = args.text("value") ?: return voiceFailure("invalid_arguments")
    val numeric = value.toIntOrNull()
    if (key == "phone_max_call_seconds" || key == "phone_auto_answer_delay_seconds") {
        return changePhoneTiming(key, numeric)
    }
    val voice = voiceSettings.state.value
    val image = ImageModelSettings.get(this)
    val video = VideoSettings.get(this)
    val currentVideo = video.state.value
    val caps by lazy { (VideoProviders.resolve(currentVideo.choice, providers.providers.value) as? VideoSelection.Ready)?.capabilities }
    val previous = when (key) {
        "auto_read" -> voice.autoRead.toString()
        "voice_speed" -> voice.speed.toString()
        "voice_max_chars" -> voice.maxCharsPerSpeak.toString()
        "image_max_per_task" -> image.state.value.maxPerTask.toString()
        "video_max_per_task" -> currentVideo.maxPerTask.toString()
        "video_duration_seconds" -> currentVideo.durationSec.toString()
        "video_aspect" -> currentVideo.aspect
        "video_resolution" -> currentVideo.resolution
        else -> return voiceFailure("setting_not_found")
    }
    val applied = when (key) {
        "auto_read" -> value.toBooleanStrictOrNull()?.let { voiceSettings.setAutoRead(it); voiceSettings.state.value.autoRead.toString() }
        "voice_speed" -> value.toFloatOrNull()?.takeIf { it.isFinite() && it in 0.25f..4f }?.let {
            voiceSettings.setSpeed(it)
            voiceSettings.state.value.speed.toString()
        }
        "voice_max_chars" -> numeric?.takeIf { it in 1..VoiceSettingsState.MAX_CHARS_LIMIT }?.let {
            voiceSettings.setMaxChars(it)
            voiceSettings.state.value.maxCharsPerSpeak.toString()
        }
        "image_max_per_task" -> numeric?.takeIf { it in 1..ImageSettingsState.MAX_PER_TASK_LIMIT }?.let {
            image.setMaxPerTask(it)
            image.state.value.maxPerTask.toString()
        }
        "video_max_per_task" -> numeric?.takeIf { it in 1..VideoSettingsState.MAX_PER_TASK_LIMIT }?.let {
            video.setMaxPerTask(it)
            video.state.value.maxPerTask.toString()
        }
        "video_duration_seconds" -> numeric?.takeIf { it in 1..60 }?.let {
            video.setDurationSec(it)
            video.state.value.durationSec.toString()
        }
        "video_aspect" -> value.takeIf { caps?.aspects?.contains(it) == true }?.let {
            video.setAspect(it)
            video.state.value.aspect
        }
        "video_resolution" -> value.takeIf { caps?.resolutions?.contains(it) == true }?.let {
            video.setResolution(it)
            video.state.value.resolution
        }
        else -> null
    } ?: return voiceFailure("invalid_value")
    return voiceSettingReceipt(key, previous, applied)
}

private fun MikaApp.changePhoneTiming(key: String, value: Int?): JsonObject {
    val isMax = key == "phone_max_call_seconds"
    if (value == null) return voiceFailure("invalid_value")
    val valid = if (isMax) value == 0 || value in CallPolicy.MIN_SECONDS..CallPolicy.MAX_SECONDS
        else value in CallConfig.MIN_AUTO_ANSWER_DELAY_SECONDS..CallConfig.MAX_AUTO_ANSWER_DELAY_SECONDS
    if (!valid) return voiceFailure("invalid_value")
    val runtime = calls
    return synchronized(runtime.settings) {
        val state = runtime.state.value
        if (state.phase != CallPhase.IDLE || state.lockedDialRequestId != null) return@synchronized voiceFailure("call_in_progress")
        val before = runtime.settings.state.value
        val original = if (isMax) before.maxCallSeconds else before.autoAnswerDelaySeconds
        val next = if (isMax) before.copy(maxCallSeconds = value) else before.copy(autoAnswerDelaySeconds = value)
        val applied = if (original == value) before else runtime.settings.save(next)
        val actual = if (isMax) applied.maxCallSeconds else applied.autoAnswerDelaySeconds
        voiceSettingReceipt(key, original.toString(), actual.toString())
    }
}

private fun voiceSettingReceipt(key: String, previous: String, applied: String) = buildJsonObject {
    val changed = previous != applied
    put("ok", true)
    put("changed", changed)
    put("status", if (changed) "updated" else "unchanged")
    put("key", key)
    put("value", applied)
}

private suspend fun MikaApp.inAppVoiceSession(conversationId: String, name: String, args: JsonObject): JsonObject {
    if (!FeatureFlags.get(this).selfOperate()) return voiceFailure("authorization_required", "Allow Mika to operate its interface.")
    return withContext(Dispatchers.Main.immediate) {
        val controller = VoiceCallControlHost.current(this@inAppVoiceSession)
            ?: return@withContext voiceFailure("voice_screen_unavailable")
        val live = controller.live?.takeIf { it.conversationId == conversationId }
        if (name == "mika_voice_session") return@withContext voiceSession(live)
        val callId = args.text("call_id") ?: return@withContext voiceFailure("invalid_arguments")
        if (live == null || live.callId != callId) return@withContext voiceFailure("call_not_found")
        val before = voiceSession(live)
        val action = args.text("action") ?: return@withContext voiceFailure("invalid_arguments")
        when (action) {
            "show", "hide" -> {
                if (action == "show") controller.showPage() else controller.collapse()
                val after = voiceSession(live)
                return@withContext JsonObject(after + mapOf(
                    "changed" to JsonPrimitive(before != after), "navigation_requested" to JsonPrimitive(action),
                ))
            }
            "mute" -> {
                if (live.session.state.value !is VoiceCallState.Active) return@withContext voiceFailure("call_not_active")
                live.session.setMuted(true)
            }
            "private_output" -> {
                if (live.session.state.value !is VoiceCallState.Active) return@withContext voiceFailure("call_not_active")
                live.audioRoute.setSpeakerRequested(false)
                if (live.audioRoute.route.value == RouteDevice.Speaker) return@withContext voiceFailure("private_output_unavailable")
            }
            "hangup" -> live.session.hangup()
            "unmute", "speaker", "retry" -> return@withContext confirmVoiceSessionAction(conversationId, live, action)
            else -> return@withContext voiceFailure("invalid_arguments")
        }
        val after = voiceSession(live)
        JsonObject(after + ("changed" to JsonPrimitive(before != after)))
    }
}

private suspend fun MikaApp.startVoiceSession(conversationId: String): JsonObject {
    if (!FeatureFlags.get(this).selfOperate()) return voiceFailure("authorization_required")
    return withContext(Dispatchers.Main.immediate) {
        val controller = VoiceCallControlHost.current(this@startVoiceSession)
            ?: return@withContext voiceFailure("voice_screen_unavailable")
        if (controller.shownConversationId() != conversationId) return@withContext voiceFailure("conversation_not_visible")
        if (controller.live != null) return@withContext voiceFailure("voice_call_already_open")
        if (!controller.microphoneAllowed()) return@withContext voiceFailure("microphone_authorization_required")
        confirmProductOperation(getString(R.string.voicecall_menu), getString(R.string.voicecall_agent_start_confirm)) {
            withContext(Dispatchers.Main.immediate) start@{
                if (!FeatureFlags.get(this@startVoiceSession).selfOperate()) return@start voiceFailure("authorization_required")
                val current = VoiceCallControlHost.current(this@startVoiceSession)
                    ?: return@start voiceFailure("voice_screen_unavailable")
                if (current.shownConversationId() != conversationId) return@start voiceFailure("conversation_not_visible")
                if (current.live != null) return@start voiceFailure("voice_call_already_open")
                if (!current.microphoneAllowed()) return@start voiceFailure("microphone_authorization_required")
                current.start()
                val live = current.live
                if (live != null) return@start JsonObject(voiceSession(live) + ("changed" to JsonPrimitive(true)))
                val status = when ((current.stage as? VoiceCallStage.Gate)?.stage) {
                    VoiceCallGateStage.NeedPermission, VoiceCallGateStage.PermissionDenied -> "microphone_authorization_required"
                    VoiceCallGateStage.NeedListenSpeak, VoiceCallGateStage.NeedCredentials -> "voice_setup_required"
                    VoiceCallGateStage.UnsupportedProtocol -> "voice_protocol_unsupported"
                    null -> "voice_start_failed"
                }
                voiceFailure(status)
            }
        }
    }
}

private fun MikaApp.confirmVoiceSessionAction(conversationId: String, expected: VoiceCallHolder, action: String): JsonObject {
    val state = expected.session.state.value
    if (action == "retry") {
        if (state !is VoiceCallState.Failed) return voiceFailure("call_not_failed")
    } else if (state !is VoiceCallState.Active) return voiceFailure("call_not_active")
    val (title, question) = when (action) {
        "unmute" -> R.string.voicecall_unmute to R.string.voicecall_agent_unmute_confirm
        "speaker" -> R.string.voicecall_speaker to R.string.voicecall_agent_speaker_confirm
        else -> R.string.voicecall_retry to R.string.voicecall_agent_retry_confirm
    }
    return confirmProductOperation(getString(title), getString(question)) {
        withContext(Dispatchers.Main.immediate) applyAction@{
            if (!FeatureFlags.get(this@confirmVoiceSessionAction).selfOperate()) return@applyAction voiceFailure("authorization_required")
            val controller = VoiceCallControlHost.current(this@confirmVoiceSessionAction)
                ?: return@applyAction voiceFailure("voice_screen_unavailable")
            val live = controller.live?.takeIf { it === expected && it.conversationId == conversationId }
                ?: return@applyAction voiceFailure("call_not_found")
            val before = voiceSession(live)
            if (action == "retry") {
                val failed = live.session.state.value as? VoiceCallState.Failed ?: return@applyAction voiceFailure("call_not_failed")
                if (failed != state) return@applyAction voiceFailure("call_changed")
                if (!controller.microphoneAllowed()) return@applyAction voiceFailure("microphone_authorization_required")
                live.session.retry()
                val next = withTimeoutOrNull(1200L) { live.session.state.first { it != failed } }
                if (next == null) return@applyAction buildJsonObject {
                    put("ok", true)
                    put("status", "retry_requested")
                    put("changed", false)
                    put("call_id", live.callId)
                }
            } else {
                if (live.session.state.value !is VoiceCallState.Active) return@applyAction voiceFailure("call_not_active")
                if (action == "unmute") {
                    if (!controller.microphoneAllowed()) return@applyAction voiceFailure("microphone_authorization_required")
                    live.session.setMuted(false)
                } else {
                    live.audioRoute.setSpeakerRequested(true)
                    if (live.audioRoute.route.value != RouteDevice.Speaker) return@applyAction voiceFailure("speaker_unavailable")
                }
            }
            val after = voiceSession(live)
            JsonObject(after + ("changed" to JsonPrimitive(before != after)))
        }
    }
}

private fun voiceSession(call: VoiceCallHolder?) = buildJsonObject {
    put("ok", true)
    val state = call?.session?.state?.value
    put("status", when (state) {
        VoiceCallState.Connecting -> "connecting"
        VoiceCallState.MicCheck -> "checking_microphone"
        is VoiceCallState.Active -> "active"
        is VoiceCallState.Ended -> "ended"
        is VoiceCallState.Failed -> "failed"
        null -> "idle"
    })
    call?.let {
        put("call_id", it.callId)
        put("muted", it.session.muted.value)
        put("audio_route", it.audioRoute.route.value.name.lowercase())
    }
    if (state is VoiceCallState.Active) put("started_at_ms", state.startedAt)
    if (state is VoiceCallState.Ended) put("end_reason", state.reason.wire)
    if (state is VoiceCallState.Failed) put("call_error", state.error.name.lowercase())
}

private fun voiceFailure(error: String, guidance: String? = null) = buildJsonObject {
    put("ok", false)
    put("error", error)
    guidance?.let { put("message", it) }
}

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str

internal val mikaVoiceOperations = listOf(
    MikaProductOperation(
        "mika_call_history",
        "List Mika's own completed phone-call records or the current conversation's in-app voice calls. " +
            "Requires permission to operate Mika's interface. List rows contain metadata only. " +
            "To read a saved phone-call summary, supply one record_id and detail=summary.",
        writes = false,
        properties = mapOf(
            "kind" to str("Phone records (default) or in-app calls from this conversation.", listOf("phone", "app_voice")),
            "record_id" to str("Exact ID from an earlier list response."),
            "direction" to str("Phone call direction.", listOf("incoming", "outgoing")),
            "handled" to str("Phone record handling status.", listOf("open", "done")),
            "detail" to str("Request the saved summary for one phone-call ID.", listOf("summary")),
            "offset" to int("Offset from next_offset in an earlier response.", 0, 500),
            "limit" to int("Maximum number of rows. Defaults to 10.", 1, 25),
        ),
    ),
    MikaProductOperation(
        "mika_manage_call_record",
        "Manage exactly one saved phone call: mark handled/open, save an unsent draft, or retry a failed summary. " +
            "Deleting a recording or record, playing the recording on the device, and reading a transcript page ask the owner to confirm. " +
            "Playback can also be stopped. Requires permission to operate Mika's interface. Stored data changes also require permission to modify settings.",
        writes = true,
        properties = mapOf(
            "record_id" to str("Exact phone-call ID from mika_call_history."),
            "action" to str("Operation on this record.", listOf(
                "mark_handled", "mark_open", "save_draft", "retry_summary", "delete_record", "delete_recording", "read_transcript",
                "play_recording", "stop_recording",
            )),
            "text" to str("Complete draft text for save_draft. Use an empty string to clear the draft."),
            "offset" to int("Transcript page offset from next_offset.", 0, 1000),
            "limit" to int("Transcript lines to read. Defaults to 12.", 1, 20),
        ),
        required = listOf("record_id", "action"),
    ),
    MikaProductOperation(
        "mika_clear_call_history",
        "Ask the owner to clear the current snapshot of saved phone call records and their audio. " +
            "Requires permission to operate Mika's interface and modify settings.",
        writes = true,
    ),
    MikaProductOperation(
        "mika_open_phone_settings",
        "Open a native phone control for the owner: auto-answer, recording consent, summary consent, or history. " +
            "Requires permission to operate Mika's interface. The owner can review and change their settings on that page.",
        writes = true,
        properties = mapOf("section" to str("Control to open.", listOf("auto_answer", "recording", "summary", "history"))),
        required = listOf("section"),
    ),
    MikaProductOperation(
        "mika_voice_media_settings",
        "Read Mika's active voice, image, video, and phone preferences without credentials or access lists. " +
            "Returns the names of settings that Mika can change with mika_set_voice_media_settings.",
        writes = false,
    ),
    MikaProductOperation(
        "mika_set_voice_media_settings",
        "Change one reversible voice or media preference, using the same settings as the app. " +
            "Requires permission to modify Mika's settings.",
        writes = true,
        properties = mapOf(
            "key" to str(
                "Setting from mika_voice_media_settings.",
                listOf("auto_read", "voice_speed", "voice_max_chars", "image_max_per_task",
                    "video_max_per_task", "video_duration_seconds", "video_aspect", "video_resolution",
                    "phone_max_call_seconds", "phone_auto_answer_delay_seconds"),
            ),
            "value" to str("New value as a string. For auto_read use true or false. Phone max is 15–600 seconds or 0 for unlimited, and delay is 3–15 seconds."),
        ),
        required = listOf("key", "value"),
    ),
    MikaProductOperation(
        "mika_voice_session",
        "Read the live in-app voice session in this conversation. Requires permission to operate Mika's interface.",
        writes = false,
    ),
    MikaProductOperation(
        "mika_manage_voice_session",
        "Show, hide, mute, switch to private output, or end the current in-app voice session. " +
            "Unmuting, switching to the speaker, or retrying requires the owner's confirmation. " +
            "Requires permission to operate Mika's interface and the call ID returned by mika_voice_session.",
        writes = true,
        properties = mapOf(
            "call_id" to str("Exact live session ID from mika_voice_session."),
            "action" to str("Action on the existing session.", listOf(
                "show", "hide", "mute", "private_output", "hangup", "unmute", "speaker", "retry",
            )),
        ),
        required = listOf("call_id", "action"),
    ),
    MikaProductOperation(
        "mika_start_voice_session",
        "Ask the owner to start an in-app voice session in the currently visible conversation. " +
            "Requires permission to operate Mika's interface, confirmation, and the app's existing microphone and voice configuration.",
        writes = true,
    ),
)

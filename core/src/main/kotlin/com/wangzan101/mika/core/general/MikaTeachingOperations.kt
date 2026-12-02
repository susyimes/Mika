package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.str

internal val mikaTeachingOperations = listOf(
    MikaProductOperation(
        "mika_teach_status",
        "Read the status of the current Teach Mika demonstration, including the step count and any skill draft ID. Requires permission to operate Mika's interface.",
        writes = false,
    ),
    MikaProductOperation(
        "mika_open_teach",
        "Open Teach Mika for the owner to start, resume, or review a demonstration and accept its complete skill draft. Requires a visible Mika screen.",
        writes = true,
        properties = mapOf(
            "goal" to str("Optional non-sensitive goal of up to 200 characters for a new demonstration."),
            "session_id" to str("Optional exact demonstration ID to open an existing recording or review."),
        ),
    ),
    MikaProductOperation(
        "mika_manage_teach",
        "Pause a recording, finish it, retry the draft, discard it, or prepare a new demonstration of the same goal. Finishing, retrying, discarding, and repeating require owner confirmation.",
        writes = true,
        properties = mapOf(
            "session_id" to str("Exact demonstration ID returned by mika_teach_status."),
            "action" to str("Action for the current demonstration.", listOf("pause", "finish", "retry", "discard", "redo")),
        ),
        required = listOf("session_id", "action"),
    ),
)

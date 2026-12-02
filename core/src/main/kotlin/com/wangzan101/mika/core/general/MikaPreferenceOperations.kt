package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.tool.strArray

internal val mikaPreferenceOperations = listOf(
    MikaProductOperation(
        "mika_preferences",
        "Read Mika preferences, their current values, allowed choices, and the native handoff for owner-controlled settings. Requires the user's permission to change Mika settings.",
        writes = false,
        properties = mapOf("key" to str("Optional exact preference key. Omit to list all supported preferences and how to use them.")),
    ),
    MikaProductOperation(
        "mika_set_preference",
        "Change one reversible preference. Read mika_preferences for details first. Resource limits may be tightened here; increasing or clearing them requires the owner. Requires the user's permission to change Mika settings.",
        writes = true,
        properties = mapOf(
            "key" to str("Exact preference key returned by mika_preferences."),
            "value" to str("Desired value as a string, using the choices or format reported for this preference."),
        ),
        required = listOf("key", "value"),
    ),
    MikaProductOperation(
        "mika_set_app_pace",
        "Set or remove an operating pace override for an installed app. Requires the user's permission to change Mika settings.",
        writes = true,
        properties = mapOf(
            "package_name" to str("Exact package name of the app shown by phone_list_apps or the preference list."),
            "pace" to str("Operating pace. default removes the override and follows the global preference.", listOf("fast", "standard", "human", "default")),
        ),
        required = listOf("package_name", "pace"),
    ),
    MikaProductOperation(
        "mika_sms_login_status",
        "Read whether SMS login and its Android permission are enabled and how many rules exist. Requires settings permission. The owner configures rules and grants consent in native settings.",
        writes = false,
    ),
    MikaProductOperation(
        "mika_capsule_shortcuts",
        "Read the four capsule shortcuts in order and the available replacements. Requires settings permission. An installed mini app is first pinned using its own capsule pin action.",
        writes = false,
    ),
    MikaProductOperation(
        "mika_set_capsule_shortcuts",
        "Replace or reorder the four capsule shortcuts. Requires the user's permission to change Mika settings. Read mika_capsule_shortcuts first.",
        writes = true,
        properties = mapOf(
            "expected_slots" to strArray("The four shortcut IDs as last read, in order.", 4),
            "slots" to strArray("Four different shortcut IDs in the desired order, selected from current slots and available replacements.", 4),
        ),
        required = listOf("expected_slots", "slots"),
    ),
)

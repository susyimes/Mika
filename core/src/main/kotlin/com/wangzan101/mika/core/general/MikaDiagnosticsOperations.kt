package com.wangzan101.mika.core.general

internal val mikaDiagnosticsOperations = listOf(
    MikaProductOperation(
        name = "mika_self_check_status",
        description = "Run Mika's read-only device compatibility and permission checks. Returns Android and app version, " +
            "phone-control compatibility, and accessibility, notification, and battery findings. To run the remaining " +
            "checks, use mika_open_maintenance with section self_check and let the user start the native check.",
        writes = false,
    ),
)

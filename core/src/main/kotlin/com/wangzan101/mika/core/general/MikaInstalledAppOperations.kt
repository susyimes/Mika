package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str

private val installedAppId = str("ID of an installed package returned by mika_installed_app_records.")
private val savedAppTarget = mapOf(
    "app_id" to str("Saved HTML app ID from mika_list_apps."),
    "revision" to str("Saved app revision from mika_read_app."),
    "selector" to str("Visible element selector returned by inspection, such as #id or a structural DOM path."),
)
private val appPage = mapOf(
    "offset" to int("Items to skip. Use next_offset to continue.", 0, 1000),
    "limit" to int("Maximum items to return, default 10.", 1, 20),
)

internal val mikaInstalledAppOperations: List<MikaProductOperation> = listOf(
    MikaProductOperation(
        "mika_open_saved_app",
        "Open a saved HTML mini app in its actual user view and existing local storage. Requires the visible app and permission to operate Mika's interface. Reports a navigation request.",
        true,
        mapOf("app_id" to str("Saved HTML app ID from mika_list_apps.")),
        listOf("app_id"),
    ),
    MikaProductOperation(
        "mika_inspect_live_saved_app",
        "Read visible text and control selectors in the currently open saved HTML app. Requires permission to operate Mika's interface and the app view in the foreground. This observes persistent state. Use mika_test_app for isolated testing.",
        false,
        savedAppTarget,
        listOf("app_id", "revision"),
    ),
    MikaProductOperation(
        "mika_interact_live_saved_app",
        "Request the owner's confirmation for one click or input change in the currently open saved HTML app, targeting the inspected revision and visible element. Check mika_product_receipt afterwards and inspect again to verify the app result.",
        true,
        savedAppTarget + mapOf(
            "op" to str("DOM interaction to request.", listOf("click", "set_input")),
            "value" to str("New text for set_input, at most 512 characters."),
        ),
        listOf("app_id", "revision", "selector", "op"),
    ),
    MikaProductOperation(
        "mika_installed_app_records",
        "List installed package apps or inspect one app's versions, change log or declared data sources. The ID namespace is separate from saved HTML apps.",
        false,
        appPage + mapOf(
            "section" to str("Installed package records to read, default apps.", listOf("apps", "versions", "logs", "feeds")),
            "app_id" to installedAppId,
        ),
    ),
    MikaProductOperation(
        "mika_manage_installed_app",
        "Operate an installed package app through shared app operations and screens. Uninstall, data export, snapshot restore, pinning, notification-source setup and running a feed now use the owner's UI or confirmation. Version rollback without replacing data and feed changes require permission to change settings. Use miniapp_undo for eligible write batches.",
        true,
        mapOf(
            "app_id" to installedAppId,
            "op" to str("Action to perform.", listOf("open", "uninstall", "export", "pin_home", "pin_capsule", "show_versions", "restore_version", "show_log", "show_feeds", "enable_feed", "disable_feed", "run_feed")),
            "version" to int("Target version for restore_version.", 1, Int.MAX_VALUE),
            "feed_id" to str("Declared feed ID from the feeds section."),
        ),
        listOf("app_id", "op"),
    ),
    MikaProductOperation(
        "mika_export_installed_app",
        "Export an installed app code package into this conversation's workspace, or open Android sharing for a package. Sharing app data requires the owner's existing data export confirmation.",
        true,
        mapOf(
            "app_id" to installedAppId,
            "mode" to str("Where to export and whether to include data.", listOf("package_to_workspace", "share_package", "share_with_data")),
        ),
        listOf("app_id", "mode"),
    ),
    MikaProductOperation(
        "mika_miniapp_catalog",
        "Read the currently configured installed-app catalog. Listing fetches its public index from the configured GitHub repository.",
        false,
        appPage + mapOf("op" to str("Read the repository setting or list its apps. Defaults to settings.", listOf("settings", "list"))),
    ),
    MikaProductOperation(
        "mika_preview_miniapp_import",
        "Open the owner's installation preview for a .mikaapp package in the current conversation's workspace. Requires permission to operate Mika's interface. The user completes installation from the preview.",
        true,
        mapOf("path" to str("Existing .mikaapp path relative to the current conversation's workspace, or /workspace/ path.")),
        listOf("path"),
    ),
    MikaProductOperation(
        "mika_manage_miniapp_catalog",
        "Set the catalog repository with settings permission, or download a verified catalog package and open the owner's installation preview. Opening a preview does not install it.",
        true,
        mapOf(
            "op" to str("Update the setting or open an installation preview.", listOf("set_repository", "preview_install")),
            "repository" to str("GitHub owner/repository for set_repository. An empty string clears it."),
            "name" to str("Exact package name from mika_miniapp_catalog for preview_install."),
        ),
        listOf("op"),
    ),
)

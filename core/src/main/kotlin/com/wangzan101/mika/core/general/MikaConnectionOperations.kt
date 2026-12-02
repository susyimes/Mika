package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str

internal val mikaConnectionOperations = listOf(
    MikaProductOperation(
        "mika_connections",
        "Read non-secret connection and maintenance status, including phone helper, app access policy, proxy, search and environment configuration.",
        false,
        mapOf(
            "section" to str(
                "The connection or maintenance area.",
                listOf("mcp_servers", "plugins", "wechat", "computer_access", "phone_ops", "app_access", "proxy", "web_search", "env_vars", "updates", "backup"),
            ),
            "id" to str("Optional Android package name for app_access. Without it, returns category, restriction and share-grant counts."),
            "offset" to int("Offset for MCP servers or plugins. Use the next offset from the last page.", 0, 10000),
            "limit" to int("Maximum MCP servers or plugins to return. Default 10.", 1, 20),
        ),
        listOf("section"),
    ),
    MikaProductOperation(
        "mika_manage_connections",
        "Manage configured connections, installed plugins, update settings, and app access. Permission to modify Mika settings is required. Adding app or computer access, unlinking a device or account, enabling or switching web search, changing the port, and destructive plugin changes ask the owner for confirmation. For pairing, credentials or installation use mika_open_maintenance.",
        true,
        mapOf(
            "action" to str(
                "The operation to perform.",
                listOf(
                    "set_mcp_server", "test_mcp_server", "set_plugin", "restore_plugin_rules", "uninstall_plugin",
                    "set_wechat_receiving", "unbind_wechat", "set_computer_access", "set_computer_port", "unpair_relay",
                    "unpair_phone_helper", "set_app_access", "set_app_category", "revoke_app_share",
                    "set_web_search", "check_updates", "set_update_mirrors", "set_auto_updates",
                ),
            ),
            "id" to str("Stable MCP server ID, plugin ID or Android app package name."),
            "enabled" to bool("Required for toggle actions."),
            "mode" to str("Computer access setting for set_computer_access.", listOf("usb", "lan", "relay", "history")),
            "port" to int("Listening port for set_computer_port.", 1024, 65535),
            "category" to str(
                "App grouping for set_app_category.",
                listOf("finance", "social", "game", "shopping", "productivity", "media", "other", "unknown"),
            ),
            "provider" to str("Optional saved provider for set_web_search.", listOf("google", "you", "jina", "exa", "deepseek", "searxng")),
        ),
        listOf("action"),
    ),
    MikaProductOperation(
        "mika_open_maintenance",
        "Open an exact native settings page or dialog for the owner. Use phone_pairing for the Android pairing flow, computer_access for relay pairing, wechat for QR linking, and models for provider or API credential setup. This queues the interface. Requires permission to operate Mika's interface and a visible Mika screen.",
        true,
        mapOf(
            "section" to str(
                "The native settings section for the owner to use.",
                listOf(
                    "backup", "computer_access", "mcp_servers", "plugins", "wechat", "phone_ops", "phone_pairing",
                    "accessibility", "shizuku", "shell_transport", "recovery", "self_check", "about",
                    "app_access", "proxy", "web_search", "env_vars", "models", "sms_login", "during_work",
                    "run_screenshots", "background_skin", "custom_logo", "proactive", "proactive_learn",
                    "image_model", "video_model", "voice_stt", "voice_tts", "voice_services", "voice_catalog", "voice_packs", "call_mode",
                ),
            ),
            "target_id" to str("Optional configured provider ID for models or Android package name for app_access."),
        ),
        listOf("section"),
    ),
)

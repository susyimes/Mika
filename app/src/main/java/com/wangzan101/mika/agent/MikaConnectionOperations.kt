package com.wangzan101.mika.agent

import android.os.Build
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.about.CheckStatus
import com.wangzan101.mika.backup.BackupEngine
import com.wangzan101.mika.cap.phone.a11y.launchableApps
import com.wangzan101.mika.core.device.access.AppCategory
import com.wangzan101.mika.core.device.access.AppClassification
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.search.WebSearchProvider
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.mcp.McpServerState
import com.wangzan101.mika.settings.EnvVarStore
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.McpSettings
import com.wangzan101.mika.settings.NetProxyStore
import com.wangzan101.mika.settings.Prerequisites
import com.wangzan101.mika.settings.SystemStatusMonitor
import com.wangzan101.mika.settings.WebSearchSettings
import com.wangzan101.mika.wechat.WechatConnectionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

@Suppress("UNUSED_PARAMETER")
internal suspend fun MikaApp.connectionOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        when (name) {
            "mika_connections" -> connectionStatus(args)
            "mika_manage_connections" -> manageConnection(args)
            "mika_open_maintenance" -> {
                val section = args.text("section")
                val targetId = args.text("target_id")
                if (section == null || "target_id" in args && targetId == null) connectionFailure("invalid_arguments")
                else openMaintenanceSection(section, targetId)
            }
            else -> connectionFailure("unknown_tool")
        }
    }

internal fun MikaApp.openMaintenanceSection(section: String, targetId: String? = null): JsonObject {
    if (section !in MAINTENANCE_SECTIONS) return connectionFailure("invalid_arguments")
    if (!FeatureFlags.get(this).selfOperate()) return connectionFailure("authorization_required")
    if (!foreground.visible.value) return connectionFailure("foreground_required")
    if (section in PHONE_HELPER_SECTIONS && Build.VERSION.SDK_INT < Prerequisites.MIN_SDK) {
        return connectionFailure("unsupported")
    }
    if (targetId != null) {
        val exists = when (section) {
            "models" -> providers.providers.value.any { it.id == targetId }
            "app_access" -> hasLaunchableApp(targetId)
            else -> return connectionFailure("invalid_arguments")
        }
        if (!exists) return connectionFailure("not_found")
    }
    val request = selfUi.requestOpen(settingsSection = section, settingsTargetId = targetId)
    return connectionResult {
        put("status", "waiting_for_user")
        put("request_id", request)
        put("section", section)
        targetId?.let { put("target_id", it) }
    }
}

private suspend fun MikaApp.connectionStatus(args: JsonObject): JsonObject = when (args.text("section")) {
    "mcp_servers" -> connectionPage(args, mcpServers.servers.value) { server ->
        val health = mcpServers.health.value[server.id]
        put("id", server.id)
        put("name", Untrusted.wrapWithin(server.name, TEXT_LIMIT))
        put("transport", server.transport)
        put("enabled", server.enabled)
        put("connection_status", when (health?.ok) {
            true -> "connected"
            false -> "failed"
            null -> "not_checked"
        })
        put("checked_at_ms", health?.atMs)
        val allowed = health?.tools.orEmpty().filter { server.allowedTools?.contains(it) != false }
        put("tool_count", allowed.size)
        putJsonArray("tools") { allowed.take(TOOLS_LIMIT).forEach { add(Untrusted.wrapWithin(it, TEXT_LIMIT)) } }
    }
    "plugins" -> connectionPage(args, plugins.plugins.value) { plugin ->
        put("id", plugin.id)
        put("name", Untrusted.wrapWithin(plugin.name, TEXT_LIMIT))
        put("version", Untrusted.wrapWithin(plugin.version, TEXT_LIMIT))
        put("enabled", plugin.enabled)
        put("skill_count", plugin.skillNames.size)
        putJsonArray("permissions") { plugin.permissions.take(TOOLS_LIMIT).forEach { add(Untrusted.wrapWithin(it, TEXT_LIMIT)) } }
    }
    "wechat" -> connectionResult {
        put("bound", wechat.store.account() != null)
        put("enabled", wechat.store.enabled())
        put("connection_status", wechatState())
        put("device_unlock_allowed", wechat.store.unlockAllowed())
    }
    "computer_access" -> connectionResult {
        val state = mcp.state.value
        put("usb_enabled", mcp.usb.enabled.value)
        put("lan_enabled", mcp.settings.enabled.value)
        put("history_enabled", mcp.settings.historyEnabled.value)
        put("relay_enabled", mcp.relaySettings.config.value.enabled)
        put("relay_paired", mcp.relaySettings.config.value.paired)
        put("relay_device_unlock_allowed", mcp.relaySettings.config.value.deviceAccess)
        put("relay_state", mcp.relayState.value.name.lowercase())
        put("server_status", when (state) {
            McpServerState.Off -> "off"
            is McpServerState.Listening -> "listening"
            is McpServerState.Failed -> "failed"
        })
        put("configured_port", mcp.settings.port)
        put("listening_port", (state as? McpServerState.Listening)?.port)
        val activity = mcp.activity
        put("recent_clients", activity.recentClients)
        put("last_request_at_ms", activity.lastRequestAtMs)
    }
    "updates" -> {
        updates.load()
        updateStatus()
    }
    "phone_ops" -> phoneOperationStatus()
    "app_access" -> {
        val id = args.text("id")
        if ("id" in args && id == null) connectionFailure("invalid_arguments") else appAccessStatus(id)
    }
    "proxy" -> connectionResult { put("configured", NetProxyStore.get(this@connectionStatus).get().isNotBlank()) }
    "web_search" -> {
        val config = WebSearchSettings.get(this).get()
        connectionResult {
            put("enabled", config.enabled)
            put("provider", config.provider.wire)
            put("provider_ready", config.copy(enabled = true).problem == null)
        }
    }
    "env_vars" -> connectionResult { put("configured_count", EnvVarStore.get(this@connectionStatus).all().size) }
    "backup" -> connectionResult {
        put("has_existing_data", BackupEngine.create(this@connectionStatus).hasExistingData())
        put("native_confirmation_required", true)
        put("contains_plaintext_credentials", true)
    }
    else -> connectionFailure("invalid_arguments")
}

private suspend fun MikaApp.manageConnection(args: JsonObject): JsonObject {
    val action = args.text("action") ?: return connectionFailure("invalid_arguments")
    if (!FeatureFlags.get(this).selfConfig()) return connectionFailure("authorization_required")
    when (action) {
        "set_computer_port" -> return changeComputerPort(args)
        "restore_plugin_rules", "uninstall_plugin" -> return confirmPluginChange(action, args)
        "unbind_wechat", "unpair_relay", "unpair_phone_helper" -> return disconnectBinding(action)
        "set_app_access", "set_app_category", "revoke_app_share" -> return changeAppAccess(action, args)
    }
    if (action == "check_updates") {
        val completed = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
            updates.check(manual = true)
            true
        }
        if (completed == null) {
            return connectionFailure("timed_out")
        }
        return updateStatus(failed = updates.state.value.status == CheckStatus.Failed)
    }
    if (action == "test_mcp_server") {
        val id = args.text("id") ?: return connectionFailure("invalid_arguments")
        val server = mcpServers.servers.value.firstOrNull { it.id == id } ?: return connectionFailure("not_found")
        // A provisioned stdio package may need installation or repair. Use its normal owner-facing workflow.
        if (server.presetSnapshot?.packageSpec != null) return connectionFailure("native_confirmation_required")
        val result = withTimeoutOrNull(CHECK_TIMEOUT_MS) { mcpServers.test(server) }
            ?: return connectionFailure("timed_out")
        return result.fold(
            onSuccess = { tested ->
                val tools = tested.tools.filter { server.allowedTools?.contains(it) != false }
                connectionResult {
                    put("id", id)
                    put("connection_status", "connected")
                    put("tool_count", tools.size)
                    putJsonArray("tools") { tools.take(TOOLS_LIMIT).forEach { add(Untrusted.wrapWithin(it, TEXT_LIMIT)) } }
                }
            },
            onFailure = { connectionFailure("connection_failed") },
        )
    }

    val enabled = args.flag("enabled") ?: return connectionFailure("invalid_arguments")
    return when (action) {
        "set_mcp_server" -> {
            val id = args.text("id") ?: return connectionFailure("invalid_arguments")
            val before = mcpServers.servers.value.firstOrNull { it.id == id } ?: return connectionFailure("not_found")
            if (enabled && before.presetSnapshot?.packageSpec?.let { !mcpServers.packageAccepted(it) } == true) {
                return connectionFailure("native_confirmation_required")
            }
            if (!mcpServers.setEnabled(id, enabled)) return connectionFailure("save_failed")
            connectionChange(before.enabled != enabled, enabled, id)
        }
        "set_plugin" -> {
            val id = args.text("id") ?: return connectionFailure("invalid_arguments")
            val before = plugins.record(id) ?: return connectionFailure("not_found")
            if (!plugins.setEnabled(id, enabled)) return connectionFailure("save_failed")
            connectionChange(before.enabled != enabled, enabled, id)
        }
        "set_wechat_receiving" -> {
            if (wechat.store.account() == null) return connectionFailure("native_binding_required")
            val before = wechat.store.enabled()
            if (before != enabled) wechat.setEnabled(enabled)
            connectionResult {
                put("changed", before != enabled)
                put("enabled", wechat.store.enabled())
                put("connection_status", wechatState())
            }
        }
        "set_update_mirrors" -> {
            val before = updateMirrors.snapshot().enabled
            val error = updateMirrors.setEnabled(enabled)
            if (error != null) return connectionFailure("save_failed")
            connectionChange(before != enabled, enabled)
        }
        "set_auto_updates" -> {
            val before = automaticUpdates.enabled.value
            if (before != enabled) automaticUpdates.setEnabled(enabled)
            connectionChange(before != enabled, automaticUpdates.enabled.value)
        }
        "set_computer_access" -> changeComputerAccess(args, enabled)
        "set_web_search" -> changeWebSearch(args, enabled)
        else -> connectionFailure("invalid_arguments")
    }
}

private fun MikaApp.phoneOperationStatus(): JsonObject {
    val status = SystemStatusMonitor(this, phone.shellControl).status.value
    val helper = when (status.builtinShell) {
        BuiltinShellStatus.NotPaired -> "not_paired"
        BuiltinShellStatus.WirelessDebuggingOff -> "wireless_debugging_off"
        BuiltinShellStatus.Connecting -> "connecting"
        BuiltinShellStatus.Running -> "running"
        BuiltinShellStatus.Paused -> "paused"
        is BuiltinShellStatus.Failed -> "failed"
    }
    return connectionResult {
        put("supported", status.sdkInt >= Prerequisites.MIN_SDK)
        put("wireless_paired", status.wirelessPaired ?: phone.shellControl.paired)
        put("helper_status", helper)
        put("helper_restart", status.helperRestart.name.lowercase())
        put("shell_transport", status.shellTransport.name.lowercase())
        put("wireless_debugging_enabled", status.wirelessDebugging)
        put("wireless_debugging_supported", !status.wirelessDebuggingMissing)
        put("accessibility_status", status.accessibility.name.lowercase())
        put("pairing_notification_status", status.pairingChannel.name.lowercase())
        put("shizuku_installed", status.shizuku.installed)
        put("shizuku_running", status.shizuku.running)
        put("shizuku_authorized", status.shizuku.permissionGranted)
    }
}

private fun MikaApp.disconnectBinding(action: String): JsonObject = when (action) {
    "unbind_wechat" -> {
        val account = wechat.store.account()
        if (account == null) bindingStatus(changed = false, bound = false)
        else confirmConnectionChange(tr(R.string.wechat_unbind_title), tr(R.string.wechat_unbind_body)) {
            if (wechat.store.account() != account) return@confirmConnectionChange connectionFailure("binding_changed")
            wechat.unbind()
            if (wechat.store.account() != null) return@confirmConnectionChange connectionFailure("unbind_failed")
            bindingStatus(changed = true, bound = false)
        }
    }
    "unpair_relay" -> {
        val binding = mcp.relaySettings.pairing()
        if (binding == null) bindingStatus(changed = false, bound = false)
        else confirmConnectionChange(tr(R.string.relay_unpair), tr(R.string.relay_unpair_body)) {
            if (mcp.relaySettings.pairing() != binding) return@confirmConnectionChange connectionFailure("binding_changed")
            val completed = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
                mcp.unpairRelay()
                true
            }
            if (completed == null) {
                return@confirmConnectionChange connectionFailure("timed_out")
            }
            if (mcp.relaySettings.config.value.paired) return@confirmConnectionChange connectionFailure("unbind_failed")
            bindingStatus(changed = true, bound = false)
        }
    }
    "unpair_phone_helper" -> {
        if (Build.VERSION.SDK_INT < Prerequisites.MIN_SDK) connectionFailure("unsupported")
        else if (!phone.shellControl.paired) bindingStatus(changed = false, bound = false)
        else confirmConnectionChange(tr(R.string.phone_unpair_title), tr(R.string.phone_unpair_body)) {
            if (!phone.shellControl.paired) return@confirmConnectionChange bindingStatus(changed = false, bound = false)
            phone.recovery.unpair()
            if (phone.shellControl.paired) return@confirmConnectionChange connectionFailure("unbind_failed")
            bindingStatus(changed = true, bound = false)
        }
    }
    else -> connectionFailure("invalid_arguments")
}

private fun bindingStatus(changed: Boolean, bound: Boolean) = connectionResult {
    put("changed", changed)
    put("bound", bound)
}

private fun MikaApp.hasLaunchableApp(packageId: String) =
    launchableApps(packageManager, packageName).any { it.first == packageId }

private fun MikaApp.appAccessStatus(packageId: String?): JsonObject {
    val state = appAccess.current()
    if (!state.available) return connectionFailure("app_access_unavailable")
    if (packageId != null) {
        if (!hasLaunchableApp(packageId)) return connectionFailure("not_found")
        val classification = state.classifications[packageId]
        return connectionResult {
            put("id", packageId)
            put("allowed", packageId !in state.blocked)
            put("screen_share_granted", packageId in state.shareAllowed)
            put("category", (classification?.category ?: AppCategory.Unknown).name.lowercase())
            put("manual_category", classification?.manual ?: false)
        }
    }
    val packages = launchableApps(packageManager, packageName).map { it.first }
    val categories = packages.groupingBy { state.classifications[it]?.category ?: AppCategory.Unknown }.eachCount()
    return connectionResult {
        put("total", packages.size)
        put("blocked_count", packages.count { it in state.blocked })
        put("screen_share_grant_count", packages.count { it in state.shareAllowed })
        putJsonObject("categories") {
            AppCategory.entries.forEach { put(it.name.lowercase(), categories[it] ?: 0) }
        }
    }
}

private fun MikaApp.changeAppAccess(action: String, args: JsonObject): JsonObject {
    val id = args.text("id") ?: return connectionFailure("invalid_arguments")
    val before = appAccess.current()
    if (!before.available) return connectionFailure("app_access_unavailable")
    if (!hasLaunchableApp(id)) return connectionFailure("not_found")
    return when (action) {
        "set_app_access" -> {
            val enabled = args.flag("enabled") ?: return connectionFailure("invalid_arguments")
            if (enabled == (id !in before.blocked)) return connectionChange(false, enabled, id)
            if (!enabled) {
                appAccess.setBlocked(id, true)
                return connectionChange(true, id !in appAccess.current().blocked, id)
            }
            confirmConnectionChange(tr(R.string.appaccess_title), "${tr(R.string.appaccess_allowed)}\n$id\n${tr(R.string.appaccess_intro)}") {
                if (!hasLaunchableApp(id)) return@confirmConnectionChange connectionFailure("not_found")
                if (id !in appAccess.current().blocked) return@confirmConnectionChange connectionChange(false, true, id)
                appAccess.setBlocked(id, false)
                connectionChange(true, id !in appAccess.current().blocked, id)
            }
        }
        "set_app_category" -> {
            val category = args.text("category")?.let { key -> AppCategory.entries.firstOrNull { it.name.equals(key, true) } }
                ?: return connectionFailure("invalid_arguments")
            val record = AppClassification(category, manual = true)
            val changed = before.classifications[id] != record
            if (changed) appAccess.classify(mapOf(id to record))
            connectionResult {
                put("id", id)
                put("changed", changed)
                put("category", category.name.lowercase())
                put("manual_category", true)
            }
        }
        "revoke_app_share" -> {
            val changed = id in before.shareAllowed
            if (changed) appAccess.setShareAllowed(id, false)
            connectionResult {
                put("id", id)
                put("changed", changed)
                put("screen_share_granted", id in appAccess.current().shareAllowed)
            }
        }
        else -> connectionFailure("invalid_arguments")
    }
}

private suspend fun MikaApp.changeWebSearch(args: JsonObject, enabled: Boolean): JsonObject {
    val settings = WebSearchSettings.get(this)
    val before = settings.get()
    val provider = if ("provider" in args) WebSearchProvider.of(args.text("provider"))
        ?: return connectionFailure("invalid_arguments")
    else before.provider
    val after = before.copy(enabled = enabled, provider = provider)
    if (after == before) return connectionChange(false, enabled)
    if (after.problem != null) return connectionFailure("native_setup_required")
    val apply: suspend () -> JsonObject = apply@{
        if (settings.get() != before) return@apply connectionFailure("settings_changed")
        settings.set(after)
        val saved = settings.get()
        if (saved.enabled != enabled || saved.provider != provider) return@apply connectionFailure("save_failed")
        connectionResult {
            put("changed", true)
            put("enabled", enabled)
            put("provider", provider.wire)
        }
    }
    if (!enabled && provider == before.provider) return apply()
    return confirmConnectionChange(tr(R.string.web_search_title), provider.wire, apply)
}

private suspend fun MikaApp.changeComputerAccess(args: JsonObject, enabled: Boolean): JsonObject {
    val mode = args.text("mode")?.let { key -> ComputerMode.entries.firstOrNull { it.key == key } }
        ?: return connectionFailure("invalid_arguments")
    if (enabled == computerAccessEnabled(mode)) return connectionChange(false, enabled)
    if (enabled && mode == ComputerMode.Relay && !mcp.relaySettings.config.value.paired) {
        return connectionFailure("native_binding_required")
    }
    if (!enabled) return saveComputerAccess(mode, false)
    return confirmConnectionChange(tr(mode.title), tr(mode.detail)) { saveComputerAccess(mode, true) }
}

private fun MikaApp.computerAccessEnabled(mode: ComputerMode): Boolean = when (mode) {
    ComputerMode.Usb -> mcp.usb.enabled.value
    ComputerMode.Lan -> mcp.settings.enabled.value
    ComputerMode.Relay -> mcp.relaySettings.config.value.enabled
    ComputerMode.History -> mcp.settings.historyEnabled.value
}

private fun MikaApp.saveComputerAccess(mode: ComputerMode, enabled: Boolean): JsonObject {
    val before = computerAccessEnabled(mode)
    if (before == enabled) return connectionChange(false, enabled)
    when (mode) {
        ComputerMode.Usb -> mcp.setUsbEnabled(enabled)
        ComputerMode.Lan -> mcp.setEnabled(enabled)
        ComputerMode.Relay -> {
            if (enabled && !mcp.relaySettings.config.value.paired) return connectionFailure("native_binding_required")
            mcp.setRelayEnabled(enabled)
        }
        ComputerMode.History -> mcp.settings.setHistoryEnabled(enabled)
    }
    if (computerAccessEnabled(mode) != enabled) return connectionFailure("save_failed")
    return connectionResult {
        put("mode", mode.key)
        put("enabled", enabled)
        put("changed", true)
        put("status", "setting_applied")
    }
}

private fun MikaApp.changeComputerPort(args: JsonObject): JsonObject {
    val port = args.integer("port", 0, McpSettings.PORT_RANGE)?.takeIf { it in McpSettings.PORT_RANGE }
        ?: return connectionFailure("invalid_arguments")
    val before = mcp.settings.port
    if (port == before) return connectionResult { put("changed", false); put("configured_port", before) }
    return confirmConnectionChange(
        tr(R.string.mcp_port_title),
        "${tr(R.string.mcp_port_custom)}: $port\n${tr(R.string.mcp_port_dialog_sub)}",
    ) {
        if (mcp.settings.port != before) return@confirmConnectionChange connectionFailure("settings_changed")
        mcp.setPort(port)
        if (mcp.settings.port != port) return@confirmConnectionChange connectionFailure("save_failed")
        connectionResult {
            put("changed", true)
            put("configured_port", port)
            put("status", "setting_applied")
        }
    }
}

private fun MikaApp.confirmPluginChange(action: String, args: JsonObject): JsonObject {
    val id = args.text("id") ?: return connectionFailure("invalid_arguments")
    val plugin = plugins.record(id) ?: return connectionFailure("not_found")
    val uninstall = action == "uninstall_plugin"
    val title = tr(if (uninstall) R.string.plugins_uninstall else R.string.plugins_rules_restore)
    val detail = if (uninstall) tr(R.string.plugins_uninstall_body) else tr(R.string.plugins_rules_view)
    return confirmConnectionChange(title, "${plugin.name.take(TEXT_LIMIT)}\n$id\n$detail") {
        val applied = if (uninstall) plugins.uninstall(id, expected = plugin) else plugins.restoreRules(id, expected = plugin)
        if (!applied) return@confirmConnectionChange connectionFailure("plugin_changed_or_unavailable")
        connectionResult { put("changed", true); put("id", id) }
    }
}

private fun MikaApp.confirmConnectionChange(title: String, detail: String, perform: suspend () -> JsonObject): JsonObject {
    if (!foreground.visible.value) return connectionFailure("foreground_required")
    return confirmProductOperation(title, detail) {
        withContext(Dispatchers.IO) {
            if (!FeatureFlags.get(this@confirmConnectionChange).selfConfig()) {
                connectionFailure("authorization_required")
            } else {
                perform()
            }
        }
    }
}

private enum class ComputerMode(val key: String, val title: Int, val detail: Int) {
    Usb("usb", R.string.mcp_usb_title, R.string.mcp_usb_on),
    Lan("lan", R.string.mcp_network_enable, R.string.mcp_network_scope),
    Relay("relay", R.string.relay_enable, R.string.relay_client_help),
    History("history", R.string.mcp_history_title, R.string.mcp_history_detail),
}

private fun MikaApp.updateStatus(failed: Boolean = false): JsonObject {
    val current = updates.state.value
    val mirrors = updateMirrors.snapshot()
    return buildJsonObject {
        put("ok", !failed)
        if (failed) put("error", "update_check_failed")
        put("installed_version", BuildConfig.VERSION_NAME)
        put("check_status", current.status.name.lowercase())
        put("update_available", current.hasUpdate)
        put("automatic_updates", automaticUpdates.enabled.value)
        put("mirrors_enabled", mirrors.enabled)
        put("mirror_count", mirrors.mirrors.size)
        current.latest?.let { release ->
            put("latest_version", Untrusted.wrapWithin(release.version, TEXT_LIMIT))
            release.date?.let { put("release_date", Untrusted.wrapWithin(it, TEXT_LIMIT)) }
            put("release_notes", Untrusted.wrapWithin(release.notes, RELEASE_NOTES_LIMIT))
        }
    }
}

private fun MikaApp.wechatState(): String = when (wechat.state.value) {
    WechatConnectionState.Off -> "off"
    WechatConnectionState.NeedsBinding -> "needs_binding"
    WechatConnectionState.Connecting -> "connecting"
    WechatConnectionState.Connected -> "connected"
    is WechatConnectionState.Failed -> "failed"
}

private fun connectionResult(fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
    put("ok", true)
    fields()
}

private fun connectionFailure(error: String) = buildJsonObject {
    put("ok", false)
    put("error", error)
}

private fun connectionChange(changed: Boolean, enabled: Boolean, id: String? = null) = connectionResult {
    put("changed", changed)
    put("enabled", enabled)
    id?.let { put("id", it) }
}

private fun <T> connectionPage(args: JsonObject, entries: List<T>, item: JsonObjectBuilder.(T) -> Unit): JsonObject {
    val offset = args.integer("offset", 0, 0..10000) ?: return connectionFailure("invalid_arguments")
    val limit = args.integer("limit", 10, 1..20) ?: return connectionFailure("invalid_arguments")
    val shown = entries.drop(offset).take(limit)
    return connectionResult {
        put("total", entries.size)
        put("next_offset", (offset + shown.size).takeIf { it < entries.size })
        putJsonArray("items") { shown.forEach { entry -> addJsonObject { item(entry) } } }
    }
}

private fun JsonObject.text(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= TEXT_LIMIT }

private fun JsonObject.flag(key: String): Boolean? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun JsonObject.integer(key: String, default: Int, range: IntRange): Int? {
    val value = get(key) ?: return default
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in range }
}

private const val TEXT_LIMIT = 200
private const val TOOLS_LIMIT = 20
private const val RELEASE_NOTES_LIMIT = 3000
private const val CHECK_TIMEOUT_MS = 30_000L
private val MAINTENANCE_SECTIONS = setOf(
    "backup", "computer_access", "mcp_servers", "plugins", "wechat", "phone_ops", "phone_pairing", "accessibility",
    "shizuku", "shell_transport", "recovery", "self_check", "about", "app_access", "proxy", "web_search", "env_vars",
    "models", "sms_login", "during_work", "run_screenshots", "background_skin", "custom_logo", "proactive", "proactive_learn",
    "image_model", "video_model", "voice_stt", "voice_tts", "voice_services", "voice_catalog", "voice_packs", "call_mode",
)
private val PHONE_HELPER_SECTIONS = setOf("phone_pairing", "shizuku", "shell_transport", "recovery", "self_check")

package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ui.AttachFiles
import com.wangzan101.mika.core.miniapp.AppOrigin
import com.wangzan101.mika.core.miniapp.MiniAppPackage
import com.wangzan101.mika.core.miniapp.RollbackResult
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.miniapp.MiniAppActivity
import com.wangzan101.mika.miniapp.MiniAppFeeds
import com.wangzan101.mika.miniapp.MiniAppImportActivity
import com.wangzan101.mika.miniapp.MiniAppLiveSession
import com.wangzan101.mika.miniapp.MiniAppMarket
import com.wangzan101.mika.miniapp.MiniAppPanel
import com.wangzan101.mika.miniapp.MiniAppTransfer
import com.wangzan101.mika.miniapp.MiniApps
import com.wangzan101.mika.miniapp.installedAppRecords
import com.wangzan101.mika.miniapp.revision
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TriggerRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal suspend fun MikaApp.installedAppOperation(
    conversationId: String,
    name: String,
    args: JsonObject,
): JsonObject = withContext(Dispatchers.IO) {
    try {
        when (name) {
            "mika_open_saved_app" -> openSavedApp(args)
            "mika_inspect_live_saved_app" -> interactWithSavedApp(args, writes = false)
            "mika_interact_live_saved_app" -> interactWithSavedApp(args, writes = true)
            "mika_installed_app_records" -> readInstalledRecords(args)
            "mika_manage_installed_app" -> manageInstalledApp(args)
            "mika_export_installed_app" -> exportInstalledApp(conversationId, args)
            "mika_miniapp_catalog" -> readCatalog(args)
            "mika_preview_miniapp_import" -> previewWorkspacePackage(conversationId, args)
            "mika_manage_miniapp_catalog" -> manageCatalog(args)
            else -> appFailure("unknown_tool")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        appFailure("miniapp_operation_failed")
    }
}

private suspend fun MikaApp.interactWithSavedApp(args: JsonObject, writes: Boolean): JsonObject {
    val flags = FeatureFlags.get(this)
    if (!flags.selfOperate()) return appFailure("authorization_required")
    if (!foreground.visible.value) return appFailure("foreground_required")
    val id = args.id() ?: return appFailure("invalid_arguments")
    val revision = args.text("revision")?.takeIf { savedAppRevisionPattern.matches(it) } ?: return appFailure("invalid_arguments")
    val record = miniApps.get(id) ?: return appFailure("app_not_found")
    if (record.revision() != revision) return appFailure("revision_conflict")
    val selector = args.text("selector")?.takeIf(MiniAppLiveSession::validSelector)
    if ((writes || "selector" in args) && selector == null) return appFailure("invalid_selector")
    val target = withContext(Dispatchers.Main) { MiniAppLiveSession.capture(id, revision) }
        ?: return appFailure("live_page_unavailable")
    val inspect = buildJsonObject {
        put("op", "inspect")
        selector?.let { put("selector", it) }
    }
    val observed = withContext(Dispatchers.Main) {
        if (flags.selfOperate()) MiniAppLiveSession.perform(target, inspect) else appFailure("authorization_required")
    }
    if (!writes || observed["ok"] != JsonPrimitive(true)) return observed
    val op = args.text("op")?.takeIf { it == "click" || it == "set_input" } ?: return appFailure("invalid_arguments")
    val value = if (op == "set_input") args.text("value")?.takeIf { it.length <= 512 } ?: return appFailure("invalid_arguments") else null
    val element = (observed["page"] as? JsonObject)?.get("element") as? JsonObject ?: return appFailure("invalid_page_result")
    if (element[if (op == "click") "clickable" else "editable"] != JsonPrimitive(true)) return appFailure("action_unavailable")
    val action = buildJsonObject {
        put("op", op)
        put("selector", selector)
        value?.let { put("value", it) }
    }
    val detail = buildString {
        appendLine(Redactor.text(record.title).take(120))
        appendLine(if (op == "click") "点击小程序控件" else "填写小程序输入框")
        appendLine(JsonPrimitive(selector).toString())
        if (value != null) appendLine(JsonPrimitive(value).toString())
    }
    return confirmProductOperation(getString(R.string.miniapp_library_title), detail) {
        if (!flags.selfOperate()) return@confirmProductOperation appFailure("authorization_required")
        if (!foreground.visible.value) return@confirmProductOperation appFailure("foreground_required")
        val current = withContext(Dispatchers.IO) { miniApps.get(id) }
        if (current?.revision() != revision) return@confirmProductOperation appFailure("revision_conflict")
        withContext(Dispatchers.Main) {
            val again = MiniAppLiveSession.perform(target, inspect)
            if (again["ok"] != JsonPrimitive(true)) return@withContext again
            if (again["page"] != observed["page"]) return@withContext appFailure("live_element_changed")
            if (!flags.selfOperate() || !foreground.visible.value) return@withContext appFailure("authorization_required")
            MiniAppLiveSession.perform(target, action)
        }
    }
}

private suspend fun MikaApp.openSavedApp(args: JsonObject): JsonObject {
    val id = args.id() ?: return appFailure("invalid_arguments")
    if (!FeatureFlags.get(this).selfOperate()) return appFailure("authorization_required")
    if (miniApps.get(id) == null) return appFailure("app_not_found")
    return withContext(Dispatchers.Main) {
        if (!FeatureFlags.get(this@openSavedApp).selfOperate()) return@withContext appFailure("authorization_required")
        if (!foreground.visible.value) return@withContext appFailure("foreground_required")
        val request = selfUi.requestOpen(miniAppId = id)
        appResult("navigation_requested", id) { put("request_id", request) }
    }
}

private fun MikaApp.readInstalledRecords(args: JsonObject): JsonObject {
    val mini = MiniApps.get(this)
    if (!mini.enabled()) return appFailure("miniapps_disabled")
    val page = args.page() ?: return appFailure("invalid_pagination")
    val section = args.text("section") ?: "apps"
    if (section !in setOf("apps", "versions", "logs", "feeds")) return appFailure("invalid_section")
    if (section != "apps") {
        val id = args.id() ?: return appFailure("invalid_arguments")
        return installedAppRecords(this, id, section, page.offset, page.limit)
    }
    val items = mini.store.list().sortedByDescending { it.usedMs }.map { entry ->
        buildJsonObject {
            put("app_id", entry.id)
            put("name", Untrusted.wrapWithin(entry.name, 120))
            put("version", entry.version)
            put("origin", entry.origin.name.lowercase())
            put("created_at_ms", entry.createdMs)
            put("updated_at_ms", entry.updatedMs)
            put("last_used_at_ms", entry.usedMs)
        }
    }
    return appResult("listed") {
        put("section", section)
        putPage(items, page)
    }
}

private suspend fun MikaApp.manageInstalledApp(args: JsonObject): JsonObject {
    val mini = MiniApps.get(this)
    if (!mini.enabled()) return appFailure("miniapps_disabled")
    val id = args.id() ?: return appFailure("invalid_arguments")
    val op = args.text("op") ?: return appFailure("invalid_arguments")
    if (mini.store.entry(id) == null) return appFailure("app_not_found")
    return when (op) {
        "open" -> openInstalled(id)
        "uninstall" -> openInstalled(id, MiniAppPanel.Delete)
        "export" -> openInstalled(id, MiniAppPanel.Export)
        "show_feeds" -> openInstalled(id, MiniAppPanel.Feeds)
        "show_versions" -> openInstalled(id, MiniAppPanel.Versions)
        "show_log" -> openInstalled(id, MiniAppPanel.Log)
        "pin_home" -> openInstalled(id, MiniAppPanel.PinHome)
        "pin_capsule" -> openInstalled(id, MiniAppPanel.PinCapsule)
        "restore_version" -> restoreInstalledVersion(mini, id, args)
        "enable_feed", "disable_feed", "run_feed" -> changeInstalledFeed(mini, id, op, args)
        else -> appFailure("unsupported_operation")
    }
}

private suspend fun MikaApp.openInstalled(id: String, panel: MiniAppPanel? = null): JsonObject = withContext(Dispatchers.Main) {
    val app = this@openInstalled
    if (!FeatureFlags.get(app).selfOperate()) return@withContext appFailure("authorization_required")
    if (!foreground.visible.value) return@withContext appFailure("foreground_required")
    if (!MiniAppActivity.requestOpen(app, id, panel)) return@withContext appFailure("navigation_failed")
    val needsOwner = panel in setOf(MiniAppPanel.Delete, MiniAppPanel.Export, MiniAppPanel.PinHome, MiniAppPanel.PinCapsule)
    appResult(if (needsOwner) "confirmation_requested" else "navigation_requested", id)
}

private suspend fun MikaApp.restoreInstalledVersion(mini: MiniApps, id: String, args: JsonObject): JsonObject {
    if (!FeatureFlags.get(this).selfConfig()) return appFailure("authorization_required")
    val version = args.number("version")?.takeIf { it > 0 } ?: return appFailure("invalid_arguments")
    if (mini.store.entry(id)?.version == version) return appResult("already_current", id) { put("version", version) }
    if (mini.store.versions(id).none { it.version == version }) return appFailure("version_not_found")
    return when (val result = mini.rollback(id, version, useSnapshot = false)) {
        RollbackResult.Done -> {
            if (mini.store.entry(id)?.version != version) return appFailure("version_state_changed")
            appResult("restored", id) { put("version", version); put("changed", true) }
        }
        RollbackResult.NoSnapshot -> appFailure("snapshot_unavailable")
        is RollbackResult.NeedsSnapshot -> {
            val opened = openInstalled(id, MiniAppPanel.Versions)
            buildJsonObject {
                put("ok", false)
                put("status", "confirmation_required")
                put("error", "snapshot_requires_confirmation")
                put("app_id", id)
                put("version", version)
                put("snapshot_at_ms", result.atMs)
                put("newer_rows", result.newerRows)
                put("presentation", opened)
            }
        }
    }
}

private suspend fun MikaApp.changeInstalledFeed(mini: MiniApps, id: String, op: String, args: JsonObject): JsonObject {
    if (!FeatureFlags.get(this).selfConfig()) return appFailure("authorization_required")
    val feedId = args.text("feed_id")?.takeIf { it.length in 1..128 } ?: return appFailure("invalid_arguments")
    val entry = mini.store.entry(id) ?: return appFailure("app_not_found")
    val feed = mini.store.manifest(id, entry.version).feeds.firstOrNull { it.id == feedId } ?: return appFailure("feed_not_found")
    val state = entry.feeds[feedId]
    if (op == "run_feed") {
        if (MikaPause.get(this).paused()) return appFailure("paused")
        val triggerId = state?.takeIf { it.enabled }?.triggerId ?: return appFailure("feed_not_scheduled")
        val app = this
        val detail = Redactor.text("${entry.name}\n${feed.title}").take(400)
        return confirmProductOperation(getString(R.string.plans_run_now), detail) {
            withContext(Dispatchers.IO) {
                if (!FeatureFlags.get(app).selfConfig()) return@withContext appFailure("authorization_required")
                if (MikaPause.get(app).paused()) return@withContext appFailure("paused")
                val current = mini.store.entry(id) ?: return@withContext appFailure("app_not_found")
                if (current.version != entry.version || current.feeds[feedId] != state) {
                    return@withContext appFailure("feed_state_changed")
                }
                synchronized(TriggerRuntime) {
                    val plan = TriggerRuntime.list(app).firstOrNull {
                        it.id == triggerId && it.enabled && it.miniappId == id && it.miniappFeed == feedId
                    } ?: return@synchronized appFailure("feed_not_scheduled")
                    TriggerRuntime.runNow(app, plan.id)
                    appResult("dispatch_requested", id) { put("feed_id", feedId) }
                }
            }
        }
    }
    val enable = op == "enable_feed"
    if (enable && state?.enabled == true) return appResult("already_enabled", id) { put("feed_id", feedId) }
    if (enable && feed.on.notification != null) {
        val opened = openInstalled(id, MiniAppPanel.Feeds)
        return buildJsonObject {
            put("ok", false)
            put("status", "confirmation_required")
            put("error", "notification_feed_requires_confirmation")
            put("app_id", id)
            put("feed_id", feedId)
            put("presentation", opened)
        }
    }
    if (enable) {
        if (MiniAppFeeds.enable(this, id, feedId, state?.apps.orEmpty(), allowNotification = false).isFailure) {
            return appFailure("feed_enable_failed")
        }
    } else MiniAppFeeds.disable(this, id, feedId)
    val actual = mini.store.entry(id) ?: return appFailure("app_not_found")
    val enabled = actual.feeds[feedId]?.enabled == true
    if (enabled != enable) return appFailure("feed_state_changed")
    return appResult(if (enabled) "enabled" else "disabled", id) {
        put("feed_id", feedId)
        put("changed", enabled != (state?.enabled == true) || state?.triggerId != actual.feeds[feedId]?.triggerId)
    }
}

private fun MikaApp.readCatalog(args: JsonObject): JsonObject {
    if (!MiniApps.get(this).enabled()) return appFailure("miniapps_disabled")
    val repo = MiniAppMarket.repo(this)
    return when (args.text("op") ?: "settings") {
        "settings" -> appResult("read") { put("repository", repo) }
        "list" -> {
            if (!MiniAppMarket.validRepo(repo)) return appFailure("repository_not_configured")
            val page = args.page() ?: return appFailure("invalid_pagination")
            val items = MiniAppMarket().list(repo).map { entry ->
                buildJsonObject {
                    put("name", entry.name)
                    put("title", Untrusted.wrapWithin(entry.title, 120))
                    put("description", Untrusted.wrapWithin(entry.description, 360))
                    put("bytes", entry.bytes)
                    put("sha256", entry.sha256)
                }
            }
            appResult("listed") {
                put("repository", repo)
                putPage(items, page)
            }
        }
        else -> appFailure("unsupported_operation")
    }
}

private suspend fun MikaApp.manageCatalog(args: JsonObject): JsonObject {
    if (!MiniApps.get(this).enabled()) return appFailure("miniapps_disabled")
    val flags = FeatureFlags.get(this)
    return when (args.text("op")) {
        "set_repository" -> {
            if (!flags.selfConfig()) return appFailure("authorization_required")
            val repo = args.text("repository")?.trim() ?: return appFailure("invalid_arguments")
            if (repo.isNotEmpty() && !MiniAppMarket.validRepo(repo)) return appFailure("invalid_repository")
            val saved = MiniAppMarket.setRepo(this, repo) ?: return appFailure("repository_save_failed")
            if (saved.repository != repo) appFailure("repository_state_changed") else appResult("saved") {
                put("repository", saved.repository)
                put("changed", saved.changed)
            }
        }
        "preview_install" -> {
            if (!flags.selfOperate()) return appFailure("authorization_required")
            if (!foreground.visible.value) return appFailure("foreground_required")
            val name = args.text("name")?.takeIf { MiniAppMarket.validName(it) } ?: return appFailure("invalid_arguments")
            val repo = MiniAppMarket.repo(this)
            if (!MiniAppMarket.validRepo(repo)) return appFailure("repository_not_configured")
            val market = MiniAppMarket()
            val entry = market.list(repo).firstOrNull { it.name == name } ?: return appFailure("catalog_app_not_found")
            val bytes = market.download(repo, entry)
            openPackagePreview(bytes, AppOrigin.Directory, name, repo)
        }
        else -> appFailure("unsupported_operation")
    }
}

private suspend fun MikaApp.previewWorkspacePackage(conversationId: String, args: JsonObject): JsonObject {
    if (!MiniApps.get(this).enabled()) return appFailure("miniapps_disabled")
    if (!FeatureFlags.get(this).selfOperate()) return appFailure("authorization_required")
    if (!foreground.visible.value) return appFailure("foreground_required")
    val path = args.text("path")?.takeIf { it.length in 1..1024 && it.endsWith(".mikaapp", ignoreCase = true) }
        ?: return appFailure("invalid_arguments")
    val bytes = AttachFiles.readSent(this, conversationId, path, MiniAppPackage.MAX_BYTES)
        ?: return appFailure("package_unavailable")
    return openPackagePreview(bytes, AppOrigin.Imported, path.substringAfterLast('/'))
}

private suspend fun MikaApp.openPackagePreview(
    bytes: ByteArray,
    origin: AppOrigin,
    name: String,
    repository: String? = null,
): JsonObject = withContext(Dispatchers.Main) {
    val app = this@openPackagePreview
    if (!FeatureFlags.get(app).selfOperate()) return@withContext appFailure("authorization_required")
    if (!foreground.visible.value) return@withContext appFailure("foreground_required")
    if (repository != null && MiniAppMarket.repo(app) != repository) return@withContext appFailure("repository_state_changed")
    val handoff = MiniAppTransfer.handoff(bytes, origin)
    try {
        MiniAppImportActivity.openHanded(app, handoff)
    } catch (_: Exception) {
        MiniAppTransfer.release(handoff)
        return@withContext appFailure("navigation_failed")
    }
    appResult("confirmation_requested") { put("name", Untrusted.wrapWithin(name, 180)) }
}

private val miniAppIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val savedAppRevisionPattern = Regex("[a-f0-9]{64}")
private fun JsonObject.id(): String? = text("app_id")?.takeIf(miniAppIdPattern::matches)
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private data class AppPage(val offset: Int, val limit: Int)

private fun JsonObject.page(): AppPage? {
    val offset = if ("offset" in this) number("offset") ?: return null else 0
    val limit = if ("limit" in this) number("limit") ?: return null else 10
    return AppPage(offset, limit).takeIf { offset in 0..1000 && limit in 1..20 }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putPage(items: List<JsonObject>, page: AppPage) {
    val pageItems = items.drop(page.offset).take(page.limit)
    put("total", items.size)
    put("items", JsonArray(pageItems))
    put("next_offset", (page.offset + pageItems.size).takeIf { it < items.size })
}

private fun appResult(
    status: String,
    id: String? = null,
    fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
) = buildJsonObject {
    put("ok", true)
    put("status", status)
    id?.let { put("app_id", it) }
    fields()
}

private fun appFailure(reason: String) = buildJsonObject {
    put("ok", false)
    put("error", reason)
}

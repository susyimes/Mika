package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.core.miniapp.MiniAppStore
import com.wangzan101.mika.core.workspace.SandboxPaths
import com.wangzan101.mika.miniapp.MiniAppActivity
import com.wangzan101.mika.miniapp.MiniAppPanel
import com.wangzan101.mika.miniapp.MiniAppTransfer
import com.wangzan101.mika.miniapp.MiniApps
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun MikaApp.exportInstalledApp(conversationId: String, args: JsonObject): JsonObject {
    val flags = FeatureFlags.get(this)
    if (!flags.selfOperate()) return exportFailure("authorization_required")
    val mini = MiniApps.get(this)
    if (!mini.enabled()) return exportFailure("miniapps_disabled")
    val id = args.exportString("app_id")?.takeIf { it.length <= 128 && MiniAppStore.ID.matches(it) }
        ?: return exportFailure("invalid_arguments")
    if (mini.store.entry(id) == null) return exportFailure("app_not_found")
    return when (args.exportString("mode")) {
        "package_to_workspace" -> exportToWorkspace(conversationId, id, flags)
        "share_package" -> requestExportShare(id, flags, withData = false)
        "share_with_data" -> requestExportShare(id, flags, withData = true)
        else -> exportFailure("invalid_arguments")
    }
}

private suspend fun MikaApp.requestExportShare(id: String, flags: FeatureFlags, withData: Boolean): JsonObject =
    withContext(Dispatchers.Main) {
        if (!flags.selfOperate()) return@withContext exportFailure("authorization_required")
        if (!foreground.visible.value) return@withContext exportFailure("foreground_required")
        val panel = if (withData) MiniAppPanel.ExportWithData else MiniAppPanel.ExportPackage
        if (!MiniAppActivity.requestOpen(this@requestExportShare, id, panel)) return@withContext exportFailure("navigation_failed")
        buildJsonObject {
            put("ok", true)
            put("changed", false)
            put("app_id", id)
            put("status", if (withData) "confirmation_requested" else "share_sheet_requested")
            put("includes_data", withData)
        }
    }

private suspend fun MikaApp.exportToWorkspace(conversationId: String, id: String, flags: FeatureFlags): JsonObject {
    val packed = try {
        MiniAppTransfer.packExport(this, id, withData = false)
    } catch (_: MiniAppTransfer.TooLarge) {
        return exportFailure("package_too_large")
    }
    val dirs = SandboxDirs(this)
    val workspace = dirs.workspace(workspaceResolver.resolve(conversationId))
    val directory = "out/miniapps"
    return dirs.tree.shared {
        if (!flags.selfOperate()) return@shared exportFailure("authorization_required")
        if (!flags.miniApps()) return@shared exportFailure("miniapps_disabled")
        // A conversation can export before any attachment or sandbox run creates its workspace.
        dirs.gate.mkdirs(filesDir, workspace.relativeTo(filesDir).invariantSeparatorsPath)
        val (name, file) = dirs.gate.createNumbered(workspace, directory, "$id-v${packed.version}.mikaapp")
        file.use {
            try {
                it.write(packed.bytes)
                check(it.currentSize() == packed.bytes.size.toLong()) { "incomplete mini app export" }
            } catch (e: Throwable) {
                runCatching { it.delete() }
                throw e
            }
        }
        buildJsonObject {
            put("ok", true)
            put("changed", true)
            put("status", "exported")
            put("app_id", id)
            put("version", packed.version)
            put("path", "${SandboxPaths.WORKSPACE}/$directory/$name")
            put("bytes", packed.bytes.size)
            put("includes_data", false)
        }
    }
}

private fun JsonObject.exportString(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun exportFailure(code: String) = buildJsonObject {
    put("ok", false)
    put("error", code)
}

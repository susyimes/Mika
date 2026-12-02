package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.files.ui.FolderGrantRequest
import com.wangzan101.mika.files.ui.requestFolderGrant
import com.wangzan101.mika.record.DetailedTraces
import com.wangzan101.mika.settings.DeviceDirectory
import com.wangzan101.mika.settings.DeviceDirectoryStore
import com.wangzan101.mika.settings.FeatureFlags
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun MikaApp.libraryDirectoryOperation(name: String, args: JsonObject): JsonObject? = when (name) {
    "mika_device_directories" -> directoryStatus()
    "mika_add_directory_hint", "mika_delete_directory_hint", "mika_set_directory_hint_access", "mika_sync_directory_hints" ->
        directoryManagementBlocked(shell = true) ?: when (name) {
            "mika_add_directory_hint" -> addDirectoryHint(args)
            "mika_delete_directory_hint" -> changeDirectoryHint(args, delete = true)
            "mika_set_directory_hint_access" -> changeDirectoryHint(args, delete = false)
            else -> syncDirectoryHints()
        }
    "mika_request_folder_access", "mika_change_folder_scope", "mika_revoke_folder_access" ->
        directoryManagementBlocked(shell = false) ?: when (name) {
            "mika_request_folder_access" -> requestDirectoryGrant(args, existingRequired = false)
            "mika_change_folder_scope" -> requestDirectoryGrant(args, existingRequired = true)
            else -> revokeDirectoryGrant(args)
        }
    else -> null
}

private fun MikaApp.directoryManagementBlocked(shell: Boolean): JsonObject? {
    val flags = FeatureFlags.get(this)
    return when {
        !flags.selfOperate() -> libraryFailure("self_operate_required")
        !flags.selfConfig() -> libraryFailure("self_config_required")
        !DetailedTraces.supportedBuild -> libraryFailure("authorization_ui_unavailable")
        shell && !flags.deviceFiles() -> libraryFailure("device_files_required")
        else -> null
    }
}

private fun MikaApp.directoryStatus(): JsonObject {
    val shellEnabled = FeatureFlags.get(this).deviceFiles()
    val store = DeviceDirectoryStore.get(this)
    val revision = if (shellEnabled) store.authorizationSnapshot().revision else null
    val directories = if (shellEnabled) store.directories() else emptyList()
    val synced = revision != null && revision == store.authorizationSnapshot().revision && revision == store.syncedRevision().value
    val folders = GrantedFolderFiles(this).grants()
    return libraryOk("listed") {
        put("device_file_access_enabled", shellEnabled)
        put("directory_policy_synced", synced)
        put("authorization_ui_available", DetailedTraces.supportedBuild)
        put("directories", JsonArray(directories.map(::directoryRecord)))
        put("granted_folders", JsonArray(folders.map(::folderRecord)))
    }
}

private fun DeviceDirectory.hintId(): String =
    UUID.nameUUIDFromBytes("mika:directory-hint:$path".toByteArray(Charsets.UTF_8)).toString()

private fun directoryRecord(directory: DeviceDirectory) = buildJsonObject {
    put("hint_id", directory.hintId())
    put("path", directory.path)
    put("name", Untrusted.wrapWithin(directory.name, 400))
    put("description", Untrusted.wrapWithin(directory.description, 800))
    put("authorized", directory.allowed)
    put("include_subdirectories", directory.includeSubdirectories)
}

private fun GrantedFolderFiles.Grant.folderId(): String = path.substringAfterLast('/')

private fun folderRecord(grant: GrantedFolderFiles.Grant) = buildJsonObject {
    put("folder_id", grant.folderId())
    put("path", grant.path)
    if (grant.available) put("name", Untrusted.wrapWithin(grant.name, 400))
    put("available", grant.available)
    put("write_granted", grant.writable)
    put("can_create", grant.canCreate)
}

private fun MikaApp.addDirectoryHint(args: JsonObject): JsonObject {
    val store = DeviceDirectoryStore.get(this)
    val path = args.libraryString("path")?.let(store::normalizedPath)
        ?: return libraryFailure("invalid_directory_path")
    if (path.any { it.isISOControl() || it == '\\' }) return libraryFailure("invalid_directory_path")
    val name = args.libraryString("name")?.trim()?.takeIf { it.length <= 100 }
        ?: return libraryFailure("invalid_directory_name")
    val description = if ("description" in args) {
        (args["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= 1_000 }
            ?: return libraryFailure("invalid_directory_description")
    } else ""
    val directory = DeviceDirectory(path, name, description, "user")
    if (store.directories().any { it.path == path }) return libraryFailure("directory_hint_exists")
    val detail = listOf(directory.confirmationLabel(), Redactor.text(description).confirmationText(), getString(R.string.device_dirs_explanation))
        .filter { it.isNotBlank() }.joinToString("\n\n")
    return confirmProductOperation(getString(R.string.device_dirs_add), detail) {
        withContext(Dispatchers.IO) {
            directoryManagementBlocked(shell = true)?.let { return@withContext it }
            try {
                store.save(directory)
            } catch (_: IllegalArgumentException) {
                return@withContext libraryFailure("directory_hint_conflict_or_limit")
            }
            val saved = store.directories().firstOrNull { it.path == path }
                ?: return@withContext libraryFailure("directory_hint_unverified")
            libraryOk("directory_hint_added", changed = true) { put("directory", directoryRecord(saved)) }
        }
    }
}

private fun MikaApp.changeDirectoryHint(args: JsonObject, delete: Boolean): JsonObject {
    val id = args.libraryString("hint_id") ?: return libraryFailure("invalid_hint_id")
    val store = DeviceDirectoryStore.get(this)
    val directory = store.directories().firstOrNull { it.hintId() == id } ?: return libraryFailure("directory_hint_not_found")
    val allowed = if (delete) false else args.directoryBoolean("authorized") ?: return libraryFailure("invalid_authorized")
    val nested = if (delete) false else args.directoryBoolean("include_subdirectories", default = false)
        ?: return libraryFailure("invalid_include_subdirectories")
    if (!allowed && nested) return libraryFailure("invalid_directory_scope")
    if (!delete && allowed == directory.allowed && nested == directory.includeSubdirectories) {
        return libraryOk("unchanged") { put("directory", directoryRecord(directory)) }
    }
    val title = getString(if (delete) R.string.device_dirs_delete else R.string.device_dirs_agent_change_access)
    val scope = getString(when {
        !allowed -> R.string.device_dirs_not_authorized
        nested -> R.string.device_dirs_agent_with_subfolders
        else -> R.string.device_dirs_agent_folder_only
    })
    return confirmProductOperation(title, "${directory.confirmationLabel()}\n\n$scope") {
        withContext(Dispatchers.IO) {
            directoryManagementBlocked(shell = true)?.let { return@withContext it }
            val changed = if (delete) store.removeIfUnchanged(directory) else {
                try { store.setAuthorizationIfUnchanged(directory, allowed, nested) }
                catch (_: IllegalArgumentException) { return@withContext libraryFailure("invalid_directory_path") }
            }
            if (!changed) return@withContext libraryFailure("stale_target")
            val synced = phone.hub.syncDeviceFiles()
            libraryOk(if (delete) "directory_hint_deleted" else "directory_hint_access_changed", changed = true) {
                put("hint_id", id)
                put("authorized", allowed)
                put("include_subdirectories", nested)
                put("directory_policy_synced", synced)
            }
        }
    }
}

private fun MikaApp.syncDirectoryHints(): JsonObject = if (phone.hub.syncDeviceFiles()) {
    libraryOk("directory_policy_synced") { put("directory_policy_synced", true) }
} else libraryFailure("directory_policy_unsynced")

private suspend fun MikaApp.requestDirectoryGrant(args: JsonObject, existingRequired: Boolean): JsonObject {
    val write = args.directoryBoolean("write") ?: return libraryFailure("invalid_folder_scope")
    val id = if (existingRequired || "folder_id" in args) {
        args.libraryString("folder_id") ?: return libraryFailure("invalid_folder_id")
    } else null
    val existing = id?.let {
        GrantedFolderFiles(this).grants().firstOrNull { grant -> grant.folderId() == it }
            ?: return libraryFailure("folder_not_found")
    }
    if (existingRequired && existing?.available == true && existing.writable == write) {
        return libraryOk("unchanged") { put("folder", folderRecord(existing)) }
    }
    return withContext(Dispatchers.Main.immediate) {
        directoryManagementBlocked(shell = false)?.let { return@withContext it }
        if (foreground.resumedActivity() == null) return@withContext libraryFailure("foreground_required")
        when (requestFolderGrant(write, existing)) {
            FolderGrantRequest.Launched -> libraryOk("waiting_for_user_choice") {
                id?.let { put("folder_id", it) }
                put("write_requested", write)
                put("verify_with", "mika_device_directories")
            }
            FolderGrantRequest.Busy -> libraryFailure("folder_picker_busy")
            FolderGrantRequest.Unavailable -> libraryFailure("folder_picker_unavailable")
        }
    }
}

private fun MikaApp.revokeDirectoryGrant(args: JsonObject): JsonObject {
    val id = args.libraryString("folder_id") ?: return libraryFailure("invalid_folder_id")
    val folders = GrantedFolderFiles(this)
    val grant = folders.grants().firstOrNull { it.folderId() == id } ?: return libraryFailure("folder_not_found")
    val label = if (grant.available) grant.name.confirmationText() else getString(R.string.folder_grant_unavailable)
    val detail = listOfNotNull(label, grant.displayLocation?.confirmationText(), id).joinToString("\n")
    return confirmProductOperation(getString(R.string.folder_grant_revoke), detail) {
        withContext(Dispatchers.IO) {
            directoryManagementBlocked(shell = false)?.let { return@withContext it }
            if (!folders.revokeIfUnchanged(grant)) return@withContext libraryFailure("stale_target")
            libraryOk("folder_access_revoked", changed = true) { put("folder_id", id) }
        }
    }
}

private fun JsonObject.directoryBoolean(key: String, default: Boolean? = null): Boolean? =
    if (key !in this) default else (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun DeviceDirectory.confirmationLabel(): String = "${name.confirmationText()}\n${path.confirmationText()}"

private fun String.confirmationText(): String = buildString {
    this@confirmationText.forEach { character ->
        if (character.isISOControl() || Character.getType(character) == Character.FORMAT.toInt()) {
            append("\\u")
            append(character.code.toString(16).padStart(4, '0'))
        } else append(character)
    }
}

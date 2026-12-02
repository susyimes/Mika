package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.tool.bool
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val libraryFileId = mapOf("file_id" to str("Stable file ID returned by mika_find_files."))
private val directoryHintId = mapOf("hint_id" to str("Opaque hint ID returned by mika_device_directories."))
private val safFolderId = mapOf("folder_id" to str("Opaque Android folder ID returned by mika_device_directories."))
private val safWriteScope = mapOf("write" to bool("True to request read and write. False to request read only."))
private val libraryFileIds = mapOf("file_ids" to buildJsonObject {
    put("type", "array")
    put("description", "One to twelve stable file IDs returned by mika_find_files.")
    put("maxItems", 12)
    put("items", str("File ID."))
})

internal val mikaLibraryOperations = listOf(
    MikaProductOperation(
        name = "mika_library_file_info",
        description = "Find a recorded file's availability and source link by its saved ID. Requires permission to operate Mika itself.",
        writes = false,
        properties = libraryFileId,
        required = listOf("file_id"),
    ),
    MikaProductOperation(
        name = "mika_read_library_file",
        description = "Read a recorded UTF-8 text, Markdown, or HTML file by its saved ID. Requires permission to operate Mika itself.",
        writes = false,
        properties = libraryFileId + mapOf(
            "offset" to int("UTF-16 offset in the source text. Use next_offset to continue.", 0, 2_000_000),
            "limit" to int("Page length in UTF-16 units. Defaults to 4000.", 1, 8_000),
        ),
        required = listOf("file_id"),
    ),
    MikaProductOperation(
        name = "mika_preview_library_file",
        description = "Present a recorded file using Mika's viewer. Requires permission to operate Mika and a visible Mika screen.",
        writes = true,
        properties = libraryFileId,
        required = listOf("file_id"),
    ),
    MikaProductOperation(
        name = "mika_attach_library_files",
        description = "Add recorded files to an existing conversation draft. Requires permission to operate Mika. The user still sends the draft.",
        writes = true,
        properties = libraryFileIds + ("conversation_id" to str("An existing eligible conversation ID. Defaults to the calling conversation.")),
        required = listOf("file_ids"),
    ),
    MikaProductOperation(
        name = "mika_share_library_files",
        description = "Open Android's share chooser for recorded files. Requires permission to operate Mika and a visible Mika screen. The user chooses a destination.",
        writes = true,
        properties = libraryFileIds,
        required = listOf("file_ids"),
    ),
    MikaProductOperation(
        name = "mika_device_directories",
        description = "Inspect existing folder hints, Android folder grants, their IDs, policy sync, and native authorization UI availability. Requires permission to operate Mika.",
        writes = false,
    ),
    MikaProductOperation(
        name = "mika_add_directory_hint",
        description = "Ask the user to add a folder hint without granting access. Requires Mika operation and settings permissions, device-file access, and the build with the folder settings UI.",
        writes = true,
        properties = mapOf(
            "path" to str("Shared-storage folder path under /sdcard or the current Android user's emulated storage."),
            "name" to str("Display name, up to 100 characters."),
            "description" to str("Optional description, up to 1000 characters."),
        ),
        required = listOf("path", "name"),
    ),
    MikaProductOperation(
        name = "mika_delete_directory_hint",
        description = "Ask the user to remove a saved folder hint and its helper read access. Requires Mika operation and settings permissions, device-file access, and the build with the folder settings UI.",
        writes = true,
        properties = directoryHintId,
        required = listOf("hint_id"),
    ),
    MikaProductOperation(
        name = "mika_set_directory_hint_access",
        description = "Ask the user to change a saved hint's helper read authorization and subfolder scope. Requires Mika operation and settings permissions, device-file access, and the build with the folder settings UI. Check whether the helper synchronized its policy.",
        writes = true,
        properties = directoryHintId + mapOf(
            "authorized" to bool("Allow the device helper to read this saved directory."),
            "include_subdirectories" to bool("Include nested folders when authorized. Defaults to false."),
        ),
        required = listOf("hint_id", "authorized"),
    ),
    MikaProductOperation(
        name = "mika_sync_directory_hints",
        description = "Retry synchronization of existing folder read authorizations with the current device helper. Requires Mika operation and settings permissions, device-file access, and the build with the folder settings UI.",
        writes = true,
    ),
    MikaProductOperation(
        name = "mika_request_folder_access",
        description = "Ask the user to choose an Android folder in the system file picker. Requires Mika operation and settings permissions, the build with the folder settings UI, and visible Mika. Query mika_device_directories after the user acts.",
        writes = true,
        properties = safWriteScope + safFolderId,
        required = listOf("write"),
    ),
    MikaProductOperation(
        name = "mika_change_folder_scope",
        description = "Ask the user to reselect a specific Android folder in the system file picker for a different access scope. Requires Mika operation and settings permissions, the build with the folder settings UI, and visible Mika. Query mika_device_directories after the user acts.",
        writes = true,
        properties = safFolderId + safWriteScope,
        required = listOf("folder_id", "write"),
    ),
    MikaProductOperation(
        name = "mika_revoke_folder_access",
        description = "Ask the user to revoke a saved Android folder authorization. Requires Mika operation and settings permissions and the build with the folder settings UI. Leaves the user's files in place.",
        writes = true,
        properties = safFolderId,
        required = listOf("folder_id"),
    ),
)

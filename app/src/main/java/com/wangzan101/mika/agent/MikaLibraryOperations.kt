package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.FileLibrary
import com.wangzan101.mika.chat.FileSource
import com.wangzan101.mika.chat.LibraryFile
import com.wangzan101.mika.chat.ui.ChatTarget
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.files.ui.LibraryFileActions
import com.wangzan101.mika.files.ui.LibraryFileHandle
import com.wangzan101.mika.files.ui.LibrarySelection
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.DeviceImportStore
import com.wangzan101.mika.ui.viewer.ViewerKind
import com.wangzan101.mika.ui.viewer.ViewerKinds
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal class MikaLibraryCatalog(private val app: MikaApp) {
    private val library = FileLibrary(app.conversations)

    suspend fun findFiles(query: String, limit: Int): JsonObject {
        val snapshot = snapshot()
        val matches = snapshot.rows.filter { it.name.contains(query, ignoreCase = true) }
            .sortedWith(compareByDescending<FileMatch> { it.atMs }.thenBy { it.key })
        val files = matches.take(limit).map { fileRecord(it) }
        return buildJsonObject {
            put("ok", true)
            put("files", JsonArray(files))
            put("has_more", matches.size > limit)
            put("partial", snapshot.partial)
            put("includes_device_imports", snapshot.deviceImportsEnabled)
        }
    }

    fun snapshot(): Snapshot {
        val snapshot = library.snapshot()
        var partial = snapshot.hasReadFailures
        val deviceImportsEnabled = FeatureFlags.get(app).deviceFiles()
        val imports = if (deviceImportsEnabled) {
            try {
                DeviceImportStore.get(app).allRecords()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                partial = true
                emptyList()
            }
        } else emptyList()
        val rows = snapshot.files.mapNotNull(::libraryMatch) + imports.map { record ->
            FileMatch("device-import:${record.id}", record.workspacePath.substringAfterLast('/'), "device_import", record.importedAt,
                LibraryFileHandle.Workspace(record.conversationId, record.workspacePath), sizeBytes = record.size)
        }
        return Snapshot(rows, partial, deviceImportsEnabled)
    }

    internal data class Snapshot(val rows: List<FileMatch>, val partial: Boolean, val deviceImportsEnabled: Boolean)

    internal data class FileMatch(
        val key: String,
        val name: String,
        val kind: String,
        val atMs: Long?,
        val handle: LibraryFileHandle,
        val source: FileSource? = null,
        val sizeBytes: Long? = null,
        val sizeLabel: String? = null,
    ) {
        val id: String = UUID.nameUUIDFromBytes("mika:file:$key".toByteArray(Charsets.UTF_8)).toString()
    }

    private fun libraryMatch(file: LibraryFile): FileMatch? = when (file) {
        is LibraryFile.Input -> file.sources.maxByOrNull { it.source.atMs ?: Long.MIN_VALUE }?.let { latest ->
            val source = latest.source
            FileMatch(LibrarySelection.inputKey(source.conversationId, file.path), file.name, "input", file.latestAtMs,
                LibraryFileHandle.Workspace(source.conversationId, file.path), source, sizeLabel = latest.sizeLabel)
        }
        is LibraryFile.Output -> file.sources.maxByOrNull { it.source.atMs ?: Long.MIN_VALUE }?.let { latest ->
            FileMatch(LibrarySelection.outputKey(latest.file, latest.source), latest.file.name, "output", file.latestAtMs,
                LibraryFileHandle.Exported(latest.file), latest.source, sizeBytes = latest.file.size)
        }
    }

    suspend fun fileRecord(file: FileMatch): JsonObject {
        val available = LibraryFileActions.isAvailable(app, file.handle)
        val source = file.source
        val fileConversation = source?.conversationId ?: checkNotNull((file.handle as? LibraryFileHandle.Workspace)?.conversationId)
        val chatTarget = source?.takeIf { app.conversations.deskParent(fileConversation) == null }?.let {
            if (file.kind == "output") ChatTarget.Files(it.turnIndex) else ChatTarget.Message(it.turnIndex, it.steerIndex)
        }
        val link = if (chatTarget == null) MikaResourceLink.Files(fileConversation)
        else MikaResourceLink.Chat(fileConversation, chatTarget)
        return buildJsonObject {
            put("file_id", file.id)
            put("name", Untrusted.wrapWithin(file.name, TEXT_LIMIT))
            put("kind", file.kind)
            put("available", available)
            file.sizeBytes?.let { put("size_bytes", it) }
            file.sizeLabel?.let { put("size_label", Untrusted.wrapWithin(it, TEXT_LIMIT)) }
            file.atMs?.let { put("recorded_at_ms", it) }
            put("url", link.url())
            put("target", buildJsonObject {
                put("conversation_id", fileConversation)
                if (source == null || chatTarget == null) {
                    put("route", "files")
                } else {
                    put("route", "chat")
                    put("anchor", if (file.kind == "output") "files" else "message")
                    put("turn_index", source.turnIndex)
                    source.steerIndex?.let { put("steer_index", it) }
                    source.runId?.let { put("run_id", it) }
                }
            })
        }
    }

    private companion object { const val TEXT_LIMIT = 400 }
}

private const val MAX_BATCH = 12
private const val DEFAULT_PAGE = 4_000
private const val MAX_PAGE = 8_000
private const val MAX_OFFSET = 2_000_000
private val libraryConversationId = Regex("[A-Za-z0-9_-]{1,128}")

internal suspend fun MikaApp.libraryOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        val app = this@libraryOperation
        if (!FeatureFlags.get(app).selfOperate()) return@withContext libraryFailure("self_operate_required")
        app.libraryDirectoryOperation(name, args)?.let { return@withContext it }

        val ids = when (name) {
            "mika_library_file_info", "mika_read_library_file", "mika_preview_library_file" -> listOf(
                args.libraryString("file_id") ?: return@withContext libraryFailure("invalid_file_id"),
            )
            "mika_attach_library_files", "mika_share_library_files" ->
                args.libraryIds() ?: return@withContext libraryFailure("invalid_file_ids")
            else -> return@withContext libraryFailure("unknown_operation")
        }
        val catalog = MikaLibraryCatalog(app)
        val snapshot = catalog.snapshot()
        val found = snapshot.rows.asSequence().associateBy { it.id }
        val matches = ids.map { id -> found[id] ?: return@withContext libraryFailure(
            if (snapshot.partial) "file_catalog_incomplete" else "file_not_found", id,
        ) }

        when (name) {
            "mika_library_file_info" -> {
                val file = catalog.fileRecord(matches.single())
                if (!FeatureFlags.get(app).selfOperate()) return@withContext libraryFailure("self_operate_required")
                libraryOk("found") { put("file", file) }
            }
            "mika_read_library_file" -> app.readLibraryFile(matches.single(), args)
            "mika_preview_library_file" -> app.presentLibraryFiles(matches, share = false)
            "mika_attach_library_files" -> {
                val target = args.libraryString("conversation_id")
                if ("conversation_id" in args && target == null) return@withContext libraryFailure("invalid_conversation_id")
                app.attachLibraryFiles(conversationId, matches, target)
            }
            "mika_share_library_files" -> app.presentLibraryFiles(matches, share = true)
            else -> libraryFailure("unknown_operation")
        }
    }

private fun MikaApp.readLibraryFile(file: MikaLibraryCatalog.FileMatch, args: JsonObject): JsonObject {
    val offset = args.libraryInt("offset", 0, MAX_OFFSET) ?: return libraryFailure("invalid_offset", file.id)
    val limit = args.libraryInt("limit", DEFAULT_PAGE, MAX_PAGE, min = 1)
        ?: return libraryFailure("invalid_limit", file.id)
    return try {
        LibraryFileActions.readSource(this, file.handle, withMime = true) { input, mime ->
            val kind = ViewerKinds.of(mime, file.name)
            if (kind != ViewerKind.Text && kind != ViewerKind.Markdown && kind != ViewerKind.Html) {
                return@readSource libraryFailure("unsupported_file_type", file.id)
            }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val reader = InputStreamReader(input, decoder)
            val result = reader.page(offset, limit) ?: return@readSource libraryFailure("invalid_offset", file.id)
            if ('\u0000' in result.text) return@readSource libraryFailure("unsupported_file_type", file.id)
            if (!FeatureFlags.get(this).selfOperate()) return@readSource libraryFailure("self_operate_required")
            val next = offset + result.text.length
            libraryOk("read") {
                put("file_id", file.id)
                put("name", Untrusted.wrapWithin(file.name, 400))
                put("text", Untrusted.wrap(Redactor.text(result.text)))
                put("offset", offset)
                put("next_offset", next.takeIf { result.more && it <= MAX_OFFSET })
                put("truncated", result.more && next > MAX_OFFSET)
            }
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: CharacterCodingException) {
        libraryFailure("invalid_utf8", file.id)
    } catch (_: Exception) {
        libraryFailure("file_unavailable", file.id)
    }
}

private data class TextPage(val text: String, val more: Boolean)

/** Offsets are UTF-16 indices in the original text. Do not split a surrogate pair. */
private fun InputStreamReader.page(offset: Int, limit: Int): TextPage? {
    var skipped = 0L
    while (skipped < offset) {
        val count = skip(offset - skipped)
        if (count <= 0) return null
        skipped += count
    }
    val chars = CharArray(limit + 1)
    var count = 0
    while (count < chars.size) {
        val read = read(chars, count, chars.size - count)
        if (read <= 0) break
        count += read
    }
    if (count > 0 && chars[0].isLowSurrogate()) return null
    val end = if (count > limit && chars[limit - 1].isHighSurrogate() && chars[limit].isLowSurrogate()) {
        if (limit == 1) 2 else limit - 1
    } else minOf(count, limit)
    val more = count > end || (end > limit && read() >= 0)
    return TextPage(String(chars, 0, end), more)
}

private suspend fun MikaApp.attachLibraryFiles(
    conversationId: String,
    matches: List<MikaLibraryCatalog.FileMatch>,
    requestedTarget: String?,
): JsonObject {
    val target = requestedTarget ?: conversations.deskParent(conversationId) ?: conversationId
    if (!libraryConversationId.matches(target) || !canAttachLibraryFiles(target)) return libraryFailure("conversation_unavailable")
    val result = LibraryFileActions.addAllToDraft(this, chat, target, matches.map { it.handle },
        mayMerge = { FeatureFlags.get(this).selfOperate() && canAttachLibraryFiles(target) })
    if (result.unavailable) return libraryFailure("draft_unavailable")
    if (result.accepted == 0 && result.failed.isNotEmpty()) return libraryFailure("files_unavailable")
    return libraryOk(
        when {
            result.failed.isNotEmpty() || result.overLimit > 0 -> "partial"
            result.added > 0 -> "added_to_draft"
            else -> "already_attached"
        },
        changed = result.added > 0,
    ) {
        put("conversation_id", target)
        put("url", MikaResourceLink.Chat(target).url())
        put("added", result.added)
        put("duplicates", result.duplicates)
        put("over_limit", result.overLimit)
        put("failed_files", JsonArray(result.failed.map { JsonPrimitive(Untrusted.wrapWithin(it, 400)) }))
    }
}

private fun MikaApp.canAttachLibraryFiles(target: String): Boolean =
    conversations.exists(target) && conversations.deskParent(target) == null && conversations.archivedAt(target) == null

private suspend fun MikaApp.presentLibraryFiles(matches: List<MikaLibraryCatalog.FileMatch>, share: Boolean): JsonObject {
    // Check again on Main after staging so a switch away never launches a new surface.
    val mayPresent = { foreground.resumedActivity() != null && FeatureFlags.get(this).selfOperate() }
    if (!withContext(Dispatchers.Main.immediate) { mayPresent() }) return libraryFailure("foreground_required")
    if (!share) {
        val file = matches.single()
        val presented = LibraryFileActions.preview(this, file.handle, mayPresent)
        if (!presented) return libraryFailure("preview_unavailable", file.id)
        return libraryOk("preview_requested") { put("file_id", file.id) }
    }
    val result = LibraryFileActions.shareAll(this, matches.map { it.handle }, mayPresent = mayPresent)
    if (result.shared == 0) return libraryFailure("share_chooser_unavailable")
    return libraryOk("waiting_for_user_choice") {
        put("files_in_chooser", result.shared)
        put("failed_files", JsonArray(result.failed.map { JsonPrimitive(Untrusted.wrapWithin(it, 400)) }))
    }
}

internal fun JsonObject.libraryString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

private fun JsonObject.libraryInt(key: String, default: Int, max: Int, min: Int = 0): Int? =
    if (key !in this) default
    else (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in min..max }

private fun JsonObject.libraryIds(): List<String>? {
    val values = (get("file_ids") as? JsonArray)?.takeIf { it.size in 1..MAX_BATCH } ?: return null
    return values.map {
        (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content?.takeIf { id -> id.length == 36 } ?: return null
    }.distinct()
}

internal fun libraryOk(
    status: String,
    changed: Boolean = false,
    body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
): JsonObject = buildJsonObject {
    put("ok", true)
    put("status", status)
    put("changed", changed)
    body()
}

internal fun libraryFailure(error: String, fileId: String? = null) = buildJsonObject {
    put("ok", false)
    put("error", error)
    fileId?.let { put("file_id", it) }
}

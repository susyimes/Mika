package com.wangzan101.mika.miniapp

import android.content.Context
import android.os.FileObserver
import com.wangzan101.mika.agent.MikaResourceLink
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

@Serializable
internal data class MiniApp(
    val id: String,
    val title: String,
    val description: String? = null,
    val html: String,
    val createdAt: Long,
    val emoji: String? = null,
)

internal fun MiniApp.revision(): String = MessageDigest.getInstance("SHA-256")
    .digest(Json.encodeToString(MiniApp.serializer(), this).toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

data class MiniAppSummary(val id: String, val title: String, val description: String?, val emoji: String? = null)

/** Keeps each app's metadata and document together so readers only see completed saves. */
internal class MiniAppStore(
    private val directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(File(context.filesDir, "mini-apps-v1"))

    private val summaries by lazy {
        // The shelf and drawer share one filesystem watch even when both are composed.
        observeFiles().conflate().map {
            list().map { app -> MiniAppSummary(app.id, app.title, app.description, app.emoji) }
        }.distinctUntilChanged().shareIn(
            CoroutineScope(Dispatchers.IO),
            SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
            replay = 1,
        )
    }

    fun get(id: String): MiniApp? {
        if (!APP_ID.matches(id)) return null
        val file = File(directory, "$id.json")
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(MiniApp.serializer(), file.readText()) }
            .getOrNull()?.takeIf { it.id == id }
            ?.let { if (it.emoji?.let(::isMiniAppEmoji) == false) it.copy(emoji = null) else it }
    }

    fun list(): List<MiniApp> = directory.listFiles { file -> file.isFile && file.extension == "json" }
        .orEmpty().mapNotNull { get(it.nameWithoutExtension) }
        .sortedWith(compareByDescending<MiniApp> { it.createdAt }.thenBy { it.id })

    fun observeSummaries(): Flow<List<MiniAppSummary>> = summaries

    fun observeApp(id: String): Flow<MiniApp?> = observeFiles(id).conflate().map { get(id) }
        .distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun observeFiles(id: String? = null): Flow<Unit> = callbackFlow {
        directory.mkdirs()
        val changes = FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.DELETE or FileObserver.CLOSE_WRITE
        val observer = object : FileObserver(directory, changes) {
            override fun onEvent(event: Int, path: String?) {
                if (path?.endsWith(".json") == true && (id == null || path == "$id.json")) trySend(Unit)
            }
        }
        observer.startWatching()
        trySend(Unit)
        awaitClose { observer.stopWatching() }
    }

    suspend fun call(name: String, arguments: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        when (name) {
            "mika_create_app" -> create(arguments)
            "mika_list_apps" -> list(arguments)
            "mika_read_app" -> read(arguments)
            "mika_update_app" -> update(arguments)
            "mika_delete_app" -> deleteMatchingRevision(arguments.string("app_id").orEmpty(), arguments.string("revision").orEmpty())
            else -> failure("unknown_tool")
        }
    }

    suspend fun delete(id: String, revision: String): JsonObject = withContext(Dispatchers.IO) {
        deleteMatchingRevision(id, revision)
    }

    private fun create(arguments: JsonObject): JsonObject {
        val title = arguments.string("title")?.trim().orEmpty()
        val description = arguments.string("description")?.trim()?.takeIf(String::isNotEmpty)
        val html = arguments.string("html").orEmpty()
        val emoji = arguments.string("emoji")?.trim()
        if (emoji == null && !arguments.omitted("emoji")) return failure("invalid_arguments")
        val app = MiniApp(UUID.randomUUID().toString(), title, description, html, clock(), emoji?.takeIf(String::isNotEmpty))
        if (!app.valid()) return failure("invalid_arguments")
        return if (save(app)) success(app) else failure("app_not_saved")
    }

    private fun read(arguments: JsonObject): JsonObject {
        val id = arguments.appId() ?: return failure("invalid_arguments")
        val offset = arguments.intOrDefault("offset", 0) ?: return failure("invalid_arguments")
        val limit = arguments.intOrDefault("limit", DEFAULT_READ_CHARS) ?: return failure("invalid_arguments")
        val pinnedRevision = arguments.string("revision")
        if (offset < 0 || limit !in 1..MAX_READ_CHARS ||
            (!arguments.omitted("revision") && pinnedRevision?.let(REVISION::matches) != true)
        ) return failure("invalid_arguments")

        val app = get(id) ?: return failure("app_not_found")
        val revision = app.revision()
        if (pinnedRevision != null && pinnedRevision != revision) return failure("revision_conflict")
        val source = app.html
        if (offset > source.length || source.splitsSurrogates(offset)) return failure("invalid_arguments")
        val upperBound = (offset + limit).coerceAtMost(source.length)
        // Keep a surrogate pair together even if a limit of one UTF-16 unit meets a supplementary character.
        val end = when {
            !source.splitsSurrogates(upperBound) -> upperBound
            upperBound == offset + 1 -> upperBound + 1
            else -> upperBound - 1
        }
        return buildJsonObject {
            put("ok", true)
            app.record().forEach { (key, value) -> put(key, value) }
            put("revision", revision)
            put("html", Untrusted.wrap(source.substring(offset, end)))
            put("offset", offset)
            put("total_chars", source.length)
            if (end < source.length) put("next_offset", end)
        }
    }

    private fun update(arguments: JsonObject): JsonObject {
        val id = arguments.appId() ?: return failure("invalid_arguments")
        val revision = arguments.string("revision")?.takeIf(REVISION::matches) ?: return failure("invalid_arguments")
        val changes = arguments.filterKeys(updateFields::contains).filterValues { it != JsonNull }
        if (changes.isEmpty() || changes.values.any { (it as? JsonPrimitive)?.isString != true }) {
            return failure("invalid_arguments")
        }
        val html = arguments.string("html")
        val title = arguments.string("title")?.trim()
        val description = arguments.string("description")?.trim()
        val emoji = arguments.string("emoji")?.trim()

        // Compare and replace together even when two store instances share a directory.
        return synchronized(updateLock) {
            val old = get(id) ?: return@synchronized failure("app_not_found")
            if (old.revision() != revision) return@synchronized failure("revision_conflict")
            val updated = old.copy(
                title = title ?: old.title,
                description = if (description == null) old.description else description.takeIf(String::isNotEmpty),
                html = html ?: old.html,
                emoji = if (emoji == null) old.emoji else emoji.takeIf(String::isNotEmpty),
            )
            when {
                !updated.valid() -> failure("invalid_arguments")
                updated != old && !save(updated) -> failure("app_not_saved")
                else -> success(updated)
            }
        }
    }

    private fun deleteMatchingRevision(id: String, revision: String): JsonObject {
        if (!APP_ID.matches(id) || !REVISION.matches(revision)) return failure("invalid_arguments")
        return synchronized(updateLock) {
            val app = get(id) ?: return@synchronized failure("app_not_found")
            if (app.revision() != revision) return@synchronized failure("revision_conflict")
            val deleted = try {
                Files.deleteIfExists(File(directory, "$id.json").toPath())
            } catch (_: IOException) {
                return@synchronized failure("app_not_deleted")
            }
            if (!deleted) return@synchronized failure("app_not_found")
            buildJsonObject {
                put("ok", true)
                put("app_id", id)
                put("revision", revision)
            }
        }
    }

    private fun MiniApp.valid(): Boolean =
        title.isNotEmpty() && title.length <= MAX_TITLE && html.isNotBlank() && html.length <= MAX_HTML &&
            (description == null || description.length <= MAX_DESCRIPTION) &&
            (emoji == null || isMiniAppEmoji(emoji))

    private fun save(app: MiniApp): Boolean {
        val file = File(directory, "${app.id}.json")
        directory.mkdirs()
        val saved = try {
            AtomicFiles.write(file, json.encodeToString(MiniApp.serializer(), app), durable = true, move = AtomicFiles.Move.AtomicThenRename)
        } catch (_: IOException) {
            false
        }
        if (!saved) AtomicFiles.tempFor(file).delete()
        return saved
    }

    private fun list(arguments: JsonObject): JsonObject {
        val query = arguments.string("query")?.trim().orEmpty()
        val limit = ((arguments["limit"] as? JsonPrimitive)?.intOrNull ?: 10).coerceIn(1, 25)
        val matching = list().asSequence().filter {
            it.id == query || it.title.contains(query, ignoreCase = true) || it.description?.contains(query, ignoreCase = true) == true
        }.take(limit + 1).toList()
        return buildJsonObject {
            put("ok", true)
            put("apps", JsonArray(matching.take(limit).map { it.record() }))
            put("has_more", matching.size > limit)
        }
    }

    private fun MiniApp.record(): JsonObject = buildJsonObject {
        put("app_id", id)
        put("title", Untrusted.wrap(title))
        description?.let { put("description", Untrusted.wrap(it)) }
        emoji?.let { put("emoji", it) }
        put("created_at_ms", createdAt)
        put("url", MikaResourceLink.MiniApp(id).url())
    }

    private fun success(app: MiniApp) = buildJsonObject {
        put("ok", true)
        app.record().forEach { (key, value) -> put(key, value) }
        put("revision", app.revision())
    }

    private fun JsonObject.appId(): String? = string("app_id")?.takeIf(APP_ID::matches)

    private fun JsonObject.omitted(key: String): Boolean = get(key) == null || get(key) == JsonNull

    private fun JsonObject.intOrDefault(key: String, default: Int): Int? =
        if (omitted(key)) default else (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun String.splitsSurrogates(index: Int): Boolean =
        index in 1 until length && this[index - 1].isHighSurrogate() && this[index].isLowSurrogate()

    private fun failure(error: String) = buildJsonObject { put("ok", false); put("error", error) }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        val APP_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val REVISION = Regex("[0-9a-f]{64}")
        val updateLock = Any()
        val updateFields = setOf("title", "description", "html", "emoji")
        const val MAX_TITLE = 80
        const val MAX_DESCRIPTION = 500
        const val MAX_HTML = 131072
        const val DEFAULT_READ_CHARS = 8000
        const val MAX_READ_CHARS = 16000
    }
}

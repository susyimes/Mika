package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.proactive.NoticeRuns
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.ok
import com.wangzan101.mika.core.tool.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal data class MikaProductOperation(
    val name: String,
    val description: String,
    val writes: Boolean,
    val properties: Map<String, JsonObject> = emptyMap(),
    val required: List<String> = emptyList(),
)

/** Only the product operations explicitly registered here can reach the Android host. */
object MikaProductOperations {
    internal const val CATALOG = "mika_product_actions"
    internal const val READ = "mika_product_read"
    internal const val CHANGE = "mika_product_change"
    const val RECEIPT = "mika_product_receipt"
    private const val PAGE_SIZE = 8
    private const val MAX_INPUT_CHARS = 65_536

    private data class Entry(val domain: String, val operation: MikaProductOperation)

    private val entries: Map<String, Entry> by lazy {
        val groups = mapOf(
            "approvals" to listOf(MikaProductOperation(
                RECEIPT, "Check a previously requested human confirmation and get its outcome.", false,
                mapOf("approval_id" to str("Approval ID returned by an awaiting_user receipt.")), listOf("approval_id"),
            )),
            "conversations" to mikaConversationOperations,
            "tasks_and_plans" to mikaTaskOperations,
            "memory_and_skills" to mikaLearningOperations,
            "personas" to mikaPersonaOperations,
            "workflows_and_templates" to mikaWorkflowOperations,
            "teaching" to mikaTeachingOperations,
            "browser" to mikaBrowserOperations,
            "file_library" to mikaLibraryOperations,
            "installed_apps" to mikaInstalledAppOperations,
            "attention" to mikaAttentionOperations,
            "preferences" to mikaPreferenceOperations,
            "voice_and_media" to mikaVoiceOperations,
            "connections" to (mikaConnectionOperations + mikaDiagnosticsOperations),
            "models_and_usage" to mikaModelOperations,
        )
        buildMap {
            for ((domain, operations) in groups) {
                for (operation in operations) {
                    check(put(operation.name, Entry(domain, operation)) == null) { "Duplicate product operation: ${operation.name}" }
                }
            }
        }
    }

    fun domainFor(name: String): String? = entries[name]?.domain

    fun requiresWrite(name: String): Boolean = entries[name]?.operation?.writes == true

    internal fun catalog(args: Args, allowWrites: Boolean): ToolExecution {
        val query = args.str("query", max = 120)?.trim().orEmpty()
        val offset = args.int("offset", 0, Int.MAX_VALUE) ?: 0
        val accessible = entries.values.filter { allowWrites || !it.operation.writes }
        val exact = accessible.firstOrNull { it.operation.name.equals(query, ignoreCase = true) }
        val matches = if (exact != null) listOf(exact) else accessible.filter { entry ->
            entry.domain.contains(query, ignoreCase = true) ||
                entry.operation.name.contains(query, ignoreCase = true) ||
                entry.operation.description.contains(query, ignoreCase = true)
        }
        val page = matches.drop(offset).take(PAGE_SIZE)
        return ok {
            put("total", matches.size)
            put("next_offset", (offset + page.size).takeIf { it < matches.size })
            putJsonArray("domains") { accessible.map { it.domain }.distinct().forEach { add(it) } }
            putJsonArray("operations") {
                for ((domain, operation) in page) {
                    addJsonObject {
                        put("operation", operation.name)
                        put("domain", domain)
                        put("call_with", if (operation.writes) CHANGE else READ)
                        put("description", operation.description)
                        put("properties", JsonObject(operation.properties))
                        putJsonArray("required") { operation.required.forEach { add(it) } }
                    }
                }
            }
        }
    }

    internal suspend fun invoke(name: String, args: Args, port: MikaAppToolPort, allowWrites: Boolean): ToolExecution {
        val id = args.str("operation", max = 100) ?: throw ArgError("operation", "required")
        val operation = entries[id]?.operation ?: return fail("unknown_operation", "Look up the operation with ${CATALOG}.")
        if (operation.writes && !allowWrites) return fail("permission_denied", "This context does not have app write access.")
        if (operation.writes != (name == CHANGE)) {
            return fail("wrong_tool", "Use ${if (operation.writes) CHANGE else READ} for this operation.")
        }
        val input = args.obj("arguments") ?: buildJsonObject {}
        if (input.toString().length > MAX_INPUT_CHARS) throw ArgError("arguments", "input is too large")
        Args(ToolDef(operation.name, operation.description, operation.properties, operation.required), input)
        operation.properties.forEach { (key, property) ->
            input[key]?.takeUnless { it is JsonNull }?.let { validate(key, it, property) }
        }
        return try {
            val content = port.call(id, input)
            val record = buildJsonObject {
                if (id == PROACTIVE_KNOWLEDGE_OPERATION && (content["records"] as? JsonArray)?.isNotEmpty() == true) {
                    put(NoticeRuns.PROACTIVE_KNOWLEDGE_READ, true)
                }
            }
            ToolExecution(content, committed = operation.writes && content["ok"] == JsonPrimitive(true) &&
                content["changed"] == JsonPrimitive(true), record = record)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fail("mika_operation_failed", "Mika could not complete the requested app operation.")
        }
    }

    private fun validate(key: String, value: JsonElement, property: JsonObject) {
        val primitive = value as? JsonPrimitive
        val type = (property["type"] as? JsonPrimitive)?.content
        val number = primitive?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
        val matches = when (type) {
            "string" -> primitive?.isString == true
            "boolean" -> primitive?.takeUnless { it.isString }?.booleanOrNull != null
            "integer" -> primitive?.takeUnless { it.isString }?.longOrNull != null
            "number" -> number != null
            "object" -> value is JsonObject
            "array" -> value is JsonArray
            else -> true
        }
        if (!matches) throw ArgError(key, "must be a $type")
        (property["enum"] as? JsonArray)?.let { if (value !in it) throw ArgError(key, "must be one of $it") }
        if (number != null) {
            val min = (property["minimum"] as? JsonPrimitive)?.doubleOrNull
            val max = (property["maximum"] as? JsonPrimitive)?.doubleOrNull
            if (min != null && number < min || max != null && number > max) throw ArgError(key, "out of range")
        }
        if (value is JsonArray) {
            val max = (property["maxItems"] as? JsonPrimitive)?.content?.toIntOrNull()
            if (max != null && value.size > max) throw ArgError(key, "must contain at most $max items")
            (property["items"] as? JsonObject)?.let { schema -> value.forEach { validate(key, it, schema) } }
        }
    }
}

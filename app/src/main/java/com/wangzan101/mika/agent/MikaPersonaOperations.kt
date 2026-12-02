package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.prompt.PersonaPrompt
import com.wangzan101.mika.core.prompt.PersonaStyle
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.Persona
import com.wangzan101.mika.settings.PersonaStore
import com.wangzan101.mika.settings.assistant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Persona settings are app-wide. [conversationId] belongs to the enclosing App tools context. */
@Suppress("UNUSED_PARAMETER")
internal suspend fun MikaApp.personaOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        val flags = FeatureFlags.get(this@personaOperation)
        if (!flags.persona()) return@withContext personaError("feature_disabled")
        val store = personas
        when (name) {
            "mika_list_personas" -> synchronized(store) {
                if (args.isNotEmpty()) return@synchronized personaError("invalid_arguments")
                val activeId = store.activeId.value
                personaReceipt("listed", activeId) {
                    put("self_configuration_authorized", flags.selfConfig())
                    putJsonArray("personas") {
                        store.personas.value.take(PersonaStore.MAX_PERSONAS).forEach { add(it.asRecord(activeId)) }
                    }
                }
            }
            "mika_read_persona" -> synchronized(store) {
                if (args.keys.any { it !in READ_FIELDS }) return@synchronized personaError("invalid_arguments")
                val id = args.personaId() ?: return@synchronized personaError("invalid_persona_id")
                val preview = if ("preview" in args) {
                    (args["preview"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                        ?: return@synchronized personaError("invalid_arguments")
                } else false
                val persona = store.get(id) ?: return@synchronized personaError("persona_not_found")
                val activeId = store.activeId.value
                personaReceipt("read", activeId) {
                    put("persona", persona.asRecord(activeId, includePrompt = true))
                    if (preview) {
                        val layer = PersonaPrompt.layer(persona.name, persona.prompt, persona.style, persona.assistant)
                        put("preview", layer?.let { Untrusted.wrap(it) })
                    }
                }
            }
            "mika_manage_persona" -> {
                if (!flags.selfConfig()) return@withContext personaError(
                    "authorization_required", "Enable Let Mika change its own settings to manage personas.",
                )
                when (val operation = args.text("op")) {
                    "delete" -> requestPersonaDeletion(store, flags, args)
                    else -> synchronized(store) { managePersona(store, operation, args) }
                }
            }
            else -> personaError("unknown_tool")
        }
    }

private fun managePersona(store: PersonaStore, operation: String?, args: JsonObject): JsonObject {
    if (operation == null) return personaError("invalid_operation")
    val allowed = MANAGE_FIELDS[operation] ?: return personaError("invalid_operation")
    if (args.keys.any { it !in allowed }) return personaError("invalid_arguments")
    if (operation == "use_default") return activatePersona(store, null)
    if (operation == "create" || operation == "duplicate") {
        if (store.personas.value.size >= PersonaStore.MAX_PERSONAS) return personaError("persona_limit_reached")
        if (operation == "create") {
            val name = args.validName() ?: return personaError("invalid_name")
            return store.create(name).receipt(store, "created")
        }
        val id = args.personaId() ?: return personaError("invalid_persona_id")
        if (store.get(id) == null) return personaError("persona_not_found")
        val name = args.validName()
        if ("name" in args && name == null) return personaError("invalid_name")
        return store.duplicate(id) { original -> name ?: tr(R.string.persona_copy_name, original) }.receipt(store, "duplicated")
    }
    val id = args.personaId() ?: return personaError("invalid_persona_id")
    val current = store.get(id) ?: return personaError("persona_not_found")
    if (operation == "activate") return activatePersona(store, id)
    val revision = args.personaRevision() ?: return personaError("revision_required")
    if (current.revision != revision) return personaError("revision_conflict")
    if (args.keys.none { it in PERSONA_FIELDS }) return personaError("missing_changes")
    val change = try {
        current.withChanges(args)
    } catch (_: IllegalArgumentException) {
        return personaError("invalid_persona_fields", "Use the supported persona fields and their documented limits.")
    }
    return store.update(change).receipt(store, if (change == current) "unchanged" else "updated")
}

private fun MikaApp.requestPersonaDeletion(store: PersonaStore, flags: FeatureFlags, args: JsonObject): JsonObject {
    if (args.keys.any { it !in DELETE_FIELDS }) return personaError("invalid_arguments")
    val id = args.personaId() ?: return personaError("invalid_persona_id")
    val revision = args.personaRevision() ?: return personaError("revision_required")
    val target = synchronized(store) {
        val saved = store.get(id) ?: return personaError("persona_not_found")
        if (saved.builtin) return personaError("read_only")
        if (saved.revision != revision) return personaError("revision_conflict")
        saved
    }
    return confirmProductOperation(
        title = tr(R.string.persona_delete_title, target.name),
        detail = tr(R.string.persona_delete_body),
    ) {
        withContext(Dispatchers.IO) {
            synchronized(store) {
                if (!flags.persona() || !flags.selfConfig()) return@synchronized personaError("authorization_required")
                val current = store.get(id) ?: return@synchronized personaError("persona_not_found")
                if (current.builtin) return@synchronized personaError("read_only")
                if (current.revision != revision) return@synchronized personaError("revision_conflict")
                if (!store.delete(id)) return@synchronized personaError("write_failed")
                personaReceipt("deleted", store.activeId.value, changed = true) { put("persona_id", id) }
            }
        }
    }
}

private fun activatePersona(store: PersonaStore, id: String?): JsonObject {
    val status = when {
        store.activeId.value == id -> "unchanged"
        id != null -> "activated"
        else -> "default_restored"
    }
    if (!store.setActive(id)) return personaError("write_failed")
    return personaReceipt(status, store.activeId.value, changed = status != "unchanged") {
        store.active()?.let { put("persona", it.asRecord(id)) }
    }
}

private fun Persona.withChanges(args: JsonObject): Persona {
    val base = args.readText("base")?.let { wire ->
        requireNotNull(PersonaStyle.Base.entries.firstOrNull { it.wire == wire })
    }
    fun level(key: String) = args.readText(key)?.let { wire ->
        requireNotNull(PersonaStyle.Level.entries.firstOrNull { it.wire == wire })
    }
    val rawNickname = args.readText("nickname")?.trim()
    require(rawNickname == null || rawNickname.length <= PersonaPrompt.MAX_NICKNAME * 4 && PersonaPrompt.nicknameAccepted(rawNickname))
    return copy(
        name = if ("name" in args) requireNotNull(args.validName()) else name,
        description = args.readText("description")?.also { require(it.length <= PersonaStore.MAX_DESCRIPTION) }?.trim() ?: description,
        prompt = args.readText("prompt")?.also { require(it.length <= PersonaPrompt.MAX_PROMPT_CHARS) }?.trim() ?: prompt,
        nickname = rawNickname ?: nickname,
        style = style.copy(
            base = base ?: style.base,
            emoji = level("emoji_level") ?: style.emoji,
            length = level("answer_length") ?: style.length,
            progress = level("progress_detail") ?: style.progress,
        ),
    )
}

private fun Result<Persona>.receipt(store: PersonaStore, status: String): JsonObject {
    val persona = getOrNull() ?: return personaError("write_failed")
    val activeId = store.activeId.value
    return personaReceipt(status, activeId, changed = status != "unchanged") { put("persona", persona.asRecord(activeId)) }
}

private fun Persona.asRecord(activeId: String?, includePrompt: Boolean = false) = buildJsonObject {
    put("persona_id", id)
    put("revision", revision)
    put("active", activeId == id)
    put("builtin", builtin)
    put("name", Untrusted.wrapWithin(name, 80))
    put("description", Untrusted.wrapWithin(description, 200))
    put("nickname", Untrusted.wrapWithin(nickname, 100))
    put("style", buildJsonObject {
        put("base", style.base.wire)
        put("emoji_level", style.emoji.wire)
        put("answer_length", style.length.wire)
        put("progress_detail", style.progress.wire)
    })
    if (includePrompt) put("prompt", Untrusted.wrapWithin(prompt, PersonaPrompt.MAX_PROMPT_CHARS + Untrusted.OVERHEAD))
}

private fun personaReceipt(
    status: String, activeId: String?, changed: Boolean? = null, fields: JsonObjectBuilder.() -> Unit = {},
) = buildJsonObject {
    put("ok", true)
    put("status", status)
    put("active_persona_id", activeId)
    changed?.let { put("changed", it) }
    fields()
}

private fun personaError(reason: String, message: String? = null) = buildJsonObject {
    put("ok", false)
    put("status", reason)
    put("error", reason)
    message?.let { put("message", it) }
}

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.readText(key: String): String? = if (key in this) requireNotNull(text(key)) else null
private fun JsonObject.personaId() = text("persona_id")?.takeIf(PersonaStore::isValidId)
private fun JsonObject.personaRevision() =
    (get("revision") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }

private fun JsonObject.validName() = text("name")?.trim()?.takeIf {
    it.isNotEmpty() && it.length <= PersonaPrompt.MAX_NAME && it.none(Char::isISOControl)
}

private val READ_FIELDS = setOf("persona_id", "preview")
private val PERSONA_FIELDS = setOf("name", "description", "prompt", "nickname", "base", "emoji_level", "answer_length", "progress_detail")
private val DELETE_FIELDS = setOf("op", "persona_id", "revision")
private val MANAGE_FIELDS = mapOf(
    "create" to setOf("op", "name"),
    "duplicate" to setOf("op", "persona_id", "name"),
    "update" to DELETE_FIELDS + PERSONA_FIELDS,
    "activate" to setOf("op", "persona_id"),
    "use_default" to setOf("op"),
)

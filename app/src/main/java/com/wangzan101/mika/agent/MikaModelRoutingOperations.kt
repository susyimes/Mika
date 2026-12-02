package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.model.GroupMember
import com.wangzan101.mika.core.model.GroupStrategy
import com.wangzan101.mika.core.model.ModelGroup
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.MAX_FALLBACKS
import com.wangzan101.mika.settings.ProbeResult
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.configFor
import com.wangzan101.mika.settings.deleteGroup
import com.wangzan101.mika.settings.group
import com.wangzan101.mika.settings.groupUsable
import com.wangzan101.mika.settings.listedOf
import com.wangzan101.mika.settings.markVerified
import com.wangzan101.mika.settings.moveFallback
import com.wangzan101.mika.settings.probe
import com.wangzan101.mika.settings.providerKey
import com.wangzan101.mika.settings.saveGroup
import com.wangzan101.mika.settings.setFallback
import com.wangzan101.mika.settings.ui.models.ModelSetupViewModel.Companion.PROBE_TIMEOUT_MS
import com.wangzan101.mika.settings.ui.models.ModelsCopy
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun ModelGroup.modelGroupRecord(store: ProviderStore, memberOffset: Int? = null) = buildJsonObject {
    put("group_id", id)
    put("revision", routingRevision())
    put("name", modelLabel(name))
    put("strategy", strategy.wire)
    put("sticky", sticky)
    put("enabled_member_count", enabledMembers.size)
    put("member_count", members.size)
    put("usable_roles", JsonArray(ModelRole.entries.filter { store.groupUsable(this@modelGroupRecord, it) }
        .map { JsonPrimitive(it.name.lowercase()) }))
    if (memberOffset != null) {
        val page = members.drop(memberOffset).take(20)
        put("members", JsonArray(page.map { member ->
            buildJsonObject {
                put("config_id", member.configId)
                put("enabled", member.enabled)
                put("priority", member.priority)
                put("weight", member.weight)
            }
        }))
        put("next_member_offset", (memberOffset + page.size).takeIf { it < members.size })
    }
}

private fun ModelGroup.routingRevision(): String {
    val membersJson = JsonArray(members.map { m ->
        buildJsonObject {
            put("id", m.configId)
            put("priority", m.priority)
            put("weight", m.weight)
            put("enabled", m.enabled)
            put("effort", m.reasoningEffort)
            put("cost", m.costRank)
        }
    })
    val json = buildJsonObject {
        put("id", id)
        put("name", name)
        put("strategy", strategy.wire)
        put("sticky", sticky)
        put("race", raceReadOnly)
        put("members", membersJson)
        put("rate", limits.requestsPerMinute)
        put("concurrent", limits.maxConcurrent)
        put("tokens", limits.dailyTokens)
        put("cost", limits.dailyCostMicros)
    }
    return MessageDigest.getInstance("SHA-256").digest(json.toString().toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

internal fun MikaApp.requestModelGroup(args: JsonObject): JsonObject {
    val action = args.modelString("action")
    val id = args.modelString("group_id")
    val revision = args.modelString("revision")
    val before = when (action) {
        "create" -> {
            if (id != null || revision != null) return modelFailure("invalid_arguments")
            null
        }
        "edit", "delete" -> {
            if (id == null || revision == null) return modelFailure("revision_required")
            val current = providers.group(id) ?: return modelFailure("model_group_not_found")
            if (current.routingRevision() != revision) return modelFailure("configuration_changed")
            current
        }
        else -> return modelFailure("invalid_action")
    }
    val initialRoles = providers.roles.value
    if (action == "delete" && before != null) {
        val title = ModelsCopy.groupDeleteTitle(before.name.forModelApproval(100))
        return confirmProductOperation(title, ModelsCopy.GROUP_DELETE_BODY) {
            withContext(Dispatchers.IO) {
                synchronized(providers) {
                    if (providers.group(before.id) != before || providers.roles.value != initialRoles) {
                        return@synchronized modelFailure("configuration_changed")
                    }
                    providers.deleteGroup(before.id)
                    if (providers.group(before.id) != null) return@synchronized modelFailure("save_failed")
                    groupReceipt(before, changed = true, deleted = true)
                }
            }
        }
    }
    val groupId = before?.id ?: UUID.randomUUID().toString()
    val name = args.modelString("name")?.trim() ?: before?.name
    if (name.isNullOrBlank() || name.length > 120 && name != before?.name) return modelFailure("invalid_name")
    val strategy = args.modelString("strategy")?.let { wire ->
        GroupStrategy.entries.firstOrNull { it.wire == wire && it != GroupStrategy.CostFirst }
            ?: return modelFailure("invalid_strategy")
    } ?: before?.strategy ?: GroupStrategy.Failover
    val sticky = args.routingBool("sticky") ?: before?.sticky ?: true
    val members = if (args["members"] == null || args["members"] == JsonNull) before?.members
        else args.parseGroupMembers(before)
    if (members.isNullOrEmpty()) return modelFailure("invalid_members")
    val candidate = (before ?: ModelGroup(groupId, name)).copy(name = name, strategy = strategy, sticky = sticky, members = members)
    if (candidate == before) return groupReceipt(candidate, changed = false)
    val references = members.map { member -> providers.routingReference(member.configId) ?: return modelFailure("model_unavailable") }
    val title = if (before == null) ModelsCopy.NEW_GROUP else ModelsCopy.editGroup(before.name.forModelApproval(100))
    val detail = (listOf(name.forModelApproval(120), ModelsCopy.strategyTitle(strategy), ModelsCopy.groupCount(members.size)) +
        references.take(3).map { it.displayName } + ModelsCopy.GROUP_PRIVACY).joinToString("\n")
    return confirmProductOperation(title, detail) {
        withContext(Dispatchers.IO) {
            synchronized(providers) {
                if (providers.group(groupId) != before || providers.roles.value != initialRoles ||
                    members.map { providers.routingReference(it.configId) } != references
                ) return@synchronized modelFailure("configuration_changed")
                if (!providers.saveGroup(candidate) || providers.group(groupId) != candidate) return@synchronized modelFailure("save_failed")
                groupReceipt(candidate, changed = true)
            }
        }
    }
}

private fun JsonObject.parseGroupMembers(before: ModelGroup?): List<GroupMember>? {
    val items = (get("members") as? JsonArray)?.takeIf { it.size in 1..100 } ?: return null
    val seen = hashSetOf<String>()
    val old = before?.members?.associateBy { it.configId }.orEmpty()
    return items.mapIndexed { position, item ->
        val record = item as? JsonObject ?: return null
        if (record.keys.any { it !in setOf("config_id", "enabled", "priority", "weight") }) return null
        val id = record.modelString("config_id")?.takeIf { it.isNotBlank() && seen.add(it) } ?: return null
        val previous = old[id] ?: GroupMember(id)
        val enabled = if ("enabled" in record) record.routingBool("enabled") ?: return null else previous.enabled
        val weight = if ("weight" in record) record.modelInteger("weight")?.takeIf { it in 1..100 } ?: return null else previous.weight
        previous.copy(priority = position, enabled = enabled, weight = weight)
    }
}

private fun MikaApp.groupReceipt(group: ModelGroup, changed: Boolean, deleted: Boolean = false) = buildJsonObject {
    put("ok", true)
    put("status", "verified")
    put("changed", changed)
    put("group_id", group.id)
    put("deleted", deleted)
    if (!deleted) put("group", group.modelGroupRecord(providers, memberOffset = 0))
}

internal fun MikaApp.requestModelFallback(args: JsonObject): JsonObject {
    val role = ModelRole.entries.firstOrNull { it.name.equals(args.modelString("role"), ignoreCase = true) }
        ?: return modelFailure("invalid_role")
    val action = args.modelString("action")
    val slot = args.modelInteger("slot")?.takeIf { it in 0 until MAX_FALLBACKS } ?: return modelFailure("invalid_slot")
    val to = args.modelInteger("to")
    val configId = args.modelString("config_id")
    val initialRoles = providers.roles.value
    val chain = initialRoles.fallbacks(role)
    val reference = when (action) {
        "set" -> {
            if (to != null || configId == null) return modelFailure("invalid_arguments")
            providers.routingReference(configId) ?: return modelFailure("model_unavailable")
        }
        "remove" -> {
            if (to != null || configId != null) return modelFailure("invalid_arguments")
            if (slot !in chain.indices) return fallbackReceipt(role, changed = false)
            providers.routingReference(chain[slot])
        }
        "move" -> {
            if (configId != null || slot !in chain.indices || to == null || to !in chain.indices) return modelFailure("invalid_slot")
            if (slot == to) return fallbackReceipt(role, changed = false)
            providers.routingReference(chain[slot])
        }
        else -> return modelFailure("invalid_action")
    }
    if (action == "set") {
        val primary = providers.configFor(role)
        if (primary?.id == configId) return modelFailure("already_primary")
        if (chain.getOrNull(slot) == configId) return fallbackReceipt(role, changed = false)
    }
    val title = tr(R.string.main_fallback_name, slot + 1)
    val detail = listOfNotNull(ModelsCopy.roleName(role), reference?.displayName,
        when (action) {
            "remove" -> tr(R.string.main_fallback_clear)
            "move" -> tr(R.string.main_fallback_name, checkNotNull(to) + 1)
            else -> tr(R.string.main_fallback_what)
        }).joinToString("\n")
    return confirmProductOperation(title, detail) {
        withContext(Dispatchers.IO) {
            fun stillCurrent(): Boolean = providers.roles.value == initialRoles &&
                (reference == null || providers.routingReference(reference.config.id) == reference)
            if (!stillCurrent()) return@withContext modelFailure("configuration_changed")
            val listed = reference?.let { providers.listedOf(it.config) }
            val probe = action == "set" && configId !in chain && reference != null &&
                (listed?.usable != true || role == ModelRole.Main && reference.provider.savedUntested)
            if (probe && reference != null) {
                val p = reference.provider
                val cfg = reference.config
                val result = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                    providers.probe(p.kind, p.baseUrl, providers.providerKey(p.id), p.sessionHeader,
                        cfg.model, listed?.endpoint, cfg.capabilities, p.id)
                }
                if (result == null) return@withContext modelFailure("probe_timeout")
                if (result != ProbeResult.ToolCalled && !(role == ModelRole.Vision && result == ProbeResult.NoToolCall)) {
                    return@withContext modelFailure("model_probe_failed")
                }
            }
            synchronized(providers) {
                if (!stillCurrent()) return@synchronized modelFailure("configuration_changed")
                if (action == "set" && providers.configFor(role)?.id == configId) return@synchronized modelFailure("already_primary")
                if (probe && reference != null) providers.markVerified(reference.provider.id, reference.config.model)
                val saved = when (action) {
                    "move" -> providers.moveFallback(role, slot, checkNotNull(to))
                    else -> providers.setFallback(role, slot, configId)
                }
                if (!saved) return@synchronized modelFailure("save_failed")
                fallbackReceipt(role, changed = providers.roles.value.fallbacks(role) != chain)
            }
        }
    }
}

private fun MikaApp.fallbackReceipt(role: ModelRole, changed: Boolean) = buildJsonObject {
    put("ok", true)
    put("status", "verified")
    put("changed", changed)
    put("role", role.name.lowercase())
    put("fallback_config_ids", JsonArray(providers.roles.value.fallbacks(role).map(::JsonPrimitive)))
}

private fun JsonObject.routingBool(key: String): Boolean? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

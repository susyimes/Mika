package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ConversationSettings
import com.wangzan101.mika.chat.ui.ProviderMainModelCatalog
import com.wangzan101.mika.core.model.ModelGroup
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.usage.UsageQuery
import com.wangzan101.mika.core.model.usage.UsageRange
import com.wangzan101.mika.core.model.usage.UsageTotals
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.ModelChoice
import com.wangzan101.mika.settings.ProbeResult
import com.wangzan101.mika.settings.Provider
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.RoleChoice
import com.wangzan101.mika.settings.choose
import com.wangzan101.mika.settings.configById
import com.wangzan101.mika.settings.group
import com.wangzan101.mika.settings.groupUsable
import com.wangzan101.mika.settings.isMainModel
import com.wangzan101.mika.settings.listedOf
import com.wangzan101.mika.settings.markVerified
import com.wangzan101.mika.settings.probe
import com.wangzan101.mika.settings.providerKey
import com.wangzan101.mika.settings.ui.models.ModelSetupViewModel.Companion.PROBE_TIMEOUT_MS
import com.wangzan101.mika.settings.ui.models.ModelsCopy
import com.wangzan101.mika.settings.usableMainChoice
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal suspend fun MikaApp.modelOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        when (name) {
            "mika_model_catalog" -> modelCatalog(conversationId, args)
            "mika_model_usage" -> modelUsage(args)
            "mika_select_conversation_model" -> requestConversationModel(conversationId, args)
            "mika_select_model_role" -> requestModelRole(args)
            "mika_manage_model_group" -> requestModelGroup(args)
            "mika_manage_model_fallback" -> requestModelFallback(args)
            "mika_provider_model_list", "mika_refresh_provider_models", "mika_test_configured_model" -> modelProviderOperation(name, args)
            else -> modelRuntimeOperation(name, args)
        }
    }

private fun MikaApp.modelCatalog(conversationId: String, args: JsonObject): JsonObject {
    val view = args.modelString("view") ?: "models"
    val providerId = args.modelString("provider_id")
    val groupId = args.modelString("group_id")
    val memberOffset = args.modelInteger("member_offset")
    if (providerId != null && view !in setOf("providers", "models") || groupId != null && view != "groups" ||
        memberOffset != null && (groupId == null || memberOffset < 0)
    ) {
        return modelFailure("invalid_filter")
    }
    if (view == "conversation") return conversationModelState(modelConversationId(conversationId))
    return synchronized(providers) {
        val knownProviders = providers.providers.value
        val configs = providers.configs.value
        val roles = providers.roles.value
        val rows = when (view) {
            "providers" -> knownProviders.filter { providerId == null || it.id == providerId }.map { provider ->
                provider.record(configs.count { it.providerId == provider.id })
            }
            "models" -> configs.filter { providerId == null || it.providerId == providerId }.map { config ->
                config.record(providers)
            }
            "groups" -> providers.groups.value.filter { groupId == null || it.id == groupId }
                .map { it.modelGroupRecord(providers, memberOffset = (memberOffset ?: 0).takeIf { groupId != null }) }
            "roles" -> ModelRole.entries.map { role ->
                buildJsonObject {
                    put("role", role.name.lowercase())
                    put("choice", roles[role].record())
                    put("effective_config_id", roles.resolveConfig(role))
                    put("effective_group_id", roles.resolveGroup(role))
                    put("reasoning_effort", roles.reasoningEffort(role))
                    put("fallback_config_ids", JsonArray(roles.fallbacks(role).map(::JsonPrimitive)))
                }
            }
            else -> return@synchronized modelFailure("invalid_view")
        }
        modelPage(args, rows) { put("view", view) }
    }
}

private fun Provider.record(configuredCount: Int) = buildJsonObject {
    put("provider_id", id)
    put("name", modelLabel(name))
    nickname?.let { put("nickname", modelLabel(it)) }
    put("kind", kind.name)
    put("configured_model_count", configuredCount)
    put("listed_model_count", models?.size)
    put("saved_untested", savedUntested)
    put("daily_token_budget", dailyTokenBudget)
}

private fun ProviderConfig.record(store: ProviderStore) = buildJsonObject {
    val provider = store.provider(providerId)
    put("config_id", id)
    put("provider_id", providerId)
    put("model", modelLabel(model))
    put("verified", provider?.verifiedModels?.contains(model) == true)
    put("supports_tools", capabilities.toolCalls)
    put("supports_vision", capabilities.vision)
    put("context_tokens", provider?.contextSettings?.get(model)?.windowTokens ?: capabilities.contextTokens)
    put("main_conversation_choice", store.usableMainChoice(ModelChoice.Model(id)) != null)
}

private fun MikaApp.modelUsage(args: JsonObject): JsonObject {
    val now = Instant.now()
    val zone = ZoneId.systemDefault()
    val today = now.atZone(zone).toLocalDate()
    val start = args.modelString("from")
    val end = args.modelString("to")
    val from = if (start == null && end == null) today.minusDays(6) else start?.let(::localModelDate)
    val to = if (start == null && end == null) today else end?.let(::localModelDate)
    if (from == null || to == null || from > to || to > today ||
        ChronoUnit.DAYS.between(from, to) >= UsageQuery.MAX_DAILY_BARS
    ) {
        return modelFailure("invalid_date_range")
    }
    val providerId = args.modelString("provider_id")
    val model = args.modelString("model")
    val snapshot = usage.snapshot()
    val rows = if (providerId == null && model == null) snapshot.rows else snapshot.rows.filter { row ->
        (providerId == null || row.key.providerId == providerId) && (model == null || row.key.model == model)
    }
    val report = UsageQuery.report(snapshot.copy(rows = rows), UsageRange.Custom(from, to), now, zone,
        providers.providers.value.associate { it.id to it.name })
    val byModel = providerId != null || model != null
    val breakdown = if (byModel) report.providers.flatMap { provider ->
        provider.models.map { entry ->
            buildJsonObject {
                put("provider_id", provider.id)
                put("provider_name", modelLabel(provider.name))
                put("provider_removed", provider.deleted)
                put("model", modelLabel(entry.model))
                put("usage", entry.totals.record())
            }
        }
    } else report.providers.map { provider ->
        buildJsonObject {
            put("provider_id", provider.id)
            put("provider_name", modelLabel(provider.name))
            put("provider_removed", provider.deleted)
            put("usage", provider.totals.record())
        }
    }
    return modelPage(args, breakdown) {
        put("from", from.toString())
        put("to", to.toString())
        put("time_zone", zone.id)
        put("group_by", if (byModel) "model" else "provider")
        put("usage", report.totals.record())
        put("daily", JsonArray(report.series.map { day ->
            buildJsonObject {
                put("date", day.start.toLocalDate().toString())
                put("tokens", day.tokens)
            }
        }))
    }
}

private fun UsageTotals.record() = buildJsonObject {
    put("input_tokens", input)
    put("output_tokens", output)
    put("cached_input_tokens", cached)
    put("tokens", tokens)
    put("requests", calls)
    put("requests_without_usage", callsWithoutUsage)
}

private fun localModelDate(value: String): LocalDate? =
    if (value.length == 10) runCatching { LocalDate.parse(value) }.getOrNull() else null

private fun MikaApp.modelConversationId(id: String): String = conversations.deskParent(id) ?: id

private fun MikaApp.conversationModelState(id: String, changed: Boolean? = null): JsonObject {
    if (!conversations.exists(id)) return modelFailure("conversation_unavailable")
    val catalog = ProviderMainModelCatalog(providers)
    val settings = conversations.pendingSettings(id) ?: conversations.settings(id)
    val usable = catalog.usable(settings.main)
    return buildJsonObject {
        put("ok", true)
        put("status", "verified")
        changed?.let { put("changed", it) }
        put("conversation_id", id)
        put("selection", settings.main.record())
        put("effective_label", (usable?.let(catalog::label) ?: catalog.globalLabel())?.let(::modelLabel))
        put("reasoning_effort", settings.effort)
        put("global_reasoning_effort", catalog.globalReasoningEffort())
        put("reasoning_levels", JsonArray(catalog.reasoningLevels(usable).map(::JsonPrimitive)))
    }
}

private fun MikaApp.requestConversationModel(conversationId: String, args: JsonObject): JsonObject {
    val id = modelConversationId(conversationId)
    if (!conversations.exists(id)) return modelFailure("conversation_unavailable")
    val catalog = ProviderMainModelCatalog(providers)
    val storedBefore = conversations.settings(id)
    val pendingBefore = conversations.pendingSettings(id)
    val before = pendingBefore ?: storedBefore
    val kind = args.modelString("kind")
    val referenceId = args.modelString("id")
    val effort = args.modelString("effort")
    if (kind == null && effort == null || referenceId != null && kind !in setOf("model", "group")) {
        return modelFailure("invalid_arguments")
    }
    val model = when (kind) {
        "model" -> referenceId?.let(ModelChoice::Model) ?: return modelFailure("missing_id")
        "group" -> referenceId?.let(ModelChoice::Group) ?: return modelFailure("missing_id")
        "global" -> null
        null -> before.main
        else -> return modelFailure("invalid_kind")
    }
    val route = providers.captureModelRoute(model) ?: return modelFailure("model_unavailable")
    if (model != null && catalog.usable(model) == null) return modelFailure("unusable_model")
    val effortAfter = when (effort) {
        null -> before.effort
        "inherit" -> null
        else -> effort.takeIf { it in catalog.reasoningLevels(model) } ?: return modelFailure("unsupported_reasoning_effort")
    }
    val after = ConversationSettings(model, effortAfter)
    if (after == before) return conversationModelState(id, changed = false)
    val detail = listOfNotNull(
        if (model == null) tr(R.string.chat_model_follow_note, route.displayName) else route.displayName,
        route.memberDetails(),
        effort?.let { tr(R.string.model_reasoning_title, if (it == "inherit") tr(R.string.model_reasoning_default) else it) },
        tr(R.string.chat_model_sheet_note),
    )
        .joinToString("\n")
    return confirmProductOperation(tr(R.string.chat_model_sheet_title), detail) {
        withContext(Dispatchers.IO) {
            synchronized(providers) {
                synchronized(conversations) save@{
                    if (!conversations.exists(id) || conversations.settings(id) != storedBefore ||
                        conversations.pendingSettings(id) != pendingBefore ||
                        providers.captureModelRoute(model) != route || (model != null && catalog.usable(model) == null)
                    ) return@save modelFailure("configuration_changed")
                    if (!conversations.setSettings(id, after)) return@save modelFailure("save_failed")
                    conversations.clearPendingMainChoice(id)
                    conversationModelState(id, changed = true)
                }
            }
        }
    }
}

private fun MikaApp.requestModelRole(args: JsonObject): JsonObject {
    val role = ModelRole.entries.firstOrNull { it.name.equals(args.modelString("role"), ignoreCase = true) }
        ?: return modelFailure("invalid_role")
    val id = args.modelString("id")
    val kind = args.modelString("kind")
    if (id != null && kind !in setOf("model", "group")) return modelFailure("invalid_arguments")
    val choice = when (kind) {
        "model" -> id?.let(RoleChoice::Model) ?: return modelFailure("missing_id")
        "group" -> id?.let(RoleChoice::Group) ?: return modelFailure("missing_id")
        "same_as_main" -> RoleChoice.SameAsMain
        "off" -> RoleChoice.Off
        else -> return modelFailure("invalid_kind")
    }
    val initialRoles = providers.roles.value
    if (initialRoles.with(role, choice) == null) return modelFailure("unsupported_role_choice")
    val target = providers.captureRoleTarget(role, choice) ?: return modelFailure("model_unavailable")
    if (initialRoles[role] == choice) return roleSelectionReceipt(role, choice, changed = false)
    val detail = listOfNotNull(ModelsCopy.roleName(role), target.displayName, target.memberDetails()).joinToString("\n")
    return confirmProductOperation(tr(R.string.models_use_as, target.displayName), detail) {
        withContext(Dispatchers.IO) {
            if (providers.roles.value != initialRoles || providers.captureRoleTarget(role, choice) != target) {
                return@withContext modelFailure("configuration_changed")
            }
            val reference = (choice as? RoleChoice.Model)?.let { target.references.single() }
            val listed = reference?.let { providers.listedOf(it.config) }
            val check = reference?.let {
                role == ModelRole.Main && !providers.isMainModel(it.provider.id, it.config.model) ||
                    role != ModelRole.Main && listed?.usable != true
            } ?: false
            if (check && reference != null) {
                val result = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                    val p = reference.provider
                    val c = reference.config
                    providers.probe(p.kind, p.baseUrl, providers.providerKey(p.id), p.sessionHeader,
                        c.model, listed?.endpoint, c.capabilities, p.id)
                }
                if (result == null) return@withContext modelFailure("probe_timeout")
                if (result != ProbeResult.ToolCalled && !(role == ModelRole.Vision && result == ProbeResult.NoToolCall)) {
                    return@withContext modelFailure("model_probe_failed")
                }
            }
            synchronized(providers) {
                if (providers.roles.value != initialRoles || providers.captureRoleTarget(role, choice) != target) {
                    return@synchronized modelFailure("configuration_changed")
                }
                if (reference != null && providers.list().firstOrNull {
                        it.providerId == reference.provider.id && it.model == reference.config.model.trim()
                    }?.id != reference.config.id
                ) return@synchronized modelFailure("configuration_changed")
                if (check && reference != null) providers.markVerified(reference.provider.id, reference.config.model)
                val saved = if (reference != null) {
                    providers.use(role, reference.provider.id, reference.config.model, reference.config.capabilities)
                } else providers.choose(role, choice)
                if (!saved || providers.roles.value[role] != choice) return@synchronized modelFailure("save_failed")
                roleSelectionReceipt(role, choice, changed = true)
            }
        }
    }
}

internal data class ModelReference(val config: ProviderConfig, val provider: Provider) {
    val displayName get() = "${provider.name.forModelApproval(80)} · ${config.model.forModelApproval(120)}"
}

internal fun ProviderStore.routingReference(id: String): ModelReference? {
    val config = configById(id)?.takeIf { it.model.isNotBlank() } ?: return null
    return provider(config.providerId)?.let { ModelReference(config, it) }
}

private data class ModelTarget(
    val displayName: String,
    val references: List<ModelReference> = emptyList(),
    val group: ModelGroup? = null,
) {
    fun memberDetails(): String? = group?.let {
        val examples = references.take(3).map { it.displayName }
        (listOf(tr(R.string.chat_model_group_members, references.size)) + examples).joinToString("\n")
    }
}

private fun ProviderStore.captureModelRoute(choice: ModelChoice?): ModelTarget? = when (choice) {
    is ModelChoice.Model -> captureRoleTarget(ModelRole.Main, RoleChoice.Model(choice.configId))
    is ModelChoice.Group -> captureRoleTarget(ModelRole.Main, RoleChoice.Group(choice.groupId))
    null -> when (val global = roles.value[ModelRole.Main]) {
        null -> ModelTarget(tr(R.string.chat_model_follow_none))
        else -> captureRoleTarget(ModelRole.Main, global)
    }
}

private fun ProviderStore.captureRoleTarget(role: ModelRole, choice: RoleChoice): ModelTarget? {
    return when (choice) {
        is RoleChoice.Model -> {
            val r = routingReference(choice.configId) ?: return null
            ModelTarget(r.displayName, listOf(r))
        }
        is RoleChoice.Group -> {
            val current = group(choice.groupId)?.takeIf { groupUsable(it.id, role) } ?: return null
            val references = current.enabledMembers.map { routingReference(it.configId) ?: return null }
            ModelTarget(current.name.forModelApproval(120), references, current)
        }
        RoleChoice.SameAsMain -> captureModelRoute(null)?.let {
            it.copy(displayName = tr(R.string.chat_model_follow_note, it.displayName))
        }
        RoleChoice.Off -> ModelTarget(ModelsCopy.OFF)
    }
}

private fun roleSelectionReceipt(role: ModelRole, choice: RoleChoice, changed: Boolean) = buildJsonObject {
    put("ok", true)
    put("status", "verified")
    put("changed", changed)
    put("role", role.name.lowercase())
    put("choice", choice.record())
}

private fun RoleChoice?.record() = buildJsonObject {
    when (val choice = this@record) {
        is RoleChoice.Model -> {
            put("kind", "model")
            put("id", choice.configId)
        }
        is RoleChoice.Group -> {
            put("kind", "group")
            put("id", choice.groupId)
        }
        RoleChoice.SameAsMain -> put("kind", "same_as_main")
        RoleChoice.Off -> put("kind", "off")
        null -> put("kind", "unset")
    }
}

private fun ModelChoice?.record() = when (this) {
    is ModelChoice.Model -> RoleChoice.Model(configId).record()
    is ModelChoice.Group -> RoleChoice.Group(groupId).record()
    null -> buildJsonObject { put("kind", "global") }
}

private fun modelPage(args: JsonObject, rows: List<JsonElement>, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
    buildJsonObject {
        val offset = args.modelInteger("offset")?.coerceIn(0, 10_000) ?: 0
        val limit = args.modelInteger("limit")?.coerceIn(1, 20) ?: 10
        val page = rows.drop(offset).take(limit)
        put("ok", true)
        put("status", "verified")
        put("total", rows.size)
        put("next_offset", (offset + page.size).takeIf { it < rows.size })
        put("items", JsonArray(page))
        extra()
    }

internal fun JsonObject.modelString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.modelInteger(key: String): Int? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

internal fun modelLabel(text: String): String = Untrusted.wrapWithin(text, 160)

internal fun String.forModelApproval(max: Int): String = filterNot(Char::isISOControl).take(max)

internal fun modelFailure(code: String) = buildJsonObject {
    put("ok", false)
    put("status", "rejected")
    put("error", code)
}

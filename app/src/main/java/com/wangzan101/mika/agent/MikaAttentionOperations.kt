package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ui.TodayWorkbenchDiscovery
import com.wangzan101.mika.chat.ui.readTodayWorkbench
import com.wangzan101.mika.core.model.usage.ProactiveBudget
import com.wangzan101.mika.core.model.usage.TokenBudgetLimits
import com.wangzan101.mika.core.proactive.LearnLevel
import com.wangzan101.mika.core.proactive.NoticeFilter
import com.wangzan101.mika.core.proactive.NoticeHint
import com.wangzan101.mika.core.proactive.SourceTier
import com.wangzan101.mika.core.proactive.TriageGate
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.self.SelfScreen
import com.wangzan101.mika.proactive.NoticeHintList
import com.wangzan101.mika.self.AndroidSelfPort
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.TaskService
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal fun discoveryId(hint: NoticeHint): String =
    UUID.nameUUIDFromBytes("${hint.packageName}\u0000${hint.key}\u0000${hint.postedAtMs}".toByteArray(Charsets.UTF_8)).toString()

internal fun TodayWorkbenchDiscovery.discoveryRecord(): JsonObject = buildJsonObject {
    put("discovery_id", discoveryId(hint))
    put("title", Untrusted.wrapWithin(title, 300))
    put("source", Untrusted.wrapWithin(source, 160))
    put("time", time)
    put("reason", Untrusted.wrapWithin(reason, 400))
}

internal suspend fun MikaApp.attentionOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        when (name) {
            "mika_discoveries" -> {
                val discoveries = readTodayWorkbench(this@attentionOperation).discoveries
                buildJsonObject {
                    put("ok", true)
                    put("enabled", FeatureFlags.get(this@attentionOperation).proactive())
                    putJsonArray("discoveries") { discoveries.forEach { add(it.discoveryRecord()) } }
                }
            }
            "mika_handle_discovery" -> handleDiscovery(args)
            "mika_proactive_status" -> proactiveStatus()
            "mika_configure_proactive" -> configureProactive(conversationId, args)
            "mika_proactive_knowledge", "mika_manage_proactive_knowledge" -> attentionKnowledgeOperation(name, args)
            else -> attentionFailure("unknown_operation")
        }
    }

private suspend fun MikaApp.handleDiscovery(args: JsonObject): JsonObject {
    val action = args.string("action") ?: return attentionFailure("invalid_arguments")
    val id = args.string("discovery_id")?.takeIf(DISCOVERY_ID::matches)
        ?: return attentionFailure("invalid_arguments")
    val flags = FeatureFlags.get(this)
    if (!flags.proactive()) return attentionFailure("disabled")
    if (action == "open") {
        if (!flags.selfOperate()) return attentionFailure("authorization_required")
        if (!foreground.visible.value) return attentionFailure("app_not_in_foreground")
    }
    val discovery = readTodayWorkbench(this).discoveries.firstOrNull { discoveryId(it.hint) == id }
        ?: return attentionFailure("discovery_not_found")
    return when (action) {
        "mark_read" -> if (proactive.acknowledgeHint(discovery.hint)) {
            attentionApplied("marked_read", changed = true)
        } else attentionFailure("discovery_not_found")
        "open" -> {
            val chat = NoticeHintList.openTalk(this, discovery.hint)
                ?: return attentionFailure("discovery_not_opened")
            val requested = withContext(Dispatchers.Main) {
                foreground.visible.value && FeatureFlags.get(this@handleDiscovery).selfOperate() && runCatching {
                    startActivity(TaskService.openAppIntent(this@handleDiscovery, chat))
                }.isSuccess
            }
            buildJsonObject {
                put("ok", true)
                put("changed", true)
                put("status", "reminder_chat_saved")
                put("navigation_requested", requested)
                put("conversation_id", chat)
                put("url", MikaResourceLink.Chat(chat).url())
            }
        }
        else -> attentionFailure("invalid_arguments")
    }
}

private fun MikaApp.proactiveStatus(): JsonObject {
    val runtime = proactive
    val enabled = FeatureFlags.get(this).proactive()
    val target = if (enabled) runtime.triageTarget() else null
    val usage = if (enabled) runtime.triageUsage() else 0L to 0L
    val triage = runtime.triageState.value
    val hints = runtime.hints.value
    val sources = runtime.allowed.current().filterNot(NoticeFilter::isSelf).sorted()
    return buildJsonObject {
        put("ok", true)
        put("enabled", enabled)
        put("listener_authorized", runtime.authorized())
        put("listener_connected", runtime.isConnected.value)
        put("app_access_known", runtime.accessKnownNow())
        put("allowed_sources_loaded", runtime.allowed.readable)
        put("allowed_sources_saved", !runtime.allowed.dirty)
        put("triage_status", triage.status.wire())
        put("learning_status", runtime.learnState.value.status.wire())
        put("model_consent", TriageGate.of(enabled, runtime.consent.value, target).wire())
        target?.let {
            putJsonObject("model") {
                put("provider", Untrusted.wrapWithin(it.providerName, 120))
                put("name", Untrusted.wrapWithin(it.model, 120))
            }
        }
        put("daily_token_budget", runtime.triageLimit.value)
        put("tokens_today", usage.first)
        put("requests_today", usage.second)
        put("pending_checks", triage.counts.pending)
        put("failed_checks", triage.counts.failed)
        put("read_discoveries", hints.seenTotal)
        put("dismissed_before_read", hints.dismissedUnseenTotal)
        put("learning_level", runtime.learnLevel.value.wire)
        put("digest_enabled", runtime.learnDigest.value)
        put("sensitive_inference", runtime.learnSensitive.value)
        putJsonArray("allowed_sources") {
            sources.take(100).forEach { pkg ->
                addJsonObject {
                    put("package_name", pkg)
                    put("source_tier", runtime.learnTier(pkg).wire)
                }
            }
        }
        put("allowed_source_count", sources.size)
    }
}

private suspend fun MikaApp.configureProactive(conversationId: String, args: JsonObject): JsonObject {
    val action = args.string("action") ?: return attentionFailure("invalid_arguments")
    val flags = FeatureFlags.get(this)
    if (action == "open_settings") return requestProactiveSettings(conversationId)
    if (action == "request_listener_permission" || action == "request_model_consent") {
        val granted = if (action == "request_listener_permission") proactive.authorized() else
            flags.proactive() && proactive.consent.value?.covers(proactive.triageTarget()) == true
        if (granted) return attentionApplied("already_authorized", changed = false)
        return requestProactiveSettings(conversationId, action)
    }
    if (!flags.selfConfig()) return attentionFailure("authorization_required")
    val runtime = proactive
    return when (action) {
        "set_enabled" -> {
            val enabled = args.boolean("enabled") ?: return attentionFailure("invalid_arguments")
            if (flags.proactive() == enabled) return attentionApplied("unchanged", changed = false)
            if (enabled) return requestProactiveSettings(conversationId, "enable_proactive")
            runtime.setEnabled(false)
            if (!flags.proactive()) attentionApplied("disabled", changed = true) else attentionFailure("not_applied")
        }
        "set_source" -> {
            val pkg = args.string("package_name")?.takeIf(PACKAGE_NAME::matches)
                ?.takeUnless(NoticeFilter::isSelf) ?: return attentionFailure("invalid_arguments")
            val wire = args.string("source_tier") ?: return attentionFailure("invalid_arguments")
            val tier = SourceTier.ofWire(wire)
            if (tier == null && wire != "off") return attentionFailure("invalid_arguments")
            if (!runtime.allowed.readable) return attentionFailure("allowed_sources_unavailable")
            val old = runtime.learnTier(pkg).takeIf { pkg in runtime.allowed.current() }
            if (old == tier) return attentionApplied("unchanged", changed = false)
            // Adding a source expands consent. Low and Off also erase derived data.
            if (old != SourceTier.High || tier != SourceTier.Mid) return requestProactiveSettings(conversationId, "change_source_scope")
            if (runtime.setAppReading(pkg, tier)) attentionApplied("source_tier_updated", changed = true)
            else attentionFailure("not_saved")
        }
        "set_learning_level" -> {
            val level = args.string("learning_level")?.let { wire -> LearnLevel.entries.firstOrNull { it.wire == wire } }
                ?: return attentionFailure("invalid_arguments")
            val old = runtime.learnLevel.value
            if (level == old) return attentionApplied("unchanged", changed = false)
            if (level.ordinal > old.ordinal) return requestProactiveSettings(conversationId, "expand_learning_scope")
            runtime.setLearnLevel(level)
            if (runtime.learnLevel.value == level) attentionApplied("learning_level_updated", changed = true)
            else attentionFailure("not_applied")
        }
        "set_budget" -> {
            val limit = args.integer("daily_token_budget")?.takeIf(TokenBudgetLimits::valid)
                ?: return attentionFailure("invalid_arguments")
            val old = runtime.triageLimit.value
            if (limit == old) return attentionApplied("unchanged", changed = false)
            if (limit > old) return requestProactiveSettings(conversationId, "raise_budget")
            runtime.setTriageBudget(limit)
            if (runtime.triageLimit.value == limit) attentionApplied("budget_updated", changed = true)
            else attentionFailure("not_applied")
        }
        "set_digest" -> {
            val enabled = args.boolean("enabled") ?: return attentionFailure("invalid_arguments")
            if (runtime.learnDigest.value == enabled) attentionApplied("unchanged", changed = false)
            else requestProactiveSettings(conversationId, "change_digest_retention")
        }
        "set_sensitive" -> {
            val enabled = args.boolean("enabled") ?: return attentionFailure("invalid_arguments")
            if (runtime.learnSensitive.value == enabled) return attentionApplied("unchanged", changed = false)
            if (enabled) return requestProactiveSettings(conversationId, "enable_sensitive_inference")
            runtime.setLearnSensitive(false, deleteExisting = false)
            if (!runtime.learnSensitive.value) attentionApplied("sensitive_inference_disabled", changed = true)
            else attentionFailure("not_applied")
        }
        "retry" -> {
            if (!flags.proactive()) return attentionFailure("disabled")
            if (runtime.consent.value?.covers(runtime.triageTarget()) != true) {
                return requestProactiveSettings(conversationId, "request_model_consent")
            }
            if (!runtime.authorized()) return requestProactiveSettings(conversationId, "request_listener_permission")
            if (runtime.triageState.value.counts.failed == 0) return attentionApplied("no_failed_checks", changed = false)
            val (tokens, calls) = runtime.triageUsage()
            if (ProactiveBudget.triageExhausted(tokens, calls, runtime.triageLimit.value) != null) {
                return attentionFailure("budget_exhausted")
            }
            runtime.retryTriage()
            attentionApplied("retry_queued", changed = false)
        }
        else -> attentionFailure("invalid_arguments")
    }
}

private suspend fun MikaApp.requestProactiveSettings(conversationId: String, confirmation: String? = null): JsonObject {
    val handoff = openMaintenanceSection("proactive")
    val targeted = handoff["ok"] == JsonPrimitive(true)
    val background = if (handoff["error"] == JsonPrimitive("foreground_required")) {
        AndroidSelfPort(this, conversationId, "proactive_settings").openScreen(SelfScreen.Settings)
    } else null
    val requested = targeted || background?.ok == true
    return buildJsonObject {
        put("ok", confirmation == null && requested)
        put("changed", false)
        put("status", if (confirmation != null) "needs_user" else if (requested) "settings_handoff_requested" else "handoff_unavailable")
        put("settings_path", "Settings > Proactive abilities")
        put("navigation_requested", targeted || background?.requested == true)
        put("user_notified", background?.notified == true)
        if (targeted) handoff["request_id"]?.let { put("request_id", it) }
        confirmation?.let { put("confirmation", it) }
        if (!requested) (background?.reason ?: (handoff["error"] as? JsonPrimitive)?.content)?.let {
            put("handoff_error", it)
        }
    }
}

private fun attentionApplied(status: String, changed: Boolean) = buildJsonObject {
    put("ok", true)
    put("status", status)
    put("changed", changed)
}

private fun attentionFailure(error: String) = buildJsonObject {
    put("ok", false)
    put("error", error)
}

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.boolean(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
private fun JsonObject.integer(key: String): Long? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
private fun Enum<*>.wire(): String = name.replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase(Locale.ROOT)

private val DISCOVERY_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")

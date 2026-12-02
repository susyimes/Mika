package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.model.ListFailure
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.ProbeResult
import com.wangzan101.mika.settings.Provider
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.accountSession
import com.wangzan101.mika.settings.chatGptSession
import com.wangzan101.mika.settings.hasKey
import com.wangzan101.mika.settings.isMainModel
import com.wangzan101.mika.settings.listModels
import com.wangzan101.mika.settings.listedOf
import com.wangzan101.mika.settings.markVerified
import com.wangzan101.mika.settings.probe
import com.wangzan101.mika.settings.providerKey
import com.wangzan101.mika.settings.rememberModels
import com.wangzan101.mika.settings.ui.models.ModelSetupViewModel.Companion.PROBE_TIMEOUT_MS
import com.wangzan101.mika.settings.ui.models.ModelsCopy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun MikaApp.modelProviderOperation(name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        when (name) {
            "mika_provider_model_list" -> readProviderModels(args)
            "mika_refresh_provider_models" -> refreshProviderModels(args)
            "mika_test_configured_model" -> testConfiguredModel(args)
            else -> modelFailure("unknown_operation")
        }
    }

private fun MikaApp.readProviderModels(args: JsonObject): JsonObject {
    val provider = args.modelString("provider_id")?.let(providers::provider)
        ?: return modelFailure("provider_unavailable")
    val offset = args.modelInteger("offset") ?: 0
    val limit = args.modelInteger("limit") ?: 10
    if (offset !in 0..10_000 || limit !in 1..20) return modelFailure("invalid_pagination")
    val models = provider.models.orEmpty()
    val page = models.drop(offset).take(limit)
    return buildJsonObject {
        put("ok", true)
        put("status", if (provider.models == null) "not_listed" else "verified")
        put("provider_id", provider.id)
        put("total", models.size)
        put("next_offset", (offset + page.size).takeIf { it < models.size })
        put("items", JsonArray(page.map { model ->
            buildJsonObject {
                put("model", modelLabel(model.id))
                if (model.displayName.isNotBlank()) put("display_name", modelLabel(model.displayName))
                put("usable", model.usable)
                put("chat", model.chat)
                put("supports_tools", model.toolCalls)
                put("supports_vision", model.vision)
                put("context_tokens", model.contextTokens)
            }
        }))
    }
}

private fun MikaApp.refreshProviderModels(args: JsonObject): JsonObject {
    val id = args.modelString("provider_id") ?: return modelFailure("provider_unavailable")
    val provider = providers.provider(id) ?: return modelFailure("provider_unavailable")
    if (!modelProviderSignedIn(provider)) return modelFailure("provider_sign_in_required")
    val credentials = modelProviderCredentials(provider)
    return confirmProductOperation(tr(R.string.refresh), ModelsCopy.providerName(provider).forModelApproval(120)) {
        withContext(Dispatchers.IO) {
            if (providers.provider(id) != provider || !modelProviderSignedIn(provider) || modelProviderCredentials(provider) != credentials) {
                return@withContext modelFailure("configuration_changed")
            }
            val result = withTimeoutOrNull(35_000L) {
                try {
                    providers.listModels(provider)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withTimeoutOrNull ModelListResult.Failed(ListFailure.Network)
                }
            } ?: return@withContext modelFailure("provider_refresh_timeout")
            val models = when (result) {
                is ModelListResult.Ok -> result.models
                is ModelListResult.Failed -> if (result.reason == ListFailure.NotSupported) emptyList()
                    else return@withContext modelFailure(result.reason.providerErrorCode())
            }
            synchronized(providers) {
                if (providers.provider(id) != provider || modelProviderCredentials(provider) != credentials) {
                    return@synchronized modelFailure("configuration_changed")
                }
                providers.rememberModels(id, models)
                val saved = providers.provider(id)
                if (saved == null || saved.models != models || saved.savedUntested) return@synchronized modelFailure("save_failed")
                buildJsonObject {
                    put("ok", true)
                    put("status", "verified")
                    put("changed", saved != provider)
                    put("provider_id", id)
                    put("model_count", models.size)
                    put("supports_listing", result is ModelListResult.Ok)
                }
            }
        }
    }
}

private fun MikaApp.testConfiguredModel(args: JsonObject): JsonObject {
    val id = args.modelString("config_id") ?: return modelFailure("model_unavailable")
    val reference = providers.routingReference(id) ?: return modelFailure("model_unavailable")
    val (config, provider) = reference
    if (!modelProviderSignedIn(provider)) return modelFailure("provider_sign_in_required")
    val credentials = modelProviderCredentials(provider)
    val detail = tr(R.string.models_retest_confirm_body, config.model.forModelApproval(120),
        ModelsCopy.providerName(provider).forModelApproval(100))
    return confirmProductOperation(tr(R.string.models_retest_confirm_title), detail) {
        withContext(Dispatchers.IO) {
            if (providers.routingReference(id) != reference || !modelProviderSignedIn(provider) || modelProviderCredentials(provider) != credentials) {
                return@withContext modelFailure("configuration_changed")
            }
            val result = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                providers.probe(provider.kind, provider.baseUrl, providers.providerKey(provider.id), provider.sessionHeader,
                    config.model, providers.listedOf(config)?.endpoint, config.capabilities, provider.id)
            } ?: return@withContext modelFailure("probe_timeout")
            if (result is ProbeResult.Failed) return@withContext modelFailure(when (result.error) {
                is ModelError.Auth, is ModelError.SignInExpired -> "provider_sign_in_required"
                is ModelError.ToolsUnsupported -> "model_tools_unsupported"
                is ModelError.ModelNotAvailable, is ModelError.ModelNotFound -> "model_unavailable"
                else -> "model_probe_failed"
            })
            synchronized(providers) {
                if (providers.routingReference(id) != reference || modelProviderCredentials(provider) != credentials) {
                    return@synchronized modelFailure("configuration_changed")
                }
                val calledTool = result == ProbeResult.ToolCalled
                if (!calledTool && providers.isMainModel(provider.id, config.model)) {
                    return@synchronized modelFailure("model_tools_unsupported")
                }
                providers.markVerified(provider.id, config.model)
                val verified = providers.provider(provider.id) ?: return@synchronized modelFailure("provider_unavailable")
                if (config.model !in verified.verifiedModels) return@synchronized modelFailure("save_failed")
                buildJsonObject {
                    put("ok", true)
                    put("status", "verified")
                    put("changed", verified != provider)
                    put("provider_id", provider.id)
                    put("config_id", id)
                    put("replied", true)
                    put("called_test_tool", calledTool)
                }
            }
        }
    }
}

private fun MikaApp.modelProviderSignedIn(provider: Provider): Boolean =
    if (provider.signIn != null) providers.hasKey(provider.id) else when (provider.kind) {
        ProviderConfig.Kind.ChatGpt -> providers.chatGptSession(provider.id)?.signedIn == true
        ProviderConfig.Kind.Xai -> providers.accountSession(provider.id)?.signedIn == true
        else -> true
    }

// OAuth can rotate its token while a request runs. Compare the signed-in account identity there,
// and the existing key revision for explicit or OpenRouter credentials.
private fun MikaApp.modelProviderCredentials(provider: Provider): String? = when (provider.kind) {
    ProviderConfig.Kind.ChatGpt -> providers.chatGptSession(provider.id)?.takeIf { it.signedIn }?.sub
    ProviderConfig.Kind.Xai -> providers.accountSession(provider.id)?.takeIf { it.signedIn }?.accountId
    else -> (providers.providerKeyRevisions.value[provider.id] ?: 0L).toString()
}

private fun ListFailure.providerErrorCode(): String = when (this) {
    ListFailure.Auth -> "provider_sign_in_required"
    ListFailure.IllegalKey -> "provider_key_invalid"
    ListFailure.RateLimited -> "provider_rate_limited"
    ListFailure.Quota -> "provider_quota_exhausted"
    ListFailure.Network, ListFailure.ProxyAuth, ListFailure.ProxyUnreachable -> "provider_network_error"
    else -> "provider_refresh_failed"
}

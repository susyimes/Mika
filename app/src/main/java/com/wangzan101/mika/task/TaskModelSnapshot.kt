package com.wangzan101.mika.task

import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.settings.ModelChoice
import com.wangzan101.mika.settings.Provider
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.ProviderStore.Companion.adapterFor
import com.wangzan101.mika.settings.configById
import com.wangzan101.mika.settings.configFor
import com.wangzan101.mika.settings.effectiveRoles
import com.wangzan101.mika.settings.group
import com.wangzan101.mika.settings.listedOf
import com.wangzan101.mika.settings.lightFallbackChain
import com.wangzan101.mika.settings.mainFallbackChain
import com.wangzan101.mika.settings.mainProviderId
import com.wangzan101.mika.settings.modelFor
import com.wangzan101.mika.settings.untestedMainProvider
import com.wangzan101.mika.settings.usableMainChoice
import com.wangzan101.mika.settings.visionFallbackChain
import java.security.MessageDigest

/** 一次任务不可变的模型路由；任务开始后设置或对话覆盖再变也不会改这份实例。 */
data class TaskModelSnapshot(
    val main: ChatModel?,
    val light: ChatModel?,
    val vision: ChatModel?,
    val mainFallbacks: List<ChatModel> = emptyList(),
    val mainProviderIds: List<String?> = emptyList(),
    val lightFallbacks: List<ChatModel> = emptyList(),
    val visionFallbacks: List<ChatModel> = emptyList(),
    val retestProvider: Provider? = null,
    val routeLightSeparately: Boolean = true,
    val conversationChoice: ModelChoice? = null,
    /** Hash of the providers and endpoints allowed by this run's main model. */
    val learningRoute: String? = null,
) {
    companion object {
        /** 在同一个 ProviderStore 锁内解析一次完整路由，避免设置写入拼出半新半旧的快照。 */
        fun capture(
            store: ProviderStore,
            session: ModelSession,
            mainOverride: ModelChoice? = null,
            mainEffort: String? = null,
        ): TaskModelSnapshot =
            synchronized(store) {
                val choices = store.effectiveRoles(mainOverride, mainEffort)
                val (mainFallbacks, fallbackProviders) = store.mainFallbackChain(session, mainOverride, mainEffort)
                TaskModelSnapshot(
                    main = store.modelFor(ModelRole.Main, session, mainOverride, mainEffort),
                    light = store.modelFor(ModelRole.Light, session, mainOverride, mainEffort),
                    vision = store.modelFor(ModelRole.Vision, session, mainOverride, mainEffort),
                    mainFallbacks = mainFallbacks.toList(),
                    mainProviderIds = (listOf(store.mainProviderId(mainOverride)) + fallbackProviders).toList(),
                    lightFallbacks = store.lightFallbackChain(session, mainOverride, mainEffort).toList(),
                    visionFallbacks = store.visionFallbackChain(session, mainOverride, mainEffort).toList(),
                    retestProvider = store.untestedMainProvider(mainOverride),
                    routeLightSeparately = !choices.sameModel(ModelRole.Main, ModelRole.Light),
                    conversationChoice = store.usableMainChoice(mainOverride),
                    learningRoute = store.learningRoute(mainOverride),
                )
            }

        internal fun ProviderStore.learningRoute(mainOverride: ModelChoice?): String? {
            val choices = effectiveRoles(mainOverride)
            val configs = choices.resolveGroup(ModelRole.Main)?.let { groupId ->
                val group = group(groupId) ?: return null
                group.enabledMembers.map { configById(it.configId) ?: return null }
            } ?: listOfNotNull(configFor(ModelRole.Main, choices))
            if (configs.isEmpty()) return null
            val targets = configs.flatMap { cfg ->
                val (kind, endpoint) = adapterFor(cfg, listedOf(cfg)?.endpoint)
                listOf(cfg.providerId, cfg.model, kind.name, endpoint)
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(targets.joinToString("\u0000").toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
    }
}

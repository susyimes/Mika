package com.wangzan101.mika.chat.ui

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.agent.MikaResourceLink
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.ProviderPresets
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.RoleChoice
import com.wangzan101.mika.settings.choose
import com.wangzan101.mika.settings.connect
import com.wangzan101.mika.settings.ensureConfig
import com.wangzan101.mika.settings.removeProvider
import com.wangzan101.mika.settings.writeConfig
import com.wangzan101.mika.ui.MainActivity
import com.wangzan101.mika.ui.appString
import com.wangzan101.mika.voice.model.ThinkModel
import com.wangzan101.mika.voice.model.VoiceModelEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OpenCodeGoMiniAppDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun createsAndOpensCounterFromForegroundChat() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val keyFile = File(context.cacheDir, "mika-opencode-go-smoke.key")
        assumeTrue("This smoke test requires a temporary OpenCode Go key on the emulator.", keyFile.isFile)
        val key = keyFile.readText().trim()
        check(keyFile.delete()) { "Could not remove the temporary test credential." }
        require(key.startsWith("oc_sk_") && key.none(Char::isWhitespace)) { "Invalid OpenCode Go key format." }

        val app = context.applicationContext as MikaApp
        val store = app.conversations
        val previousChat = store.currentChat()
        val previousScreen = app.chat.ui.value.conversationId
        val source = store.newConversation()
        val suffix = UUID.randomUUID().toString().take(8)
        val title = "Mika smoke counter $suffix"
        val label = "Open test counter"
        val prompt = """
            Create exactly one local Mika mini app named "$title" using the mika_create_app tool directly now.
            It is an isolated smoke-test counter, with a number starting at zero and a single button that increments it using inline JavaScript.
            Use a complete self-contained HTML document. After the tool returns, reply with a single Markdown link labeled "$label" using the exact URL from its result.
        """.trimIndent()
        val providers = ProviderStore.get(context)
        val savedProviders = providers.providers.value
        val savedConfigs = providers.configs.value
        val savedRoles = providers.roles.value
        val savedGroups = providers.groups.value
        val voice = VoiceModelEnvironment.get(context).catalog
        val savedThink = voice.state.value.selections
        val memory = app.memory.settings()
        val savedMemory = memory.switches.value
        val flags = FeatureFlags.get(context)
        val wasPersonaEnabled = flags.persona()
        var providerId: String? = null
        try {
            memory.update { it.copy(useMemory = false, autoRemember = false, learnSkills = false, rememberTasks = false) }
            flags.setPersona(false)
            val preset = requireNotNull(ProviderPresets.forBaseUrl(BASE_URL))
            val model = requireNotNull(preset.preferredMainModelId)
            val provider = providers.connect(
                "OpenCode Go smoke $suffix", ProviderConfig.Kind.OpenAiCompat, BASE_URL, key, listOf(ListedModel(model)),
                sessionHeader = preset.sessionHeader,
            )
            providerId = provider.id
            val config = requireNotNull(providers.ensureConfig(provider.id, model,
                Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)))
            assertTrue(providers.choose(ModelRole.Main, RoleChoice.Model(config)))
            voice.setCallStyle(think = ThinkModel.Main)
            voice.setThinkUseFallbackChain(false)
            assertTrue(store.rename(source, title))

            ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_CONVERSATION, source)).use {
                val dismiss = appString(R.string.language_prompt_dismiss)
                if (compose.onAllNodesWithText(dismiss).fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithText(dismiss).performClick()
                }
                compose.waitUntil(10_000) { app.chat.ui.value.conversationId == source }
                compose.onNodeWithTag("composer-field").performTextInput(prompt)
                compose.onNodeWithContentDescription(appString(R.string.chat_send)).performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(90_000) { store.turns(source).any { it.userText == prompt } }
                val turn = store.turns(source).single { it.userText == prompt }
                val failureStatus = turn.note?.let { Regex("HTTP \\d{3}", RegexOption.IGNORE_CASE).find(it)?.value }
                assertTrue("OpenCode Go request failed${failureStatus?.let { ": $it" }.orEmpty()}", turn.note == null)
                val saved = app.miniApps.list().singleOrNull { it.title == title }
                    ?: throw AssertionError("The model did not save the requested mini app.")
                assertTrue("The saved app has no counter control.", "<button" in saved.html.lowercase())
                val url = Regex("mika://local/app/[a-f0-9-]+", RegexOption.IGNORE_CASE).find(turn.outcome)?.value
                    ?: throw AssertionError("The model did not return an in-app link.")
                assertEquals(MikaResourceLink.MiniApp(saved.id), MikaResourceLink.parse(url))
                compose.waitUntil(10_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(label).performTouchInput { click() }
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("miniapp-preview")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("miniapp-preview").assertIsDisplayed()
            }
        } finally {
            instrumentation.runOnMainSync {
                if (app.chat.ui.value.conversationId == source) app.chat.stopAll()
                app.chat.openConversation(previousScreen ?: ConversationStore.MAIN_ID)
            }
            try {
                store.delete(source)
                store.setCurrent(previousChat)
                app.miniApps.list().filter { it.title == title }.forEach {
                    File(context.filesDir, "mini-apps-v1/${it.id}.json").delete()
                }
            } finally {
                memory.update { savedMemory }
                flags.setPersona(wasPersonaEnabled)
                voice.setCallStyle(think = savedThink.think)
                voice.setThinkUseFallbackChain(savedThink.thinkUseFallbackChain)
                providerId?.let(providers::removeProvider)
                providers._providers.value = savedProviders
                providers._configs.value = savedConfigs
                providers._roles.value = savedRoles
                providers._groups.value = savedGroups
                providers.writeConfig()
            }
        }
    }

    private companion object {
        const val BASE_URL = "https://opencode.ai/inference/go/openai/v1"
    }
}

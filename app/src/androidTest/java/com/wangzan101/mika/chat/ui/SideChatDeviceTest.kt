package com.wangzan101.mika.chat.ui

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.agent.appToolPort
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.CurrentChat
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.settings.ProviderConfig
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class SideChatDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun foregroundChatCreatesASideChatAndKeepsTheCurrentChatOpen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as MikaApp
        val store = app.conversations
        val previous = store.currentChat()
        val previousScreen = app.chat.ui.value.conversationId
        val source = store.newConversation()
        val testIds = mutableSetOf(source)
        val script = SideChatScript(UUID.randomUUID().toString().take(8))
        val providers = ProviderStore.get(context)
        val savedProviders = providers.providers.value
        val savedConfigs = providers.configs.value
        val savedRoles = providers.roles.value
        val savedGroups = providers.groups.value
        val voice = VoiceModelEnvironment.get(context).catalog
        val savedThink = voice.state.value.selections
        var providerId: String? = null

        MockWebServer().use { server ->
            server.dispatcher = script
            server.start()
            try {
                val endpoint = server.url("/v1").toString().trimEnd('/')
                val provider = providers.connect(script.sourceTitle, ProviderConfig.Kind.OpenAiCompat, endpoint,
                    "local", listOf(ListedModel(MODEL)))
                providerId = provider.id
                val config = requireNotNull(providers.ensureConfig(provider.id, MODEL,
                    Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)))
                assertTrue(providers.choose(ModelRole.Main, RoleChoice.Model(config)))
                voice.setCallStyle(think = ThinkModel.Main)
                voice.setThinkUseFallbackChain(false)
                assertTrue(store.rename(source, script.sourceTitle))

                val intent = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_CONVERSATION, source)
                ActivityScenario.launch<MainActivity>(intent).use {
                    val dismiss = appString(R.string.language_prompt_dismiss)
                    if (compose.onAllNodesWithText(dismiss).fetchSemanticsNodes().isNotEmpty()) {
                        compose.onNodeWithText(dismiss).performClick()
                    }
                    compose.waitUntil(TIMEOUT) { app.chat.ui.value.conversationId == source }
                    compose.onNodeWithTag("chat-more").assertIsDisplayed()
                    send(script.request)
                    compose.waitUntil(TIMEOUT) { store.turns(source).any { it.outcome == script.confirmation } }

                    val reopened = ConversationStore(context)
                    val side = reopened.list().single { it.title == script.title }.id
                    testIds += side
                    assertTrue(script.toolWasAdvertised.get())
                    assertEquals(side, script.reportedId.get())
                    assertEquals(source, app.chat.ui.value.conversationId)
                    assertEquals(CurrentChat.Open(source), reopened.currentChat())
                    assertNull(reopened.deskParent(side))
                    val opening = reopened.turns(side).single()
                    assertEquals("", opening.userText)
                    assertEquals(script.opening, opening.outcome)
                    assertTrue(opening.deskTasks.isEmpty())

                    openDrawer()
                    compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("drawer")))
                        .performScrollToNode(hasText(script.title))
                    compose.onNodeWithText(script.title).performClick()
                    compose.waitUntil(TIMEOUT) { app.chat.ui.value.conversationId == side }
                    compose.onNodeWithText(script.opening).assertIsDisplayed()
                    send(script.followUp)
                    compose.waitUntil(TIMEOUT) { store.turns(side).any { it.outcome == script.answer } }
                    assertTrue("The follow-up did not receive Mika's opening message", script.openingInFollowUp.get())

                    val runs = RunStore(context, keep = Int.MAX_VALUE)
                    runs.open(script.savedRunGoal).use { run ->
                        run.event(RunEvent.TaskEnded(System.currentTimeMillis(), "succeeded", script.savedRunAnswer))
                        script.savedRunId.set(run.runId)
                    }
                    val runId = requireNotNull(script.savedRunId.get())
                    try {
                        send(script.findRun)
                        compose.waitUntil(TIMEOUT) { store.turns(side).any { it.outcome == "[${script.runLinkLabel}](mika://local/run/$runId)" } }
                        assertTrue(script.catalogRead.get())
                        assertTrue(script.attentionRead.get())
                        assertTrue(script.runFound.get())
                        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(script.runLinkLabel).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithText(script.runLinkLabel).performTouchInput { click() }
                        compose.onNodeWithText(appString(R.string.timeline_title)).assertIsDisplayed()
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        compose.onNodeWithTag("chat-more").assertIsDisplayed()
                    } finally {
                        File(context.filesDir, "runs/$runId").deleteRecursively()
                    }

                    try {
                        send(script.createMiniApp)
                        compose.onNodeWithTag("desk-thinking").assertIsDisplayed()
                        openDrawer()
                        script.writeMiniApp.countDown()
                        compose.waitUntil(TIMEOUT) { script.savedMiniAppId.get() != null }
                        val miniAppId = requireNotNull(script.savedMiniAppId.get())
                        val drawerApp = "drawer-miniapp-$miniAppId"
                        compose.waitUntil(TIMEOUT) {
                            compose.onNode(hasTestTag(drawerApp) and hasText(script.miniAppEmoji)).isDisplayed()
                        }
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        compose.onNodeWithTag("desk-thinking").assertIsDisplayed()
                        assertTrue(app.chat.ui.value.exchanges.any {
                            it.goal == script.createMiniApp && it.status == ExchangeStatus.Working && it.deskReply?.contains(script.miniAppIntro) == true
                        })

                        val link = "[${script.miniAppLinkLabel}](mika://local/app/$miniAppId)"
                        script.finishMiniAppReply.countDown()
                        compose.waitUntil(TIMEOUT) { store.turns(side).any { it.userText == script.createMiniApp && it.outcome.endsWith(link) } }
                        compose.onNodeWithTag("desk-thinking").assertDoesNotExist()
                        assertEquals(script.miniAppHtml, app.miniApps.get(miniAppId)?.html)

                        openDrawer()
                        compose.onNodeWithTag(drawerApp).performClick()
                        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasTestTag("miniapp-preview")).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithTag("miniapp-preview").assertIsDisplayed()
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        compose.onNodeWithTag(drawerApp).assertIsDisplayed()
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)

                        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(script.miniAppLinkLabel).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithText(script.miniAppLinkLabel).performTouchInput { click() }
                        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasTestTag("miniapp-preview")).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithTag("miniapp-preview").assertIsDisplayed()
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        compose.onNodeWithTag("chat-more").assertIsDisplayed()

                        send(script.repairMiniApp)
                        compose.waitUntil(TIMEOUT) { store.turns(side).any { it.userText == script.repairMiniApp } }
                        val repair = store.turns(side).single { it.userText == script.repairMiniApp }
                        assertEquals(repair.note ?: repair.outcome, script.verifiedMiniApp, repair.outcome)
                        assertEquals(script.repairedMiniAppHtml, app.miniApps.get(miniAppId)?.html)
                        assertEquals(script.miniAppEmoji, app.miniApps.get(miniAppId)?.emoji)

                        send(script.changeMiniAppAppearance)
                        compose.waitUntil(TIMEOUT) { store.turns(side).any { it.userText == script.changeMiniAppAppearance } }
                        val changed = store.turns(side).single { it.userText == script.changeMiniAppAppearance }
                        assertEquals(changed.note ?: changed.outcome, script.appearanceChanged, changed.outcome)
                        val updatedApp = requireNotNull(app.miniApps.get(miniAppId))
                        assertEquals(script.repairedMiniAppHtml, updatedApp.html)
                        assertEquals(script.changedMiniAppTitle, updatedApp.title)
                        assertEquals(script.changedMiniAppEmoji, updatedApp.emoji)

                        openDrawer()
                        compose.waitUntil(TIMEOUT) {
                            compose.onNode(hasTestTag(drawerApp) and hasText(script.changedMiniAppTitle) and
                                hasText(script.changedMiniAppEmoji)).isDisplayed()
                        }
                        compose.onNodeWithTag("drawer-library").performClick()
                        compose.onNodeWithTag("file-library-miniapps").performClick()
                        compose.onNode(hasTestTag("miniapp-open-$miniAppId") and hasText(script.changedMiniAppTitle) and
                            hasText(script.changedMiniAppEmoji)).performScrollTo().performClick()
                        compose.onNodeWithTag("miniapp-preview").assertIsDisplayed()
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        compose.onNodeWithTag("miniapp-shelf").assertIsDisplayed()
                        val shelfRow = compose.onNodeWithTag("miniapp-open-$miniAppId")
                        shelfRow.performScrollTo().performTouchInput { longClick() }
                        compose.waitUntil(TIMEOUT) { compose.onNodeWithTag("miniapp-delete-cancel").isDisplayed() }
                        compose.onNodeWithTag("miniapp-delete-cancel").performClick()
                        assertEquals(script.repairedMiniAppHtml, app.miniApps.get(miniAppId)?.html)
                        shelfRow.performTouchInput { longClick() }
                        compose.waitUntil(TIMEOUT) { compose.onNodeWithTag("miniapp-delete-confirm").isDisplayed() }
                        compose.onNodeWithTag("miniapp-delete-confirm").performClick()
                        compose.waitUntil(TIMEOUT) {
                            app.miniApps.get(miniAppId) == null && compose.onAllNodes(hasTestTag("miniapp-open-$miniAppId"))
                                .fetchSemanticsNodes().isEmpty()
                        }
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        compose.onNodeWithTag("file-library-miniapps").assertIsDisplayed()
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        openDrawer()
                        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasTestTag(drawerApp)).fetchSemanticsNodes().isEmpty() }
                    } finally {
                        script.writeMiniApp.countDown()
                        script.finishMiniAppReply.countDown()
                        script.savedMiniAppId.get()?.let { File(context.filesDir, "mini-apps-v1/$it.json").delete() }
                    }

                    openDrawer()
                    compose.onNodeWithTag("drawer-main-chat").performClick()
                    compose.waitUntil(TIMEOUT) { app.chat.ui.value.conversationId == ConversationStore.MAIN_ID }
                    openDrawer()
                    compose.onNodeWithTag("drawer-main-chat").assertIsSelected()
                    compose.onNode(hasContentDescription(appString(R.string.chat_new_side_conversation)) and
                        hasAnyAncestor(hasTestTag("drawer"))).performClick()
                    val manual = requireNotNull(app.chat.ui.value.conversationId)
                    assertNotEquals(ConversationStore.MAIN_ID, manual)
                    assertNotEquals(side, manual)
                    testIds += manual
                    assertTrue(store.turns(manual).isEmpty())
                }
            } finally {
                testIds += store.list(includeArchived = true).filter { it.title == script.title }.map { it.id }
                instrumentation.runOnMainSync {
                    if (app.chat.ui.value.conversationId in testIds) app.chat.stopAll()
                    app.chat.openConversation(previousScreen ?: ConversationStore.MAIN_ID)
                }
                try {
                    testIds.forEach(store::delete)
                    store.setCurrent(previous)
                } finally {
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
    }

    @Test fun miniAppDeleteToolRequiresWriteAccess() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as MikaApp
        val reader = app.appToolPort(ConversationStore.MAIN_ID, allowWrites = false)
        val writer = app.appToolPort(ConversationStore.MAIN_ID, allowWrites = true)
        val created = writer.call("mika_create_app", buildJsonObject {
            put("title", "Delete test ${UUID.randomUUID()}")
            put("html", "<!doctype html><title>Delete test</title>")
        })
        val appId = requireNotNull(created["app_id"]).jsonPrimitive.content
        try {
            val source = reader.call("mika_read_app", buildJsonObject { put("app_id", appId) })
            val request = buildJsonObject {
                put("app_id", appId)
                put("revision", requireNotNull(source["revision"]))
            }
            val denied = reader.call("mika_delete_app", request)
            assertEquals(JsonPrimitive("permission_denied"), denied["error"])
            assertEquals(appId, app.miniApps.get(appId)?.id)

            val deleted = writer.call("mika_delete_app", request)
            assertEquals(JsonPrimitive(true), deleted["ok"])
            assertNull(app.miniApps.get(appId))
        } finally {
            File(context.filesDir, "mini-apps-v1/$appId.json").delete()
        }
    }

    private fun openDrawer() {
        if (!compose.onNodeWithTag("drawer-main-chat").isDisplayed()) {
            compose.onNodeWithTag("chat-menu").performClick()
        }
        compose.onNodeWithTag("drawer-main-chat").assertIsDisplayed()
    }

    private fun send(text: String) {
        compose.onNodeWithTag("composer-field").performTextInput(text)
        compose.onNodeWithContentDescription(appString(R.string.chat_send)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private class SideChatScript(id: String) : Dispatcher() {
        val sourceTitle = "Side chat device test $id"
        val title = "Local topic $id"
        val request = "Start a side chat about local topic $id."
        val opening = "One useful fact for $id: the key color is violet."
        val confirmation = "The side chat is ready for $id."
        val followUp = "What color did you mention for $id?"
        val answer = "The key color is violet."
        val findRun = "Find the saved run for audit $id."
        val savedRunGoal = "Audit fixture $id"
        val savedRunAnswer = "Archived report of $id"
        val runLinkLabel = "Open the saved run"
        val savedRunId = AtomicReference<String?>()
        val catalogRead = AtomicBoolean()
        val attentionRead = AtomicBoolean()
        val runFound = AtomicBoolean()
        val createMiniApp = "Create an in-app counter called Counter $id."
        val repairMiniApp = "Fix Counter $id. Clicking the counter should increase it by one."
        val miniAppTitle = "Counter $id"
        val miniAppEmoji = "🧮"
        val changedMiniAppTitle = "Study counter $id"
        val changedMiniAppEmoji = "📚"
        val changeMiniAppAppearance = "Rename Counter $id to $changedMiniAppTitle and set its icon to $changedMiniAppEmoji."
        val appearanceChanged = "The title and icon were updated."
        val miniAppIntro = "I'm building the counter."
        val miniAppHtml = counterHtml(2)
        val repairedMiniAppHtml = counterHtml(1)
        val miniAppLinkLabel = "Open the mini app"
        val verifiedMiniApp = "The counter now increases by one and the preview test passed."
        val writeMiniApp = CountDownLatch(1)
        val finishMiniAppReply = CountDownLatch(1)
        val savedMiniAppId = AtomicReference<String?>()
        val toolWasAdvertised = AtomicBoolean()
        val reportedId = AtomicReference<String?>()
        val openingInFollowUp = AtomicBoolean()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            val messages = body.getValue("messages").jsonArray.map { it.jsonObject }
            val lastUser = messages.lastOrNull { it["role"]?.jsonPrimitive?.content == "user" &&
                listOf(this.request, followUp, findRun, createMiniApp, repairMiniApp, changeMiniAppAppearance)
                    .any { words -> words in it["content"].toString() } }
            return when {
                lastUser == null -> textReply(sourceTitle)
                findRun in lastUser["content"].toString() -> findResult(messages.drop(messages.indexOfLast { it === lastUser } + 1))
                createMiniApp in lastUser["content"].toString() -> miniAppResult(messages.drop(messages.indexOfLast { it === lastUser } + 1))
                repairMiniApp in lastUser["content"].toString() -> repairResult(messages.drop(messages.indexOfLast { it === lastUser } + 1))
                changeMiniAppAppearance in lastUser["content"].toString() -> appearanceResult(messages.drop(messages.indexOfLast { it === lastUser } + 1))
                followUp in lastUser["content"].toString() -> {
                    openingInFollowUp.set(messages.any { opening in it["content"].toString() })
                    textReply(answer)
                }
                else -> {
                    val tool = messages.lastOrNull { it["role"]?.jsonPrimitive?.content == "tool" }
                    if (tool != null) {
                        val result = Json.parseToJsonElement(tool.getValue("content").jsonPrimitive.content).jsonObject
                        reportedId.set(result["conversationId"]?.jsonPrimitive?.content)
                        textReply(confirmation)
                    } else {
                        toolWasAdvertised.set(body["tools"]?.jsonArray.orEmpty().any {
                            it.jsonObject["function"]?.jsonObject?.get("name")?.jsonPrimitive?.content == TOOL
                        })
                        val args = buildJsonObject { put("message", opening); put("title", title) }.toString()
                        stream("""{"tool_calls":[{"index":0,"id":"open-side","type":"function","function":{"name":"$TOOL","arguments":${JsonPrimitive(args)}}}]}""", "tool_calls")
                    }
                }
            }
        }

        private fun miniAppResult(messages: List<kotlinx.serialization.json.JsonObject>): MockResponse {
            val tool = messages.lastOrNull { it["role"]?.jsonPrimitive?.content == "tool" }
            if (tool == null) {
                if (!writeMiniApp.await(30, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                val args = buildJsonObject {
                    put("title", miniAppTitle)
                    put("html", miniAppHtml)
                    put("emoji", miniAppEmoji)
                }
                return requestTool("mini-app", "mika_create_app", args.toString(), intro = "$miniAppIntro\n\n")
            }
            val result = Json.parseToJsonElement(tool.getValue("content").jsonPrimitive.content).jsonObject
            savedMiniAppId.set(result["app_id"]?.jsonPrimitive?.content)
            if (!finishMiniAppReply.await(30, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
            return textReply("[$miniAppLinkLabel](${result["url"]?.jsonPrimitive?.content})")
        }

        private fun counterHtml(step: Int) = "<!doctype html><title>$miniAppTitle</title>" +
            "<button id='count' onclick='this.textContent=Number(this.textContent)+$step'>0</button>"

        private fun repairResult(messages: List<kotlinx.serialization.json.JsonObject>): MockResponse {
            val appId = requireNotNull(savedMiniAppId.get())
            val tool = messages.lastOrNull { it["role"]?.jsonPrimitive?.content == "tool" }
            val result = tool?.get("content")?.jsonPrimitive?.content?.let { Json.parseToJsonElement(it).jsonObject }
            val args = buildJsonObject { put("app_id", appId) }
            fun testCounter(callId: String) = requestTool(callId, "mika_test_app", buildJsonObject {
                put("app_id", appId)
                putJsonArray("actions") {
                    addJsonObject { put("action", "click"); put("selector", "#count") }
                    addJsonObject { put("action", "assert_text"); put("selector", "#count"); put("text", "1") }
                }
            }.toString())

            return when (tool?.get("tool_call_id")?.jsonPrimitive?.content) {
                "repair-list" -> if (appId in result.toString()) requestTool("repair-read", "mika_read_app", args.toString())
                    else textReply("The saved counter was missing from the app catalog.")
                "repair-read" -> if (miniAppHtml in result?.get("html")?.jsonPrimitive?.content.orEmpty()) testCounter("repair-before")
                    else textReply("Reading the saved counter did not return its source.")
                "repair-before" -> {
                    val revision = result?.get("revision")?.jsonPrimitive?.content
                    if (result?.get("ok") != JsonPrimitive(false) || revision == null ||
                        result["actions"]?.jsonArray?.size != 2) {
                        textReply("The preview did not reproduce the counter bug: $result")
                    } else requestTool("repair-write", "mika_update_app", buildJsonObject {
                        put("app_id", appId)
                        put("revision", revision)
                        put("html", repairedMiniAppHtml)
                    }.toString())
                }
                "repair-write" -> if (result?.get("app_id") == JsonPrimitive(appId) && result["ok"] == JsonPrimitive(true)) testCounter("repair-after")
                    else textReply("The counter could not be updated in place: $result")
                "repair-after" -> if (result?.get("ok") == JsonPrimitive(true)) textReply(verifiedMiniApp)
                    else textReply("The repaired counter did not pass the preview test: $result")
                else -> requestTool("repair-list", "mika_list_apps", buildJsonObject { put("query", miniAppTitle) }.toString())
            }
        }

        private fun appearanceResult(messages: List<kotlinx.serialization.json.JsonObject>): MockResponse {
            val appId = requireNotNull(savedMiniAppId.get())
            val tool = messages.lastOrNull { it["role"]?.jsonPrimitive?.content == "tool" }
            val result = tool?.get("content")?.jsonPrimitive?.content?.let { Json.parseToJsonElement(it).jsonObject }
            return when (tool?.get("tool_call_id")?.jsonPrimitive?.content) {
                "appearance-read" -> {
                    val revision = result?.get("revision") ?: return textReply("The app revision was unavailable.")
                    requestTool("appearance-update", "mika_update_app", buildJsonObject {
                        put("app_id", appId)
                        put("revision", revision)
                        put("title", changedMiniAppTitle)
                        put("emoji", changedMiniAppEmoji)
                    }.toString())
                }
                "appearance-update" -> if (result?.get("ok") == JsonPrimitive(true) && result["app_id"] == JsonPrimitive(appId)) {
                    textReply(appearanceChanged)
                } else textReply("The app appearance could not be updated: $result")
                else -> requestTool("appearance-read", "mika_read_app", buildJsonObject {
                    put("app_id", appId)
                    put("limit", 1)
                }.toString())
            }
        }

        private fun findResult(messages: List<kotlinx.serialization.json.JsonObject>): MockResponse {
            val tool = messages.lastOrNull { it["role"]?.jsonPrimitive?.content == "tool" }
            val result = tool?.get("content")?.jsonPrimitive?.content?.let { Json.parseToJsonElement(it).jsonObject }
            return when (tool?.get("tool_call_id")?.jsonPrimitive?.content) {
                "catalog" -> {
                    catalogRead.set(result?.get("current_tools")?.jsonArray?.any { it.jsonPrimitive.content == "mika_find_runs" } == true)
                    requestTool("attention", "mika_attention", "{}")
                }
                "attention" -> {
                    attentionRead.set(result?.containsKey("needs_you") == true)
                    val args = buildJsonObject { put("query", savedRunGoal); put("limit", 1) }
                    requestTool("search", "mika_find_runs", args.toString())
                }
                "search" -> {
                    val row = result?.get("runs")?.jsonArray?.singleOrNull()?.jsonObject
                    val url = row?.get("url")?.jsonPrimitive?.content
                    runFound.set(row?.get("run_id")?.jsonPrimitive?.content == savedRunId.get() && savedRunAnswer in row?.get("result").toString())
                    textReply("[$runLinkLabel]($url)")
                }
                else -> requestTool("catalog", "mika_capabilities", "{}")
            }
        }

        private fun requestTool(id: String, name: String, args: String, intro: String? = null) =
            stream("""{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(args)}}}]}""", "tool_calls", intro)

        private fun textReply(text: String) = stream(buildJsonObject { put("content", text) }.toString(), "stop")

        private fun stream(delta: String, reason: String, intro: String? = null): MockResponse {
            val textEvent = intro?.let { "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(it)}}}]}\n\n" }.orEmpty()
            return MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(textEvent + "data: {\"choices\":[{\"delta\":$delta,\"finish_reason\":\"$reason\"}]}\n\ndata: [DONE]\n\n")
        }
    }

    private companion object {
        const val TIMEOUT = 20_000L
        const val MODEL = "side-chat-fixture"
        const val TOOL = "start_side_chat"
    }
}

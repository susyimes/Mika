package com.wangzan101.mika.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ConversationStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import com.wangzan101.mika.settings.ui.models.edit

/** 验证真实侧栏入口、工具页、系统返回和聊天草稿。 */
class SidebarDestinationsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = listOf("onboarding" to "model_setup_done", "phone_setup" to "guide_seen", "app_language" to "language_prompted")
    private var saved = emptyList<Boolean?>()
    @get:Rule(order = 0) val setup = object : ExternalResource() {
        override fun before() {
            saved = preferences.map { (file, key) ->
                context.getSharedPreferences(file, Context.MODE_PRIVATE).let { if (it.contains(key)) it.getBoolean(key, false) else null }
            }
            preferences.forEach { (file, key) -> context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().putBoolean(key, true).commit() }
        }
        override fun after() {
            preferences.forEachIndexed { index, (file, key) ->
                context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().apply {
                    saved[index]?.let { putBoolean(key, it) } ?: remove(key)
                }.commit()
            }
        }
    }
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private fun openSettings() {
        if (compose.onAllNodes(hasTestTag("chat-menu")).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("chat-menu").performClick()
        }
        compose.onNodeWithTag("drawer-settings").performClick()
    }

    private fun openBrowserFromSettings() {
        openSettings()
        compose.onNodeWithTag("settings-browser").performScrollTo().performClick()
        assertBrowserDisplayed()
        compose.onNodeWithTag("permanent-navigation").assertIsDisplayed()
        val navigation = compose.onNodeWithTag("permanent-navigation").fetchSemanticsNode().boundsInRoot
        val detail = compose.onNodeWithTag("navigation-detail").fetchSemanticsNode().boundsInRoot
        assertTrue("detail must stay beside the sidebar", detail.left >= navigation.right && detail.width > 0)
    }

    private fun assertBrowserDisplayed() {
        val page = compose.onNode(hasTestTag("browser-search") or hasTestTag("browser-page"))
        compose.waitUntil(10_000) { page.isDisplayed() }
    }

    @Test fun sidebarKeepsMainChatAndSettingsKeepsManualTools() {
        if (compose.onAllNodes(hasTestTag("chat-menu")).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("chat-menu").performClick()
        }
        compose.onNodeWithTag("drawer-main-chat").assertIsDisplayed()
        listOf(
            "drawer-tasks" to hasTestTag("plans-segment-running"),
            "drawer-library" to hasTestTag("file-library-search"),
            "drawer-browser" to (hasTestTag("browser-search") or hasTestTag("browser-page")),
        ).forEach { (entryTag, pageTag) ->
            val entry = compose.onNodeWithTag(entryTag)
            entry.assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { compose.onNode(pageTag).isDisplayed() }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            compose.waitUntil(10_000) { entry.isDisplayed() }
            compose.onNode(pageTag).assertDoesNotExist()
        }
        listOf("drawer-teach", "drawer-calls").forEach { tag ->
            compose.onNodeWithTag(tag).assertDoesNotExist()
        }
        compose.onNodeWithTag("drawer-settings").performClick()
        listOf(R.string.drawer_plans, R.string.file_library_title, R.string.teach_title, R.string.drawer_calls).forEach { label ->
            compose.onNode(hasText(appString(label)) and !hasAnyAncestor(hasTestTag("drawer")))
                .performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("settings-browser").performScrollTo().performClick()
        assertBrowserDisplayed()
    }

    @Test fun createAppReturnsToMainAndPrefillsWithoutSending() {
        val app = context.applicationContext as MikaApp
        val previous = app.chat.ui.value.conversationId
        val main = ConversationStore.MAIN_ID
        val previousDraft = compose.runOnUiThread {
            app.chat.openMainConversation()
            app.chat.ui.value.input.also {
                app.chat.input("保留已有草稿")
                app.chat.newConversation()
            }
        }
        val existingTurns = app.conversations.turns(main)
        try {
            if (compose.onAllNodes(hasTestTag("chat-menu")).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("chat-menu").performClick()
            }
            compose.onNodeWithTag("drawer-create-app").performClick()
            val expected = "保留已有草稿\n\n" + appString(R.string.drawer_hub_create_app_draft)
            compose.waitUntil(5_000) { app.chat.ui.value.conversationId == main && app.chat.ui.value.input == expected }
            compose.onNodeWithTag("composer-field").assertTextEquals(expected).assertIsFocused()
            assertEquals(existingTurns, app.conversations.turns(main))
        } finally {
            compose.runOnUiThread {
                app.chat.openMainConversation()
                app.chat.input(previousDraft)
                previous?.let(app.chat::openConversation)
            }
        }
    }

    @Test fun sidebarPagesStayBesideNavigationAndBackRestoresChatDraft() {
        assumeTrue(context.resources.configuration.let { it.screenWidthDp >= 640 && it.screenHeightDp >= 480 })
        compose.runOnUiThread { (context.applicationContext as MikaApp).chat.newConversation() }
        compose.onNodeWithTag("composer-field").performTextReplacement("保留这段折叠屏草稿")
        openBrowserFromSettings()
        // 旋转到窄窗口后只显示功能页，回到宽窗口时恢复侧栏且仍停留在浏览器。
        compose.runOnUiThread { compose.activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("permanent-navigation")).fetchSemanticsNodes().isEmpty() }
        assertBrowserDisplayed()
        compose.runOnUiThread { compose.activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("permanent-navigation")).fetchSemanticsNodes().isNotEmpty() }
        assertBrowserDisplayed()
        // 首帧出现不代表新 Activity 已恢复；等系统返回回调恢复后再发送真实返回键。
        compose.waitUntil(10_000) { compose.activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED }
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("settings-browser").performScrollTo().assertIsDisplayed()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("composer-field").assertTextEquals("保留这段折叠屏草稿")
        compose.onNodeWithTag("permanent-navigation").assertIsDisplayed()
        // 在功能页点新对话也必须回到右侧聊天，而不是只改隐藏的 ViewModel。
        openBrowserFromSettings()
        compose.onNode(
            hasContentDescription(context.getString(R.string.chat_new_side_conversation)) and hasAnyAncestor(hasTestTag("drawer")),
        ).performClick()
        compose.onNodeWithTag("composer-field").assertIsDisplayed()
    }
}

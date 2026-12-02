package com.wangzan101.mika.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.ChineseUi
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.DeleteImpact
import com.wangzan101.mika.chat.ProjectStore
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.miniapp.MiniAppSummary
import com.wangzan101.mika.settings.Prerequisites
import com.wangzan101.mika.settings.RecommendedTaskStore
import com.wangzan101.mika.takeover.Takeover
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import com.wangzan101.mika.chat.ui.ChatScreen
import com.wangzan101.mika.chat.ui.ChatViewModel
import com.wangzan101.mika.chat.ui.ChatWithDrawer
import com.wangzan101.mika.chat.ui.TaskActions

/** 项目不占侧栏入口，成员旁聊仍可浏览、搜索并打开。 */
@RunWith(AndroidJUnit4::class)
class ProjectDrawerUiTest {
    @get:Rule(order = Int.MIN_VALUE) val chinese = ChineseUi()

    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = ConversationStore(File(context.cacheDir, "project-drawer-chat-" + UUID.randomUUID()))
    private val projects = ProjectStore(File(context.cacheDir, "project-drawer-proj-" + UUID.randomUUID()))
    private val recommendations = RecommendedTaskStore(File(context.cacheDir, "recommendations-" + UUID.randomUUID())).also {
        it.ensureLoaded { emptyList() }
    }

    private val actions = object : TaskActions {
        override fun start(goal: String, conversationId: String) {}
        override fun cancel() {}
        override fun resume() {}
        override fun takeOver() {}
        override fun handBack() {}
        override fun finishedMyself() {}
        override fun skip() {}
        override fun answer(text: String) {}
        override fun approve(key: Int) {}
        override fun decline(key: Int) {}
    }

    private fun vm() = ChatViewModel(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        MutableStateFlow(TaskState.Idle),
        MutableStateFlow(Takeover.Stage.None),
        actions,
        store,
        deletionImpact = { DeleteImpact(runningTask = false, schedules = 0) },
        removeConversation = { store.delete(it) },
        branchTitle = { "$it · 分支" },
        sandboxReady = MutableStateFlow(false),
        io = Dispatchers.Main.immediate,
        projectStore = projects,
    )

    private fun show(
        vm: ChatViewModel,
        drawerOpen: Boolean,
        showDestinations: Boolean = false,
        miniApps: Flow<List<MiniAppSummary>> = emptyFlow(),
    ) {
        compose.setContent {
            val open: (() -> Unit)? = if (showDestinations) ({}) else null
            ChatWithDrawer(
                vm, Prerequisites.Check(emptyList()), reduceMotion = true,
                conversations = { store.list(includeArchived = true) }, conversationChanges = store.changes, conversationTitle = store::title,
                onSettings = {}, reopen = drawerOpen, search = store.search,
                onOpenTasks = open, onOpenLibrary = open, onOpenBrowser = open, onCreateApp = open,
                miniApps = miniApps, onOpenMiniApp = { },
            ) { open ->
                ChatScreen(
                    vm, Prerequisites.Check(emptyList()), MutableStateFlow(null), MutableStateFlow(false),
                    reduceMotion = true, onOpenDrawer = open, openSettings = {}, recommendations = recommendations,
                )
            }
        }
        compose.waitForIdle()
    }

    @Test fun destinationOrderKeepsMainConversationImmediatelyBelowSearch() {
        store.append("side", Turn("现有旁聊", "好", "succeeded"))
        store.setTitle("side", "现有旁聊")
        val vm = vm()
        val miniApps = MutableStateFlow(emptyList<MiniAppSummary>())
        show(vm, drawerOpen = true, showDestinations = true, miniApps = miniApps)
        val helpText = appString(R.string.drawer_hub_create_app_help)
        val createHelp = compose.onNodeWithText(helpText)
        createHelp.assertIsDisplayed()

        miniApps.value = listOf(MiniAppSummary("counter", "计数器", null, emoji = "🧮"))
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("drawer-miniapp-counter")).fetchSemanticsNodes().isNotEmpty() }

        val expectedOrder = listOf(
            "drawer-search", "drawer-main-chat", "drawer-tasks",
            "drawer-library", "drawer-browser", "drawer-create-app", "drawer-miniapp-counter", "drawer-side-chats",
        )
        expectedOrder.zipWithNext().forEach { (above, below) ->
            val previous = compose.onNodeWithTag(above).fetchSemanticsNode().boundsInRoot
            val next = compose.onNodeWithTag(below).fetchSemanticsNode().boundsInRoot
            assertTrue("$above should appear above $below", previous.bottom <= next.top)
        }
        compose.onNodeWithTag("drawer-activity").assertDoesNotExist()
        compose.onNodeWithTag("drawer-ideas").assertDoesNotExist()
        compose.onNodeWithTag("drawer-miniapps").assertDoesNotExist()
        compose.onNodeWithText(appString(R.string.drawer_recent)).assertDoesNotExist()
        createHelp.assertDoesNotExist()
        compose.onNodeWithText("🧮").assertDoesNotExist()
        val createTitle = compose.onNodeWithText(appString(R.string.drawer_hub_create_app), useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val appTitle = compose.onNodeWithText("计数器", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(createTitle.left, appTitle.left, 0.5f)
        assertTrue(appTitle.height < createTitle.height)
        val createRow = compose.onNodeWithTag("drawer-create-app").fetchSemanticsNode().boundsInRoot
        val appRow = compose.onNodeWithTag("drawer-miniapp-counter").fetchSemanticsNode().boundsInRoot
        val sideChats = compose.onNodeWithTag("drawer-side-chats").fetchSemanticsNode().boundsInRoot
        assertTrue(appRow.height < createRow.height)
        assertTrue(sideChats.top > appRow.bottom)

        miniApps.value = emptyList()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(helpText)).fetchSemanticsNodes().isNotEmpty() }
        createHelp.assertIsDisplayed()
        compose.onNodeWithTag("drawer-miniapp-counter").assertDoesNotExist()
        compose.onNode(hasTestTag("conversation-row") and hasText("现有旁聊")).assertExists()
        compose.onNodeWithTag("drawer-main-chat").performClick()
        compose.waitUntil(5_000) { vm.ui.value.conversationId == ConversationStore.MAIN_ID }
    }

    @Test fun projectChatsStayVisibleAndSearchableWithoutProjectControls() {
        val existing = projects.create("客户端").getOrThrow()
        store.append("c1", Turn("架构讨论", "好", "succeeded"))
        store.setTitle("c1", "架构讨论")
        store.setProject("c1", existing.id)
        store.setPinned("c1", true)
        store.append("c2", Turn("成员聊天", "好", "succeeded"))
        store.setTitle("c2", "成员聊天")
        store.setProject("c2", existing.id)
        store.append("c3", Turn("独立对话", "好", "succeeded"))
        store.setTitle("c3", "独立对话")

        val vm = vm()
        show(vm, drawerOpen = true)

        compose.onNodeWithTag("drawer-new-project").assertDoesNotExist()
        compose.onNodeWithTag("project-header").assertDoesNotExist()
        compose.onNode(hasTestTag("conversation-row") and hasText("架构讨论")).assertExists()
        val member = hasTestTag("conversation-row") and hasText("成员聊天")
        compose.onNode(member).assertExists()
        compose.onNode(hasTestTag("conversation-row") and hasText("独立对话")).assertExists()

        compose.onNodeWithTag("drawer-search").performTextReplacement("成员聊天")
        compose.waitUntil(5_000) { compose.onAllNodes(member and hasText("客户端")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(member).performClick()
        compose.waitUntil(5_000) { vm.ui.value.conversationId == "c2" }
        assertEquals(existing.id, vm.ui.value.projectId)
        compose.onNode(hasText("客户端") and hasAnyAncestor(hasTestTag("chat-project-pill"))).assertIsDisplayed()
    }

    @Test fun archivedListShowsProjectNameForProjectChats() {
        val project = projects.create("科研项目").getOrThrow()
        store.append("c-arch", Turn("归档成员", "好", "succeeded"))
        store.setTitle("c-arch", "归档成员")
        store.setProject("c-arch", project.id)
        store.setArchived("c-arch", true)
        store.append("c-solo", Turn("归档独立", "好", "succeeded"))
        store.setTitle("c-solo", "归档独立")
        store.setArchived("c-solo", true)

        val vm = vm()
        show(vm, drawerOpen = true)

        compose.onNodeWithTag("drawer-archive").performClick()
        compose.waitForIdle()

        compose.onNode(hasTestTag("conversation-row") and hasText("归档成员") and hasText("科研项目")).assertExists()
        compose.onNode(hasTestTag("conversation-row") and hasText("归档独立")).assertExists()
    }
}

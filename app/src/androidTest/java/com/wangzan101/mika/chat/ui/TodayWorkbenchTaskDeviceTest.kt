package com.wangzan101.mika.chat.ui

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.ChineseUi
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.task.ScriptedModel
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.task.testTasks
import com.wangzan101.mika.ui.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TodayWorkbenchTaskDeviceTest {
    @get:Rule(order = Int.MIN_VALUE) val chinese = ChineseUi()
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun waitingTaskOpensItsQuestionAndFinishedTaskOpensItsRun() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as MikaApp
        val home = app.conversations.newConversation()
        val task = app.conversations.newConversation()
        val goal = "先在铁路12306查余票，再去携程看酒店，最后去小红书找攻略，先问我哪天出发。"
        val prompt = "这次计划哪天出发？"
        val option = "周五"
        val model = ScriptedModel()
        val environment = testTasks
        val primary = environment.modelFactory
        val light = environment.lightModelFactory
        val vision = environment.visionModelFactory
        val autoAnswer = environment.evalHooks.autoAnswer
        val learnSkills = environment.evalHooks.learnSkills
        val rememberMemory = environment.evalHooks.rememberMemory
        environment.modelFactory = { _, _ -> model }
        environment.lightModelFactory = { _, _ -> null }
        environment.visionModelFactory = { _, _ -> null }
        environment.evalHooks.autoAnswer = null
        environment.evalHooks.learnSkills = false
        environment.evalHooks.rememberMemory = false

        try {
            val launch = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_CONVERSATION, home)
            ActivityScenario.launch<MainActivity>(launch).use {
                val languageDismiss = context.getString(R.string.language_prompt_dismiss)
                if (compose.onAllNodesWithText(languageDismiss).fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithText(languageDismiss).performClick()
                }
                waitForTag("chat-more")
                compose.waitUntil(TIMEOUT) { app.chat.ui.value.conversationId == home }
                TaskService.start(context, goal, task)
                model.awaitCall()
                model.feed("wait", """{"seconds":0.3}""")
                model.awaitCall()
                model.feed("ask_user", """{"prompt":"$prompt","options":["$option","周六"]}""")
                compose.waitUntil(TIMEOUT) { app.taskState.run(task)?.state?.value is TaskState.WaitingInput }
                val run = requireNotNull(app.taskState.run(task))
                val runId = requireNotNull(run.runId.value)
                val pending = "today-workbench-pending-${run.key}"

                openWorkbench()
                waitForTag(pending)
                compose.onNodeWithTag(pending).performClick()
                compose.waitUntil(TIMEOUT) { app.chat.ui.value.conversationId == task }
                waitForText(prompt, substring = true)
                compose.onNodeWithText(option).assertIsDisplayed().performClick()
                model.awaitCall()
                repeat(2) { model.answer("出发日期是周五。") }
                val records = RunStore(context)
                compose.waitUntil(TIMEOUT) { records.summary(runId)?.outcome == "succeeded" }

                openWorkbench()
                val recent = "today-workbench-recent-$runId"
                waitForTag(recent)
                compose.onNodeWithTag(pending).assertDoesNotExist()
                compose.onNodeWithTag(recent).performClick()
                waitForText(context.getString(R.string.timeline_title))
                waitForText(goal)
            }
        } finally {
            app.taskState.run(task)?.let { running -> TaskService.cancel(context, running.key) }
            compose.waitUntil(TIMEOUT) { app.taskState.run(task) == null }
            environment.modelFactory = primary
            environment.lightModelFactory = light
            environment.visionModelFactory = vision
            environment.evalHooks.autoAnswer = autoAnswer
            environment.evalHooks.learnSkills = learnSkills
            environment.evalHooks.rememberMemory = rememberMemory
            app.conversations.delete(task)
            app.conversations.delete(home)
        }
    }

    private fun openWorkbench() {
        compose.onNodeWithTag("chat-more").performClick()
        waitForTag("today-workbench")
    }

    private fun waitForTag(tag: String) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitForText(text: String, substring: Boolean = false) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val TIMEOUT = 15_000L
    }
}

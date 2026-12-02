package com.wangzan101.mika.memory

import android.app.job.JobScheduler
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.agent.appToolPort
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.learn.skills.Eligibility
import com.wangzan101.mika.core.learn.skills.SkillStatus
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TaskModelSnapshot
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PeriodicLearningDeviceTest {
    @Test fun periodicReviewSchedulesAndClearsPendingWorkThroughTheAppAndAgentTools() = runBlocking {
        withReviewEnabled { app ->
            val runtime = app.periodicLearning
            val scheduler = checkNotNull(app.getSystemService(JobScheduler::class.java))
            fun pendingJob() = scheduler.getPendingJob(PeriodicLearningJob.JOB_ID)
            val settings = app.memory.settings()
            val conversation = app.conversations.newConversation()
            val missingRun = UUID.randomUUID().toString()
            val reader = app.appToolPort(conversation, allowWrites = false)
            val writer = app.appToolPort(conversation, allowWrites = true)
            val turnOff = buildJsonObject { put("enabled", false) }
            assertNull(pendingJob())
            runtime.offer(conversation, UUID.randomUUID().toString(), "test-route", completedAtMs = 1L)
            assertNull(pendingJob())

            runtime.offer(conversation, missingRun, "test-route")
            val job = checkNotNull(pendingJob())
            assertTrue(job.isPeriodic)
            assertTrue(job.isPersisted)
            assertEquals(30 * 60_000L, job.intervalMillis)
            assertEquals(PeriodicLearningJob::class.java.name, job.service.className)

            settings.update { it.copy(learnSkills = false) }
            runtime.reconcile()
            assertFalse(runtime.status().active)
            assertNull(pendingJob())

            settings.update { it.copy(learnSkills = true) }
            runtime.reconcile()
            assertTrue(runtime.status().active)
            assertNotNull(pendingJob())

            val draftsBefore = app.memory.skills().drafts()
            val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
            val dispatch = shell.executeShellCommand("cmd jobscheduler run -f ${app.packageName} ${PeriodicLearningJob.JOB_ID}")
            val dispatchOutput = ParcelFileDescriptor.AutoCloseInputStream(dispatch).bufferedReader().use { it.readText() }
            assertTrue(dispatchOutput, dispatchOutput.contains("Running job"))
            withTimeout(20_000L) { while (pendingJob() != null) delay(100L) }
            assertEquals(draftsBefore, app.memory.skills().drafts())
            val reviewed = reader.call("mika_learning_review", JsonObject(emptyMap()))
            assertEquals("no_new_evidence", reviewed.getValue("last_result").jsonPrimitive.content)
            assertNotNull(runtime.status().lastRunAtMs)

            runtime.offer(conversation, UUID.randomUUID().toString(), "test-route")
            assertNotNull(pendingJob())
            val denied = reader.call("mika_set_learning_review", turnOff)
            assertEquals("permission_denied", denied.getValue("error").jsonPrimitive.content)
            assertNotNull(pendingJob())

            val disabled = writer.call("mika_set_learning_review", turnOff)
            assertFalse(disabled.getValue("enabled").jsonPrimitive.boolean)
            assertNull(pendingJob())
            runtime.runOnce()
            runtime.offer(conversation, UUID.randomUUID().toString(), "test-route")
            assertTrue(runtime.setEnabled(true).active)
            assertNull(pendingJob())
            assertEquals(draftsBefore, app.memory.skills().drafts())
        }
    }

    @Test fun periodicReviewCreatesOnlyOnePendingDraftAndDoesNotSendEvidenceToAChangedModel() = runBlocking {
        withReviewEnabled { app ->
            val runtime = app.periodicLearning
            val skills = app.memory.skills()
            val suffix = UUID.randomUUID().toString().take(8).map { if (it.isDigit()) 'g' + (it - '0') else it }.joinToString("")
            val skillName = "periodic-review-$suffix"
            val model = RecordingDraftModel(skillName)
            val conversation = app.conversations.newConversation()
            val fixtureRoot = File(app.cacheDir, "periodic-review-${UUID.randomUUID()}")
            val source = RunStore(fixtureRoot, { null }, 2, System::currentTimeMillis, { null })
            val records = mutableMapOf<String, File>()
            try {
                fun recordRun(): String {
                    val runId = source.open(GOAL).use { run ->
                        val at = System.currentTimeMillis()
                        run.event(RunEvent.TaskStarted(at, GOAL, "periodic-test-model", origin = RunOrigin.Ui.name))
                        repeat(Eligibility.MIN_ACTIONS) { index ->
                            val step = index + 1
                            run.event(RunEvent.ToolResult(at + step, step, "phone_tap",
                                """{"ok":true,"currentApp":"com.android.settings"}""", true, null))
                        }
                        run.event(RunEvent.Verifier(at + 20, "pass", "{}"))
                        run.event(RunEvent.TaskEnded(at + 21, "succeeded", ANSWER))
                        run.event(RunEvent.OutcomeJudged(at + 22, "done"))
                        run.runId
                    }
                    val destination = File(app.filesDir, "runs/$runId")
                    assertFalse(destination.exists())
                    records[runId] = destination
                    assertTrue(source.copyTo(runId, destination))
                    app.conversations.append(conversation, Turn(GOAL, ANSWER, "succeeded", runId = runId,
                        result = "done", atMs = System.currentTimeMillis(), verified = true))
                    return runId
                }

                val changedRouteRun = recordRun()
                runtime.offer(conversation, changedRouteRun, "original-route")
                runtime.runOnce { TaskModelSnapshot(model, null, null, learningRoute = "changed-route") }
                assertEquals("model_changed", runtime.status().lastResult)
                assertTrue(model.requests.isEmpty())
                assertTrue(skills.pending().none { it.learnedFrom == changedRouteRun })

                val runId = recordRun()
                runtime.offer(conversation, runId, "original-route")
                runtime.runOnce { TaskModelSnapshot(model, null, null, learningRoute = "original-route") }
                assertEquals("draft_created", runtime.status().lastResult)
                val draft = skills.pending().single { it.learnedFrom == runId }
                assertEquals(skillName, draft.name)
                assertEquals(SkillStatus.pending, draft.status)
                assertNull(skills.get(skillName))
                assertTrue(model.requests.single().contains("phone_tap"))
                assertFalse(model.requests.single().contains(ANSWER))

                runtime.offer(conversation, runId, "original-route")
                runtime.runOnce { TaskModelSnapshot(model, null, null, learningRoute = "original-route") }
                assertEquals(1, model.requests.size)
                assertEquals(listOf(draft), skills.pending().filter { it.learnedFrom == runId })
            } finally {
                skills.drafts().filterValues { it.learnedFrom?.let(records::containsKey) == true }.keys.forEach(skills::reject)
                app.conversations.delete(conversation)
                records.values.forEach { it.deleteRecursively() }
                fixtureRoot.deleteRecursively()
            }
        }
    }

    private suspend fun withReviewEnabled(test: suspend (MikaApp) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        assumeFalse(FeatureFlags.get(app).quitRequested())
        assumeFalse(MikaPause.get(app).paused())
        val runtime = app.periodicLearning
        val settings = app.memory.settings()
        val originalSwitches = settings.switches.value
        val originalEnabled = runtime.enabled.value
        val prefs = app.getSharedPreferences("periodic_learning", Context.MODE_PRIVATE)
        val originalSavedEnabled = prefs.contains("enabled")
        val originalQueue = prefs.getString("queue", null)
        val originalResult = prefs.getString("last_result", null)
        val originalRunAt = prefs.getLong("last_run_at", 0L)
        val originalClearedAt = prefs.getLong("cleared_at", 0L)
        try {
            runtime.clearPending()
            settings.update { it.copy(learnSkills = true) }
            assertTrue(runtime.setEnabled(true).active)
            test(app)
        } finally {
            runtime.setEnabled(originalEnabled)
            settings.update { originalSwitches }
            val restore = prefs.edit().putString("queue", originalQueue).putString("last_result", originalResult)
            if (!originalSavedEnabled) restore.remove("enabled")
            if (originalRunAt == 0L) restore.remove("last_run_at") else restore.putLong("last_run_at", originalRunAt)
            if (originalClearedAt == 0L) restore.remove("cleared_at") else restore.putLong("cleared_at", originalClearedAt)
            check(restore.commit())
            runtime.reconcile()
        }
    }

    private class RecordingDraftModel(private val skill: String) : ChatModel {
        override val capabilities = Capabilities(toolCalls = false, vision = false, contextTokens = 8192, reasoning = false)
        val requests = mutableListOf<String>()

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            assertTrue(tools.isEmpty())
            requests += messages.single().parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
            val markdown = """
                ---
                name: $skill
                display: 检查系统设置
                description: 打开系统设置并找到要检查的页面
                apps: [com.android.settings]
                source: learned
                ---
                ## 入口
                打开系统设置。
                ## 步骤
                使用 `phone_tap` 按顺序打开目标页面。
                ## 容易出错的地方
                留意相似的菜单名字。
                ## 怎样算办成(核实证据)
                页面标题与目标一致。
                ## 什么时候停下交给用户
                遇到系统授权时请用户确认。
            """.trimIndent()
            return ModelReply(listOf(Part.Text(markdown)), StopReason.EndTurn, null)
        }
    }

    private companion object {
        const val GOAL = "打开系统设置的指定页面"
        const val ANSWER = "用户的私密答案"
    }
}

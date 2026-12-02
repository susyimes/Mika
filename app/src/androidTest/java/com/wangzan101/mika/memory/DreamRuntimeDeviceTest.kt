package com.wangzan101.mika.memory

import android.app.job.JobScheduler
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.house.CoreFiles
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.run.record.RunMetrics
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TaskModelSnapshot
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DreamRuntimeDeviceTest {
    @Test fun nightlyScheduleConsentAndEvidenceSurviveReload() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val pause = MikaPause.get(app)
        assumeFalse(pause.paused() || FeatureFlags.get(app).quitRequested())
        assumeFalse(app.taskState.busy.value || app.taskState.runs.value.isNotEmpty())
        assumeTrue(app.memory.settings().switches.value.useMemory)

        val prefsName = "dream-device-test-${UUID.randomUUID()}"
        val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val directory = File(app.cacheDir, prefsName)
        val coreFiles = CoreFiles(directory)
        val scheduler = checkNotNull(app.getSystemService(JobScheduler::class.java))
        val reference = Instant.parse("2026-12-02T08:00:00Z").toEpochMilli()
        var zone = ZoneId.of("Asia/Shanghai")
        var configuredRoute = "test-route"
        val model = DraftModel()
        val records = listOf(
            RunMetrics(runId = "local-a", goal = "personal A", startedAtMs = reference - 3_000L,
                totalMs = 1_000L, ended = true, outcome = "succeeded", judged = "done", steps = 2, actCalls = 1),
            RunMetrics(runId = "local-b", goal = "personal B", startedAtMs = reference - 2_000L,
                totalMs = 1_000L, ended = true, outcome = "failed", failKind = "environment", steps = 3, actCalls = 2),
        )
        fun runtime() = DreamRuntime(app,
            modelSnapshot = { TaskModelSnapshot(model, null, null, learningRoute = configuredRoute) },
            now = { reference }, zone = { zone }, readMetrics = { records }, coreFiles = { coreFiles },
            preferenceName = prefsName, jobId = TEST_JOB_ID,
        )
        fun queuedWorkId(): String = Json.parseToJsonElement(checkNotNull(prefs.getString("journal", null)))
            .jsonObject.getValue("work").jsonObject.getValue("id").jsonPrimitive.content

        var dream = runtime()
        try {
            assertEquals("disabled", dream.requestRun())
            val state = dream.setEnabled(true)
            assertTrue(state.enabled)
            assertTrue(state.active)
            val nightlyAt = Instant.parse("2026-12-02T15:00:00Z").toEpochMilli()
            assertEquals(nightlyAt, state.nextRunAtMs)
            val pending = checkNotNull(scheduler.getPendingJob(TEST_JOB_ID))
            assertTrue(pending.isPersisted)
            assertFalse(pending.isPeriodic)
            assertEquals(DreamJob::class.java.name, pending.service.className)
            assertEquals(nightlyAt, pending.extras.getLong("dream_at_ms"))

            zone = ZoneId.of("UTC")
            dream.refresh(force = true)
            assertEquals(Instant.parse("2026-12-02T23:00:00Z").toEpochMilli(), dream.state().nextRunAtMs)
            assertTrue(pause.set(true))
            dream.refresh()
            assertFalse(dream.state().active)
            assertEquals("paused", dream.requestRun())
            assertNull(scheduler.getPendingJob(TEST_JOB_ID))
            assertTrue(pause.set(false))
            dream.refresh()
            assertNotNull(scheduler.getPendingJob(TEST_JOB_ID))

            configuredRoute = "changed-route"
            assertEquals("model_changed", dream.requestRun())
            dream.refresh()
            assertFalse(dream.state().active)
            assertTrue(model.requests.isEmpty())
            assertNull(scheduler.getPendingJob(TEST_JOB_ID))
            assertTrue(dream.setEnabled(true).active)

            assertEquals("queued", dream.requestRun())
            assertEquals("already_queued", dream.requestRun())
            dream.runOnce(queuedWorkId())
            dream = runtime()
            val summary = dream.state()
            assertEquals("summarized", summary.lastResult)
            val report = summary.reports.single()
            assertEquals("pending", report.review)
            assertEquals(setOf("local-a", "local-b"), report.insight.evidenceIds.toSet())
            val input = model.requests.single()
            assertTrue(input.contains("R1"))
            assertFalse(input.contains("local-a") || input.contains("personal A"))
            val marker = "<!-- mika-dream:${report.id} -->"
            assertFalse(checkNotNull(coreFiles.read("EXP.md")).text.contains(marker))
            assertEquals("accepted", dream.review(report.id, true))
            assertEquals("already_reviewed", runtime().review(report.id, true))
            assertEquals(1, checkNotNull(coreFiles.read("EXP.md")).text.lineSequence().count { it == marker })

            assertEquals("queued", dream.requestRun())
            dream.runOnce(queuedWorkId())
            assertEquals("no_new_evidence", dream.state().lastResult)
            assertEquals(1, model.requests.size)
            assertEquals("accepted", dream.state().reports.single().review)
            assertFalse(dream.setEnabled(false).enabled)
            assertNull(scheduler.getPendingJob(TEST_JOB_ID))
        } finally {
            pause.set(false)
            DreamJob.cancel(app, TEST_JOB_ID)
            directory.deleteRecursively()
            app.deleteSharedPreferences(prefsName)
        }
    }

    private class DraftModel : ChatModel {
        override val name = "Dream test model"
        override val capabilities = Capabilities(toolCalls = false, vision = false, contextTokens = 8192, reasoning = false)
        val requests = mutableListOf<String>()

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            assertTrue(tools.isEmpty())
            requests += messages.single().parts.filterIsInstance<Part.Text>().joinToString { it.text }
            return ModelReply(
                listOf(Part.Text("""{"summary":"两次任务的完成情况不同。","hypothesis":null,"experience":"先确认任务的完成标准，再逐项核对结果。","evidenceIds":["R1","R2"]}""")),
                StopReason.EndTurn,
                null,
            )
        }
    }

    private companion object {
        const val TEST_JOB_ID = 0x44524542
    }
}

package com.wangzan101.mika.core.learn.skills

import com.wangzan101.mika.core.assembly.knownTools
import com.wangzan101.mika.core.general.NOTICES_READ
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.proactive.ObservedContext
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSummary
import com.wangzan101.mika.core.screen.observation.Place
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeriodicSkillReviewTest {
    private val tools = knownTools()
    private val catalog = GuideCatalog.loadBundled()
    private val summary = RunSummary("saved-run", "打开系统设置的指定页面", startedAtMs = 1, endedAtMs = 40,
        outcome = "succeeded", answerOrReason = "用户的私密答案", judged = "done")

    private val start = RunEvent.TaskStarted(1, summary.goal, "test-model")
    private val actions = (1..Eligibility.MIN_ACTIONS).map { step ->
        RunEvent.ToolResult(10L + step, step, "phone_tap", """{"ok":true,"currentApp":"com.android.settings"}""", true, null)
    }
    private val end = RunEvent.TaskEnded(40, "succeeded", "用户的私密答案")
    private val judge = RunEvent.OutcomeJudged(41, "done")
    private val events = listOf(start) + actions + listOf(end, judge)

    @Test fun selectsCompletedUserActionsAndOmitsAnswerAndObservedText() {
        val observed = RunEvent.Observed(3, 1, "页面原文", place = Place.app("com.android.settings"), title = "私人标题")
        val result = requireNotNull(PeriodicSkillReview.draftInput(summary, listOf(start, observed) + events.drop(1), tools, catalog))
        assertEquals(summary.id, result.runId)
        assertEquals(summary.goal, result.goal)
        assertTrue(result.answer.isEmpty())
        assertTrue(result.sources.isEmpty())
        assertEquals("", result.events.filterIsInstance<RunEvent.Observed>().single().text)
        assertNull(result.events.filterIsInstance<RunEvent.Observed>().single().title)
        assertEquals(Eligibility.MIN_ACTIONS, ActionDigest.of(result.events, tools).size)
        assertEquals("", result.events.filterIsInstance<RunEvent.TaskEnded>().single().answerOrReason)
    }

    @Test fun summaryRejectsPreviouslyDraftedFailedUnverifiedAndNonUserRuns() {
        assertTrue(PeriodicSkillReview.isCandidate(summary))
        assertFalse(PeriodicSkillReview.isCandidate(summary, setOf(summary.id)))
        val rejected = listOf(
            summary.copy(endedAtMs = null), summary.copy(outcome = "failed"), summary.copy(verdict = "fail"),
            summary.copy(judged = "partial"), summary.copy(origin = "trigger"), summary.copy(origin = "child"),
            summary.copy(goal = "[[screen:example]]"), summary.copy(goal = "密码 123456"),
        )
        rejected.forEach { assertFalse(PeriodicSkillReview.isCandidate(it)) }
    }

    @Test fun fullCheckRequiresRecordedSuccessAndIndependentOutcome() {
        fun input(events: List<RunEvent>) = PeriodicSkillReview.draftInput(summary, events, tools, catalog)
        assertNull(input(actions + listOf(end, judge)))
        assertNull(input(events.dropLast(1)))
        assertNull(input(events.dropLast(2) + listOf(end.copy(outcome = "failed"), judge)))
        assertNull(input(listOf(start.copy(origin = "channel")) + events.drop(1)))
        assertNull(input(events + judge.copy(outcome = "unknown")))
        assertNull(input(events + RunEvent.Unconfirmed(32, 5, listOf("source missing"))))
        assertNull(input(events + RunEvent.Verifier(30, "cannot_verify", "{}")))
        assertNotNull(input(events + listOf(RunEvent.Verifier(30, "fail", "{}"), RunEvent.Verifier(31, "pass", "{}"))))
    }

    @Test fun fullCheckSkipsReplayNoticesExistingSkillsAndIneligibleActions() {
        fun input(extra: RunEvent) = PeriodicSkillReview.draftInput(summary, listOf(start, extra) + events.drop(1), tools, catalog)
        assertNull(input(RunEvent.Replay(2, "route", 1, 1, true, "matched")))
        assertNull(input(RunEvent.State(2, ObservedContext.RUN_STATE, "1")))
        assertNull(input(RunEvent.Activity(2, 1, "read", NOTICES_READ)))
        assertNull(input(RunEvent.ToolResult(2, 1, NOTICES_READ, "{}", null, null)))
        assertNull(input(RunEvent.SkillUsed(2, "already-learned", "viewed")))
        assertNull(PeriodicSkillReview.draftInput(summary, events, tools, catalog, noticeTurnInContext = true))
        assertNull(PeriodicSkillReview.draftInput(summary, events - actions.first(), tools, catalog))
        assertNotNull(PeriodicSkillReview.draftInput(summary, events + RunEvent.SkillUsed(42, "only-read", "viewed"), tools, catalog))
    }
}

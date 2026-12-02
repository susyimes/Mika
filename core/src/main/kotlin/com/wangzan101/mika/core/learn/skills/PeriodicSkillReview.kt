package com.wangzan101.mika.core.learn.skills

import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.general.NOTICES_READ
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.proactive.NoticeRuns
import com.wangzan101.mika.core.proactive.ObservedContext
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSummary
import com.wangzan101.mika.core.safety.verify.Verdict
import com.wangzan101.mika.core.screen.user.UserScreenMessage
import com.wangzan101.mika.core.tool.ToolIndex
import com.wangzan101.mika.core.tool.Verb

/** Selects recorded user runs that can still produce a skill draft after the original run ends. */
object PeriodicSkillReview {
    fun isCandidate(summary: RunSummary, alreadyDraftedRunIds: Set<String> = emptySet()): Boolean =
        summary.id !in alreadyDraftedRunIds && summary.endedAtMs != null &&
            summary.outcome == "succeeded" && summary.judged == RunOutcome.Done.wire &&
            uiOrigin(summary.origin) && acceptedVerdict(summary.verdict) &&
            summary.goal.isNotBlank() && !UserScreenMessage.has(summary.goal) && SensitiveFilter.hit(summary.goal) == null

    fun draftInput(
        summary: RunSummary,
        events: List<RunEvent>,
        tools: ToolIndex,
        catalog: GuideCatalog,
        alreadyDraftedRunIds: Set<String> = emptySet(),
        noticeTurnInContext: Boolean = false,
    ): DraftInput? {
        if (!isCandidate(summary, alreadyDraftedRunIds) || NoticeRuns.readNotices(events, noticeTurnInContext)) return null
        val start = events.filterIsInstance<RunEvent.TaskStarted>().lastOrNull() ?: return null
        val end = events.filterIsInstance<RunEvent.TaskEnded>().lastOrNull() ?: return null
        if (!uiOrigin(start.origin) || RunOutcome.recorded(events) != RunOutcome.Done ||
            !acceptedVerdict(events.filterIsInstance<RunEvent.Verifier>().lastOrNull()?.verdict)) return null
        if (events.any { event ->
                when (event) {
                    is RunEvent.Unconfirmed -> event.items.isNotEmpty()
                    is RunEvent.Replay -> event.matched
                    is RunEvent.State -> event.name == ObservedContext.RUN_STATE
                    is RunEvent.ToolResult -> event.tool == NOTICES_READ
                    else -> false
                }
            }) return null

        val followed = SkillFollow.followed(events, events.filterIsInstance<RunEvent.SkillUsed>(), tools, catalog::skillPlaces)
        if (Eligibility.check(events, followed.firstOrNull(), tools, done = true) != null) return null

        // The drafter needs action evidence. Leave the answer, sources and observed page text out of its request.
        val steps = events.mapNotNull { event ->
            when (event) {
                is RunEvent.ModelReply -> event.takeIf { it.acted && tools.verb(it.tool) in ACTION_VERBS }?.copy(text = "")
                is RunEvent.Observed -> event.copy(text = "", title = null, inputs = null, focused = null)
                is RunEvent.ToolResult -> event.takeIf { tools.verb(it.tool) in DIGEST_VERBS }
                else -> null
            }
        }
        if (SensitiveFilter.hit(ActionDigest.render(ActionDigest.of(steps, tools))) != null) return null
        return DraftInput(summary.id, summary.goal, "", emptyList(), steps + end.copy(answerOrReason = ""), tools.names, tools)
    }

    private fun uiOrigin(origin: String?) = origin == null || RunOrigin.Ui.name.equals(origin, ignoreCase = true)
    private fun acceptedVerdict(verdict: String?) = verdict == null || verdict == Verdict.Pass.wire
    private val DIGEST_VERBS = ACTION_VERBS + setOf(Verb.Observe, Verb.ListElements)
}

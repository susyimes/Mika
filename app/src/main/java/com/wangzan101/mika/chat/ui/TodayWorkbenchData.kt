package com.wangzan101.mika.chat.ui

import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.proactive.NoticeHint
import com.wangzan101.mika.core.run.record.RunSummary
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.core.trigger.upcoming
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.i18n.uiLocale
import com.wangzan101.mika.proactive.NoticeHintList
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.takeover.Takeover
import com.wangzan101.mika.task.ConfirmationNotifier
import com.wangzan101.mika.task.TaskGate
import com.wangzan101.mika.task.TriggerRuntime
import com.wangzan101.mika.task.ui.PlanTimeFormat
import com.wangzan101.mika.task.ui.systemUses24Hour
import java.text.DateFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive

internal data class TodayWorkbenchUi(
    val pending: List<TodayWorkbenchRow> = emptyList(),
    val discoveries: List<TodayWorkbenchDiscovery> = emptyList(),
    val plans: List<TodayWorkbenchRow> = emptyList(),
    val recent: List<TodayWorkbenchRow> = emptyList(),
)

internal data class TodayWorkbenchDiscovery(
    val hint: NoticeHint,
    val title: String,
    val source: String,
    val time: String,
    val reason: String,
)

internal data class TodayWorkbenchRow(
    val id: String,
    val title: String,
    val subtitle: String,
    val tone: TodayWorkbenchTone,
    val target: TodayWorkbenchTarget,
    val status: String,
    val atMs: Long? = null,
)

internal enum class TodayWorkbenchTone { Normal, Warn, Good }

internal sealed interface TodayWorkbenchTarget {
    data class Task(val conversationId: String, val runId: String? = null) : TodayWorkbenchTarget
    data class Discovery(val hint: NoticeHint) : TodayWorkbenchTarget
    data class Run(val runId: String) : TodayWorkbenchTarget
    data class Plan(val triggerId: String) : TodayWorkbenchTarget
}

/** 侧栏打开时才订阅。任务等待态实时更新，计划及运行记录在 IO 上统一读。 */
@Composable
internal fun rememberTodayWorkbench(app: MikaApp): TodayWorkbenchUi {
    val use24Hour = systemUses24Hour()
    val locale = uiLocale()
    return remember(app, locale, use24Hour) { todayWorkbench(app, use24Hour, locale) }
        .collectAsStateWithLifecycle(TodayWorkbenchUi()).value
}

/** Agent 读工作台时与界面使用同一份状态和筛选规则。 */
internal suspend fun readTodayWorkbench(app: MikaApp): TodayWorkbenchUi =
    todayWorkbench(app, android.text.format.DateFormat.is24HourFormat(app), uiLocale()).first()

private fun todayWorkbench(app: MikaApp, use24Hour: Boolean, locale: Locale): Flow<TodayWorkbenchUi> {
    val records = RunStore(app)
    val stored = merge(
        app.conversations.changes.map { Unit },
        app.taskState.endedRunIds.map { Unit },
        refreshClock(),
    ).conflate().map {
        val now = Instant.now()
        TodayWorkbenchUi(
            plans = todayPlans(TriggerRuntime.list(app), now, ZoneId.systemDefault(), use24Hour, locale),
            recent = importantResults(app, records.list(), now),
        )
    }.distinctUntilChanged()
    val discoveries = NoticeHintList.unseenHints(app).map { hints ->
        val now = System.currentTimeMillis()
        val labels = mutableMapOf<String, String>()
        hints.asSequence().filter { it.reason.isNotBlank() }.take(ADVISORY_LIMIT).map { hint ->
            val source = labels.getOrPut(hint.packageName) { ConfirmationNotifier.appLabel(app, hint.packageName) }
            TodayWorkbenchDiscovery(
                hint = hint,
                title = hint.title.ifBlank { hint.text.ifBlank { source } },
                source = source,
                time = DateUtils.formatSameDayTime(hint.postedAtMs, now, DateFormat.SHORT, DateFormat.SHORT).toString(),
                reason = hint.reason,
            )
        }.toList()
    }
    return combine(pendingTasks(app), discoveries, stored) { pending, findings, snapshot ->
        snapshot.copy(pending = pending, discoveries = findings)
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun pendingTasks(app: MikaApp): Flow<List<TodayWorkbenchRow>> = app.taskState.runs.flatMapLatest { runs ->
    if (runs.isEmpty()) return@flatMapLatest flowOf(emptyList())
    val rows = runs.map { run ->
        combine(
            run.state.map(::pendingStatus).distinctUntilChanged(), run.takeoverStage, run.runId,
        ) { status, takeover, runId ->
            status?.let {
                val handedOver = it == PendingStatus.Takeover && takeover == Takeover.Stage.HandedOver
                it.ordinal to TodayWorkbenchRow(
                    run.key, run.goal, tr(if (handedOver) R.string.capsule_handed_over else it.label),
                    if (it == PendingStatus.Confirmation) TodayWorkbenchTone.Warn else TodayWorkbenchTone.Normal,
                    TodayWorkbenchTarget.Task(run.conversationId, runId), it.key,
                )
            }
        }
    }
    combine(rows) { rowsByRun -> rowsByRun.filterNotNull().sortedBy { it.first }.map { it.second } }
}.distinctUntilChanged()

private enum class PendingStatus(val key: String, @StringRes val label: Int) {
    Confirmation("waiting_confirmation", R.string.chat_wait_approval),
    Input("waiting_input", R.string.chat_wait_answer),
    Takeover("waiting_takeover", R.string.takeover_title),
    Unlock("waiting_unlock", R.string.chat_wait_unlock),
    User("waiting_user", R.string.chat_waiting_for_you),
    Resume("paused", R.string.chat_paused),
}

private fun pendingStatus(state: TaskState): PendingStatus? = when (state) {
    is TaskState.WaitingConfirmation -> PendingStatus.Confirmation
    is TaskState.WaitingInput -> PendingStatus.Input
    is TaskState.WaitingTakeover -> PendingStatus.Takeover
    is TaskState.Held -> when {
        state.reason.code == TaskGate.LOCKED.code -> PendingStatus.Unlock
        state.reason.needsYou -> PendingStatus.User
        state.reason.resumable -> PendingStatus.Resume
        else -> null
    }
    else -> null
}

private fun todayPlans(
    plans: List<TriggerDefinition>, now: Instant, zone: ZoneId, use24Hour: Boolean, locale: Locale,
): List<TodayWorkbenchRow> {
    val today = now.atZone(zone).toLocalDate()
    val nowMs = now.toEpochMilli()
    val horizon = now.plus(Duration.ofHours(2)).toEpochMilli()
    return plans.asSequence().filter { it.enabled }.mapNotNull { plan ->
        val nextAt = runCatching { upcoming(plan, nowMs, 1).firstOrNull() }.getOrNull()
            ?: return@mapNotNull null
        val localTime = Instant.ofEpochMilli(nextAt).atZone(zone)
        (plan to localTime).takeIf { nextAt <= horizon && localTime.toLocalDate() == today }
    }.sortedBy { (_, time) -> time }.map { (plan, time) ->
        val at = time.toInstant().toEpochMilli()
        TodayWorkbenchRow(
            plan.id, plan.reminderText ?: plan.goal, PlanTimeFormat.formatTime(time.toLocalTime(), use24Hour, locale),
            TodayWorkbenchTone.Normal, TodayWorkbenchTarget.Plan(plan.id), if (at <= nowMs) "due" else "due_soon", at,
        )
    }.toList()
}

private fun importantResults(app: MikaApp, runs: List<RunSummary>, now: Instant): List<TodayWorkbenchRow> {
    val cutoff = now.minus(Duration.ofHours(24)).toEpochMilli()
    val exportedRunIds by lazy(LazyThreadSafetyMode.NONE) {
        app.conversations.allRecords().conversations.asSequence().flatMap { (_, records) -> records.asSequence() }
            .filter { (_, files) -> files.isNotEmpty() }.mapNotNull { (turn, _) -> turn.runId }.toSet()
    }
    return runs.asSequence()
        .filter { run -> run.endedAtMs?.let { it >= cutoff } == true && run.goal.isNotBlank() }
        .sortedByDescending { it.endedAtMs }
        .filter { run ->
            when (run.outcome) {
                "failed", "error" -> true
                "succeeded", "unverified" -> run.verdict == "pass" || run.judged == "partial" || run.judged == "not_possible" ||
                    (run.origin == null && !run.answerOrReason.isNullOrBlank()) || run.id in exportedRunIds
                else -> false
            }
        }
        .take(ADVISORY_LIMIT)
        .map(::recentResult)
        .toList()
}

@StringRes
internal fun workbenchOutcome(summary: RunSummary): Int = when (summary.outcome) {
    "succeeded", "unverified" -> when {
        summary.judged == "partial" -> R.string.outcome_partial
        summary.judged == "not_possible" -> R.string.outcome_not_possible
        summary.outcome == "unverified" -> R.string.outcome_unverified
        summary.verdict == "pass" -> R.string.verify_passed
        else -> R.string.outcome_succeeded
    }
    "cancelled" -> R.string.steer_cancelled
    "failed" -> R.string.outcome_failed
    "error" -> R.string.result_error
    null -> R.string.outcome_unfinished
    else -> R.string.plans_result_pending
}

private fun recentResult(summary: RunSummary): TodayWorkbenchRow {
    val label = workbenchOutcome(summary)
    val tone = when (label) {
        R.string.verify_passed -> TodayWorkbenchTone.Good
        R.string.outcome_partial, R.string.outcome_not_possible, R.string.outcome_unverified,
        R.string.outcome_failed, R.string.result_error -> TodayWorkbenchTone.Warn
        else -> TodayWorkbenchTone.Normal
    }
    val status = when (label) {
        R.string.verify_passed -> "verified"
        R.string.outcome_partial -> "partial"
        R.string.outcome_not_possible -> "not_possible"
        else -> requireNotNull(summary.outcome)
    }
    return TodayWorkbenchRow(summary.id, summary.goal, tr(label), tone, TodayWorkbenchTarget.Run(summary.id), status, summary.endedAtMs)
}

/** 闹钟、提醒和手动改时间不一定改动聊天；可见期间重新读落盘，跨天时也不用重开侧栏。 */
private fun refreshClock(): Flow<Unit> = flow {
    while (currentCoroutineContext().isActive) {
        delay(30_000)
        emit(Unit)
    }
}

private const val ADVISORY_LIMIT = 3

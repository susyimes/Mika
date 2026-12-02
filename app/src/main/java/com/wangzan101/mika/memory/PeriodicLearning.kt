package com.wangzan101.mika.memory

import android.content.Context
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.assembly.knownTools
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.learn.skills.DraftResult
import com.wangzan101.mika.core.learn.skills.PeriodicSkillReview
import com.wangzan101.mika.core.learn.skills.SkillDrafter
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.skills.PersonalSkillFiles
import com.wangzan101.mika.task.TaskModelSnapshot
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class PeriodicLearningStatus(
    val enabled: Boolean,
    val active: Boolean,
    val intervalMinutes: Int,
    val lastRunAtMs: Long?,
    val lastResult: String?,
)

/** Reviews finished runs that did not already produce a skill draft. The queue contains references only. */
internal class PeriodicLearning(private val app: MikaApp) {
    private val prefs = app.getSharedPreferences("periodic_learning", Context.MODE_PRIVATE)
    private val flags = FeatureFlags.get(app)
    private val pause = MikaPause.get(app)
    private val lock = Any()
    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val _draftVersion = MutableStateFlow(0)
    val draftVersion: StateFlow<Int> = _draftVersion.asStateFlow()

    private val learningAllowed get() = app.memory.settings().switches.value.learnSkills

    fun status(): PeriodicLearningStatus {
        val active = learningAllowed && !flags.quitRequested() && !pause.paused()
        return synchronized(lock) {
            PeriodicLearningStatus(enabled.value, enabled.value && active, INTERVAL_MINUTES,
                prefs.getLong("last_run_at", 0).takeIf { it > 0 }, prefs.getString("last_result", null))
        }
    }

    fun setEnabled(enabled: Boolean): PeriodicLearningStatus {
        synchronized(lock) {
            if (_enabled.value != enabled) {
                val edit = prefs.edit().putBoolean("enabled", enabled)
                if (!enabled) edit.remove("queue").putLong("cleared_at", System.currentTimeMillis())
                check(edit.commit()) { "Could not save periodic learning settings" }
                _enabled.value = enabled
            }
        }
        reconcile()
        return status()
    }

    fun observeSettings(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            combine(app.memory.settings().switches, flags.quitChanges(), pause.state) { _, _, _ -> Unit }
                .collect { reconcile() }
        }
    }

    fun offer(conversationId: String, runId: String, route: String, completedAtMs: Long = System.currentTimeMillis()) {
        if (!learningAllowed) return
        synchronized(lock) {
            if (!enabled.value || completedAtMs < prefs.getLong("cleared_at", 0L)) return
            val items = queued()
            if (items.any { it.runId == runId }) return
            save((items + Review(conversationId, runId, route)).takeLast(MAX_QUEUE))
        }
        reconcile()
    }

    fun clearPending() {
        synchronized(lock) {
            check(prefs.edit().remove("queue").putLong("cleared_at", System.currentTimeMillis()).commit()) {
                "Could not clear periodic learning queue"
            }
        }
        PeriodicLearningJob.reconcile(app, false)
    }

    fun reconcile() {
        val active = learningAllowed && !flags.quitRequested() && !pause.paused()
        synchronized(lock) {
            runCatching {
                PeriodicLearningJob.reconcile(app, active && enabled.value && queued().isNotEmpty())
            }.onFailure { Log.w(TAG, "Unable to reconcile periodic learning", it) }
        }
    }

    // Called by the unique persisted Android job. One draft attempt per tick.
    suspend fun runOnce(resolveModel: (String) -> TaskModelSnapshot = ::resolveModel) {
        if (!canRun() || synchronized(lock) { queued().isEmpty() }) return
        val records = RunStore(app)
        val skills = app.memory.skills()
        val existing = (skills.list() + skills.pending()).mapNotNull { it.learnedFrom }.toSet()
        val catalog = GuideCatalog.withPersonal(GuideCatalog.loadBundled(), skills)
        val tools = knownTools()
        repeat(MAX_QUEUE) {
            if (!canRun()) return
            val item = synchronized(lock) { queued().firstOrNull() } ?: return
            val summary = if (app.conversations.exists(item.conversationId)) records.summary(item.runId) else null
            val input = summary?.takeIf { PeriodicSkillReview.isCandidate(it, existing) }?.let {
                PeriodicSkillReview.draftInput(it, records.events(item.runId), tools, catalog, existing)
            }
            if (input == null) {
                finish(item, "no_new_evidence")
                return@repeat
            }
            if (!canRun() || !stillQueued(item)) return
            val model = resolveModel(item.conversationId)
            if (model.learningRoute != item.route || model.main == null) {
                finish(item, "model_changed")
                return@repeat
            }
            if (!canRun() || !stillQueued(item)) return
            val draft = withTimeoutOrNull(REVIEW_TIMEOUT_MS) { SkillDrafter(model.main).draft(input, skills, catalog) }
            if (!canRun() || !app.conversations.exists(item.conversationId)) return
            when (draft) {
                is DraftResult.Draft -> finishDraft(item, draft, skills)
                is DraftResult.Dropped -> finish(item, if (draft.reason == "model_error") "model_error" else "no_draft",
                    retry = draft.reason == "model_error")
                null -> finish(item, "timed_out", retry = true)
            }
            return
        }
    }

    private fun resolveModel(conversationId: String): TaskModelSnapshot =
        app.tasks.modelSnapshot(app, ModelSession.of(conversationId),
            app.conversations.runMainChoice(conversationId), app.conversations.runReasoningEffort(conversationId))

    private fun stillQueued(item: Review) = synchronized(lock) { enabled.value && item in queued() }

    private fun canRun(): Boolean = enabled.value && learningAllowed && !flags.quitRequested() &&
        !pause.paused() && !app.taskState.busy.value && app.taskState.runs.value.isEmpty() &&
        app.runningCalls?.let { it.work != null || it.lockedDial != null } != true

    private fun finishDraft(item: Review, draft: DraftResult.Draft, skills: PersonalSkillFiles) {
        val switches = app.memory.settings().switches
        synchronized(lock) {
            if (!enabled.value || !switches.value.learnSkills || pause.paused() || flags.quitRequested() || item !in queued()) return
            val pending = skills.pending()
            val alreadyDrafted = (pending + skills.list()).any { it.learnedFrom == item.runId }
            val pendingForSkill = pending.any { it.name == draft.skill.name || it.replacesDraftOf == draft.skill.name }
            if (alreadyDrafted || pendingForSkill || draft.replacesPending != null) {
                finish(item, "already_drafted")
                return
            }
            val id = UUID.nameUUIDFromBytes("mika:periodic-skill:${item.runId}".toByteArray()).toString()
            skills.putPending(id, draft.skill)
            _draftVersion.update { it + 1 }
            finish(item, "draft_created")
        }
    }

    private fun finish(item: Review, result: String, retry: Boolean = false) {
        synchronized(lock) {
            if (!enabled.value) return
            val items = queued()
            if (item !in items) return
            val next = items - item
            val remaining = if (retry && item.attempts + 1 < MAX_ATTEMPTS) next + item.copy(attempts = item.attempts + 1) else next
            save(remaining, result)
        }
    }

    private fun queued(): List<Review> = prefs.getString("queue", null)?.let { Json.decodeFromString<List<Review>>(it) }.orEmpty()

    private fun save(items: List<Review>, result: String? = null) {
        val edit = prefs.edit()
        if (items.isEmpty()) edit.remove("queue") else edit.putString("queue", Json.encodeToString(items))
        if (result != null) edit.putLong("last_run_at", System.currentTimeMillis()).putString("last_result", result)
        check(edit.commit()) { "Could not save periodic learning queue" }
    }

    @Serializable private data class Review(val conversationId: String, val runId: String, val route: String, val attempts: Int = 0)

    companion object {
        const val INTERVAL_MINUTES = 30
        private const val MAX_QUEUE = 12
        private const val MAX_ATTEMPTS = 3
        private const val REVIEW_TIMEOUT_MS = 90_000L
        private const val TAG = "MikaPeriodicLearning"
    }
}

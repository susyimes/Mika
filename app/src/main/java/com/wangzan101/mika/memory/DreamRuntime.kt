package com.wangzan101.mika.memory

import android.content.Context
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.house.CoreFiles
import com.wangzan101.mika.core.learn.dream.DreamInsight
import com.wangzan101.mika.core.learn.dream.DreamResponseRejected
import com.wangzan101.mika.core.learn.dream.DreamSignal
import com.wangzan101.mika.core.learn.dream.DreamSynthesis
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.run.record.RunMetrics
import com.wangzan101.mika.core.run.record.RunMetricsStore
import com.wangzan101.mika.i18n.AppLanguage
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TaskModelSnapshot
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class DreamReport(
    val id: String,
    val createdAtMs: Long,
    val insight: DreamInsight,
    val review: String,
)

internal data class DreamState(
    val enabled: Boolean = false,
    val active: Boolean = false,
    val nextRunAtMs: Long? = null,
    val lastResult: String? = null,
    val reports: List<DreamReport> = emptyList(),
)

/** Quiet nightly reflection. A local journal holds authorization, work and results in one transaction. */
internal class DreamRuntime(
    private val app: MikaApp,
    private val modelSnapshot: () -> TaskModelSnapshot = { app.tasks.modelSnapshot(app, ModelSession.fresh()) },
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val readMetrics: () -> List<RunMetrics> = { RunStore(app).metrics.all() },
    private val coreFiles: () -> CoreFiles = { app.coreFiles },
    private val preferenceName: String = "dream",
    private val jobId: Int = DreamJob.JOB_ID,
) {
    private val flags = FeatureFlags.get(app)
    private val pause = MikaPause.get(app)
    private val memorySwitches by lazy { app.memory.settings().switches }
    private val prefs by lazy { app.getSharedPreferences(preferenceName, Context.MODE_PRIVATE) }
    private val lock = Any()
    private val runLock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val _stateChanges = MutableStateFlow(DreamState())
    val stateChanges: StateFlow<DreamState> = _stateChanges.asStateFlow()
    private val refreshRequests = MutableStateFlow(0)
    @Volatile
    private var loaded: Journal? = null
    private var running: String? = null
    private var scheduleAvailable = true

    /** The state is computed on demand as well as published in response to app settings changes. */
    fun state(): DreamState {
        val model = snapshotIfEnabled()
        val canOperate = canOperate()
        return synchronized(lock) { publish(journal(), model, canOperate) }
    }

    fun setEnabled(enabled: Boolean): DreamState {
        val model = if (enabled) resolveModel() else null
        val canOperate = canOperate()
        return synchronized(lock) {
            val old = journal()
            val route = model?.learningRoute.takeIf { model?.main != null }
            val next = when {
                !enabled -> old.copy(route = null, work = null, version = newId(), lastResult = null)
                route == null -> old.copy(lastResult = "model_unavailable")
                old.route != route -> old.copy(route = route, work = nightWork(), version = newId(), lastResult = null)
                else -> old
            }
            save(next)
            reconcile(next, model, canOperate)
        }
    }

    /** Queues a manual run durably, using the same inputs and authorization as the nightly job. */
    fun requestRun(): String {
        val model = snapshotIfEnabled()
        val canOperate = canOperate()
        return synchronized(lock) {
            val old = journal()
            if (old.route == null) return "disabled"
            if (!canOperate) return "paused"
            modelIssue(old, model)?.let { return it }
            if (old.work?.manual == true || running != null) {
                return if (reconcile(old, model, canOperate).active) "already_queued" else "schedule_unavailable"
            }
            val next = old.copy(work = Work(newId(), manual = true, retryAtMs = now()), lastResult = "queued")
            save(next)
            if (reconcile(next, model, canOperate).active) "queued" else "schedule_unavailable"
        }
    }

    /** Approval is the only path from a dream report to actual experience in EXP.md. */
    fun review(id: String, approve: Boolean): String =
        synchronized(lock) {
            val old = journal()
            val report = old.reports.firstOrNull { it.id == id } ?: return "not_found"
            report.insight.experience ?: return "no_experience"
            if (report.review != "pending") return "already_reviewed"
            if (old.accepting != null && (!approve || old.accepting != id)) return "save_failed"
            if (approve) {
                val intent = old.copy(accepting = id)
                save(intent)
                if (!finishAcceptance(intent)) return "save_failed"
            } else {
                save(old.updatedReport(id, "dismissed"))
            }
            _stateChanges.update { it.copy(reports = journal().reports) }
            if (approve) "accepted" else "dismissed"
        }

    /** Clears dream reports and prevents a delayed request from importing pre-clear records. */
    fun clear() = synchronized(lock) {
        val old = journal()
        val next = old.copy(
            reports = emptyList(), consumed = emptyList(), ignoreThroughMs = now(), lastResult = null,
            version = newId(), accepting = null, work = old.route?.let { nightWork() },
        )
        save(next)
        _stateChanges.update { it.copy(reports = emptyList(), lastResult = null, nextRunAtMs = null) }
        runCatching { DreamJob.cancel(app, jobId) }
        // A clear can run under the memory runtime's lock. Reconcile asynchronously.
        refreshRequests.update { it + 1 }
    }

    fun observeSettings(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val providers = app.providers
            val modelSettings = combine(providers.roles, providers.groups, providers.providers, providers.configs) { _, _, _, _ -> Unit }
            combine(modelSettings, flags.quitChanges(), pause.state, memorySwitches, refreshRequests) { _, _, _, _, _ -> Unit }
                .collect { refreshQuietly() }
        }
    }

    /** Rebind the one system job after a state or civil-time change. */
    fun refresh(force: Boolean = false) {
        val model = snapshotIfEnabled()
        val canOperate = canOperate()
        synchronized(lock) {
            val old = journal()
            if (old.accepting != null) finishAcceptance(old)
            reconcile(journal(), model, canOperate, force)
        }
    }

    internal fun allowSystemRetry(): Boolean =
        loaded?.route != null && _stateChanges.value.active && !pause.paused() && !flags.quitRequested()

    internal suspend fun runOnce(workId: String) {
        if (!runLock.tryLock()) return
        var cancelled = false
        try {
            val old = synchronized(lock) {
                val saved = journal()
                val work = saved.work
                if (work == null || work.id != workId || work.scheduledAt() > now()) return
                running = workId
                saved
            }
            if (!canOperate()) return
            val model = resolveModel()
            if (modelIssue(old, model) != null) return
            if (!idle()) return defer(old)
            val signals = collectSignals(old)
            if (signals.size < MIN_SIGNALS) return complete(old, "no_new_evidence")
            val evidenceIds = signals.map { it.id }
            currentCoroutineContext().ensureActive()
            if (!stillAllowed(old) || !idle()) return defer(old)
            val result = try {
                withTimeout(MODEL_TIMEOUT_MS) {
                    val language = AppLanguage.resolved(app).tag ?: java.util.Locale.getDefault().toLanguageTag()
                    DreamSynthesis(checkNotNull(model?.main)).synthesize(signals, language)
                }
            } catch (_: DreamResponseRejected) {
                currentCoroutineContext().ensureActive()
                if (stillAllowed(old)) complete(old, "response_rejected", consumed = evidenceIds)
                return
            } catch (_: TimeoutCancellationException) {
                return defer(old)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return defer(old)
            }
            currentCoroutineContext().ensureActive()
            if (!stillAllowed(old)) return
            complete(old, if (result == null) "no_result" else "summarized", result, evidenceIds)
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            synchronized(lock) { if (running == workId) running = null }
            runLock.unlock()
            if (cancelled) refreshRequests.update { it + 1 }
        }
    }

    private fun snapshotIfEnabled(): TaskModelSnapshot? {
        val enabled = synchronized(lock) { journal().route != null }
        return if (enabled) resolveModel() else null
    }

    private fun resolveModel(): TaskModelSnapshot? = try {
        modelSnapshot()
    } catch (_: Exception) {
        Log.w(TAG, "Could not resolve the dream model")
        null
    }

    private fun refreshQuietly() {
        try {
            refresh()
        } catch (_: Exception) {
            Log.w(TAG, "Could not refresh dream state")
        }
    }

    private fun canOperate(): Boolean =
        !pause.paused() && !flags.quitRequested() && memorySwitches.value.useMemory

    private fun idle(): Boolean = !app.taskState.busy.value && app.taskState.runs.value.isEmpty() &&
        app.runningCalls?.let { it.work != null || it.lockedDial != null } != true

    private fun stillAllowed(old: Journal): Boolean {
        if (!canOperate()) return false
        val model = resolveModel()
        return synchronized(lock) { matches(old) && modelIssue(journal(), model) == null }
    }

    private fun matches(old: Journal): Boolean = journal().let {
        it.route != null && it.version == old.version && it.work?.id == old.work?.id
    }

    private fun collectSignals(old: Journal): List<DreamSignal> {
        val end = now()
        val from = maxOf(old.ignoreThroughMs + 1, end - EVIDENCE_AGE_MS)
        val consumed = old.consumed.toSet()
        return readMetrics().asSequence()
            .filter { it.ended && it.runId.isNotBlank() && it.runId !in consumed && it.outcome in COMPLETED_OUTCOMES }
            .filter { it.startedAtMs in 1L..end && it.totalMs in 0L..(end - it.startedAtMs) }
            .filter { it.startedAtMs + it.totalMs in from..end }
            .sortedByDescending { it.startedAtMs + it.totalMs }
            .distinctBy { it.runId }
            .take(MAX_SIGNALS)
            .map { DreamSignal(it.runId, it.outcome, it.judged, it.failKind, it.steps, it.observeCalls, it.actCalls, it.totalMs) }
            .toList()
    }

    private fun defer(old: Journal) {
        synchronized(lock) {
            if (!matches(old)) return
            val current = journal()
            val work = checkNotNull(current.work)
            val next = if (work.retries < MAX_RETRIES) {
                current.copy(work = work.copy(id = newId(), retryAtMs = now() + RETRY_DELAY_MS, retries = work.retries + 1),
                    lastResult = "retry_later")
            } else {
                current.copy(work = nightWork(skipTonight = !work.manual), lastResult = "failed")
            }
            save(next)
        }
    }

    private fun complete(old: Journal, result: String, insight: DreamInsight? = null, consumed: List<String> = emptyList()) {
        synchronized(lock) {
            // Permission or erasure can change while a model response is on the way.
            if (!matches(old) || pause.paused() || flags.quitRequested() || !memorySwitches.value.useMemory) return
            val current = journal()
            val report = insight?.let { DreamReport(newId(), now(), it, if (it.experience == null) "none" else "pending") }
            save(current.copy(
                work = nightWork(skipTonight = current.work?.manual != true), lastResult = result,
                consumed = (current.consumed + consumed).distinct().takeLast(RunMetricsStore.DEFAULT_KEEP),
                reports = (listOfNotNull(report) + current.reports).take(MAX_REPORTS),
            ))
        }
    }

    private fun finishAcceptance(intent: Journal): Boolean {
        val report = intent.reports.firstOrNull { it.id == intent.accepting } ?: return false
        val experience = report.insight.experience ?: return false
        val appended = try {
            coreFiles().appendExperience(report.id, experience)
        } catch (_: Exception) {
            Log.w(TAG, "Could not accept dream experience")
            return false
        }
        if (!appended) {
            save(intent.copy(accepting = null))
            return false
        }
        save(intent.updatedReport(report.id, "accepted").copy(accepting = null))
        return true
    }

    private fun journal(): Journal = loaded ?: run {
        val saved = prefs.getString("journal", null)?.let { raw ->
            runCatching { json.decodeFromString(Journal.serializer(), raw) }
                .onFailure { Log.w(TAG, "Could not read the dream journal") }.getOrNull()
        }
        (saved ?: Journal()).also { loaded = it }
    }

    private fun save(next: Journal) {
        if (next == loaded) return
        check(prefs.edit().putString("journal", json.encodeToString(Journal.serializer(), next)).commit()) {
            "Could not save the dream journal"
        }
        loaded = next
    }

    private fun modelIssue(journal: Journal, model: TaskModelSnapshot?): String? = when {
        model?.main == null || model.learningRoute == null -> "model_unavailable"
        model.learningRoute != journal.route -> "model_changed"
        else -> null
    }

    private fun reconcile(journal: Journal, model: TaskModelSnapshot?, canOperate: Boolean, force: Boolean = false): DreamState {
        val permitted = canOperate && journal.route != null && modelIssue(journal, model) == null
        scheduleAvailable = try {
            if (permitted) {
                if (running == null) schedule(journal, force) else true
            } else {
                DreamJob.cancel(app, jobId)
                true
            }
        } catch (_: Exception) {
            Log.w(TAG, "Could not schedule the dream job")
            false
        }
        return publish(journal, model, canOperate)
    }

    private fun schedule(journal: Journal, force: Boolean): Boolean {
        val work = journal.work ?: return false
        return DreamJob.schedule(app, work.id, work.scheduledAt(), now(), force, jobId)
    }

    private fun publish(journal: Journal, model: TaskModelSnapshot?, canOperate: Boolean): DreamState {
        val enabled = journal.route != null
        val modelIssue = if (enabled) modelIssue(journal, model) else null
        val active = enabled && scheduleAvailable && canOperate && modelIssue == null
        val result = when {
            !scheduleAvailable -> "schedule_unavailable"
            modelIssue != null -> modelIssue
            else -> journal.lastResult
        }
        return DreamState(enabled, active, journal.work?.takeIf { active }?.scheduledAt(), result, journal.reports)
            .also { _stateChanges.value = it }
    }

    private fun nightWork(skipTonight: Boolean = false): Work {
        val local = Instant.ofEpochMilli(now()).atZone(zone())
        val today = local.toLocalDate()
        val date = if (skipTonight || local.hour >= NIGHT_HOUR) today.plusDays(1) else today
        return Work(newId(), night = date.toString())
    }

    private fun Work.scheduledAt(): Long =
        retryAtMs ?: LocalDate.parse(checkNotNull(night)).atTime(NIGHT_HOUR, 0).atZone(zone()).toInstant().toEpochMilli()

    @Serializable
    private data class Work(
        val id: String,
        val night: String? = null,
        val manual: Boolean = false,
        val retryAtMs: Long? = null,
        val retries: Int = 0,
    )

    @Serializable
    private data class Journal(
        val route: String? = null,
        val work: Work? = null,
        val version: String = "",
        val ignoreThroughMs: Long = 0,
        val lastResult: String? = null,
        val reports: List<DreamReport> = emptyList(),
        val consumed: List<String> = emptyList(),
        val accepting: String? = null,
    ) {
        fun updatedReport(id: String, review: String): Journal =
            copy(reports = reports.map { if (it.id == id) it.copy(review = review) else it })
    }

    private companion object {
        const val NIGHT_HOUR = 23
        const val MIN_SIGNALS = 2
        const val MAX_SIGNALS = 16
        const val MAX_REPORTS = 30
        const val MAX_RETRIES = 2
        const val MODEL_TIMEOUT_MS = 90_000L
        const val RETRY_DELAY_MS = 15 * 60_000L
        const val EVIDENCE_AGE_MS = 7 * 24 * 60 * 60_000L
        const val TAG = "MikaDream"
        val COMPLETED_OUTCOMES = setOf("succeeded", "unverified", "failed", "cancelled", "error")

        fun newId(): String = UUID.randomUUID().toString()
    }
}

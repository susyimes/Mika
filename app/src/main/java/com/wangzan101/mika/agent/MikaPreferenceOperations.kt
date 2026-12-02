package com.wangzan101.mika.agent

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.launchableApps
import com.wangzan101.mika.capsule.CapsuleCardScale
import com.wangzan101.mika.capsule.CapsuleIdleOpacity
import com.wangzan101.mika.capsule.CapsuleLauncher
import com.wangzan101.mika.capsule.LaunchSlot
import com.wangzan101.mika.chat.AutoArchive
import com.wangzan101.mika.chat.ui.ChatCopy
import com.wangzan101.mika.core.cap.phone.OperatingPace
import com.wangzan101.mika.core.model.usage.TokenBudgetLimits
import com.wangzan101.mika.core.tool.PACKAGE_NAME_RE
import com.wangzan101.mika.i18n.AppLanguage
import com.wangzan101.mika.pocket.PocketGuardManager
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.FeatureFlags.CapsuleSlotsChange
import com.wangzan101.mika.settings.FeatureFlags.LimitChange
import com.wangzan101.mika.settings.RecommendedTask
import com.wangzan101.mika.settings.ScheduledQuietHours
import com.wangzan101.mika.settings.SelfConfigImpl
import com.wangzan101.mika.settings.updateAutoArchivePreference
import com.wangzan101.mika.task.ParallelCapability
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private val preferenceChanges = Mutex()

@Suppress("UNUSED_PARAMETER")
internal suspend fun MikaApp.preferenceOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        val flags = FeatureFlags.get(this@preferenceOperation)
        if (!flags.selfConfig()) return@withContext preferenceError(
            "authorization_required", "Enable permission to change Mika settings in Settings > During work.",
        )
        if (name == "mika_sms_login_status") return@withContext smsLoginStatus()
        if (name == "mika_capsule_shortcuts") return@withContext capsuleShortcuts(flags)
        val settings = AppPreferences(this@preferenceOperation, flags)
        if (name == "mika_preferences") return@withContext settings.read(args.string("key"))
        preferenceChanges.withLock {
            if (!flags.selfConfig()) return@withLock preferenceError("authorization_required")
            when (name) {
                "mika_set_preference" -> settings.set(args.string("key"), args.string("value"))
                "mika_set_app_pace" -> settings.setAppPace(args.string("package_name"), args.string("pace"))
                "mika_set_capsule_shortcuts" -> setCapsuleShortcuts(flags, args)
                else -> preferenceError("unknown_operation")
            }
        }
    }

private class AppPreferences(private val app: MikaApp, private val flags: FeatureFlags) {
    private val legacy = SelfConfigImpl(flags)
    private val appLanguageChoices = AppLanguage.entries.map { it.tag ?: "system" }
    private val pocketPrefs = app.getSharedPreferences(PocketGuardManager.PREFS, Context.MODE_PRIVATE)
    private val options = buildList {
        legacy.options().forEach { item ->
            add(choice(item.key, item.label, item.choices,
                read = { legacy.options().first { it.key == item.key }.value },
                write = { legacy.set(item.key, it) == null }))
        }
        add(choice("app_language", "App language", appLanguageChoices,
            read = { AppLanguage.current(app).tag ?: "system" }, write = { tag ->
                val language = AppLanguage.entries.first { (it.tag ?: "system") == tag }
                withContext(Dispatchers.Main) { AppLanguage.set(app.foreground.resumedActivity() ?: app, language) }
                true
            }))
        add(toggle("personal_start", "Open the personal page on launch", flags::personalStart, flags::setPersonalStart))
        add(toggle("skip_splash_ads", "Skip splash ads when opening apps", flags::splashSkip, flags::setSplashSkip))
        add(toggle("task_result_alerts", "Task result alerts", flags::taskResultAlerts, flags::setTaskResultAlerts))
        add(Preference(
            "scheduled_quiet_hours", "Quiet hours for scheduled tasks",
            read = { flags.scheduledQuietHours().wire() },
            format = "on,HH:mm,HH:mm or off,HH:mm,HH:mm (local time; start and end may cross midnight)",
            normalize = { text -> parseQuietHours(text)?.wire() },
            write = { text -> flags.setScheduledQuietHours(checkNotNull(parseQuietHours(text))); true },
        ))
        add(choice("auto_archive_days", "Archive conversations after days of inactivity; 0 disables it",
            AutoArchive.DAYS.map(Int::toString), read = { flags.autoArchiveDays().toString() },
            write = { app.updateAutoArchivePreference(it.toInt()) }))
        add(limitChoice("parallel_tasks", "Maximum simultaneous phone tasks on supported devices", parallelChoices(),
            read = { flags.parallelMax().toString() }, reduce = { flags.setParallelMax(it.toInt(), onlyReduce = true) }))
        add(toggle("animations_off_in_tasks", "Disable system animations during a task and restore them afterward",
            flags::animationsOffInTasks, flags::setAnimationsOffInTasks))
        add(userPreference("autonomous_task_mode", "Autonomous task mode", "during_work") { app.approvals.autonomous.value })
        add(userPreference("pocket_guard", "Prevent accidental interaction with the phone in a pocket", "during_work") {
            pocketPrefs.getBoolean(PocketGuardManager.ENABLED, false)
        })
        add(userPreference("pocket_completion_lock", "Lock the phone when a task finishes in a pocket", "during_work") {
            pocketPrefs.getBoolean(PocketGuardManager.LOCK_ON_COMPLETION, false)
        })
        add(Preference("task_step_limit", "Steps per task", read = { (flags.taskStepLimit() ?: 0).toString() },
            format = "0 means no additional limit; 1–${FeatureFlags.MAX_TASK_STEP_LIMIT}",
            normalize = { it.toIntOrNull()?.takeIf { limit -> limit in 0..FeatureFlags.MAX_TASK_STEP_LIMIT }?.toString() },
            reduce = { flags.setTaskStepLimit(it.toInt(), onlyReduce = true) }, nativeSection = "during_work"))
        add(Preference("task_token_budget", "Maximum reported input and output tokens per task",
            read = { (flags.taskTokenBudget() ?: 0).toString() },
            format = "0 means unlimited; ${TokenBudgetLimits.MIN}–${TokenBudgetLimits.MAX}",
            normalize = { it.toLongOrNull()?.takeIf { limit -> limit == 0L || TokenBudgetLimits.valid(limit) }?.toString() },
            reduce = { flags.setTaskTokenBudget(it.toLong(), onlyReduce = true) }, nativeSection = "during_work"))
        add(limitChoice("scheduled_task_limit_minutes", "Maximum scheduled task duration in minutes; 0 means unlimited",
            (listOf(0) + FeatureFlags.TRIGGER_RUN_MINUTES).map(Int::toString),
            read = { (flags.triggerRunMinutes() ?: 0).toString() },
            reduce = { flags.setTriggerRunMinutes(it.toInt(), onlyReduce = true) }))
        add(toggle("exit_after_scheduled", "Close the app after a scheduled task finishes",
            flags::exitAfterScheduled, flags::setExitAfterScheduled))
        add(limitChoice("sandbox_budget_minutes", "Cumulative sandbox command time per task in minutes",
            FeatureFlags.SANDBOX_BUDGET_MINUTES.map(Int::toString),
            read = { flags.sandboxBudgetMinutes().toString() }, reduce = { flags.setSandboxBudgetMinutes(it.toInt(), onlyReduce = true) }))
        add(limitChoice("attachment_limit_mb", "Maximum size of a single attachment in MB",
            FeatureFlags.ATTACHMENT_FILE_LIMIT_MB.map(Int::toString),
            read = { flags.attachmentMaxMb().toString() }, reduce = { flags.setAttachmentMaxMb(it.toInt(), onlyReduce = true) }))
        add(limitChoice("workspace_limit_gb", "Maximum workspace size in GB", FeatureFlags.WORKSPACE_LIMIT_GB.map(Int::toString),
            read = { flags.workspaceMaxGb().toString() }, reduce = { flags.setWorkspaceMaxGb(it.toInt(), onlyReduce = true) }))
        add(toggle("show_task_cost", "Show estimated task cost", flags::showTaskCost, flags::setShowTaskCost))
        add(userPreference("keep_run_screenshots", "Keep run screenshots; turning this off removes previously saved screenshots",
            "run_screenshots", flags::keepRunScreens))
        add(toggle("capsule_hide_at_edge", "Hide the idle capsule at the edge", flags::capsuleHideAtEdge, flags::setCapsuleHideAtEdge))
        add(toggle("capsule_hide_fullscreen", "Hide the capsule in fullscreen apps", flags::capsuleHideFullscreen, flags::setCapsuleHideFullscreen))
        add(toggle("capsule_hold_to_talk", "Use hold to talk when the user presses the capsule",
            flags::capsuleHoldToTalk, flags::setCapsuleHoldToTalk))
        add(choice("capsule_idle_opacity_percent", "Idle capsule opacity in percent",
            CapsuleIdleOpacity.entries.map { it.percent.toString() },
            read = { flags.capsuleIdleOpacity().percent.toString() },
            write = { flags.setCapsuleIdleOpacity(CapsuleIdleOpacity.parse(it.toInt())); true }))
        add(choice("capsule_card_scale_percent", "Expanded capsule card scale in percent",
            CapsuleCardScale.entries.map { it.percent.toString() },
            read = { flags.capsuleCardScale().percent.toString() },
            write = { flags.setCapsuleCardScale(CapsuleCardScale.parse(it.toInt())); true }))
    }.associateBy { it.key }

    fun read(key: String?): JsonObject {
        if (key == "app_pace_overrides") return appPaceList()
        val listed = if (key == null) options.values else listOf(options[key] ?: return preferenceError("unknown_setting"))
        return buildJsonObject {
            put("ok", true)
            putJsonArray("settings") { listed.forEach { add(it.json()) } }
            if (key == null) {
                put("app_pace_overrides_key", "app_pace_overrides")
                put("app_pace_change_operation", "mika_set_app_pace")
            }
        }
    }

    suspend fun set(key: String?, value: String?): JsonObject {
        if (key.isNullOrBlank() || value.isNullOrBlank() || value.length > 80) return preferenceError("invalid_arguments")
        val option = options[key] ?: return preferenceError("unknown_setting")
        if (key == "parallel_tasks" && option.choices.isEmpty()) return preferenceError("unsupported_on_device")
        if (option.write == null && option.reduce == null) return nativePreferenceRequired(option)
        val desired = option.normalize(value.trim()) ?: return preferenceError("invalid_value")
        val changed = if (option.reduce != null) {
            when (option.reduce.invoke(desired)) {
                LimitChange.Updated -> true
                LimitChange.Unchanged -> false
                LimitChange.RequiresUser -> return nativePreferenceRequired(option)
                LimitChange.Failed -> return preferenceError("save_failed")
            }
        } else {
            val needsWrite = option.read() != desired
            if (needsWrite && !checkNotNull(option.write)(desired)) return preferenceError("save_failed")
            needsWrite
        }
        val actual = option.read()
        if (actual != desired) return preferenceError("write_not_verified")
        return buildJsonObject {
            put("ok", true)
            put("changed", changed)
            put("status", if (changed) "updated" else "unchanged")
            put("setting", option.json(actual))
            if (key == "auto_archive_days" && changed && desired != "0") put("archive_check", "requested")
        }
    }

    fun setAppPace(pkg: String?, value: String?): JsonObject {
        if (pkg == null || pkg.length > 255 || !PACKAGE_NAME_RE.matches(pkg)) return preferenceError("invalid_package")
        val pace = if (value == "default") null else
            OperatingPace.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: return preferenceError("invalid_value")
        val previous = flags.appPaceOverrides()[pkg]
        if (pace != null && previous == null && launchableApps(app.packageManager, app.packageName).none { it.first == pkg }) {
            return preferenceError("app_not_found")
        }
        val changed = pace != previous
        if (changed && !flags.updateAppPaceOverride(pkg, pace)) return preferenceError("save_failed")
        val actual = flags.appPaceOverrides()[pkg]
        if (actual != pace) return preferenceError("write_not_verified")
        return buildJsonObject {
            put("ok", true)
            put("changed", changed)
            put("status", if (changed) "updated" else "unchanged")
            put("package_name", pkg)
            put("pace", actual?.name?.lowercase() ?: "default")
        }
    }

    private fun appPaceList(): JsonObject {
        val overrides = flags.previewAppPaceOverrides().toSortedMap()
        return buildJsonObject {
            put("ok", true)
            put("total", overrides.size)
            putJsonArray("app_pace_overrides") {
                overrides.entries.take(100).forEach { (pkg, pace) ->
                    addJsonObject {
                        put("package_name", pkg)
                        put("pace", pace.name.lowercase())
                    }
                }
            }
        }
    }

    private fun parallelChoices(): List<String> {
        val lowRam = app.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
        val limit = ParallelCapability.detect(Build.VERSION.SDK_INT, lowRam, 3)
        return if (limit.reason != null) emptyList() else (1..limit.max).map(Int::toString)
    }
}

private data class Preference(
    val key: String,
    val label: String,
    val read: () -> String,
    val choices: List<String> = emptyList(),
    val format: String? = null,
    val normalize: (String) -> String? = { null },
    val write: (suspend (String) -> Boolean)? = null,
    val reduce: ((String) -> LimitChange)? = null,
    val nativeSection: String? = null,
) {
    fun json(value: String = read()) = buildJsonObject {
        put("key", key)
        put("label", label)
        put("value", value)
        val editable = (write != null || reduce != null) && (choices.isNotEmpty() || format != null)
        put("editable", editable)
        if (reduce != null && editable) put("change_policy", "reduce_only")
        if (choices.isNotEmpty()) putJsonArray("choices") { choices.forEach { add(it) } }
        format?.let { put("format", it) }
        nativeSection?.let { nativeHandoff(it) }
    }
}

private fun choice(key: String, label: String, choices: List<String>, read: () -> String, write: suspend (String) -> Boolean) =
    Preference(key, label, read, choices, normalize = { input -> choices.firstOrNull { it.equals(input, ignoreCase = true) } }, write = write)

private fun limitChoice(key: String, label: String, choices: List<String>, read: () -> String, reduce: (String) -> LimitChange) =
    Preference(key, label, read, choices, normalize = { input -> choices.firstOrNull { it == input } },
        reduce = reduce, nativeSection = "during_work")

private fun toggle(key: String, label: String, read: () -> Boolean, write: (Boolean) -> Unit) =
    choice(key, label, listOf("on", "off"), read = { if (read()) "on" else "off" },
        write = { write(it == "on"); true })

private fun userPreference(key: String, label: String, section: String, read: () -> Boolean) =
    Preference(key, label, read = { if (read()) "on" else "off" }, nativeSection = section)

private fun nativePreferenceRequired(option: Preference) = buildJsonObject {
    put("ok", false)
    put("error", "native_user_required")
    put("setting", option.json())
}

private fun MikaApp.smsLoginStatus() = buildJsonObject {
    val runtime = phone.smsLogin
    val consent = runtime.settings.state.value
    put("ok", true)
    put("enabled", consent.enabled)
    put("receive_sms_permission", runtime.permitted(this@smsLoginStatus))
    put("profile_count", consent.profiles.size)
    nativeHandoff("sms_login")
}

private fun MikaApp.capsuleSavedTasks() = recommendedTasks.existing { ChatCopy.retiredRecommendationSeeds(this) }

private fun MikaApp.capsuleShortcuts(flags: FeatureFlags) = capsuleShortcutReceipt(flags.capsuleSlots(), capsuleSavedTasks())

private fun MikaApp.setCapsuleShortcuts(flags: FeatureFlags, args: JsonObject): JsonObject {
    val expected = args.shortcutKeys("expected_slots") ?: return preferenceError("invalid_arguments")
    val desired = args.shortcutKeys("slots") ?: return preferenceError("invalid_arguments")
    val saved = capsuleSavedTasks()
    val current = flags.capsuleSlots()
    if (current.map(CapsuleLauncher::key) != expected) return preferenceError("stale_shortcuts")
    val allowed = (current + CapsuleLauncher.candidates(current, saved)).associateBy(CapsuleLauncher::key)
    val next = desired.map { allowed[it] ?: return preferenceError("invalid_shortcut") }
    val result = flags.updateCapsuleSlots { latest ->
        if (latest != current) null
        else if (next.toSet() == latest.toSet()) CapsuleLauncher.reorder(latest, desired)
        else next
    }
    return when (result) {
        CapsuleSlotsChange.Updated, CapsuleSlotsChange.Unchanged -> {
            val actual = flags.capsuleSlots()
            if (actual != next) preferenceError("write_not_verified")
            else capsuleShortcutReceipt(actual, saved, changed = result == CapsuleSlotsChange.Updated)
        }
        CapsuleSlotsChange.Conflict -> preferenceError("stale_shortcuts")
        CapsuleSlotsChange.Failed -> preferenceError("save_failed")
    }
}

private fun capsuleShortcutReceipt(
    slots: List<LaunchSlot>,
    saved: List<RecommendedTask>,
    changed: Boolean? = null,
) = buildJsonObject {
    put("ok", true)
    if (changed != null) {
        put("changed", changed)
        put("status", if (changed) "updated" else "unchanged")
    }
    putJsonArray("slots") { slots.forEach { add(CapsuleLauncher.key(it)) } }
    putJsonArray("available_replacements") {
        CapsuleLauncher.candidates(slots, saved).forEach { add(CapsuleLauncher.key(it)) }
    }
}

private fun JsonObject.shortcutKeys(key: String): List<String>? {
    val items = this[key] as? JsonArray ?: return null
    if (items.size != 4) return null
    val keys = items.map { item ->
        (item as? JsonPrimitive)?.takeIf { it.isString && it.content.length in 1..120 }?.content ?: return null
    }
    return keys.takeIf { it.distinct().size == it.size }
}

private fun JsonObjectBuilder.nativeHandoff(section: String) {
    putJsonObject("native_handoff") {
        put("operation", "mika_open_maintenance")
        put("section", section)
    }
}

private val quietTime = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
private val quietTimeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

private fun parseQuietHours(value: String): ScheduledQuietHours? {
    val parts = value.lowercase().split(',').map { it.trim() }
    if (parts.size != 3 || parts[0] !in setOf("on", "off") || parts.drop(1).any { !quietTime.matches(it) }) return null
    return ScheduledQuietHours(parts[0] == "on", LocalTime.parse(parts[1]), LocalTime.parse(parts[2]))
}

private fun ScheduledQuietHours.wire() =
    "${if (enabled) "on" else "off"},${start.format(quietTimeFormat)},${end.format(quietTimeFormat)}"

private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun preferenceError(code: String, note: String? = null) = buildJsonObject {
    put("ok", false)
    put("error", code)
    note?.let { put("message", it) }
}

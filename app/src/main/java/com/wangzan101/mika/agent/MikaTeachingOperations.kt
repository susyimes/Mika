package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.learn.teach.TeachPhase
import com.wangzan101.mika.core.learn.teach.teachGoalAccepted
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun MikaApp.teachingOperation(name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.Main.immediate) {
        val flags = FeatureFlags.get(this@teachingOperation)
        if (!flags.selfOperate()) return@withContext teachingFailure("authorization_required")
        if (!teachReady) return@withContext teachingFailure("not_ready")
        when (name) {
            "mika_teach_status" -> teachingStatus()
            "mika_open_teach" -> openTeaching(args)
            "mika_manage_teach" -> if (flags.selfConfig()) manageTeaching(args) else teachingFailure("authorization_required")
            else -> teachingFailure("unknown_operation")
        }
    }

private fun MikaApp.teachingStatus(changed: Boolean = false): JsonObject {
    val ui = teach.ui.value
    val session = ui.session
    return buildJsonObject {
        put("ok", true)
        put("changed", changed)
        put("status", (session?.phase ?: TeachPhase.Idle).name.lowercase())
        if (session != null) {
            put("session_id", session.id)
            put("step_count", session.steps.size)
            put("truncated", session.truncated)
            put("draft_ready", ui.draft != null)
            session.draftId?.let { put("draft_id", it) }
            session.byModel?.let { put("drafted_by_model", it) }
        }
        ui.notice?.let { put("notice", it.name) }
    }
}

private fun MikaApp.openTeaching(args: JsonObject): JsonObject {
    val id = args.teachingText("session_id")
    val goal = args.teachingText("goal")?.trim()
    if (goal != null && (id != null || !teachGoalAccepted(goal))) return teachingFailure("invalid_goal")
    val current = teach.ui.value.session
    if (id != null && current?.id != id) return teachingFailure("demonstration_not_found")
    if (goal != null && current?.phase !in setOf(null, TeachPhase.Idle, TeachPhase.Ready, TeachPhase.Saved)) {
        return teachingFailure("demonstration_in_progress")
    }
    return requestTeachingPage(goal)
}

private fun MikaApp.manageTeaching(args: JsonObject): JsonObject {
    val id = args.teachingText("session_id") ?: return teachingFailure("invalid_arguments")
    val action = args.teachingText("action")
    val ui = teach.ui.value
    val session = ui.session?.takeIf { it.id == id } ?: return teachingFailure("demonstration_not_found")
    if (action == "pause") {
        if (session.phase == TeachPhase.Paused) return teachingStatus()
        if (session.phase != TeachPhase.Recording) return teachingFailure("wrong_phase")
        if (!teach.updateIfCurrent(session, teach::pause)) return teachingFailure("demonstration_changed")
        return teachingStatus(changed = true)
    }
    val title = when (action) {
        "finish" -> if (session.phase in setOf(TeachPhase.Recording, TeachPhase.Paused, TeachPhase.Interrupted)) {
            R.string.teach_end
        } else return teachingFailure("wrong_phase")
        "retry" -> if (session.phase == TeachPhase.Reviewing && session.draftId == null) {
            R.string.teach_retry
        } else return teachingFailure("wrong_phase")
        "discard" -> R.string.teach_discard
        "redo" -> if (session.phase in setOf(TeachPhase.Interrupted, TeachPhase.Reviewing, TeachPhase.Saved)) {
            R.string.teach_redo
        } else return teachingFailure("wrong_phase")
        else -> return teachingFailure("invalid_arguments")
    }
    val detail = when (action) {
        "finish", "retry" -> "${session.goal}\n\n${tr(R.string.teach_disclosure)}"
        else -> session.goal
    }
    return confirmProductOperation(tr(title), detail) {
        withContext(Dispatchers.Main.immediate) {
            val flags = FeatureFlags.get(this@manageTeaching)
            if (!flags.selfOperate() || !flags.selfConfig()) return@withContext teachingFailure("authorization_required")
            if (action == "redo" && !foreground.visible.value) return@withContext teachingFailure("foreground_required")
            val changed = teach.updateIfCurrent(session) {
                when (action) {
                    "finish" -> teach.end()
                    "retry" -> teach.retry()
                    else -> teach.discard()
                }
            }
            if (!changed) return@withContext teachingFailure("demonstration_changed")
            if (action == "redo") return@withContext requestTeachingPage(session.goal, changed = true)
            teachingStatus(changed = true)
        }
    }
}

private fun MikaApp.requestTeachingPage(goal: String?, changed: Boolean = false): JsonObject {
    if (!foreground.visible.value) return teachingFailure("foreground_required")
    if (!teach.openReview(goal)) return buildJsonObject {
        put("ok", false)
        put("error", "launch_failed")
        put("changed", changed)
    }
    return buildJsonObject {
        put("ok", true)
        put("changed", changed)
        put("status", "awaiting_user")
        put("screen", "teach")
    }
}

private fun JsonObject.teachingText(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun teachingFailure(error: String): JsonObject = buildJsonObject {
    put("ok", false)
    put("error", error)
}

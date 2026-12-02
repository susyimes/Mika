package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.assembly.knownTools
import com.wangzan101.mika.core.learn.knowledge.AppKnowledgeDraft
import com.wangzan101.mika.core.learn.knowledge.AppKnowledgeStage
import com.wangzan101.mika.core.learn.knowledge.AppKnowledgeTrial
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.learn.memory.MemoryItem
import com.wangzan101.mika.core.learn.memory.MemoryReview
import com.wangzan101.mika.core.learn.memory.MemoryStatus
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.learn.memory.TaskMemory
import com.wangzan101.mika.core.learn.skills.PersonalSkill
import com.wangzan101.mika.core.learn.skills.PersonalSkills
import com.wangzan101.mika.core.learn.skills.SkillMeta
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.memory.MemoryOpen
import com.wangzan101.mika.memory.SkillManagement
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MemorySwitches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

@Suppress("UNUSED_PARAMETER")
internal suspend fun MikaApp.learningOperation(conversationId: String, name: String, args: JsonObject): JsonObject =
    withContext(Dispatchers.IO) {
        when (name) {
            "mika_learning_records" -> learningRecords(args)
            "mika_manage_learning" -> manageLearning(args)
            else -> skillMarketOperation(name, args)
        }
    }

private fun MikaApp.learningRecords(args: JsonObject): JsonObject {
    val section = args.text("section", 32) ?: return learningFailure("invalid_arguments")
    val id = args.text("id", 128)
    val includeBody = id != null
    val switches = memory.settings().switches.value
    if (section == "settings") return learningReceipt("read") {
        put("settings", switches.asRecord())
        put("authorized_to_change", learningAuthorized())
    }
    val rows = when (section) {
        "pending", "memories" -> {
            val pending = section == "pending"
            val items = if (switches.useMemory) {
                val store = memory.store()
                if (!store.reloadIfNeeded()) return learningFailure("memory_unavailable")
                store.items.value.sortedByDescending { it.updatedAt }
            } else emptyList()
            if (!pending && !switches.useMemory) return learningFailure("memory_disabled")
            val records = items.asSequence()
                .filter { (!pending || it.status == MemoryStatus.pending) && (id == null || it.id == id) }
                .map { it.asRecord() }
                .toList()
            if (!pending) records else records +
                memory.skills().drafts().entries.asSequence().filter { id == null || it.key == id }
                    .sortedByDescending { it.value.createdAt }
                    .map { it.value.asRecord(it.key, includeBody, pending = true) }.toList() +
                memory.appKnowledge().all().asSequence()
                    .filter { it.stage == AppKnowledgeStage.Draft && (id == null || it.id == id) }
                    .sortedByDescending { it.createdAt }.map { it.asRecord(includeBody) }.toList()
        }
        "skills" -> memory.skills().list().filter { id == null || it.name == id }
            .sortedBy { it.name }.map { it.asRecord(it.name, includeBody) }
        "skill_revisions" -> {
            val name = id?.takeIf(PersonalSkills.NAME::matches) ?: return learningFailure("invalid_skill_name")
            memory.skills().revisions(name).map { saved ->
                buildJsonObject {
                    put("skill_name", name)
                    put("revision_id", saved.id)
                    put("operation", saved.operation)
                    put("created_at_ms", saved.atMs)
                }
            }
        }
        "app_knowledge" -> {
            val knowledge = memory.appKnowledge().all()
            knowledge.filter { it.stage != AppKnowledgeStage.Archived && (id == null || it.id == id) }
                .sortedByDescending { it.createdAt }.map {
                    it.asRecord(includeBody, inUse = AppKnowledgeTrial.inUse(knowledge, it.appName)?.id == it.id)
                }
        }
        "task_memory" -> {
            if (!switches.taskMemoryEnabled) return learningFailure("task_memory_disabled")
            val store = memory.taskMemory()
            if (!store.reloadIfNeeded()) return learningFailure("task_memory_unavailable")
            store.items.value.filter { id == null || it.id == id }.sortedByDescending { it.createdAt }
                .map { it.asRecord() }
        }
        else -> return learningFailure("unknown_section")
    }
    val offset = (args.number("offset") ?: 0).coerceIn(0, 10_000)
    val limit = (args.number("limit") ?: 10).coerceIn(1, 20)
    val page = rows.drop(offset).take(limit)
    return learningReceipt("read") {
        put("section", section)
        put("records", JsonArray(page))
        put("total", rows.size)
        put("next_offset", (offset + page.size).takeIf { it < rows.size })
        put("memory_enabled", switches.useMemory)
        put("authorized_to_change", learningAuthorized())
    }
}

private fun MikaApp.manageLearning(args: JsonObject): JsonObject {
    if (!learningAuthorized()) return learningFailure("authorization_required")
    val operation = args.text("operation", 40) ?: return learningFailure("invalid_arguments")
    when (operation) {
        "set_memory_setting" -> return changeLearningSetting(args)
        "clear_learning" -> {
            if (!FeatureFlags.get(this).selfOperate()) return learningFailure("ui_navigation_permission_required")
            memory.requestOpen(MemoryOpen())
            return learningReceipt("awaiting_user") {
                put("next", "clear_learning_in_memory_and_data")
                put("message", "The Memory & data page was requested. The user must select Clear all and complete both confirmation steps.")
            }
        }
        "undo_memory" -> {
            if (!memory.settings().switches.value.useMemory) return learningFailure("memory_disabled")
            val token = args.text("undo_token", 128) ?: return learningFailure("invalid_arguments")
            if (!memory.store().hasUndo(token)) return learningFailure("undo_unavailable")
            return confirmLearning(tr(R.string.undo), tr(R.string.memory_memory)) {
                if (memory.settings().switches.value.useMemory && memory.store().undo(token)) learningReceipt("undone")
                else learningFailure("undo_unavailable")
            }
        }
    }
    val id = args.text("id", 128) ?: return learningFailure("invalid_arguments")
    return when (operation) {
        "pin_memory", "approve_memory", "reject_memory" -> manageMemoryRecord(operation, id, args)
        "approve_skill", "reject_skill", "suspend_skill", "restore_skill", "restore_skill_revision",
        "edit_skill", "delete_skill" -> manageSkillRecord(operation, id, args)
        "approve_app_knowledge", "reject_app_knowledge" -> manageAppKnowledge(operation, id, args)
        "delete_task_memory" -> forgetTaskMemory(id)
        else -> learningFailure("unknown_operation")
    }
}

private fun MikaApp.changeLearningSetting(args: JsonObject): JsonObject {
    val key = args.text("key", 32) ?: return learningFailure("invalid_arguments")
    val value = args.boolean("enabled") ?: return learningFailure("invalid_arguments")
    val settings = memory.settings()
    val before = settings.switches.value.setting(key) ?: return learningFailure("unknown_setting")
    if (before == value) return learningReceipt("unchanged") { put("settings", settings.switches.value.asRecord()) }
    val apply = {
        synchronized(settings) {
            val current = settings.switches.value
            if (current.setting(key) == value) {
                learningReceipt("unchanged") { put("settings", current.asRecord()) }
            } else {
                settings.update { it.withSetting(key, value) }
                learningReceipt("updated") { put("settings", settings.switches.value.asRecord()) }
            }
        }
    }
    return if (value) {
        confirmLearning(tr(R.string.settings_memory_data), tr(learningSettingTitles.getValue(key))) { apply() }
    } else apply()
}

private fun MikaApp.manageMemoryRecord(operation: String, id: String, args: JsonObject): JsonObject {
    if (!memory.settings().switches.value.useMemory) return learningFailure("memory_disabled")
    val store = memory.store()
    if (!store.reloadIfNeeded()) return learningFailure("memory_unavailable")
    val before = store.items.value.firstOrNull { it.id == id } ?: return learningFailure("not_found")
    if (operation == "pin_memory") {
        val pinned = args.boolean("enabled") ?: return learningFailure("invalid_arguments")
        if (before.pinned != pinned) store.setPinned(id, pinned)
        val after = store.items.value.firstOrNull { it.id == id } ?: return learningFailure("not_found")
        if (after.pinned != pinned) return learningFailure("revision_conflict")
        return learningReceipt(if (before.pinned == pinned) "unchanged" else "updated") { put("record", after.asRecord()) }
    }
    if (before.status != MemoryStatus.pending) return learningFailure("not_pending")
    if (args.text("revision", 64) != before.revision()) return learningFailure("revision_conflict")
    val approve = operation == "approve_memory"
    return confirmLearning(tr(R.string.memory_pending_title), reviewDetail(tr(if (approve) R.string.ok_yes else R.string.no_thanks), before.content)) {
        if (!memory.settings().switches.value.useMemory) return@confirmLearning learningFailure("memory_disabled")
        val status = store.reviewPending(id, approve, before)
        when (status) {
            MemoryReview.Approved -> learningReceipt("approved") { put("id", id) }
            MemoryReview.Reverted -> learningReceipt("reverted") { put("id", id) }
            MemoryReview.Forgotten -> {
                memory.stripMemory(setOf(id))
                learningReceipt("rejected") { put("id", id) }
            }
            MemoryReview.Changed -> learningFailure("revision_conflict")
            MemoryReview.NotPending -> learningFailure("not_pending")
            MemoryReview.Unavailable -> learningFailure("memory_unavailable")
        }
    }
}

private fun MikaApp.manageSkillRecord(operation: String, id: String, args: JsonObject): JsonObject {
    val files = memory.skills()
    val isDraft = operation == "approve_skill" || operation == "reject_skill"
    val skill = (if (isDraft) files.drafts()[id] else files.get(id)) ?: return learningFailure("not_found")
    val revision = args.text("revision", 64) ?: return learningFailure("invalid_arguments")
    if (revision != PersonalSkills.fingerprint(skill.markdown)) return learningFailure("revision_conflict")
    val tools = knownTools()
    val management = SkillManagement(files, tools.names, tools.nameOf(Verb.RunBundledScript),
        GuideCatalog.loadBundled().runnableScripts(), { if (teachReady) teach.forget(it) })
    val text = if (operation == "edit_skill") args.text("text", 16_000) ?: return learningFailure("invalid_arguments") else null
    val revisionId = if (operation == "restore_skill_revision") {
        args.text("revision_id", 128)?.takeIf { requested -> files.revisions(id).any { it.id == requested } }
            ?: return learningFailure("unknown_revision")
    } else null
    val apply = {
        val status = synchronized(files) {
            val current = if (isDraft) files.drafts()[id] else files.get(id)
            if (current != skill) return@synchronized "revision_conflict"
            when (operation) {
                "approve_skill" -> management.approve(id, revision = revision)
                "reject_skill" -> management.reject(id, revision)
                "suspend_skill" -> management.setSuspended(id, true, revision)
                "restore_skill" -> management.setSuspended(id, false, revision)
                "restore_skill_revision" -> management.restoreRevision(id, revisionId, revision)
                "edit_skill" -> management.edit(id, checkNotNull(text), revision)
                "delete_skill" -> management.remove(id, revision)
                else -> error("Unsupported skill operation")
            }
        }
        if (status in successfulSkillOperations) {
            if (status != "unchanged") memory.notifyManagedLearningChanged()
            learningReceipt(status) { put("id", id); put("skill_name", skill.name) }
        } else learningFailure(status)
    }
    if (operation == "suspend_skill") return apply()
    val title = tr(when (operation) {
        "approve_skill" -> R.string.skills_accept_try
        "reject_skill" -> R.string.no_thanks
        "restore_skill" -> R.string.skills_restore_prev
        "restore_skill_revision" -> R.string.skills_restore_prev
        "edit_skill" -> R.string.skills_edit_full
        else -> R.string.confirm_delete
    })
    val detail = when (operation) {
        "approve_skill" -> reviewDetail(skill.name, skill.markdown)
        "edit_skill" -> reviewDetail(skill.name, checkNotNull(text))
        "restore_skill_revision" -> reviewDetail(skill.name, checkNotNull(revisionId))
        else -> skill.name
    }
    return confirmLearning(title, detail) { apply() }
}

private fun MikaApp.manageAppKnowledge(operation: String, id: String, args: JsonObject): JsonObject {
    val store = memory.appKnowledge()
    val rows = store.all()
    val before = rows.firstOrNull { it.id == id && it.stage != AppKnowledgeStage.Archived }
        ?: return learningFailure("not_found")
    val approve = operation == "approve_app_knowledge"
    if (approve && before.stage != AppKnowledgeStage.Draft) return learningFailure("not_pending")
    if (!approve && before.stage != AppKnowledgeStage.Draft && AppKnowledgeTrial.inUse(rows, before.appName)?.id != id) {
        return learningFailure("temporarily_replaced")
    }
    if (args.text("revision", 64) != before.revision()) return learningFailure("revision_conflict")
    val title = tr(if (approve) R.string.skills_accept_try else R.string.skills_archive)
    return confirmLearning(title, reviewDetail(before.display.ifBlank { before.appName }, before.markdown)) {
        synchronized(store) {
            if (store.all().firstOrNull { it.id == id } != before) return@synchronized learningFailure("revision_conflict")
            val changed = if (approve) store.approve(id) else store.reject(id)
            if (!changed) return@synchronized learningFailure("changed_or_stale")
            memory.notifyManagedLearningChanged()
            learningReceipt(if (approve) "approved" else "archived") { put("id", id) }
        }
    }
}

private fun MikaApp.forgetTaskMemory(id: String): JsonObject {
    if (!memory.settings().switches.value.taskMemoryEnabled) return learningFailure("task_memory_disabled")
    val store = memory.taskMemory()
    if (!store.reloadIfNeeded()) return learningFailure("task_memory_unavailable")
    val item = store.items.value.firstOrNull { it.id == id } ?: return learningFailure("not_found")
    return confirmLearning(tr(R.string.confirm_delete), reviewDetail(tr(R.string.memory_tasks_title), item.goal)) {
        if (!memory.settings().switches.value.taskMemoryEnabled) return@confirmLearning learningFailure("task_memory_disabled")
        if (store.forget(id, expected = item)) learningReceipt("deleted") { put("id", id) }
        else learningFailure("changed_or_stale")
    }
}

private fun MikaApp.confirmLearning(title: String, detail: String, perform: () -> JsonObject): JsonObject =
    confirmProductOperation(title, detail) {
        withContext(Dispatchers.IO) {
            if (learningAuthorized()) perform() else learningFailure("authorization_required")
        }
    }

private fun MikaApp.learningAuthorized() = FeatureFlags.get(this).selfConfig()

private fun MemorySwitches.setting(key: String): Boolean? = when (key) {
    "use_memory" -> useMemory
    "auto_remember" -> autoRemember
    "learn_skills" -> learnSkills
    "remember_tasks" -> rememberTasks
    "infer_memories" -> inferMemories
    else -> null
}

private fun MemorySwitches.withSetting(key: String, value: Boolean): MemorySwitches = when (key) {
    "use_memory" -> copy(useMemory = value)
    "auto_remember" -> copy(autoRemember = value)
    "learn_skills" -> copy(learnSkills = value)
    "remember_tasks" -> copy(rememberTasks = value)
    "infer_memories" -> copy(inferMemories = value)
    else -> this
}

private fun MemorySwitches.asRecord() = buildJsonObject {
    learningSettingTitles.keys.forEach { put(it, setting(it)) }
}

private val learningSettingTitles = mapOf(
    "use_memory" to R.string.memory_use,
    "auto_remember" to R.string.memory_auto,
    "learn_skills" to R.string.memory_learn,
    "remember_tasks" to R.string.memory_tasks,
    "infer_memories" to R.string.memory_infer,
)
private val successfulSkillOperations = setOf("approved", "rejected", "suspended", "restored", "updated", "removed", "unchanged")

private fun MemoryItem.revision() = PersonalSkills.fingerprint(Json.encodeToString(MemoryItem.serializer(), this))
private fun AppKnowledgeDraft.revision() = PersonalSkills.fingerprint(Json.encodeToString(AppKnowledgeDraft.serializer(), this))

private fun MemoryItem.asRecord() = buildJsonObject {
    put("id", id)
    put("type", "memory")
    put("kind", kind.name)
    put("status", status.name)
    put("revision", revision())
    put("pinned", pinned)
    put("source", source.type)
    put("updated_at_ms", updatedAt)
    put("is_replacement", !replaces.isNullOrBlank())
    content("content", content, 250)
}

private fun PersonalSkill.asRecord(id: String, includeBody: Boolean, pending: Boolean = false) = buildJsonObject {
    put("id", id)
    put("type", if (pending) "skill_draft" else "skill")
    put("name", name)
    put("status", status.name)
    put("revision", PersonalSkills.fingerprint(markdown))
    put("standard_import", standardImport)
    put("replaces_skill", replacesDraftOf)
    put("created_at_ms", createdAt)
    val summary = SkillMeta.of(markdown).description
    content("description", summary, 400)
    if (includeBody) content("markdown", markdown, 8000)
}

private fun AppKnowledgeDraft.asRecord(includeBody: Boolean, inUse: Boolean = false) = buildJsonObject {
    put("id", id)
    put("type", "app_knowledge")
    put("status", stage.name.lowercase())
    put("revision", revision())
    put("package_name", packageName)
    put("created_at_ms", createdAt)
    put("revises", revises)
    put("in_use", inUse)
    put("can_archive", inUse || stage == AppKnowledgeStage.Draft)
    content("display", display.ifBlank { appName }, 200)
    content("markdown", markdown, if (includeBody) 3000 else 380)
}

private fun TaskMemory.asRecord() = buildJsonObject {
    put("id", id)
    put("type", "task_memory")
    put("created_at_ms", createdAt)
    content("goal", goal, 280)
    content("conclusion", conclusion, 400)
}

private fun JsonObjectBuilder.content(key: String, value: String, limit: Int) {
    if (SensitiveFilter.hit(value) != null) put("${key}_hidden", true)
    else put(key, Untrusted.wrapWithin(value, limit))
}

private fun JsonObject.text(key: String, max: Int): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() && it.content.length <= max }?.content
private fun JsonObject.boolean(key: String): Boolean? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
private fun JsonObject.number(key: String): Int? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private fun learningReceipt(status: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("ok", true)
    put("status", status)
    put("changed", status !in setOf("read", "unchanged", "awaiting_user"))
    fields()
}

private fun reviewDetail(name: String, body: String): String =
    name.take(160) + "\n\n" + body.take(700) + if (body.length > 700) "…" else ""

private fun learningFailure(reason: String) = buildJsonObject {
    put("ok", false)
    put("status", reason)
    put("error", reason)
    if (reason == "authorization_required") put("message", "Enable Allow Mika to change settings before modifying learning records.")
}

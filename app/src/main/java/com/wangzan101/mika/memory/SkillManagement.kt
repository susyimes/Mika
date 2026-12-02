package com.wangzan101.mika.memory

import com.wangzan101.mika.core.learn.skills.PersonalSkill
import com.wangzan101.mika.core.learn.skills.PersonalSkills
import com.wangzan101.mika.core.learn.skills.SkillDrafter
import com.wangzan101.mika.core.learn.skills.SkillStatus

/** Shared transitions for the skills page and Mika's management tools. */
internal class SkillManagement(
    private val skills: PersonalSkills,
    private val toolNames: Set<String>,
    private val scriptTool: String?,
    private val runnableScripts: Set<String>,
    private val onSkillRetired: (PersonalSkill) -> Unit,
) {
    fun approve(draftId: String, edited: String? = null, revision: String? = null): String {
        val before = synchronized(skills) {
            val draft = skills.drafts()[draftId] ?: return "not_found"
            if (!matches(draft, revision)) return "revision_conflict"
            if (revision != null && draft.standardImport && edited != null) return "standard_import_read_only"
            // Imported Mika skills are revalidated, and previously validated learned skills only need revalidation after editing.
            val text = if (draft.standardImport) null else edited ?: draft.takeIf { it.imported }?.markdown
            text?.let { SkillDrafter.validate(it, toolNames, scriptTool, runnableScripts) }?.let { return it }
            val installed = skills.approve(draftId, edited) ?: return "revision_conflict"
            if (skills.get(installed.name) != installed || skills.drafts().containsKey(draftId)) return "write_failed"
            draft
        }
        onSkillRetired(before)
        return "approved"
    }

    fun reject(draftId: String, revision: String? = null): String {
        val before = synchronized(skills) {
            val draft = skills.drafts()[draftId] ?: return "not_found"
            if (!matches(draft, revision)) return "revision_conflict"
            skills.reject(draftId)
            if (skills.drafts().containsKey(draftId)) return "write_failed"
            draft
        }
        onSkillRetired(before)
        return "rejected"
    }

    fun setSuspended(name: String, suspend: Boolean, revision: String? = null): String = synchronized(skills) {
        if (!PersonalSkills.NAME.matches(name)) return "not_found"
        val before = skills.get(name) ?: return "not_found"
        if (!matches(before, revision)) return "revision_conflict"
        if ((before.status == SkillStatus.suspended) == suspend) return "unchanged"
        val next = if (suspend) before.copy(status = SkillStatus.suspended)
            else before.copy(status = before.restoredStatus(), outcomes = emptyList())
        skills.put(next)
        if (skills.get(name) != next) return "write_failed"
        if (suspend) "suspended" else "restored"
    }

    fun restoreRevision(name: String, revisionId: String? = null, revision: String? = null): String = synchronized(skills) {
        if (!PersonalSkills.NAME.matches(name)) return "not_found"
        val before = skills.get(name) ?: return "not_found"
        if (!matches(before, revision)) return "revision_conflict"
        val target = skills.revisions(name).firstOrNull { revisionId == null || it.id == revisionId } ?: return "not_found"
        if (skills.restore(target.id) && skills.get(name) != null) "restored" else "write_failed"
    }

    fun edit(name: String, text: String, revision: String? = null): String = synchronized(skills) {
        if (!PersonalSkills.NAME.matches(name)) return "not_found"
        val before = skills.get(name) ?: return "not_found"
        if (!matches(before, revision)) return "revision_conflict"
        // The skill editor may save raw standard imports. Version-checked Agent writes must use the validated Mika format.
        if (before.standardImport && revision != null) return "standard_import_read_only"
        val next = if (before.standardImport) {
            before.copy(markdown = text, origin = before.origin?.copy(edited = true))
        } else {
            SkillDrafter.validate(text, toolNames, scriptTool, runnableScripts)?.let { return it }
            before.copy(markdown = PersonalSkills.withName(text, name))
        }
        if (next == before) return "unchanged"
        if (skills.update(name) { next } == null || skills.get(name) != next) return "write_failed"
        "updated"
    }

    fun remove(name: String, revision: String? = null): String {
        if (!PersonalSkills.NAME.matches(name)) return "not_found"
        val before = synchronized(skills) {
            val skill = skills.get(name) ?: return "not_found"
            if (!matches(skill, revision)) return "revision_conflict"
            skills.remove(name)
            if (skills.get(name) != null) return "write_failed"
            skill
        }
        onSkillRetired(before)
        return "removed"
    }

    private fun matches(skill: PersonalSkill, revision: String?): Boolean =
        revision == null || PersonalSkills.fingerprint(skill.markdown) == revision
}

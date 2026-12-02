package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.assembly.knownToolNames
import com.wangzan101.mika.core.assembly.knownTools
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.learn.skills.ImportCandidate
import com.wangzan101.mika.core.learn.skills.PersonalSkills
import com.wangzan101.mika.core.learn.skills.SkillImporter
import com.wangzan101.mika.core.learn.skills.SkillOrigin
import com.wangzan101.mika.core.learn.skills.SkillStatus
import com.wangzan101.mika.core.learn.skills.SkillTree
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.memory.MemoryOpen
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.skills.SkillImportFlow
import com.wangzan101.mika.skills.SkillMarketSource
import com.wangzan101.mika.skills.ui.SkillImportRequest
import com.wangzan101.mika.skills.ui.warningLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.IOException

internal suspend fun MikaApp.skillMarketOperation(name: String, args: JsonObject): JsonObject {
    if (name == "mika_import_skill_file") {
        if (!FeatureFlags.get(this).selfOperate()) return marketFailure("permission_required")
        memory.requestOpen(MemoryOpen(import = SkillImportRequest()))
        return buildJsonObject {
            put("ok", true)
            put("status", "awaiting_user")
            put("changed", false)
            put("next", "choose_file_or_folder")
        }
    }
    val installing = name == "mika_install_market_skill"
    if (!installing && name != "mika_skill_market") return marketFailure("unsupported_operation")
    if (installing && !FeatureFlags.get(this).selfConfig()) return marketFailure("permission_required")
    val id = (args["candidate_id"] as? JsonPrimitive)?.contentOrNull
    val revision = (args["revision"] as? JsonPrimitive)?.contentOrNull
    if ((id != null && !MARKET_HASH.matches(id)) ||
        (installing && (id == null || revision == null || !MARKET_HASH.matches(revision)))
    ) return marketFailure("invalid_arguments")
    val marketSource = SkillMarketSource(this)
    val source = marketSource.current() ?: return marketFailure("market_source_required")
    val bundled = GuideCatalog.loadBundled()
    val skills = memory.skills()
    val builtinNames = bundled.items.map { it.name }.toSet()
    val tools = knownToolNames()
    val scriptTool = knownTools().nameOf(Verb.RunBundledScript)
    val runnableScripts = bundled.runnableScripts()
    val flow = SkillImportFlow(skills, builtinNames, tools, scriptTool, runnableScripts)
    val loaded = try {
        flow.load(source, SkillOrigin.KIND_MARKET)
    } catch (_: IOException) {
        return marketFailure("market_unavailable")
    } catch (_: IllegalArgumentException) {
        return marketFailure("market_unavailable")
    }
    if (marketSource.current() != source) return marketFailure("market_source_changed")
    if (id == null) return marketPage(loaded, flow, source, args)
    val candidate = loaded.candidates.firstOrNull { it.marketId() == id } ?: return marketFailure("candidate_not_found")
    if (!installing) return buildJsonObject {
        put("ok", true)
        put("status", "read")
        put("skill", candidate.marketRecord(flow, source, preview = true))
    }
    if (candidate.blocked != null) return marketFailure("candidate_blocked")
    val treeHash = candidate.treeHash
    if (candidate.marketRevision(source, treeHash) != revision) return marketFailure("stale_candidate")
    val (place, expected) = synchronized(skills) {
        val destination = SkillImporter.place(candidate, loaded.origin, skills, builtinNames)
        destination to skills.marketRevision(destination.name)
    }
    val mikaFormat = SkillImporter.isMikaFormat(candidate, tools, scriptTool, runnableScripts)
    val (expectedSkill, expectedAttachments) = SkillImporter.build(candidate, loaded.origin, place.name, SkillStatus.trial, 0L, mikaFormat)
    val expectedTree = installedContentHash(expectedSkill.markdown, expectedAttachments.filterKeys {
        SkillTree.safe(it) && it != ImportCandidate.SKILL_FILE && it != "meta.json"
    })
    val detail = buildString {
        append(place.name)
        append("\n")
        append(tr(if (place.replaces) R.string.skill_update_overwrites else R.string.skill_import_add))
        for (warning in candidate.warnings) {
            append("\n")
            append(warningLabel(warning))
        }
        append("\n")
        append(treeHash.take(12))
    }
    return confirmProductOperation(tr(R.string.market_title), detail) {
        withContext(Dispatchers.IO) {
            if (!FeatureFlags.get(this@skillMarketOperation).selfConfig()) return@withContext marketFailure("permission_required")
            if (marketSource.current() != source) return@withContext marketFailure("market_source_changed")
            synchronized(skills) {
                if (SkillImporter.place(candidate, loaded.origin, skills, builtinNames) != place ||
                    skills.marketRevision(place.name) != expected
                ) return@synchronized marketFailure("target_changed")
                val installed = flow.add(listOf(candidate), loaded.origin).singleOrNull()?.let(skills::get)
                if (installed?.status != SkillStatus.trial || installed.origin?.treeHash != treeHash ||
                    skills.marketRevision(installed.name)?.treeHash != expectedTree
                ) {
                    return@synchronized marketFailure("installation_unverified")
                }
                memory.notifyManagedLearningChanged()
                buildJsonObject {
                    put("ok", true)
                    put("status", "verified")
                    put("changed", true)
                    put("skill_name", installed.name)
                    put("skill_status", "trial")
                    put("revision", revision)
                }
            }
        }
    }
}

private fun marketPage(loaded: SkillImportFlow.Loaded, flow: SkillImportFlow, source: String, args: JsonObject): JsonObject {
    val query = ((args["query"] as? JsonPrimitive)?.contentOrNull ?: "").trim().take(120)
    val offset = (args["offset"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, 10000) ?: 0
    val limit = (args["limit"] as? JsonPrimitive)?.intOrNull?.coerceIn(1, 20) ?: 10
    val matches = loaded.candidates.filter { skill ->
        query.isEmpty() || listOf(skill.name, skill.display, skill.meta.description, skill.path).any { it.contains(query, ignoreCase = true) }
    }
    val page = matches.drop(offset).take(limit)
    return buildJsonObject {
        put("ok", true)
        put("status", "read")
        put("skills", JsonArray(page.map { it.marketRecord(flow, source) }))
        put("count", matches.size)
        if (offset + page.size < matches.size) put("next_offset", offset + page.size)
    }
}

private fun ImportCandidate.marketRecord(flow: SkillImportFlow, source: String, preview: Boolean = false) = buildJsonObject {
    put("candidate_id", marketId())
    put("revision", marketRevision(source, treeHash))
    put("name", name)
    marketText(display, 180)?.let { put("display", it) }
    marketText(meta.description, 220)?.let { put("description", it) }
    put("file_count", files.size)
    put("installable", blocked == null)
    put("warnings", JsonArray(warnings.map(::JsonPrimitive)))
    if (preview) {
        marketText(path, 400)?.let { put("path", it) }
        meta.license?.let { marketText(it, 200) }?.let { put("license", it) }
        put("dependencies", JsonArray(flow.installs(this@marketRecord).take(12).mapNotNull { marketText(it, 160) }.map(::JsonPrimitive)))
        val body = marketText(markdown, 5000)
        body?.let { put("preview", it) }
        if (body == null) put("preview_redacted", true)
    }
}

private fun ImportCandidate.marketId(): String = PersonalSkills.fingerprint("$path\u0000$name")

private fun ImportCandidate.marketRevision(source: String, treeHash: String): String =
    PersonalSkills.fingerprint(listOf(source, path, name, treeHash).joinToString("\u0000"))

private data class InstalledMarketRevision(val treeHash: String, val status: SkillStatus, val createdAt: Long)

private fun PersonalSkills.marketRevision(name: String): InstalledMarketRevision? {
    val skill = get(name) ?: return null
    val attachments = files(name).associateWith { readFile(name, it) ?: byteArrayOf() }
    val hash = installedContentHash(skill.markdown, attachments)
    return InstalledMarketRevision(hash, skill.status, skill.createdAt)
}

private fun installedContentHash(markdown: String, attachments: Map<String, ByteArray>) =
    SkillTree.hash(attachments + (ImportCandidate.SKILL_FILE to markdown.toByteArray(Charsets.UTF_8)))

private fun marketText(text: String, limit: Int): String? =
    if (SensitiveFilter.hit(text) == null) Untrusted.wrapWithin(text, limit) else null

private fun marketFailure(status: String) = buildJsonObject {
    put("ok", false)
    put("status", status)
}

private val MARKET_HASH = Regex("[a-f0-9]{64}")

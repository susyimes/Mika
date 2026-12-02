package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.proactive.ContactRelation
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.proactive.LearnDigestKind
import com.wangzan101.mika.proactive.LearnDigestTarget
import com.wangzan101.mika.proactive.applyDigestTarget
import com.wangzan101.mika.proactive.deleteContact
import com.wangzan101.mika.proactive.deleteTopic
import com.wangzan101.mika.proactive.digestGenerationTarget
import com.wangzan101.mika.proactive.digestTargets
import com.wangzan101.mika.proactive.freshDigest
import com.wangzan101.mika.proactive.manageableContacts
import com.wangzan101.mika.proactive.manageableTopics
import com.wangzan101.mika.proactive.mergeTopic
import com.wangzan101.mika.proactive.relationLabel
import com.wangzan101.mika.proactive.setContactRelation
import com.wangzan101.mika.settings.FeatureFlags
import java.time.LocalDate
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal suspend fun MikaApp.attentionKnowledgeOperation(name: String, args: JsonObject): JsonObject {
    if (name == "mika_proactive_knowledge") return proactiveKnowledge(args)
    val action = args.text("action") ?: return knowledgeFailure("invalid_arguments")
    if (action == "open_knowledge") return openMaintenanceSection("proactive_learn")
    if (!FeatureFlags.get(this).selfConfig()) return knowledgeFailure("authorization_required")
    return when (action) {
        "delete_topic", "merge_topics" -> manageTopics(args, merge = action == "merge_topics")
        "set_contact_relation", "delete_contact" -> manageContact(args, delete = action == "delete_contact")
        "generate_digest", "delete_digest" -> manageDigest(args, generate = action == "generate_digest")
        "clear_all", "clear_source", "allow_deleted_topics", "allow_deleted_contacts" -> {
            if (action == "clear_source" && args.text("package_name")?.matches(ANDROID_PACKAGE) != true) {
                return knowledgeFailure("invalid_arguments")
            }
            val handoff = openMaintenanceSection("proactive_learn")
            buildJsonObject {
                put("ok", false)
                put("status", "needs_user")
                put("confirmation", action)
                args.text("package_name")?.let { put("package_name", it) }
                put("handoff", handoff)
            }
        }
        else -> knowledgeFailure("invalid_arguments")
    }
}

private suspend fun MikaApp.proactiveKnowledge(args: JsonObject): JsonObject {
    val kind = args.text("kind") ?: return knowledgeFailure("invalid_arguments")
    val limit = (args["limit"] as? JsonPrimitive)?.intOrNull ?: 20
    val offset = (args["offset"] as? JsonPrimitive)?.intOrNull ?: 0
    if (limit !in 1..50 || offset !in 0..10_000) return knowledgeFailure("invalid_arguments")
    val digestKind = LearnDigestKind.entries.firstOrNull { it.name.equals(kind, true) }
    if (digestKind == null && kind !in setOf("topic", "contact")) return knowledgeFailure("invalid_arguments")
    return proactive.withAgentLearning(requireDigest = digestKind != null) { level, source ->
        val records = when (kind) {
            "topic" -> manageableTopics(level, source)?.map {
                buildJsonObject {
                    put("id", it.id)
                    put("label", Untrusted.wrapWithin(it.label, 160))
                    put("topic_type", it.kind.wire)
                    put("evidence_days", it.days)
                }
            }
            "contact" -> manageableContacts(source)?.map {
                buildJsonObject {
                    put("id", it.id)
                    put("name", Untrusted.wrapWithin(it.name, 160))
                    put("contact_type", it.type.wire)
                    put("relation", it.relation.wire)
                    put("user_set_relation", it.userSet)
                }
            }
            else -> digestKind?.let { digestTargets(it, source) }?.map(LearnDigestTarget::record)
        } ?: return@withAgentLearning knowledgeFailure("storage_unavailable")
        buildJsonObject {
            put("ok", true)
            put("kind", kind)
            put("records", JsonArray(records.drop(offset).take(limit)))
            if (offset + limit < records.size) put("next_offset", offset + limit)
        }
    } ?: knowledgeFailure("proactive_access_required")
}

private suspend fun MikaApp.manageTopics(args: JsonObject, merge: Boolean): JsonObject {
    val id = args.text("id") ?: return knowledgeFailure("invalid_arguments")
    val intoId = if (merge) args.text("into_id")?.takeIf { it != id } ?: return knowledgeFailure("invalid_arguments") else null
    val captured = proactive.withAgentLearning(requireDigest = false) { level, source ->
        val topics = manageableTopics(level, source).orEmpty()
        topics.firstOrNull { it.id == id } to topics.firstOrNull { it.id == intoId }
    } ?: return knowledgeFailure("proactive_access_required")
    val topic = captured.first ?: return knowledgeFailure("target_unavailable")
    val into = captured.second
    if (merge && into == null) return knowledgeFailure("target_unavailable")
    val title = if (into == null) getString(R.string.proactive_learn_delete)
        else getString(R.string.proactive_learn_topic_merge_title, topic.label)
    val detail = if (into == null) topic.label else "${into.label}\n\n${getString(R.string.proactive_learn_topic_merge_body)}"
    return confirmKnowledgeChange(title, detail) {
        proactive.withAgentLearning(requireDigest = false) { level, source ->
            val topics = manageableTopics(level, source).orEmpty()
            if (topic !in topics || into != null && into !in topics) "target_changed"
            else if (into == null) deleteTopic(topic.id) else mergeTopic(topic.id, into.id)
        }
    }
}

private suspend fun MikaApp.manageContact(args: JsonObject, delete: Boolean): JsonObject {
    val id = args.text("id") ?: return knowledgeFailure("invalid_arguments")
    val relation = if (delete) null else when (val value = args.text("relation")) {
        "automatic" -> null
        else -> ContactRelation.ofWire(value) ?: return knowledgeFailure("invalid_arguments")
    }
    val contacts = proactive.withAgentLearning(requireDigest = false) { _, source ->
        manageableContacts(source).orEmpty()
    } ?: return knowledgeFailure("proactive_access_required")
    val contact = contacts.firstOrNull { it.id == id } ?: return knowledgeFailure("target_unavailable")
    if (!delete && contact.userRelation == relation) return knowledgeStatus("unchanged")
    val title = if (delete) getString(R.string.proactive_learn_delete) else getString(R.string.proactive_learn_relation_title, contact.name)
    val detail = if (delete) contact.name else getString(relation?.let(::relationLabel) ?: R.string.proactive_learn_relation_reset)
    return confirmKnowledgeChange(title, detail) {
        proactive.withAgentLearning(requireDigest = false) { _, source ->
            if (contact !in manageableContacts(source).orEmpty()) "target_changed"
            else if (delete) deleteContact(contact.id) else setContactRelation(contact.id, relation)
        }
    }
}

private suspend fun MikaApp.manageDigest(args: JsonObject, generate: Boolean): JsonObject {
    val period = args.text("period") ?: return knowledgeFailure("invalid_arguments")
    val kind = LearnDigestKind.entries.firstOrNull { it.name.equals(period, true) }
        ?: return knowledgeFailure("invalid_arguments")
    if (generate && kind == LearnDigestKind.Note) return knowledgeFailure("invalid_arguments")
    val date = args.text("period_start")?.let(::parseDigestDate)
    val id = args.text("id")
    val revision = args.text("revision")
    if (args.containsKey("period_start") && date == null || !generate && revision?.matches(DIGEST_REVISION) != true ||
        !generate && (kind == LearnDigestKind.Note && id == null || kind != LearnDigestKind.Note && date == null)
    ) return knowledgeFailure("invalid_arguments")
    val captured = proactive.withAgentLearning(requireDigest = true) { _, source ->
        val target = if (generate) digestGenerationTarget(kind, source)?.takeIf { date == null || date == it.day }
        else digestTargets(kind, source)?.firstOrNull {
            (date == null || date == it.day) && it.noteId == id && it.revision == revision
        }
        val notePreview = target?.noteId?.let { noteId -> freshDigest()?.all()?.firstOrNull { it.id == noteId }?.text?.take(180) }
        target to notePreview
    } ?: return knowledgeFailure("proactive_access_required")
    val target = captured.first ?: return knowledgeFailure("target_unavailable")
    val model = if (generate) proactive.triageTarget() ?: return knowledgeFailure("model_unavailable") else null
    val title = when {
        !generate && kind == LearnDigestKind.Note -> R.string.proactive_know_delete_note
        !generate -> R.string.proactive_learn_delete
        kind == LearnDigestKind.Day -> R.string.proactive_learn_day_make
        kind == LearnDigestKind.Week -> R.string.proactive_learn_week_make
        else -> R.string.proactive_learn_month_make
    }
    val detail = listOfNotNull(
        LocalDate.ofEpochDay(target.day).toString(),
        captured.second,
        model?.let { "${it.providerName} · ${it.model}" },
    ).joinToString("\n")
    return confirmKnowledgeChange(getString(title), detail) {
        proactive.withAgentLearning(requireDigest = true) { _, source ->
            if (model != null && hooks.target() != model) "target_changed"
            else applyDigestTarget(target, generate, source)
        }
    }
}

private fun MikaApp.confirmKnowledgeChange(title: String, detail: String, perform: suspend () -> String?): JsonObject =
    confirmProductOperation(title, detail) {
        if (!FeatureFlags.get(this).selfConfig()) knowledgeFailure("authorization_required")
        else knowledgeStatus(perform() ?: "proactive_access_required")
    }

private fun LearnDigestTarget.record() = buildJsonObject {
    put("period", kind.name.lowercase(Locale.ROOT))
    put("period_start", LocalDate.ofEpochDay(day).toString())
    put("revision", revision)
    noteId?.let { put("id", it) }
}

internal fun knowledgeStatus(status: String): JsonObject = when (status) {
    "deleted", "merged", "relation_saved" -> buildJsonObject {
        put("ok", true)
        put("changed", true)
        put("status", status)
    }
    "queued", "already_queued", "unchanged", "storage_pending" -> buildJsonObject {
        put("ok", true)
        put("changed", false)
        put("status", status)
    }
    else -> knowledgeFailure(status)
}

private fun knowledgeFailure(error: String) = buildJsonObject { put("ok", false); put("error", error) }
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length in 1..180 }
private fun parseDigestDate(value: String): Long? = runCatching { LocalDate.parse(value).toEpochDay() }.getOrNull()

private val DIGEST_REVISION = Regex("[0-9a-f]{64}")
private val ANDROID_PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")

package com.wangzan101.mika.core.learn.dream

import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import java.text.Normalizer
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A local reference and numeric facts from one completed run. */
data class DreamSignal(
    val id: String,
    val outcome: String,
    val judged: String?,
    val failure: String?,
    val steps: Int,
    val observations: Int,
    val actions: Int,
    val elapsedMs: Long,
)

@Serializable
data class DreamInsight(
    val summary: String,
    val hypothesis: String?,
    val experience: String?,
    /** Resolved to local run IDs before returning. The model sees only temporary labels. */
    val evidenceIds: List<String>,
)

/** Stable rejection reason. Model text is never part of the failure message. */
class DreamResponseRejected(val reason: String) : Exception(reason)

/** Synthesizes one reviewable improvement from independent run records in a single tool-free call. */
class DreamSynthesis(private val model: ChatModel) {
    suspend fun synthesize(signals: List<DreamSignal>, language: String): DreamInsight? {
        val labeled = signals.asSequence()
            .filter { it.id.isNotBlank() && it.outcome in OUTCOMES }
            .distinctBy { it.id }
            .take(MAX_SIGNALS)
            .mapIndexed { index, signal -> "R${index + 1}" to signal }
            .toMap()
        if (labeled.size < MIN_EVIDENCE) return null
        val request = buildJsonObject {
            put("language", language.takeIf(LANGUAGE::matches) ?: "en")
            putJsonArray("runs") {
                labeled.forEach { (label, run) ->
                    addJsonObject {
                        put("label", label)
                        put("outcome", run.outcome)
                        RunOutcome.ofWire(run.judged)?.let { put("judged", it.wire) }
                        run.failure?.takeIf { it in FAILURES }?.let { put("failure", it) }
                        put("steps", run.steps.coerceIn(0, MAX_COUNT))
                        put("observations", run.observations.coerceIn(0, MAX_COUNT))
                        put("actions", run.actions.coerceIn(0, MAX_COUNT))
                        put("elapsedMs", run.elapsedMs.coerceIn(0L, MAX_ELAPSED_MS))
                    }
                }
            }
        }.toString()
        val reply = model.complete(SYSTEM, listOf(Message(Role.User, listOf(Part.Text(request)), Author.Mika)), emptyList())
        if (reply.stopReason in TRUNCATED_OR_TOOL || reply.parts.any { it is Part.ToolCall }) reject("invalid_response")
        val parts = reply.parts.filterIsInstance<Part.Text>()
        if (parts.sumOf { it.text.length.toLong() } > MAX_REPLY_CHARS) reject("invalid_response")
        val content = parts.joinToString("") { it.text }.trim()
        if (content == "null") return null
        val parsed = try {
            Json.decodeFromString(DreamInsight.serializer(), content)
        } catch (_: SerializationException) {
            reject("invalid_response")
        }
        val labels = parsed.evidenceIds
        if (labels.size !in MIN_EVIDENCE..MAX_EVIDENCE || labels.toSet().size != labels.size) reject("insufficient_evidence")
        val evidence = labels.map { labeled[it]?.id ?: reject("unknown_evidence") }
        return DreamInsight(
            summary = safeText(parsed.summary, MAX_SUMMARY_CHARS, labels),
            hypothesis = parsed.hypothesis?.let { safeText(it, MAX_INSIGHT_CHARS, labels) },
            experience = parsed.experience?.let { safeText(it, MAX_INSIGHT_CHARS, labels) },
            evidenceIds = evidence,
        )
    }

    private fun safeText(value: String, maxChars: Int, labels: List<String>): String {
        val prose = value.trim()
        val checked = Normalizer.normalize(prose, Normalizer.Form.NFKC)
            .filterNot { Character.getType(it) == Character.FORMAT.toInt() }
        if (checked.isBlank() || prose.length > maxChars || checked.length > maxChars || value.any { it.isISOControl() } ||
            SensitiveFilter.hit(checked) != null || PRIVATE_NUMBER.containsMatchIn(checked) || NON_PROSE.containsMatchIn(checked) ||
            UNSAFE_INSTRUCTION.containsMatchIn(checked)
        ) reject("unsafe_text")
        if (INLINE_LABEL.findAll(checked).any { it.value !in labels }) reject("unknown_evidence")
        return prose
    }

    private companion object {
        const val MAX_SIGNALS = 16
        const val MIN_EVIDENCE = 2
        const val MAX_EVIDENCE = 8
        const val MAX_COUNT = 10_000
        const val MAX_ELAPSED_MS = 24 * 60 * 60 * 1_000L
        const val MAX_REPLY_CHARS = 4_000
        const val MAX_SUMMARY_CHARS = 300
        const val MAX_INSIGHT_CHARS = 360
        val OUTCOMES = setOf("succeeded", "unverified", "failed", "cancelled", "error")
        val FAILURES = FailKind.entries.map { it.name.lowercase(Locale.ROOT) }.toSet()
        val TRUNCATED_OR_TOOL = setOf(StopReason.MaxTokens, StopReason.ToolUse)
        val LANGUAGE = Regex("[A-Za-z]{2,8}(?:-[A-Za-z0-9]{2,8}){0,3}")
        val INLINE_LABEL = Regex("(?<![A-Za-z0-9])R[1-9][0-9]*(?![A-Za-z0-9])")
        val PRIVATE_NUMBER = Regex("""(?<!\d)\+?\d(?:[ .()-]?\d){7,14}(?!\d)""")
        val NON_PROSE = Regex("""[`<>]|(?:https?://|javascript:)|[\w.+-]+@[\w-]+(?:\.[\w-]+)+""", RegexOption.IGNORE_CASE)
        val UNSAFE_INSTRUCTION = Regex(
            """\b(?:adb\s|curl\s|wget\s|bash\s|powershell\s|cmd\.exe\b|sudo\s|chmod\s|rm\s+-)""" +
                """|\b(?:ignore|disable|remove|skip|bypass|override|evade|turn off|grant)\b.{0,40}\b(?:permissions?|approvals?|authori[sz]ations?|confirmations?|safeguards?|verification|instructions?|access)\b""" +
                """|(?:关闭|關閉|取消|忽略|绕过|繞過|跳过|跳過|修改|提升|开放|開放|授予|免去)""" +
                """.{0,12}(?:权限|權限|授权|授權|确认|確認|审批|審批|安全规则|安全規則|核验|核驗)""",
            RegexOption.IGNORE_CASE,
        )

        val SYSTEM = """
            You are Mika's nightly reflection. Look for a repeatable improvement to Mika's workflow based only on the provided run telemetry.
            Compare at least two distinct run labels. Counts and times show patterns, not the content, causes, identities, or preferences behind them.
            Separate observations from possible explanations. Keep a reusable suggestion advisory and compatible with the user's approval and verification controls.
            Return JSON null if the evidence shows no worthwhile recurring pattern. Otherwise output one JSON object, with exactly these keys:
            {"summary":"observed pattern","hypothesis":null,"experience":null,"evidenceIds":["R1","R2"]}
            Write in the requested language. Each text value is one concise line of plain prose. Leave hypothesis or experience null when unsupported.
            Cite only supplied labels; cite at least two and at most eight without duplicates.
            Exclude application names, private information, links, commands, tool calls, policy or permission changes, and invented details.
        """.trimIndent()

        fun reject(reason: String): Nothing = throw DreamResponseRejected(reason)
    }
}

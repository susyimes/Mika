package com.wangzan101.mika.agent

import com.wangzan101.mika.chat.ui.ChatTarget
import com.wangzan101.mika.core.remote.RunRecordExport
import com.wangzan101.mika.task.ui.TaskReportExport
import java.net.URI

/** Local navigation and user-driven document export links. */
internal sealed interface MikaResourceLink {
    data class Run(val id: String) : MikaResourceLink
    data class Report(val id: String, val export: TaskReportExport.Format? = null) : MikaResourceLink
    data class Replay(val id: String, val screenshotId: Int? = null) : MikaResourceLink
    data class Plan(val id: String) : MikaResourceLink
    data class Files(val conversationId: String) : MikaResourceLink
    data class MiniApp(val id: String) : MikaResourceLink
    data class Task(val conversationId: String, val runId: String? = null) : MikaResourceLink
    data class Chat(val conversationId: String, val position: ChatTarget? = null) : MikaResourceLink

    fun url(): String = "$PREFIX" + when (this) {
        is Run -> "run/$id"
        is Report -> "run/$id/report" + (export?.let { "/export/${it.extension}" } ?: "")
        is Replay -> "run/$id/replay" + (screenshotId?.let { "/$it" } ?: "")
        is Plan -> "plan/$id"
        is Files -> "files/$conversationId"
        is MiniApp -> "app/$id"
        is Task -> "task/$conversationId" + (runId?.let { "/$it" } ?: "")
        is Chat -> "chat/$conversationId" + when (val target = position) {
            is ChatTarget.Message -> "/message/${target.turnIndex}" + (target.steerIndex?.let { "/$it" } ?: "")
            is ChatTarget.Files -> "/files/${target.turnIndex}"
            else -> ""
        }
    }

    companion object {
        private const val PREFIX = "mika://local/"
        private val id = Regex("[A-Za-z0-9_-]{1,128}")

        fun parse(url: String): MikaResourceLink? {
            if (!url.startsWith(PREFIX) || url.length > 400) return null
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (uri.rawAuthority != "local" || uri.rawQuery != null || uri.rawFragment != null) return null
            val parts = uri.rawPath.removePrefix("/").split('/')
            val resource = parts.getOrNull(1)?.takeIf(id::matches) ?: return null
            return when (parts[0]) {
                "run" -> runLink(resource, parts)
                "plan" -> if (parts.size == 2) Plan(resource) else null
                "files" -> if (parts.size == 2) Files(resource) else null
                "app" -> if (parts.size == 2) MiniApp(resource) else null
                "task" -> when (parts.size) {
                    2 -> Task(resource)
                    3 -> parts[2].takeIf(id::matches)?.let { Task(resource, it) }
                    else -> null
                }
                "chat" -> when (parts.size) {
                    2 -> Chat(resource)
                    4, 5 -> chatPosition(parts)?.let { Chat(resource, it) }
                    else -> null
                }
                else -> null
            }
        }

        private fun runLink(id: String, parts: List<String>): MikaResourceLink? {
            if (parts.size == 2) return Run(id)
            if (!RunRecordExport.RUN_ID.matches(id)) return null
            return when (parts[2]) {
                "report" -> when {
                    parts.size == 3 -> Report(id)
                    parts.size == 5 && parts[3] == "export" ->
                        TaskReportExport.Format.entries.find { it.extension == parts[4] }?.let { Report(id, it) }
                    else -> null
                }
                "replay" -> when (parts.size) {
                    3 -> Replay(id)
                    4 -> parts[3].takeIf { it.all { digit -> digit in '0'..'9' } }?.toIntOrNull()?.let { Replay(id, it) }
                    else -> null
                }
                else -> null
            }
        }

        private fun chatPosition(parts: List<String>): ChatTarget? {
            val turn = parts[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return when (parts[2]) {
                "files" -> if (parts.size == 4) ChatTarget.Files(turn) else null
                "message" -> {
                    val steer = if (parts.size == 5) parts[4].toIntOrNull()?.takeIf { it >= 0 } ?: return null else null
                    ChatTarget.Message(turn, steer)
                }
                else -> null
            }
        }
    }
}

package com.wangzan101.mika.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext

/**
 * 删掉一个项目会连带什么:有多少条对话、多少个运行中或排队中的任务、绑在这些对话上的定时任务数(定时计划保留),
 * 以及项目外、由这些对话派活开的子对话数(保留,删完回到对话列表里)。
 */
data class ProjectDeleteImpact(val conversations: Int, val runningTasks: Int, val schedules: Int, val keptChildren: Int = 0)

internal data class ProjectRemovalSnapshot(
    val project: Project,
    val memberIds: Set<String>,
    val activeIds: Set<String>,
    val scheduleIds: Map<String, Set<String>>,
    val keptChildIds: Set<String>,
)

internal enum class ProjectRemovalResult { Deleted, StaleScope, TasksStillRunning, CleanupFailed, DeleteFailed }

/**
 * 删掉一个项目:停掉项目内所有对话在跑或排队的任务并等它们收尾,删除项目内对话历史和项目定义,
 * 然后删除项目共享工作区(`p-<projectId>`)并清理对应导入记录。定时计划保留。
 */
class ProjectDeleter(
    private val projects: ProjectStore,
    private val conversations: ConversationStore,
    private val active: StateFlow<List<String>>,
    private val cancelTasks: (conversationId: String) -> Unit,
    private val schedulesOf: (conversationId: String) -> List<String>,
    private val deleteProjectWorkspace: suspend (projectId: String) -> Unit,
    private val stopWaitMs: Long = 15_000,
    private val io: CoroutineContext = Dispatchers.IO,
    private val forgetRemoteTasks: (String) -> Unit = {},
    private val onDeleted: suspend (projectId: String, conversationIds: List<String>) -> Unit = { _, _ -> },
) {
    fun impact(projectId: String): ProjectDeleteImpact {
        val memberIds = memberConversationIds(projectId)
        val memberSet = memberIds.toSet()
        val runningCount = active.value.count { it in memberSet }
        val scheduleCount = memberIds.sumOf { id -> runCatching { schedulesOf(id).size }.getOrDefault(0) }
        val kept = memberIds.flatMap { id -> runCatching { conversations.deskChildren(id) }.getOrDefault(emptyList()) }.toSet() - memberSet
        return ProjectDeleteImpact(memberIds.size, runningCount, scheduleCount, kept.size)
    }

    suspend fun delete(projectId: String) {
        performDeletion(projectId, expected = null, beforeDelete = {})
    }

    internal fun removalSnapshot(projectId: String): ProjectRemovalSnapshot? = removalSnapshot(projectId, emptySet())

    private fun removalSnapshot(projectId: String, alreadyKnown: Set<String>): ProjectRemovalSnapshot? {
        val project = projects.get(projectId) ?: return null
        val members = (memberConversationIds(projectId) + alreadyKnown.filter { conversations.projectId(it) == projectId }).toSet()
        return ProjectRemovalSnapshot(
            project = project,
            memberIds = members,
            activeIds = active.value.filter { it in members }.toSet(),
            scheduleIds = members.associateWith { schedulesOf(it).toSet() },
            keptChildIds = members.flatMap { conversations.deskChildren(it) }.toSet() - members,
        )
    }

    internal suspend fun deleteApproved(expected: ProjectRemovalSnapshot, beforeDelete: (Set<String>) -> Unit): ProjectRemovalResult =
        performDeletion(expected.project.id, expected, beforeDelete)

    private suspend fun performDeletion(
        projectId: String,
        expected: ProjectRemovalSnapshot?,
        beforeDelete: (Set<String>) -> Unit,
    ): ProjectRemovalResult {
        val memberIds = withContext(io) {
            if (expected == null) memberConversationIds(projectId).toSet()
            else removalSnapshot(projectId)?.takeIf { it == expected }?.memberIds
        } ?: return ProjectRemovalResult.StaleScope
        val activeMembers = active.value.filter { it in memberIds }
        if (expected != null && activeMembers.toSet() != expected.activeIds) return ProjectRemovalResult.StaleScope
        if (activeMembers.isNotEmpty()) {
            activeMembers.forEach(cancelTasks)
            withTimeoutOrNull(stopWaitMs) { active.first { current -> current.none { it in memberIds } } }
        }
        val (deletedIds, result) = withContext(io) {
            // 停完任务后重新收集一次成员(期间可能有新落盘的旁文件)，然后删记录与项目定义
            val allMembers = memberIds + memberConversationIds(projectId)
            if (expected != null) {
                val current = removalSnapshot(projectId, memberIds)
                if (current == null || current.copy(activeIds = expected.activeIds) != expected || allMembers != memberIds) {
                    return@withContext emptyList<String>() to ProjectRemovalResult.StaleScope
                }
                if (current.activeIds.isNotEmpty()) return@withContext emptyList<String>() to ProjectRemovalResult.TasksStillRunning
            }
            beforeDelete(allMembers)
            for (id in allMembers) {
                forgetRemoteTasks(id)
                conversations.delete(id)
            }
            projects.delete(projectId)
            allMembers.toList() to if (projects.get(projectId) == null) ProjectRemovalResult.Deleted else ProjectRemovalResult.DeleteFailed
        }
        if (result != ProjectRemovalResult.Deleted) return result
        var cleanupComplete = true
        try {
            deleteProjectWorkspace(projectId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            cleanupComplete = false
        }
        try {
            onDeleted(projectId, deletedIds)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            cleanupComplete = false
        }
        return if (cleanupComplete) ProjectRemovalResult.Deleted else ProjectRemovalResult.CleanupFailed
    }

    /**
     * 项目里的对话:存下了首轮、旁文件指向这个项目的,加上任务在跑或排队、首轮还没存下的。
     * 新对话发出首句时先写 `.project` 旁文件,首轮等任务收尾才写进对话文件,[ConversationStore.list] 里还没有它;
     * 漏掉它,删项目时它的任务不停,收尾时又把对话写回来。
     */
    fun memberConversationIds(projectId: String): List<String> =
        (conversations.list(includeArchived = true).filter { it.projectId == projectId }.map { it.id } +
            active.value.filter { conversations.projectId(it) == projectId }).distinct()
}

package com.wangzan101.mika.chat

import com.wangzan101.mika.core.general.SideChatPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val MAX_SIDE_CHATS_PER_RUN = 3

/** 给一次本地聊天回复或任务使用。并行工具调用共用同一个创建限额。 */
internal fun ConversationStore.sideChatPort(): SideChatPort {
    val mutex = Mutex()
    var created = 0
    return SideChatPort { title, message ->
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (created >= MAX_SIDE_CHATS_PER_RUN) return@withLock null
                startSideChat(title, message)?.also { created++ }
            }
        }
    }
}

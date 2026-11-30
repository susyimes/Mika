package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.invalid
import com.wangzan101.mika.core.tool.ok
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/** 保存旁聊及 Mika 的开场消息，成功时返回已保存的会话 ID。 */
fun interface SideChatPort {
    suspend fun start(title: String?, message: String): String?
}

internal object StartSideChat : AgentTool {
    const val NAME = "start_side_chat"
    private const val MAX_TITLE = 80
    private const val MAX_MESSAGE = 4000

    override val verb = Verb.StartSideChat
    override val risk = Risk.Write
    override val offScreen = true
    override val def = ToolDef(NAME, Prompts.tool(NAME), mapOf(
        "message" to str("Opening assistant message for the user, up to $MAX_MESSAGE characters."),
        "title" to str("Optional short topic title, up to $MAX_TITLE characters."),
    ), listOf("message"))

    override fun available(ctx: ToolContext) = ctx.config.sideChats != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution = start(a, ctx.config.sideChats)

    suspend fun fromDesk(args: JsonObject, port: SideChatPort?): ToolExecution {
        if (port == null) return unavailable()
        return try {
            start(Args(def, args), port)
        } catch (e: ArgError) {
            invalid(e)
        }
    }

    private suspend fun start(a: Args, port: SideChatPort?): ToolExecution {
        if (port == null) return unavailable()
        val title = a.str("title", max = MAX_TITLE)?.trim()
        val message = a.str("message", max = MAX_MESSAGE)!!.trim()
        val id = port.start(title, message) ?: return fail("side_chat_not_saved", "The side chat could not be saved.")
        return ok { put("conversationId", id) }
    }

    private fun unavailable() = fail("side_chat_unavailable", "Starting a side chat is unavailable in this run.", recoverable = false)
}

package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.Attendance
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class StartSideChatTest {
    private val request = Part.ToolCall("side", StartSideChat.NAME, """{"message":"有两条可选路线。"}""")

    @Test fun registeredWriteToolReturnsTheSavedSideChatId() = runTest {
        val tools = toolDispatcher(FakeScreen(), sideChats = SideChatPort { title, message ->
            assertEquals(null, title)
            assertEquals("有两条可选路线。", message)
            "side-id"
        })
        val spec = tools.definitions().single { it.name == StartSideChat.NAME }
        assertEquals(StartSideChat.NAME, spec.name)
        assertEquals(JsonPrimitive("not_a_read"), tools.executeRead(request).content["error"])
        assertEquals(JsonPrimitive("side-id"), tools.execute(request, ActionPass()).content["conversationId"])
    }

    @Test fun invalidOpeningMessageDoesNotReachStorage() = runTest {
        val tools = toolDispatcher(FakeScreen(), sideChats = SideChatPort { _, _ -> error("invalid message reached storage") })
        for (args in listOf("{}", """{"message":"   "}""", """{"message":73}""")) {
            val invalid = tools.execute(request.copy(argsJson = args), ActionPass())
            assertEquals(JsonPrimitive("invalid_arguments"), invalid.content["error"])
        }
    }

    @Test fun unattendedAndReadOnlyRunsCannotUseThePort() = runTest {
        val port = SideChatPort { _, _ -> error("disabled run reached storage") }
        val base = RunSpec(RunId("run"), "goal", "thread")
        val restricted = listOf(
            base.copy(readOnly = true),
            base.copy(provenance = RunProvenance(RunOrigin.Ui, Attendance.Unattended)),
            base.copy(provenance = RunProvenance(RunOrigin.Trigger, Attendance.Reachable)),
        )
        for (spec in restricted) {
            val tools = toolDispatcher(FakeScreen(), runSpec = spec, sideChats = port)
            assertFalse(tools.definitions().any { it.name == StartSideChat.NAME })
            assertEquals(JsonPrimitive(false), tools.execute(request, ActionPass()).content["ok"])
        }
    }
}

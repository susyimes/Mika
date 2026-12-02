package com.wangzan101.mika.agent

import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MikaProductApprovalsTest {
    @Test fun callbacksRequireOneMatchingUserApproval() = runTest {
        var invoked = 0
        val approvals = MikaProductApprovals(this) { 0L }
        val requested = approvals.request("Remove item", "Saved item") {
            invoked++
            buildJsonObject { put("ok", true); put("changed", true) }
        }
        val id = (requested["approval_id"] as JsonPrimitive).content
        advanceUntilIdle()
        assertEquals(0, invoked)
        assertEquals(JsonPrimitive("awaiting_user"), approvals.receipt(id)["status"])
        approvals.resolveFromUi("another-request", true)
        assertEquals(0, invoked)
        approvals.resolveFromUi(id, true)
        approvals.resolveFromUi(id, true)
        advanceUntilIdle()
        assertEquals(1, invoked)
        assertNull(approvals.pending.value)
        assertEquals(JsonPrimitive("finished"), approvals.receipt(id)["status"])
    }

    @Test fun declinedAndExpiredRequestsCannotExecute() = runTest {
        var now = 0L
        val approvals = MikaProductApprovals(this) { now }
        fun request(): String =
            (approvals.request("Remove item", "Saved item") { error("unexpected execution") }["approval_id"] as JsonPrimitive).content
        val declined = request()
        approvals.resolveFromUi(declined, false)
        approvals.resolveFromUi(declined, true)
        val expired = request()
        now += 600_000L
        approvals.resolveFromUi(expired, true)
        advanceUntilIdle()
        assertEquals(JsonPrimitive("declined"), approvals.receipt(declined)["status"])
        assertEquals(JsonPrimitive("expired"), approvals.receipt(expired)["status"])
    }

    @Test fun expiredPromptDisappearsWithoutAnotherCall() = runTest {
        val approvals = MikaProductApprovals(this) { testScheduler.currentTime }
        val id = (approvals.request("Review fixture", "Example target") {
            error("unexpected execution")
        }["approval_id"] as JsonPrimitive).content
        assertEquals(id, approvals.pending.value?.id)
        advanceUntilIdle()
        assertNull(approvals.pending.value)
        assertEquals(JsonPrimitive("expired"), approvals.receipt(id)["status"])
    }
}

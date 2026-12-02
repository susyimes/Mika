package com.wangzan101.mika.agent

import com.wangzan101.mika.chat.ui.TodayWorkbenchDiscovery
import com.wangzan101.mika.core.proactive.NoticeHint
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MikaAttentionOperationsTest {
    @Test fun unverifiedLearningChangesRemainPending() {
        for (status in listOf("queued", "storage_pending")) {
            val result = knowledgeStatus(status)
            assertEquals(JsonPrimitive(true), result["ok"])
            assertEquals(JsonPrimitive(false), result["changed"])
            assertEquals(JsonPrimitive(status), result["status"])
        }
        assertEquals(JsonPrimitive(true), knowledgeStatus("deleted")["changed"])
        assertEquals(JsonPrimitive(false), knowledgeStatus("target_changed")["ok"])
    }

    @Test fun discoveryIdentityIsStableForASnapshotAndNeverReturnsItsNotificationKeyOrBody() {
        val hint = NoticeHint("private-os-key", "example.notifications", 200L, "title", "private-body", "reason")
        val discovery = TodayWorkbenchDiscovery(hint, "title", "app", "now", "reason")
        val record = discovery.discoveryRecord()
        assertEquals(discoveryId(hint), record.getValue("discovery_id").jsonPrimitive.content)
        assertEquals(discoveryId(hint), discoveryId(hint.copy(seen = true)))
        assertNotEquals(discoveryId(hint), discoveryId(hint.copy(postedAtMs = 201L)))
        assertNotEquals(discoveryId(hint), discoveryId(hint.copy(packageName = "example.other")))
        assertFalse(record.toString().contains(hint.key))
        assertFalse(record.toString().contains(hint.text))
    }
}

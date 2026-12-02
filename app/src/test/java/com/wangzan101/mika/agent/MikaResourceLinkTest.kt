package com.wangzan101.mika.agent

import com.wangzan101.mika.chat.ui.ChatTarget
import com.wangzan101.mika.task.ui.TaskReportExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MikaResourceLinkTest {
    @Test fun keepsTheExactRecordAndMessagePosition() {
        val links = listOf(
            MikaResourceLink.Run("20261130-090000-mika01"),
            MikaResourceLink.Report("20261130-090000-mika01"),
            MikaResourceLink.Report("20261130-090000-mika01", TaskReportExport.Format.Word),
            MikaResourceLink.Replay("20261130-090000-mika01"),
            MikaResourceLink.Replay("20261130-090000-mika01", 27),
            MikaResourceLink.Plan("weekly-report"),
            MikaResourceLink.Task("chat-123", "run-456"),
            MikaResourceLink.Files("chat-123"),
            MikaResourceLink.Chat("chat-123", ChatTarget.Files(3)),
            MikaResourceLink.Chat("chat-123", ChatTarget.Message(3, 1)),
        )
        links.forEach { assertEquals(it, MikaResourceLink.parse(it.url())) }
    }

    @Test fun rejectsOtherAuthoritiesAndRoutesThatCouldExecuteActions() {
        listOf(
            "https://local/run/run-456",
            "mika://remote/run/run-456",
            "mika://local/plan/weekly-report?op=pause",
            "mika://local/run/../../somewhere",
            "mika://local/run/run-456/report/export/md",
            "mika://local/run/20261130-090000-mika01/report/export/html",
            "mika://local/run/20261130-090000-mika01/report/export/md?target=/sdcard",
            "mika://local/run/20261130-090000-mika01/replay/-1",
            "mika://local/run/20261130-090000-mika01/replay/%31",
            "mika://local/chat/chat-123/files/-1",
            "mika://local/plan/weekly-report/resume",
            "mika://local/files/chat%2fother",
        ).forEach { assertNull(it, MikaResourceLink.parse(it)) }
    }
}

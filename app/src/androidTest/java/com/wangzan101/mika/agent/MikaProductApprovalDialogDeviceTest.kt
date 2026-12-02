package com.wangzan101.mika.agent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.ChineseUi
import com.wangzan101.mika.MikaApp
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaProductApprovalDialogDeviceTest {
    @get:Rule(order = Int.MIN_VALUE) val chinese = ChineseUi()
    @get:Rule val compose = createComposeRule()

    @Test fun cancelAndConfirmHaveDifferentReceiptsAndOnlyConfirmExecutes() {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val completed = AtomicInteger()
        fun request(): String = app.confirmProductOperation("Review fixture", "Example target") {
            completed.incrementAndGet()
            buildJsonObject { put("ok", true); put("changed", true) }
        }.getValue("approval_id").jsonPrimitive.content

        compose.setContent { ProductApprovalDialog(app) }
        val declined = request()
        try {
            compose.onNodeWithText("Example target").assertIsDisplayed()
            assertTrue(app.appAccess.sensitiveUi)
            assertEquals(0, completed.get())
            compose.onNodeWithText("取消").performClick()
            assertEquals(JsonPrimitive("declined"), app.productApprovals.receipt(declined)["status"])
        } finally {
            app.productApprovals.resolveFromUi(declined, false)
        }

        val approved = request()
        try {
            compose.onNodeWithText("Review fixture").assertIsDisplayed()
            assertEquals(0, completed.get())
            compose.onNodeWithText("好").performClick()
            compose.waitUntil(5_000) {
                app.productApprovals.receipt(approved)["status"] == JsonPrimitive("finished")
            }
            assertEquals(1, completed.get())
        } finally {
            app.productApprovals.resolveFromUi(approved, false)
        }
    }
}

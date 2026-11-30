package com.wangzan101.mika.chat.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.R
import com.wangzan101.mika.core.proactive.NoticeHint
import com.wangzan101.mika.ui.theme.MikaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TodayWorkbenchDiscoveryDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun discoveriesAppearWithTheirMetadataAndOpenTheSelectedHint() {
        val first = discovery("parcel", 200L, "Parcel arrived", "Parcel app", "09:30", "Collection closes soon")
        val second = discovery("train", 100L, "Platform changed", "Train app", "09:10", "Departure is today")
        var ui by mutableStateOf(TodayWorkbenchUi())
        var picked: TodayWorkbenchTarget? = null
        compose.setContent {
            MikaTheme(dark = false, reduceMotion = true) {
                TodayWorkbench(
                    ui = ui,
                    onDismiss = {},
                    onPick = { picked = it },
                    onRecords = {},
                    onAllTasks = {},
                )
            }
        }

        compose.onNodeWithTag("today-workbench-discoveries").assertDoesNotExist()
        compose.runOnIdle { ui = TodayWorkbenchUi(discoveries = listOf(first, second)) }
        compose.onNodeWithTag("today-workbench-discoveries").assertIsDisplayed()
        for (discovery in listOf(first, second)) {
            val reason = compose.activity.getString(R.string.notice_hint_reason, discovery.reason)
            for (text in listOf(discovery.title, discovery.source, discovery.time, reason)) {
                compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
            }
        }

        compose.onNodeWithTag("today-workbench-discovery-train").performClick()
        compose.runOnIdle { assertEquals(TodayWorkbenchTarget.Discovery(second.hint), picked) }
    }

    private fun discovery(key: String, postedAtMs: Long, title: String, source: String, time: String, reason: String) =
        TodayWorkbenchDiscovery(
            NoticeHint(key, "test.$key", postedAtMs, title, "", reason), title, source, time, reason,
        )
}

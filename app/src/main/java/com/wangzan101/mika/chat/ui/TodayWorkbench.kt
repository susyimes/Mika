package com.wangzan101.mika.chat.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.ui.components.DirectionalIcon
import com.wangzan101.mika.ui.components.MikaLogo
import com.wangzan101.mika.ui.components.lazyListScrollbar
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import com.wangzan101.mika.ui.theme.WordmarkWeight

@Composable
internal fun TodayWorkbench(
    ui: TodayWorkbenchUi,
    modifier: Modifier = Modifier,
    onDismiss: () -> Unit,
    onPick: (TodayWorkbenchTarget) -> Unit,
    onRecords: () -> Unit,
    onAllTasks: () -> Unit,
) {
    val colors = MikaTheme.colors
    Column(
        modifier.fillMaxHeight().fillMaxWidth().background(colors.bg)
            .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.navigationBars))
            .testTag("today-workbench"),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 14.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MikaLogo(32.dp, corner = 9.dp)
            Text(
                stringResource(R.string.today_workbench_title), Modifier.weight(1f),
                style = MikaType.Title.copy(fontWeight = WordmarkWeight), color = colors.ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Box(
                Modifier.size(38.dp).clip(CircleShape).background(colors.fill)
                    .clickable(role = Role.Button, onClick = onDismiss).testTag("today-workbench-close"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(MikaIcons.Close, stringResource(R.string.collapse), Modifier.size(18.dp), tint = colors.ink)
            }
        }
        val list = rememberLazyListState()
        LazyColumn(Modifier.fillMaxWidth().weight(1f).lazyListScrollbar(list), state = list) {
            workbenchSection("pending", R.string.today_workbench_pending, ui.pending, onPick)
            if (ui.pending.isEmpty()) {
                item("empty-pending") {
                    Text(
                        stringResource(R.string.today_workbench_no_pending),
                        Modifier.padding(start = 24.dp, end = 24.dp, bottom = 6.dp),
                        style = MikaType.Hint, color = colors.ink2,
                    )
                }
            }
            if (ui.plans.isNotEmpty()) workbenchSection("plan", R.string.today_workbench_due_plans, ui.plans, onPick)
            if (ui.recent.isNotEmpty()) workbenchSection("recent", R.string.today_workbench_important_results, ui.recent, onPick)
            if (ui.discoveries.isNotEmpty()) {
                item("heading-discovery") {
                    Box(Modifier.testTag("today-workbench-discoveries").semantics(mergeDescendants = true) { heading() }) {
                        SectionLabel(stringResource(R.string.today_workbench_discoveries))
                    }
                }
                items(ui.discoveries, key = { "discovery-${it.hint.key}" }) { discovery ->
                    WorkbenchDiscoveryEntry(discovery) { onPick(TodayWorkbenchTarget.Discovery(discovery.hint)) }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            DrawerFooterEntry(MikaIcons.Clock, stringResource(R.string.today_workbench_records), "today-workbench-records", onRecords)
            DrawerFooterEntry(MikaIcons.ListChecks, stringResource(R.string.chat_menu_tasks), "today-workbench-all-tasks", onAllTasks)
        }
    }
}

@Composable
private fun WorkbenchDiscoveryEntry(discovery: TodayWorkbenchDiscovery, onClick: () -> Unit) {
    val colors = MikaTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(NavShape)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("today-workbench-discovery-${discovery.hint.key}")
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(MikaIcons.Bell, null, Modifier.size(14.dp), tint = colors.ink3)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(discovery.title, style = ConversationTitle, color = colors.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    discovery.source, Modifier.weight(1f, fill = false), style = ConversationTime, color = colors.ink2,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text("·", style = ConversationTime, color = colors.ink2)
                Text(discovery.time, style = ConversationTime, color = colors.ink2, maxLines = 1)
            }
            if (discovery.reason.isNotBlank()) {
                Text(
                    stringResource(R.string.notice_hint_reason, discovery.reason), style = ConversationTime,
                    color = colors.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DirectionalIcon(MikaIcons.Chevron, null, Modifier.size(12.dp), tint = colors.ink3)
    }
}

private fun LazyListScope.workbenchSection(
    key: String,
    @StringRes title: Int,
    rows: List<TodayWorkbenchRow>,
    onPick: (TodayWorkbenchTarget) -> Unit,
) {
    item("heading-$key") { SectionLabel(stringResource(title)) }
    items(rows, key = { "$key-${it.id}" }) { row ->
        WorkbenchEntry(row, "today-workbench-$key-${row.id}") { onPick(row.target) }
    }
}

@Composable
private fun WorkbenchEntry(row: TodayWorkbenchRow, tag: String, onClick: () -> Unit) {
    val colors = MikaTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(NavShape)
            .clickable(role = Role.Button, onClick = onClick).testTag(tag)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
            when (row.tone) {
                TodayWorkbenchTone.Warn -> Box(Modifier.size(7.dp).background(colors.warnSolid, CircleShape))
                TodayWorkbenchTone.Normal -> Box(Modifier.size(7.dp).background(colors.ink3, CircleShape))
                TodayWorkbenchTone.Good -> Box(
                    Modifier.size(14.dp).background(colors.okSoft, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Icon(MikaIcons.Check, null, Modifier.size(10.dp), tint = colors.ok) }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.title, style = ConversationTitle, color = colors.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (row.subtitle.isNotEmpty()) {
                Text(
                    row.subtitle, style = ConversationTime,
                    color = if (row.tone == TodayWorkbenchTone.Warn) colors.warn else colors.ink2,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DirectionalIcon(MikaIcons.Chevron, null, Modifier.size(12.dp), tint = colors.ink3)
    }
}

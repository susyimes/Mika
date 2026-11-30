package com.wangzan101.mika.task.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ui.workbenchOutcome
import com.wangzan101.mika.core.run.record.RunSummary
import com.wangzan101.mika.i18n.uiLocale
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.ui.components.EmptyNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.SubPage
import com.wangzan101.mika.ui.theme.MikaIcons
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 最近保留的运行记录。点一项进入现有的运行过程页。 */
@Composable
internal fun RunHistoryScreen(store: RunStore, onBack: () -> Unit, onOpenRun: (String) -> Unit) {
    val history by produceState<List<RunSummary>?>(null, store) {
        value = withContext(Dispatchers.IO) {
            store.list().filter { it.endedAtMs != null }.sortedByDescending { it.endedAtMs }
        }
    }
    val locale = uiLocale()
    val dateTime = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale) }
    SubPage(stringResource(R.string.today_workbench_records), onBack, modifier = Modifier.testTag("workbench-run-history")) {
        val rows = history
        when {
            rows == null -> EmptyNote(stringResource(R.string.loading))
            rows.isEmpty() -> EmptyNote(stringResource(R.string.today_workbench_no_records))
            else -> GroupCard {
                rows.forEachIndexed { index, run ->
                    ListRow(
                        icon = MikaIcons.Clock,
                        title = run.goal,
                        subtitle = dateTime.format(Date(run.endedAtMs ?: run.startedAtMs)),
                        first = index == 0,
                        detail = stringResource(workbenchOutcome(run)),
                        onClick = { onOpenRun(run.id) },
                        modifier = Modifier.testTag("workbench-history-${run.id}"),
                        titleMaxLines = 2,
                    )
                }
            }
        }
    }
}

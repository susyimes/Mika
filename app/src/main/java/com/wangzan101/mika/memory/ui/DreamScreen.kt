package com.wangzan101.mika.memory.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.uiLocale
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.EmptyNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.RowActions
import com.wangzan101.mika.ui.components.SubPage
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DreamScreen(app: MikaApp, onBack: () -> Unit) {
    val dream = remember(app) { app.dream }
    val state by dream.stateChanges.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    val locale = uiLocale()
    val date = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale) }

    fun change(block: () -> Int?) {
        if (busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                feedback = withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                feedback = R.string.memory_not_changed
            } finally {
                busy = false
            }
        }
    }

    SubPage(stringResource(R.string.dream_title), onBack) {
        val status = feedback ?: dreamStatus(state.lastResult) ?:
            R.string.chat_paused.takeIf { state.enabled && !state.active }
        GroupCard(note = status?.let { stringResource(it) }) {
            ListRow(null, stringResource(R.string.dream_daily), stringResource(R.string.dream_daily_subtitle), first = true) {
                MikaSwitch(
                    state.enabled,
                    { on ->
                        change {
                            val result = dream.setEnabled(on)
                            if (result.enabled == on) null else dreamStatus(result.lastResult) ?: R.string.memory_not_changed
                        }
                    },
                    modifier = Modifier.testTag("dream-enabled"),
                    enabled = !busy,
                )
            }
            state.nextRunAtMs?.let {
                Text(
                    stringResource(R.string.dream_next, date.format(Date(it))),
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                    style = MikaType.Caption,
                    color = MikaTheme.colors.ink3,
                )
            }
            if (state.enabled) {
                RowActions {
                    MikaButton(stringResource(R.string.dream_run_now), {
                        change {
                            val result = dream.requestRun()
                            if (result == "queued" || result == "already_queued") null
                            else dreamStatus(result) ?: R.string.dream_failed
                        }
                    }, modifier = Modifier.testTag("dream-queue"), size = ButtonSize.Small,
                        enabled = state.active && !busy && state.lastResult != "queued")
                }
            }
        }
        GroupLabel(stringResource(R.string.dream_reports))
        if (state.reports.isEmpty()) EmptyNote(stringResource(R.string.dream_empty))
        for (report in state.reports) {
            val insight = report.insight
            GroupCard(modifier = Modifier.testTag("dream-report-${report.id}")) {
                ListRow(null, insight.summary, date.format(Date(report.createdAtMs)), first = true)
                insight.hypothesis?.let { ListRow(null, stringResource(R.string.dream_hypothesis), it) }
                insight.experience?.let {
                    ListRow(null, stringResource(R.string.dream_experience), it)
                    when (report.review) {
                        "pending" -> RowActions {
                            MikaButton(stringResource(R.string.dream_accept), {
                                change { if (dream.review(report.id, approve = true) == "accepted") null else R.string.memory_not_changed }
                            }, size = ButtonSize.Small, enabled = !busy)
                            MikaButton(stringResource(R.string.no_thanks), {
                                change { if (dream.review(report.id, approve = false) == "dismissed") null else R.string.memory_not_changed }
                            }, kind = ButtonKind.Tonal, size = ButtonSize.Small, enabled = !busy)
                        }
                        "accepted" -> ListRow(null, stringResource(R.string.dream_accepted))
                        "dismissed" -> ListRow(null, stringResource(R.string.dream_ignored))
                        else -> Unit
                    }
                }
                if (insight.evidenceIds.isNotEmpty()) {
                    SelectionContainer {
                        ListRow(null, stringResource(R.string.dream_evidence), insight.evidenceIds.joinToString("\n"))
                    }
                }
            }
        }
    }
}

private fun dreamStatus(status: String?): Int? = when (status) {
    "queued", "already_queued" -> R.string.dream_queued
    "disabled", "paused" -> R.string.chat_paused
    "model_unavailable" -> R.string.proactive_triage_no_model
    "model_changed" -> R.string.dream_model_changed
    "no_new_evidence" -> R.string.dream_waiting
    "no_result" -> R.string.dream_no_result
    "retry_later", "schedule_unavailable", "response_rejected", "failed" -> R.string.dream_failed
    else -> null
}

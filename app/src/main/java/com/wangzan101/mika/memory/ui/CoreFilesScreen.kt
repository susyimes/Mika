package com.wangzan101.mika.memory.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.house.CoreFileDocument
import com.wangzan101.mika.core.house.CoreFileEntry
import com.wangzan101.mika.core.house.CoreFiles
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.EmptyNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.RowActions
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.SubPage
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CoreFilesScreen(files: CoreFiles, onBack: () -> Unit) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val name = selected
    if (name != null) {
        CoreFileScreen(files, name, onBack = { selected = null })
        return
    }

    var refresh by remember { mutableIntStateOf(0) }
    val entries by produceState<List<CoreFileEntry>?>(null, files, refresh) {
        value = coreFileIo { files.list() }.orEmpty()
    }
    SubPage(stringResource(R.string.core_files_title), onBack) {
        val current = entries
        when {
            current == null -> EmptyNote(stringResource(R.string.loading))
            current.isEmpty() -> {
                EmptyNote(stringResource(R.string.core_files_unavailable))
                MikaButton(stringResource(R.string.retry), { refresh++ }, kind = ButtonKind.Tonal, size = ButtonSize.Small)
            }
            else -> GroupCard {
                current.forEachIndexed { index, entry ->
                    ListRow(null, entry.name, stringResource(coreFileMode(entry.editable)), first = index == 0,
                        onClick = { selected = entry.name }, modifier = Modifier.testTag("core-file-${entry.name}")) {
                        RowChevron()
                    }
                }
            }
        }
    }
}

private enum class DiscardFor { Back, Reload }

@Composable
private fun CoreFileScreen(files: CoreFiles, name: String, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var document by remember(name) { mutableStateOf<CoreFileDocument?>(null) }
    var draft by rememberSaveable(name) { mutableStateOf("") }
    var original by rememberSaveable(name) { mutableStateOf("") }
    var revision by rememberSaveable(name) { mutableStateOf<String?>(null) }
    var loading by remember(name) { mutableStateOf(true) }
    var saving by remember(name) { mutableStateOf(false) }
    var refresh by remember(name) { mutableIntStateOf(0) }
    var message by remember(name) { mutableStateOf<Int?>(null) }
    var discard by remember(name) { mutableStateOf<DiscardFor?>(null) }
    val dirty = revision != null && original != draft

    fun load(item: CoreFileDocument) {
        draft = item.text
        original = item.text
        revision = item.revision
    }

    LaunchedEffect(files, name, refresh) {
        loading = true
        val item = coreFileIo { files.read(name) }
        document = item
        if (item != null && (!dirty || refresh > 0)) load(item)
        message = if (item == null) R.string.core_files_unavailable else null
        loading = false
    }

    fun reload() {
        if (dirty) discard = DiscardFor.Reload else refresh++
    }

    fun close() {
        if (saving) return
        if (dirty) discard = DiscardFor.Back else onBack()
    }

    fun save() {
        val expected = revision ?: return
        if (!dirty || saving || document?.editable != true) return
        val text = draft
        saving = true
        message = null
        scope.launch {
            try {
                val result = coreFileIo { files.save(name, expected, text) }
                val saved = result?.takeIf { it.status == "saved" }?.document
                if (saved != null) {
                    document = saved
                    load(saved)
                    message = R.string.models_key_saved
                } else {
                    message = when (result?.status) {
                        "revision_conflict" -> R.string.core_files_stale
                        "read_only" -> R.string.folder_grant_readonly
                        "too_large" -> R.string.core_files_too_large
                        "sensitive" -> R.string.core_files_sensitive
                        else -> R.string.call_instructions_failed
                    }
                }
            } finally {
                saving = false
            }
        }
    }

    BackHandler(onBack = ::close)
    SubPage(name, onBack = ::close) {
        val entry = document
        when {
            loading -> EmptyNote(stringResource(R.string.loading))
            entry == null -> {
                EmptyNote(stringResource(R.string.core_files_unavailable))
                MikaButton(stringResource(R.string.retry), ::reload, kind = ButtonKind.Tonal, size = ButtonSize.Small)
            }
            else -> {
                GroupCard {
                    ListRow(null, stringResource(coreFileMode(entry.editable)), first = true)
                    val style = MikaType.Body.copy(fontFamily = FontFamily.Monospace, color = MikaTheme.colors.ink)
                    if (entry.editable) {
                        val conflict = message == R.string.core_files_stale
                        MikaTextField(
                            draft,
                            {
                                if (it.length > CoreFiles.MAX_TEXT_BYTES || it.toByteArray(Charsets.UTF_8).size > CoreFiles.MAX_TEXT_BYTES) {
                                    if (!conflict) message = R.string.core_files_too_large
                                } else {
                                    draft = it
                                    if (!conflict) message = null
                                }
                            },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("core-file-text"),
                            enabled = !saving,
                            textStyle = style,
                            minLines = 8,
                            maxLines = 24,
                        )
                        message?.let {
                            Text(stringResource(it), Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                                color = MikaTheme.colors.ink3, style = MikaType.Caption)
                        }
                        RowActions(Modifier.padding(top = 12.dp)) {
                            MikaButton(stringResource(R.string.save), ::save,
                                modifier = Modifier.testTag("core-file-save"), size = ButtonSize.Small, enabled = dirty && !saving && !conflict)
                            if (conflict) {
                                MikaButton(stringResource(R.string.refresh), ::reload, kind = ButtonKind.Tonal, size = ButtonSize.Small)
                            }
                        }
                    } else {
                        SelectionContainer {
                            Text(entry.text, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), style = style)
                        }
                    }
                }
            }
        }
    }
    discard?.let { intent ->
        MikaDialog(
            onDismissRequest = { discard = null },
            title = { Text(stringResource(R.string.core_files_discard)) },
            confirmButton = {
                TextButton({
                    discard = null
                    if (intent == DiscardFor.Back) onBack() else refresh++
                }) { Text(stringResource(R.string.teach_discard)) }
            },
            dismissButton = { TextButton({ discard = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private fun coreFileMode(editable: Boolean) =
    if (editable) R.string.core_files_editable else R.string.folder_grant_readonly

private suspend fun <T> coreFileIo(block: () -> T): T? = try {
    withContext(Dispatchers.IO) { block() }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

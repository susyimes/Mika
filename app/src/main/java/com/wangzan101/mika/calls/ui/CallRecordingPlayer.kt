package com.wangzan101.mika.calls.ui

import android.media.MediaPlayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.MikaButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.Context
import java.io.File

/** 通话记录里的录音操作(#820);由设置页从 [com.wangzan101.mika.calls.CallRecordings] 接上。 */
internal class CallRecordingAccess(
    val exists: (String) -> Boolean,
    /** 解密成缓存目录里的临时 WAV;播完删。 */
    val open: (String, File) -> File?,
    val delete: suspend (String) -> Unit,
)

/** The UI and Agent both use the controller belonging to the expanded history row. */
internal object CallRecordingPlaybackHost {
    private val rows = MutableStateFlow<Map<String, CallRecordingPlayback>>(emptyMap())

    fun attach(id: String, playback: CallRecordingPlayback) {
        rows.value = rows.value + (id to playback)
    }

    fun detach(id: String, playback: CallRecordingPlayback) {
        if (rows.value[id] === playback) rows.value = rows.value - id
    }

    fun current(id: String): CallRecordingPlayback? = rows.value[id]

    suspend fun await(id: String): CallRecordingPlayback = checkNotNull(rows.first { id in it }[id])
}

internal class CallRecordingPlayback(context: Context, private val id: String, private val access: CallRecordingAccess) {
    private val cache = context.cacheDir
    private var player: MediaPlayer? = null
    private var audio: File? = null
    private var generation = 0L
    private var closed = false
    var present by mutableStateOf(access.exists(id))
        private set
    var playing by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set

    suspend fun play(mayPlay: () -> Boolean = { true }): Boolean {
        if (closed || !present || !mayPlay()) return false
        if (playing) return true
        if (loading) return false
        val caller = currentCoroutineContext()
        val request = ++generation
        loading = true
        return withContext(NonCancellable) {
            var target: File? = null
            try {
                val file = withContext(Dispatchers.IO) {
                    runCatching {
                        val wav = File.createTempFile("call-recording-", ".wav", cache)
                        target = wav
                        access.open(id, wav)
                    }.getOrNull()
                }
                caller.ensureActive()
                if (file == null) {
                    present = access.exists(id)
                    return@withContext false
                }
                if (closed || request != generation || !mayPlay() || !access.exists(id)) return@withContext false
                val live = MediaPlayer()
                val started = runCatching {
                    live.setDataSource(file.path)
                    live.setOnCompletionListener { if (player === it) stop() }
                    live.setOnErrorListener { source, _, _ ->
                        if (player === source) stop()
                        true
                    }
                    live.prepare()
                    live.start()
                }.isSuccess
                if (started) {
                    audio = file
                    player = live
                    playing = true
                } else {
                    live.release()
                }
                started
            } finally {
                loading = false
                target?.takeUnless { it == audio }?.delete()
            }
        }
    }

    fun stop(): Boolean {
        val changed = playing || loading
        generation++
        player?.let {
            runCatching { it.stop() }
            it.release()
        }
        player = null
        audio?.delete()
        audio = null
        playing = false
        return changed
    }

    suspend fun delete() {
        stop()
        access.delete(id)
        present = access.exists(id)
    }

    fun close() {
        closed = true
        stop()
    }
}

/** 播放 / 停止、删除录音。播放时先解密到缓存目录,停下或离开页面就删掉临时文件。 */
@Composable
internal fun CallRecordingPlayer(id: String, access: CallRecordingAccess) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playback = remember(id) { CallRecordingPlayback(context, id, access) }
    DisposableEffect(playback) {
        CallRecordingPlaybackHost.attach(id, playback)
        onDispose {
            CallRecordingPlaybackHost.detach(id, playback)
            playback.close()
        }
    }
    if (!playback.present) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        MikaButton(
            text = stringResource(if (playback.playing) R.string.calls_recording_stop else R.string.calls_recording_play),
            onClick = {
                if (playback.playing) playback.stop()
                else scope.launch { playback.play() }
            },
            enabled = !playback.loading,
            kind = ButtonKind.Tonal,
            size = ButtonSize.Small,
            modifier = Modifier.weight(1f).testTag("call-record-recording-play"),
        )
        MikaButton(
            text = stringResource(R.string.calls_recording_delete),
            onClick = { scope.launch { playback.delete() } },
            kind = ButtonKind.Text,
            size = ButtonSize.Small,
            modifier = Modifier.weight(1f).testTag("call-record-recording-delete"),
        )
    }
}

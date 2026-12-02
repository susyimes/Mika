package com.wangzan101.mika.files.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.MainThread
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.record.DetailedTraces
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class FolderGrantRequest { Launched, Busy, Unavailable }

@MainThread
internal fun attachAgentFolderGrantPicker(activity: ComponentActivity) {
    if (DetailedTraces.supportedBuild) AgentFolderGrantPicker.attach(activity)
}

/** Opens the same picker as the settings page. Only Android can return a new grant. */
@MainThread
internal fun MikaApp.requestFolderGrant(write: Boolean, existing: GrantedFolderFiles.Grant? = null): FolderGrantRequest =
    AgentFolderGrantPicker.request(this, write, existing)

internal fun matchingFolderGrant(target: Uri?, write: Boolean, result: Pair<Uri, Int>?): Pair<Uri, Int>? =
    result?.takeIf {
        target == null || (target == it.first && (!write || it.second and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0))
    }

private object AgentFolderGrantPicker {
    private data class Pickers(
        val activity: ComponentActivity,
        val read: ActivityResultLauncher<Uri?>,
        val write: ActivityResultLauncher<Uri?>,
    )

    private class Request(val app: MikaApp, val write: Boolean, val target: Uri?, private val flags: FeatureFlags) {
        @Volatile private var invalidated = false
        private val stopWatching = flags.watchSelfPermissions { invalidated = true }
        var delivered = false

        fun allowed() = !invalidated && flags.selfOperate() && flags.selfConfig()

        fun close() {
            invalidated = true
            stopWatching()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pickers: Pickers? = null
    private var pending: Request? = null

    fun attach(activity: ComponentActivity) {
        val registry = activity.activityResultRegistry
        // Stable keys restore an outstanding picker through Activity recreation.
        val read = registry.register("mika_agent_folder_read", activity, FolderGrantPicker(write = false)) { result ->
            receive(write = false, result)
        }
        val write = registry.register("mika_agent_folder_write", activity, FolderGrantPicker(write = true)) { result ->
            receive(write = true, result)
        }
        pickers = Pickers(activity, read, write)
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (pickers?.activity !== activity) return
                pickers = null
                if (!activity.isChangingConfigurations) {
                    pending?.takeUnless { it.delivered }?.let(::finish)
                }
            }
        })
    }

    fun request(app: MikaApp, write: Boolean, existing: GrantedFolderFiles.Grant?): FolderGrantRequest {
        val flags = FeatureFlags.get(app)
        if (!DetailedTraces.supportedBuild || !flags.selfOperate() || !flags.selfConfig()) {
            return FolderGrantRequest.Unavailable
        }
        if (pending != null) return FolderGrantRequest.Busy
        val ui = pickers?.takeIf { it.activity === app.foreground.resumedActivity() } ?: return FolderGrantRequest.Unavailable
        val request = Request(app, write, existing?.uri, flags)
        pending = request
        if (!request.allowed()) {
            finish(request)
            return FolderGrantRequest.Unavailable
        }
        return try {
            (if (write) ui.write else ui.read).launch(request.target)
            FolderGrantRequest.Launched
        } catch (_: ActivityNotFoundException) {
            finish(request)
            FolderGrantRequest.Unavailable
        } catch (_: IllegalStateException) {
            finish(request)
            FolderGrantRequest.Unavailable
        }
    }

    private fun receive(write: Boolean, result: Pair<Uri, Int>?) {
        val request = pending?.takeIf { it.write == write && !it.delivered } ?: return
        val grant = matchingFolderGrant(request.target, request.write, result)
        if (grant == null || !request.allowed()) {
            finish(request)
            return
        }
        request.delivered = true
        scope.launch {
            try {
                val persisted = withContext(Dispatchers.IO) {
                    if (!request.allowed()) return@withContext true
                    runCatching { GrantedFolderFiles(request.app).authorize(grant.first, grant.second) }.isSuccess
                }
                if (!persisted) Toast.makeText(request.app, R.string.folder_grant_error, Toast.LENGTH_SHORT).show()
            } finally {
                finish(request)
            }
        }
    }

    private fun finish(request: Request) {
        request.close()
        if (pending === request) pending = null
    }
}

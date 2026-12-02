package com.wangzan101.mika.calls.ui

import android.content.Context
import android.content.Intent
import com.wangzan101.mika.ui.MainActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

internal enum class CallSettingsTarget { AUTO_ANSWER, RECORDING, SUMMARY, HISTORY }

/** Navigation is handled by the same settings workspace that normally draws these controls. */
internal object CallSettingsHandoff {
    class Request(val target: CallSettingsTarget, val recordId: String?) {
        val opened = CompletableDeferred<Unit>()
    }

    private val pending = MutableStateFlow<Request?>(null)
    val requests = pending.asStateFlow()

    suspend fun open(context: Context, target: CallSettingsTarget, recordId: String? = null): Boolean {
        val request = Request(target, recordId)
        if (!pending.compareAndSet(null, request)) return false
        return try {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_CALLS, true))
            withTimeoutOrNull(3000L) { request.opened.await() } != null
        } catch (_: android.content.ActivityNotFoundException) {
            false
        } finally {
            pending.compareAndSet(request, null)
        }
    }
}

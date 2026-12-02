package com.wangzan101.mika.agent

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.ui.components.MikaDialog
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class ProductApproval(val id: String, val title: String, val detail: String)

/** A model can only request a confirmation. The app's button is the sole acceptance path. */
internal class MikaProductApprovals(
    private val scope: CoroutineScope,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Request(val ui: ProductApproval, val expiresAt: Long, val perform: suspend () -> JsonObject)
    private data class Receipt(val state: String, val result: JsonObject? = null)

    private val _pending = MutableStateFlow<ProductApproval?>(null)
    val pending = _pending.asStateFlow()
    private var request: Request? = null
    private var expiryJob: Job? = null
    private var running: String? = null
    private val receipts = linkedMapOf<String, Receipt>()

    @Synchronized
    fun request(title: String, detail: String, perform: suspend () -> JsonObject): JsonObject {
        expire()
        if (request != null || running != null) return approvalFailure("confirmation_busy")
        if (detail.length > 24_000) return approvalFailure("confirmation_detail_too_large")
        val ui = ProductApproval(UUID.randomUUID().toString(), title.take(160), detail)
        request = Request(ui, now() + EXPIRES_MS, perform)
        _pending.value = ui
        expiryJob = scope.launch {
            delay(EXPIRES_MS)
            synchronized(this@MikaProductApprovals) {
                if (request?.ui?.id == ui.id) expire()
            }
        }
        return buildJsonObject {
            put("ok", true)
            put("changed", false)
            put("status", "awaiting_user")
            put("approval_id", ui.id)
        }
    }

    @Synchronized
    fun receipt(id: String): JsonObject {
        expire()
        val receipt = when (id) {
            request?.ui?.id -> Receipt("awaiting_user")
            running -> Receipt("running")
            else -> receipts[id]
        } ?: return approvalFailure("approval_not_found")
        return buildJsonObject {
            put("ok", true)
            put("approval_id", id)
            put("status", receipt.state)
            receipt.result?.let { put("result", it) }
        }
    }

    fun resolveFromUi(id: String, approve: Boolean) {
        val selected = synchronized(this) {
            expire()
            val selected = request?.takeIf { it.ui.id == id } ?: return
            clearRequest()
            if (!approve) {
                remember(id, Receipt("declined"))
                return
            }
            running = id
            selected
        }
        scope.launch {
            val receipt = try {
                selected.perform().let { result ->
                    val success = result["ok"] == kotlinx.serialization.json.JsonPrimitive(true)
                    Receipt(if (success) "finished" else "failed", result)
                }
            } catch (_: CancellationException) {
                Receipt("cancelled")
            } catch (_: Exception) {
                Receipt("failed", approvalFailure("operation_failed"))
            }
            synchronized(this@MikaProductApprovals) {
                running = null
                remember(id, receipt)
            }
        }
    }

    private fun expire() {
        val current = request ?: return
        if (now() < current.expiresAt) return
        clearRequest()
        remember(current.ui.id, Receipt("expired"))
    }

    private fun clearRequest() {
        expiryJob?.cancel()
        expiryJob = null
        request = null
        _pending.value = null
    }

    private fun remember(id: String, receipt: Receipt) {
        receipts[id] = receipt
        if (receipts.size > 32) receipts.remove(receipts.keys.first())
    }

    private companion object {
        const val EXPIRES_MS = 10 * 60_000L
    }
}

internal fun MikaApp.confirmProductOperation(
    title: String, detail: String, perform: suspend () -> JsonObject,
): JsonObject = productApprovals.request(title, detail, perform)

private fun approvalFailure(error: String) = buildJsonObject { put("ok", false); put("error", error) }

@Composable
internal fun ProductApprovalDialog(app: MikaApp) {
    val pending by app.productApprovals.pending.collectAsState()
    val approval = pending ?: return
    DisposableEffect(app.appAccess) {
        val protection = app.appAccess.protectUi()
        onDispose { protection.close() }
    }
    MikaDialog(
        modifier = Modifier.testTag("mika-product-approval"),
        onDismissRequest = { app.productApprovals.resolveFromUi(approval.id, false) },
        title = { Text(approval.title) },
        text = {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                Text(approval.detail)
            }
        },
        confirmButton = {
            TextButton({ app.productApprovals.resolveFromUi(approval.id, true) }) { Text(stringResource(R.string.ok_yes)) }
        },
        dismissButton = {
            TextButton({ app.productApprovals.resolveFromUi(approval.id, false) }) { Text(stringResource(R.string.cancel)) }
        },
    )
}

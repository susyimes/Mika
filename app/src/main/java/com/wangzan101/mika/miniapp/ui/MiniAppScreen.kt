package com.wangzan101.mika.miniapp.ui

import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wangzan101.mika.R
import com.wangzan101.mika.miniapp.MiniApp
import com.wangzan101.mika.miniapp.MiniAppLiveSession
import com.wangzan101.mika.miniapp.MiniAppStore
import com.wangzan101.mika.miniapp.revision
import com.wangzan101.mika.ui.components.EmptyNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.PageBackground
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.SubPage
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import java.io.ByteArrayInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun MiniAppScreen(
    store: MiniAppStore,
    appId: String?,
    onBack: () -> Unit,
    onOpenApp: (String) -> Unit,
) {
    if (appId == null) MiniAppShelf(store, onBack, onOpenApp)
    else key(appId) { MiniAppPage(store, appId, onBack) }
}

private data class MiniAppDeleteTarget(val id: String, val title: String, val revision: String)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MiniAppShelf(store: MiniAppStore, onBack: () -> Unit, onOpenApp: (String) -> Unit) {
    val apps by remember(store) { store.observeSummaries() }.collectAsStateWithLifecycle(initialValue = null)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val deleteLabel = stringResource(R.string.confirm_delete)
    var pendingDelete by remember(store) { mutableStateOf<MiniAppDeleteTarget?>(null) }
    var deleteInFlight by remember(store) { mutableStateOf(false) }

    fun requestDelete(id: String) {
        if (deleteInFlight || pendingDelete != null) return
        deleteInFlight = true
        scope.launch {
            try {
                val target = withContext(Dispatchers.IO) {
                    store.get(id)?.let { MiniAppDeleteTarget(it.id, it.title, it.revision()) }
                }
                if (target == null) Toast.makeText(context, R.string.miniapp_not_found, Toast.LENGTH_SHORT).show()
                else pendingDelete = target
            } finally {
                deleteInFlight = false
            }
        }
    }

    fun confirmDelete(target: MiniAppDeleteTarget) {
        if (deleteInFlight) return
        deleteInFlight = true
        scope.launch {
            try {
                val result = store.delete(target.id, target.revision)
                if (result["ok"] != JsonPrimitive(true)) {
                    val message = when ((result["error"] as? JsonPrimitive)?.content) {
                        "app_not_found" -> R.string.miniapp_not_found
                        "revision_conflict" -> R.string.miniapp_delete_conflict
                        else -> R.string.html_miniapp_delete_failed
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
                pendingDelete = null
            } finally {
                deleteInFlight = false
            }
        }
    }

    SubPage(stringResource(R.string.miniapp_library_title), onBack, modifier = Modifier.testTag("miniapp-shelf")) {
        val saved = apps
        when {
            saved == null -> EmptyNote(stringResource(R.string.loading))
            saved.isEmpty() -> EmptyNote(stringResource(R.string.miniapp_library_empty))
            else -> GroupCard {
                saved.forEachIndexed { index, app ->
                    ListRow(
                        icon = MikaIcons.Apps,
                        emoji = app.emoji,
                        title = app.title,
                        subtitle = app.description,
                        first = index == 0,
                        titleMaxLines = 2,
                        modifier = Modifier.testTag("miniapp-open-${app.id}").combinedClickable(
                            enabled = !deleteInFlight,
                            role = Role.Button,
                            onLongClickLabel = deleteLabel,
                            onLongClick = { requestDelete(app.id) },
                            onClick = { onOpenApp(app.id) },
                        ),
                    ) { RowChevron() }
                }
            }
        }
    }
    pendingDelete?.let { target ->
        MikaDialog(
            onDismissRequest = { if (!deleteInFlight) pendingDelete = null },
            modifier = Modifier.testTag("miniapp-delete-dialog"),
            title = { Text(stringResource(R.string.html_miniapp_delete_title)) },
            text = { Text(stringResource(R.string.html_miniapp_delete_body, target.title)) },
            confirmButton = {
                TextButton(
                    onClick = { confirmDelete(target) },
                    modifier = Modifier.testTag("miniapp-delete-confirm"),
                    enabled = !deleteInFlight,
                ) { Text(deleteLabel, color = MikaTheme.colors.bad) }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDelete = null },
                    modifier = Modifier.testTag("miniapp-delete-cancel"),
                    enabled = !deleteInFlight,
                ) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private data class LoadedApp(val app: MiniApp?)

@Composable
private fun MiniAppPage(store: MiniAppStore, id: String, onBack: () -> Unit) {
    val loaded by produceState<LoadedApp?>(null, store, id) {
        store.observeApp(id).collect { value = LoadedApp(it) }
    }
    val app = loaded?.app
    PageBackground {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            TopBar(app?.title ?: stringResource(R.string.miniapp_library_title), MikaIcons.Back, onBack, stringResource(R.string.back))
            when {
                loaded == null -> EmptyNote(stringResource(R.string.loading))
                app == null -> EmptyNote(stringResource(R.string.miniapp_not_found))
                else -> LiveMiniAppView(app, Modifier.fillMaxWidth().weight(1f).testTag("miniapp-preview"))
            }
        }
    }
}

@Composable
internal fun LiveMiniAppView(app: MiniApp, modifier: Modifier) {
    var generation by remember(app) { mutableStateOf(0) }
    key(app, generation) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                val view = WebView(context)
                createMiniAppWebView(view, app) {
                    MiniAppLiveSession.unmount(view)
                    generation++
                }
                MiniAppLiveSession.mount(app, view)
                view
            },
            onRelease = { view ->
                MiniAppLiveSession.unmount(view)
                view.destroy()
            },
        )
    }
}

private const val ENTRY = "/index.html"
private const val CONTENT_POLICY = "default-src 'none'; " +
    "script-src 'unsafe-inline' 'unsafe-eval' data: blob:; style-src 'unsafe-inline'; " +
    "img-src data: blob:; font-src data: blob:; media-src data: blob:; worker-src blob:; " +
    "connect-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'"

/** Each stored app has its own origin. The only network-shaped response is its local entry document. */
@Suppress("SetJavaScriptEnabled", "DEPRECATION")
internal fun createMiniAppWebView(view: WebView, app: MiniApp, onRendererGone: (() -> Unit)? = null): WebView = view.apply {
    val host = "mika-${app.id}.invalid"
    val document = app.html.toByteArray(Charsets.UTF_8)
    fun isEntry(url: Uri): Boolean =
        url.scheme == "https" && url.host == host && url.port == -1 && url.userInfo == null && url.encodedPath == ENTRY

    contentDescription = app.title
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        setGeolocationEnabled(false)
        allowFileAccess = false
        allowContentAccess = false
        allowFileAccessFromFileURLs = false
        allowUniversalAccessFromFileURLs = false
        blockNetworkLoads = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        useWideViewPort = true
        loadWithOverviewMode = true
    }
    webViewClient = object : WebViewClient() {
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onRendererGone?.invoke() ?: return false
            return true
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !request.isForMainFrame || !isEntry(request.url)

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            if (request.isForMainFrame && request.method == "GET" && isEntry(request.url)) {
                return WebResourceResponse(
                    "text/html", "UTF-8", 200, "OK",
                    mapOf("Content-Security-Policy" to CONTENT_POLICY, "Cache-Control" to "no-store"),
                    ByteArrayInputStream(document),
                )
            }
            return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
        }
    }
    loadUrl("https://$host$ENTRY")
}

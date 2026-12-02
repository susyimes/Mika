package com.wangzan101.mika.miniapp.ui

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.miniapp.MiniApp
import com.wangzan101.mika.miniapp.MiniAppLiveSession
import com.wangzan101.mika.miniapp.revision
import com.wangzan101.mika.miniapp.testMiniApp
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MiniAppWebViewDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun savedPageRunsInteractiveJavaScriptInItsOwnStorageOrigin() = runBlocking<Unit> {
        val first = MiniApp(
            id = UUID.randomUUID().toString(),
            title = "Counter",
            html = """
                <!doctype html><meta charset="utf-8">
                <output id="count">0</output>
                <button id="add" onclick="localStorage.setItem('count', '1'); document.getElementById('count').textContent = '1'">Add</button>
                <script>document.getElementById('count').textContent = localStorage.getItem('count') || '0';</script>
            """.trimIndent(),
            createdAt = 0,
        )
        var selected by mutableStateOf(first)
        lateinit var view: WebView
        compose.setContent {
            val app = selected
            key(app.id) {
                AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                    createMiniAppWebView(WebView(context), app).also { view = it }
                }, onRelease = WebView::destroy)
            }
        }
        compose.waitForIdle()

        awaitPage(view)
        compose.runOnIdle {
            assertTrue(view.settings.javaScriptEnabled)
            assertTrue(view.settings.blockNetworkLoads)
            assertFalse(view.settings.allowContentAccess)
            assertFalse(view.settings.allowFileAccess)
        }
        assertEquals("\"1\"", js(view, "document.getElementById('add').click(); document.getElementById('count').textContent"))
        assertEquals("\"1\"", js(view, "localStorage.getItem('count')"))

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val checks = buildJsonObject {
            putJsonArray("actions") {
                addJsonObject { put("action", "assert_text"); put("selector", "#count"); put("text", "0") }
                addJsonObject { put("action", "click"); put("selector", "#add") }
                addJsonObject { put("action", "assert_text"); put("selector", "#count"); put("text", "1") }
            }
        }
        repeat(2) {
            val preview = testMiniApp(context, first, checks)
            assertEquals(preview.toString(), JsonPrimitive(true), preview["ok"])
        }
        val error = testMiniApp(context, first.copy(html = first.html + "<script>console.error('fixture error')</script>"), buildJsonObject {})
        assertEquals(error.toString(), JsonPrimitive(false), error["ok"])
        assertTrue(error["console"].toString().contains("fixture error"))
        assertEquals("\"1\"", js(view, "localStorage.getItem('count')"))

        val animation = first.copy(html = """
            <!doctype html><output id="status">Ready</output>
            <button id="spin" onclick="requestAnimationFrame(() => requestAnimationFrame(() => {
                document.getElementById('status').textContent = 'Finished';
            }))">Spin</button>
        """.trimIndent())
        val animationResult = testMiniApp(context, animation, buildJsonObject {
            putJsonArray("actions") {
                addJsonObject { put("action", "click"); put("selector", "#spin") }
                addJsonObject { put("action", "wait"); put("ms", 500) }
                addJsonObject { put("action", "assert_text"); put("selector", "#status"); put("text", "Finished") }
            }
        })
        assertEquals(animationResult.toString(), JsonPrimitive(true), animationResult["ok"])

        compose.runOnIdle { selected = first.copy(id = UUID.randomUUID().toString()) }
        compose.waitForIdle()
        awaitPage(view)
        assertEquals("null", js(view, "localStorage.getItem('count')"))

        compose.runOnIdle { selected = first }
        compose.waitForIdle()
        awaitPage(view)
        assertEquals("\"1\"", js(view, "localStorage.getItem('count')"))
        js(view, "localStorage.removeItem('count')")
    }

    @Test fun liveOperationsStayBoundToTheVisibleSavedPageAndProtectFieldContents() = runBlocking<Unit> {
        val app = MiniApp(
            id = UUID.randomUUID().toString(),
            title = "Live counter",
            html = """
                <!doctype html><meta charset="utf-8">
                <p data-mika-private>personal fixture</p>
                <input id="pass" type="password" value="password fixture">
                <input id="count" value="input fixture" aria-label="Counter value">
                <output id="status">Ready</output>
                <button id="add" onclick="document.getElementById('status').textContent='Updated';">Add</button>
            """.trimIndent(),
            createdAt = 0,
        )
        var shown by mutableStateOf(true)
        val activity = compose.activity
        compose.runOnUiThread { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        compose.setContent { if (shown) LiveMiniAppView(app, Modifier.fillMaxSize()) }
        compose.waitForIdle()
        awaitFocusedFixture(activity, app.id)
        val inspect = buildJsonObject { put("op", "inspect") }
        val revision = app.revision()
        val target = withContext(Dispatchers.Main) {
            val target = MiniAppLiveSession.capture(app.id, revision)
                ?: throw AssertionError("The focused fixture rendered but its live session did not register")
            assertEquals(null, MiniAppLiveSession.capture(app.id, "wrong-revision"))
            val inspected = MiniAppLiveSession.perform(target, inspect)
            assertEquals(inspected.toString(), JsonPrimitive(true), inspected["ok"])
            val result = inspected.toString()
            assertTrue(result, result.contains("#add") && result.contains("#count") && result.contains("Ready"))
            assertFalse(result, result.contains("personal fixture") || result.contains("password fixture") || result.contains("input fixture"))
            val blocked = MiniAppLiveSession.perform(target, buildJsonObject {
                put("op", "set_input"); put("selector", "#pass"); put("value", "changed")
            })
            assertEquals(JsonPrimitive("action_unavailable"), blocked["error"])
            val clicked = MiniAppLiveSession.perform(target, buildJsonObject { put("op", "click"); put("selector", "#add") })
            assertEquals(JsonPrimitive("interaction_dispatched"), clicked["status"])
            assertTrue(MiniAppLiveSession.perform(target, inspect).toString().contains("Updated"))
            target
        }
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        withContext(Dispatchers.Main) {
            assertEquals(JsonPrimitive("live_page_unavailable"), MiniAppLiveSession.perform(target, inspect)["error"])
        }
    }

    /** Wait for the fixture itself so product operation failure is asserted immediately. */
    private suspend fun awaitFocusedFixture(activity: ComponentActivity, appId: String) {
        val expectedUrl = "https://mika-$appId.invalid/index.html"
        var lastObserved = "WebView not mounted"
        val ready = withTimeoutOrNull(30_000L) {
            var loaded = false
            while (!loaded) {
                val view = withContext(Dispatchers.Main) {
                    val browser = activity.window.decorView.findWebView() ?: return@withContext null
                    val attached = browser.isAttachedToWindow && browser.isShown && browser.windowVisibility == View.VISIBLE
                    val focused = browser.hasWindowFocus()
                    val url = browser.url
                    lastObserved = "attached and visible=$attached, focused=$focused, url=$url"
                    browser.takeIf { attached && focused && url == expectedUrl }
                }
                if (view != null) {
                    val doc = withTimeoutOrNull(1_500L) {
                        js(view, "document.readyState !== 'loading' && Boolean(document.getElementById('add'))")
                    }
                    loaded = doc == "true"
                    lastObserved += ", fixture DOM ready=$doc"
                }
                if (!loaded) delay(80L)
            }
            true
        }
        assertTrue("Live test WebView was not ready after 30 seconds ($lastObserved)", ready == true)
    }

    private fun View.findWebView(): WebView? {
        if (this is WebView) return this
        if (this is ViewGroup) for (index in 0 until childCount) {
            getChildAt(index).findWebView()?.let { return it }
        }
        return null
    }

    private suspend fun awaitPage(view: WebView) = withTimeout(10_000L) {
        while (js(view, "Boolean(document.getElementById('add'))") != "true") delay(50L)
    }

    private suspend fun js(view: WebView, script: String): String = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            view.evaluateJavascript(script) { result -> if (continuation.isActive) continuation.resume(result) }
        }
    }
}

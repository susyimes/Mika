package com.wangzan101.mika.miniapp.ui

import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.miniapp.MiniApp
import com.wangzan101.mika.miniapp.testMiniApp
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
    @get:Rule val compose = createComposeRule()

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

    private suspend fun awaitPage(view: WebView) = withTimeout(10_000L) {
        while (js(view, "Boolean(document.getElementById('add'))") != "true") delay(50L)
    }

    private suspend fun js(view: WebView, script: String): String = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation -> view.evaluateJavascript(script) { continuation.resume(it) } }
    }
}

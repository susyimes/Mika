package com.wangzan101.mika.miniapp

import android.content.Context
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.miniapp.ui.createMiniAppWebView
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.UUID

private const val MAX_ACTIONS = 12
private const val MAX_SELECTOR_CHARS = 256
private const val MAX_TEXT_CHARS = 1_024
private const val MAX_WAIT_MS = 3_000
private const val MAX_TOTAL_WAIT_MS = 6_000
private const val MAX_CONSOLE_MESSAGES = 12
private const val LOAD_TIMEOUT_MS = 7_000L
private const val RUN_TIMEOUT_MS = 18_000L
private const val MAX_BROWSER_RESULT_CHARS = 24_000
private val diagnosticSlot = Mutex()

/** Uses the same offline renderer as the opened app, with a fresh origin and no user WebView. */
internal suspend fun testMiniApp(context: Context, app: MiniApp, arguments: JsonObject): JsonObject {
    val actions = diagnosticActions(arguments) ?: return diagnosticFailure("invalid_actions")
    return diagnosticSlot.withLock {
        withContext(Dispatchers.Main.immediate) { runPreview(context.applicationContext, app, actions) }
    }
}

private fun diagnosticActions(arguments: JsonObject): List<JsonObject>? {
    val steps = arguments["actions"] ?: return emptyList()
    if (steps !is JsonArray || steps.size > MAX_ACTIONS) return null
    var totalWait = 0
    return steps.map { step ->
        val action = step as? JsonObject ?: return null
        val name = action.string("action") ?: return null
        if (name == "wait") {
            val wait = action.number("ms")?.takeIf { it in 0..MAX_WAIT_MS } ?: return null
            totalWait += wait
            if (totalWait > MAX_TOTAL_WAIT_MS) return null
            return@map buildJsonObject { put("action", name); put("ms", wait) }
        }
        val selector = action.string("selector")?.takeIf { it.isNotBlank() && it.length <= MAX_SELECTOR_CHARS }
            ?: return null
        val requiredText = when (name) {
            "set_input" -> "value"
            "assert_text" -> "text"
            "click", "inspect", "assert_visible" -> null
            else -> return null
        }
        val content = requiredText?.let { action.string(it)?.takeIf { value -> value.length <= MAX_TEXT_CHARS } ?: return null }
        buildJsonObject {
            put("action", name)
            put("selector", selector)
            if (requiredText != null) put(requiredText, content)
        }
    }
}

private suspend fun runPreview(context: Context, app: MiniApp, actions: List<JsonObject>): JsonObject {
    val sandbox = app.copy(id = UUID.randomUUID().toString())
    val origin = "https://mika-" + sandbox.id + ".invalid"
    val profileName = "mika-miniapp-check-" + sandbox.id
    val profiles = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) ProfileStore.getInstance() else null
    val console = PreviewConsole()
    val results = ArrayList<JsonObject>(actions.size)
    var view: WebView? = null
    var rendererGone = false

    fun report(error: String? = null, snapshot: JsonObject? = null) = buildJsonObject {
        put("ok", error == null)
        error?.let { put("error", it) }
        put("actions", JsonArray(results))
        snapshot?.let { put("snapshot", it) }
        put("console", JsonArray(console.messages))
        put("console_errors", console.errors)
    }

    return try {
        val browser = WebView(context).also { view = it }
        if (profiles != null) {
            profiles.getOrCreateProfile(profileName)
            WebViewCompat.setProfile(browser, profileName)
        }
        browser.webChromeClient = console
        val density = context.resources.displayMetrics.density
        val width = (390 * density).roundToInt()
        val height = (800 * density).roundToInt()
        browser.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        browser.layout(0, 0, width, height)
        createMiniAppWebView(browser, sandbox) { rendererGone = true }

        withTimeoutOrNull(RUN_TIMEOUT_MS) {
            val loaded = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                val ready = "return { ready: location.origin === " + JsonPrimitive(origin) +
                    " && document.readyState === 'complete' };"
                while (!rendererGone && browser.evaluate(ready)?.bool("ready") != true) delay(40L)
                !rendererGone
            } ?: false
            if (!loaded) return@withTimeoutOrNull report(if (rendererGone) "renderer_gone" else "load_timeout")

            for (action in actions) {
                if (rendererGone) return@withTimeoutOrNull report("renderer_gone")
                val name = requireNotNull(action.string("action"))
                val result = if (name == "wait") {
                    delay(requireNotNull(action.number("ms")).toLong())
                    buildJsonObject { put("ok", true) }
                } else {
                    browser.evaluate("const step = " + action + ";\n" + ACTION_JS)
                }
                val passed = result?.bool("ok") == true
                results += buildJsonObject {
                    put("action", name)
                    action.string("selector")?.let { put("selector", it) }
                    put("ok", passed)
                    if (!passed) put("error", result?.string("error")?.takeIf { it in ACTION_ERRORS } ?: "no_action_result")
                    (result?.get("element") as? JsonObject)?.let { put("element", protect(it)) }
                }
            }
            val snapshot = browser.evaluate(SNAPSHOT_JS)
            val error = when {
                rendererGone -> "renderer_gone"
                snapshot == null -> "no_snapshot"
                console.errors > 0 || results.any { it.bool("ok") != true } -> "checks_failed"
                else -> null
            }
            report(error, snapshot?.let(::protect))
        } ?: report(if (rendererGone) "renderer_gone" else "preview_timeout")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        report(if (rendererGone) "renderer_gone" else "preview_unavailable")
    } finally {
        // Stop before destroy unless Chromium has already torn down this renderer.
        runCatching { if (!rendererGone) view?.stopLoading() }
        runCatching { view?.destroy() }
        if (profiles != null) runCatching { profiles.deleteProfile(profileName) }
        else runCatching { WebStorage.getInstance().deleteOrigin(origin) }
    }
}

private suspend fun WebView.evaluate(body: String): JsonObject? {
    val script = "(function() {\n" + OBSERVATION_JS + "\n" + body + "\n})()"
    val raw = suspendCancellableCoroutine { continuation ->
        evaluateJavascript(script) { continuation.resume(it) }
    }
    if (raw.isNullOrBlank() || raw.length > MAX_BROWSER_RESULT_CHARS) return null
    return runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
}

private class PreviewConsole : WebChromeClient() {
    private val entries = mutableListOf<Pair<Boolean, JsonObject>>()
    val messages: List<JsonObject> get() = entries.map { it.second }
    var errors = 0
        private set

    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
        val error = message.messageLevel() == ConsoleMessage.MessageLevel.ERROR
        if (error && errors < Int.MAX_VALUE) errors++
        if (entries.size == MAX_CONSOLE_MESSAGES) {
            val replace = if (error) entries.indexOfFirst { !it.first } else -1
            if (replace < 0) return true
            entries.removeAt(replace)
        }
        entries += error to buildJsonObject {
            put("level", message.messageLevel().name.lowercase())
            put("message", Untrusted.wrapWithin(message.message().orEmpty(), 320))
            put("line", message.lineNumber())
        }
        return true
    }

    override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        result.confirm()
        return true
    }

    override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        result.cancel()
        return true
    }

    override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
        result.cancel()
        return true
    }

    override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        result.cancel()
        return true
    }
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull

private fun protect(value: JsonObject): JsonObject = JsonObject(value.mapValues { (key, field) -> protectField(key, field) })

private fun protectField(key: String, field: JsonElement): JsonElement = when (field) {
    is JsonObject -> protect(field)
    is JsonArray -> JsonArray(field.map { protectField(key, it) })
    is JsonPrimitive -> if (field.isString) JsonPrimitive(Untrusted.wrapWithin(field.content, if (key == "visible_text") 1_800 else 260)) else field
}

private fun diagnosticFailure(error: String) = buildJsonObject { put("ok", false); put("error", error) }

private val ACTION_ERRORS = setOf(
    "invalid_selector", "element_not_found", "element_not_visible", "unsupported_input",
    "element_disabled", "assert_text_failed", "interaction_failed",
)

// These functions are fixed. Tool inputs are serialized as JSON values rather than interpolated as code.
private val OBSERVATION_JS = """
    const clipped = (value, n) => String(value ?? "").slice(0, n);
    const visible = (node) => {
        if (!node.getClientRects().length) return false;
        for (let element = node; element; element = element.parentElement) {
            const style = getComputedStyle(element);
            if (style.display === "none" || style.visibility !== "visible" || Number(style.opacity) === 0) return false;
        }
        const bounds = node.getBoundingClientRect();
        return bounds.width > 0 && bounds.height > 0;
    };
    const textOf = (node) => {
        if (node instanceof HTMLInputElement && node.type === "password") return "";
        return node instanceof HTMLInputElement || node instanceof HTMLTextAreaElement
            ? node.value : (node.innerText ?? node.textContent ?? "");
    };
    const selectorFor = (node) => {
        const segments = [];
        for (let el = node; el && segments.length < 8; el = el.parentElement) {
            if (el.id) {
                segments.unshift("#" + CSS.escape(el.id));
                break;
            }
            let index = 1;
            for (let prev = el.previousElementSibling; prev; prev = prev.previousElementSibling) {
                if (prev.localName === el.localName) ++index;
            }
            segments.unshift(el.localName + ":nth-of-type(" + index + ")");
        }
        return segments.join(" > ");
    };
    const describe = (node, detailed) => {
        const bounds = node.getBoundingClientRect();
        const answer = {
            tag: clipped(node.localName, 24),
            selector_hint: clipped(selectorFor(node), 230),
            text: clipped(textOf(node).trim(), detailed ? 230 : 100),
            label: clipped(node.getAttribute("aria-label") || node.getAttribute("placeholder") || "", 100),
            visible: visible(node),
            disabled: Boolean(node.disabled || node.getAttribute("aria-disabled") === "true"),
            x: Math.round(bounds.x), y: Math.round(bounds.y),
            width: Math.round(bounds.width), height: Math.round(bounds.height),
        };
        if (detailed) {
            const style = getComputedStyle(node);
            answer.style = {
                transform: clipped(style.transform, 150), color: clipped(style.color, 40),
                background_color: clipped(style.backgroundColor, 40), font_size: clipped(style.fontSize, 24),
                animation_name: clipped(style.animationName, 72), animation_play_state: clipped(style.animationPlayState, 48),
                transition_duration: clipped(style.transitionDuration, 48),
            };
        }
        return answer;
    };
""".trimIndent()

private val ACTION_JS = """
    let node;
    try { node = document.querySelector(step.selector); }
    catch (error) { return { ok: false, error: "invalid_selector" }; }
    if (!node) return { ok: false, error: "element_not_found" };
    const fail = (error) => ({ ok: false, error, element: describe(node, true) });
    if (step.action === "inspect") return { ok: true, element: describe(node, true) };
    if (!visible(node)) return fail("element_not_visible");
    if (step.action === "assert_visible") return { ok: true, element: describe(node, true) };
    if (step.action === "assert_text") {
        if (!String(textOf(node)).includes(step.text)) return fail("assert_text_failed");
        return { ok: true, element: describe(node, true) };
    }
    if (node.disabled || node.getAttribute("aria-disabled") === "true") return fail("element_disabled");
    try {
        if (step.action === "click") {
            if (typeof node.click === "function") node.click();
            else node.dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true }));
        } else {
            const prototype = node instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype
                : node instanceof HTMLInputElement && !["file", "checkbox", "radio", "button", "submit", "reset", "image", "hidden"].includes(node.type)
                    ? HTMLInputElement.prototype : null;
            if (!prototype) return fail("unsupported_input");
            Object.getOwnPropertyDescriptor(prototype, "value").set.call(node, step.value);
            node.dispatchEvent(new Event("input", { bubbles: true }));
            node.dispatchEvent(new Event("change", { bubbles: true }));
        }
        return { ok: true, element: describe(node, false) };
    } catch (error) { return fail("interaction_failed"); }
""".trimIndent()

private val SNAPSHOT_JS = """
    const controls = [];
    for (const node of document.querySelectorAll(
        "button, input:not([type=hidden]), select, textarea, output, a[href], canvas, svg, [role=button], [aria-live]"
    )) {
        if (!visible(node)) continue;
        controls.push(describe(node, false));
        if (controls.length === 16) break;
    }
    return {
        title: clipped(document.title, 160),
        visible_text: clipped(document.body?.innerText, 1600),
        viewport: { width: innerWidth, height: innerHeight },
        controls,
    };
""".trimIndent()

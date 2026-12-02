package com.wangzan101.mika.miniapp

import android.net.Uri
import android.view.View
import android.webkit.WebView
import androidx.annotation.MainThread
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.screen.observation.Untrusted
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A tool can address only the HTML app view that is attached to Mika's visible window. */
internal object MiniAppLiveSession {
    class Target(val appId: String, val revision: String, view: WebView) {
        private val reference = WeakReference(view)
        internal fun view(): WebView? = reference.get()
    }

    private var active: Target? = null

    private const val SELECTOR_PART = "(?:#[A-Za-z_][A-Za-z0-9_-]{0,60}|[a-z][a-z0-9-]*(?::nth-of-type\\([1-9][0-9]{0,5}\\))?)"
    private val selectorPattern = Regex("$SELECTOR_PART(?: > $SELECTOR_PART){0,10}")

    fun validSelector(value: String): Boolean = value.length in 1..256 && selectorPattern.matches(value)

    @MainThread fun mount(app: MiniApp, view: WebView) {
        active = Target(app.id, app.revision(), view)
    }

    @MainThread fun unmount(view: WebView) {
        if (active?.view() === view) active = null
    }

    @MainThread fun capture(appId: String, revision: String): Target? = active?.takeIf {
        it.appId == appId && it.revision == revision && viewed(it)?.hasWindowFocus() == true
    }

    @MainThread suspend fun perform(target: Target, action: JsonObject): JsonObject {
        // Android may return window focus a frame after the user's approval dialog closes.
        val view = withTimeoutOrNull(1_200L) { focused(target) } ?: return failure("live_page_unavailable")
        val origin = JsonPrimitive("https://mika-${target.appId}.invalid")
        val script = "(function() { const step = $action; const expectedOrigin = $origin;\n$LIVE_ACTION\n})()"
        val raw = withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<String?> { continuation ->
                view.evaluateJavascript(script) { response -> if (continuation.isActive) continuation.resume(response) }
            }
        } ?: return failure("live_page_timeout")
        if (viewed(target) !== view) return failure("live_page_changed")
        if (raw.length > 18_000) return failure("invalid_page_result")
        val response = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return failure("invalid_page_result")
        if (response["ok"] != JsonPrimitive(true)) {
            val error = (response["error"] as? JsonPrimitive)?.content
            return failure(error?.takeIf { it in PAGE_ERRORS } ?: "invalid_page_result")
        }
        val read = action["op"] == JsonPrimitive("inspect")
        val page = if (read) (response["page"] as? JsonObject)?.let(::protectedPage)
            ?: return failure("invalid_page_result") else null
        return buildJsonObject {
            put("ok", true)
            put("status", if (read) "observed" else "interaction_dispatched")
            put("app_id", target.appId)
            put("revision", target.revision)
            page?.let { put("page", it) }
        }
    }

    private suspend fun focused(target: Target): WebView? {
        while (true) {
            val view = viewed(target) ?: return null
            if (view.hasWindowFocus()) return view
            delay(32L)
        }
    }

    private fun viewed(target: Target): WebView? = target.view()?.takeIf { view ->
        if (active !== target || !view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE) return@takeIf false
        val uri = view.url?.let(Uri::parse) ?: return@takeIf false
        uri.scheme == "https" && uri.host == "mika-${target.appId}.invalid" && uri.port == -1 &&
            uri.userInfo == null && uri.encodedPath == "/index.html"
    }

    private fun protectedPage(page: JsonObject): JsonObject = buildJsonObject {
        page.text("text")?.let { put("text", protectedText(it, 2_000)) }
        (page["element"] as? JsonObject)?.let { put("element", control(it)) }
        (page["controls"] as? JsonArray)?.let { rows ->
            put("controls", JsonArray(rows.take(18).mapNotNull { (it as? JsonObject)?.let(::control) }))
        }
    }

    private fun control(value: JsonObject): JsonObject = buildJsonObject {
        value.text("selector")?.takeIf(::validSelector)?.let { put("selector", it) }
        value.text("tag")?.let { put("tag", protectedText(it, 40)) }
        value.text("label")?.let { put("label", protectedText(it, 220)) }
        put("editable", value["editable"] == JsonPrimitive(true))
        put("clickable", value["clickable"] == JsonPrimitive(true))
    }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun protectedText(text: String, limit: Int): String = Untrusted.wrapWithin(Redactor.text(text), limit)

    private fun failure(error: String) = buildJsonObject { put("ok", false); put("error", error) }

    private val PAGE_ERRORS = setOf("page_not_ready", "invalid_selector", "element_not_found", "action_unavailable")
}

private val LIVE_ACTION = """
    if (location.origin !== expectedOrigin || location.pathname !== '/index.html' || document.readyState === 'loading') {
        return {ok: false, error: 'page_not_ready'};
    }
    function visible(el) {
        if (!el || !el.getClientRects().length) return false;
        const style = getComputedStyle(el);
        if (style.visibility !== 'visible' || style.display === 'none' ||
            el.closest('[hidden], [inert], [aria-hidden="true"], [data-mika-private]')) return false;
        for (let node = el; node; node = node.parentElement) {
            if (getComputedStyle(node).opacity === '0') return false;
        }
        return true;
    }
    function editable(el) {
        if (el.disabled || el.readOnly || !el.matches('input, textarea')) return false;
        if (el.matches('input') && !['text','search','number','email','tel','url'].includes(el.type)) return false;
        return !/password|one-time-code|cc-/i.test(el.autocomplete || '');
    }
    function clickable(el) {
        if (el.closest('a, [disabled], [aria-disabled="true"]')) return false;
        return el.matches('button, summary, canvas, [role="button"], [onclick], input[type="checkbox"], input[type="radio"], input[type="button"], input[type="submit"]') &&
            !el.matches('textarea, select, input[type="password"], input[type="file"], input[type="hidden"]');
    }
    function visibleText(root, limit) {
        const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
        let result = '', node, remaining = 1024;
        while (remaining-- > 0 && result.length < limit && (node = walker.nextNode())) {
            const parent = node.parentElement;
            if (!visible(parent) || parent.closest('input, textarea, select, script, style, [contenteditable]')) continue;
            const text = node.textContent.slice(0, limit).trim();
            if (text) result += (result ? '\n' : '') + text;
        }
        return result.slice(0, limit);
    }
    function selectorFor(el) {
        const original = el;
        const parts = [];
        while (el && el !== document.body && parts.length < 10) {
            if (/^[A-Za-z_][A-Za-z0-9_-]{0,60}$/.test(el.id) && document.getElementById(el.id) === el) {
                parts.unshift('#' + el.id);
                const selector = parts.join(' > ');
                return document.querySelector(selector) === original ? selector : '';
            }
            const siblings = el.parentElement ? Array.from(el.parentElement.children).filter(x => x.localName === el.localName) : [];
            if (!/^[a-z][a-z0-9-]*$/.test(el.localName)) return '';
            parts.unshift(el.localName + ':nth-of-type(' + (siblings.indexOf(el) + 1) + ')');
            el = el.parentElement;
        }
        return el === document.body ? 'body > ' + parts.join(' > ') : '';
    }
    function describe(el) {
        const tag = el.localName;
        const isInput = el.matches('input, textarea, select, [contenteditable]');
        const label = el.getAttribute('aria-label') || el.getAttribute('placeholder') || (isInput ? '' : visibleText(el, 220));
        return {tag: tag, selector: selectorFor(el), label: label.trim().slice(0, 220),
            editable: editable(el), clickable: clickable(el)};
    }
    let target;
    if (step.selector) {
        try { target = document.querySelector(step.selector); }
        catch (_) { return {ok: false, error: 'invalid_selector'}; }
        if (!visible(target)) return {ok: false, error: 'element_not_found'};
    }
    if (step.op === 'inspect') {
        if (target) return {ok: true, page: {element: describe(target)}};
        const controls = [];
        for (const el of document.querySelectorAll('button, input, textarea, summary, canvas, [role="button"], [onclick]')) {
            if (!visible(el) || !(clickable(el) || editable(el))) continue;
            const entry = describe(el);
            if (entry.selector) controls.push(entry);
            if (controls.length >= 18) break;
        }
        return {ok: true, page: {text: visibleText(document.body, 2000), controls: controls}};
    }
    if (step.op === 'click' && clickable(target)) {
        target.scrollIntoView({block: 'nearest'});
        target.click();
        return {ok: true};
    }
    if (step.op === 'set_input' && editable(target)) {
        target.scrollIntoView({block: 'nearest'});
        const proto = target.matches('textarea') ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
        Object.getOwnPropertyDescriptor(proto, 'value').set.call(target, step.value);
        target.dispatchEvent(new Event('input', {bubbles: true}));
        target.dispatchEvent(new Event('change', {bubbles: true}));
        return {ok: true};
    }
    return {ok: false, error: 'action_unavailable'};
""".trimIndent()

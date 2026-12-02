package com.wangzan101.mika.agent

import androidx.annotation.StringRes
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.browser.BrowserDownload
import com.wangzan101.mika.browser.BrowserTab
import com.wangzan101.mika.browser.CustomSearchEngine
import com.wangzan101.mika.browser.PageBookmark
import com.wangzan101.mika.browser.RecentPage
import com.wangzan101.mika.browser.SearchEngineSpec
import com.wangzan101.mika.browser.UserBrowser
import com.wangzan101.mika.browser.ui.openDownload
import com.wangzan101.mika.browser.ui.shareDownload
import com.wangzan101.mika.cap.web.WebSites
import com.wangzan101.mika.core.cap.web.WebUrlPolicy
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.self.SelfScreen
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.FeatureFlags
import java.net.URI
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** User-browser actions use the same live WebViews and stores as the Browser screen. */
@Suppress("UNUSED_PARAMETER")
internal suspend fun MikaApp.browserOperation(conversationId: String, name: String, args: JsonObject): JsonObject {
    if (!FeatureFlags.get(this).selfOperate()) return browserFailure("self_operate_required")
    val browser = withContext(Dispatchers.IO) { UserBrowser.of(this@browserOperation) }
    return withContext(Dispatchers.Main.immediate) {
        if (!FeatureFlags.get(this@browserOperation).selfOperate()) return@withContext browserFailure("self_operate_required")
        BrowserOperations(this@browserOperation, browser).call(name, args)
    }
}

private class BrowserOperations(private val app: MikaApp, private val browser: UserBrowser) {
    private val pageInUse get() = browser.loans.current != null || browser.loans.offeredTo != null

    suspend fun call(name: String, args: JsonObject): JsonObject = when (name) {
        "browser_bookmarks" -> page("bookmarks", filtered(browser.bookmarks.entries.value, args, PageBookmark::title, PageBookmark::url), args, ::bookmarkRecord)
        "browser_save_bookmark" -> saveBookmark(args)
        "browser_rename_bookmark" -> renameBookmark(args)
        "browser_remove_bookmark" -> removeBookmark(args)
        "browser_history" -> page("history", filtered(browser.recent.entries.value, args, RecentPage::title, RecentPage::url), args, ::historyRecord)
        "browser_remove_history_page" -> removeHistoryPage(args)
        "browser_clear_history" -> clearHistory()
        "browser_open_record" -> openRecord(args)
        "browser_tabs" -> page("tabs", browser.tabs.value, args, ::tabRecord)
        "browser_new_tab" -> newTab()
        "browser_switch_tab" -> switchTab(args)
        "browser_close_tab" -> closeTab(args)
        "browser_search_engines" -> JsonObject(page("engines", browser.searchEngine.choices.value.all, args, ::engineRecord) +
            ("selected_engine_id" to JsonPrimitive(browser.searchEngine.choices.value.selected.id)))
        "browser_select_search_engine" -> selectEngine(args)
        "browser_add_search_engine" -> addEngine(args)
        "browser_remove_search_engine" -> removeEngine(args)
        "browser_downloads" -> page("downloads", browser.downloads.list(MAX_DOWNLOADS), args, ::downloadRecord)
        "browser_remove_download" -> removeDownload(args)
        "browser_present_download" -> presentDownload(args)
        "browser_sign_out_site" -> signOutSite(args)
        "browser_sign_out_all" -> signOutAll()
        "browser_clear_browsing_data" -> clearData(args)
        else -> browserFailure("unknown_operation")
    }

    private fun bookmark(id: String?): PageBookmark? =
        browser.bookmarks.entries.value.firstOrNull { browserRecordId(it.url) == id }

    private fun history(id: String?): RecentPage? =
        browser.recent.entries.value.firstOrNull { browserRecordId(it.url) == id }

    private fun saveBookmark(args: JsonObject): JsonObject {
        val current = browser.page.value
        val input = args.browserString("url")
        if (input == null && current?.loginFor != null) return browserFailure("sign_in_page")
        val url = input ?: current?.url ?: return browserFailure("no_browser_page")
        if (!validPageUrl(url)) return browserFailure("invalid_url")
        val title = args.browserString("title") ?: current?.takeIf { it.url == url }?.title.orEmpty()
        if (title.length > 300) return browserFailure("invalid_title")
        val id = browserRecordId(url)
        val existing = bookmark(id)
        if (existing != null) return browserOk("unchanged") { put("bookmark", bookmarkRecord(existing)) }
        if (!browser.bookmarks.add(url, title)) return browserFailure("save_failed")
        val saved = bookmark(id) ?: return browserFailure("save_failed")
        return browserOk("saved", changed = true) { put("bookmark", bookmarkRecord(saved)) }
    }

    private fun renameBookmark(args: JsonObject): JsonObject {
        val before = bookmark(args.browserString("bookmark_id")) ?: return browserFailure("bookmark_not_found")
        val title = args.browserString("title")?.takeIf { it.isNotBlank() && it.length <= 300 } ?: return browserFailure("invalid_title")
        if (before.title == title && before.edited) return browserOk("unchanged") { put("bookmark", bookmarkRecord(before)) }
        browser.bookmarks.rename(before.url, title)
        val after = bookmark(browserRecordId(before.url)) ?: return browserFailure("save_failed")
        if (after.title != title || !after.edited) return browserFailure("save_failed")
        return browserOk("renamed", changed = true) { put("bookmark", bookmarkRecord(after)) }
    }

    private fun removeBookmark(args: JsonObject): JsonObject {
        val id = args.browserString("bookmark_id")
        val before = bookmark(id) ?: return browserFailure("bookmark_not_found")
        return confirm(R.string.browser_bookmark_remove, pageLabel(before.url, before.title)) {
            if (bookmark(id) != before) return@confirm browserFailure("record_changed")
            if (browser.bookmarks.remove(before.url) && bookmark(id) == null) browserOk("removed", changed = true)
            else browserFailure("save_failed")
        }
    }

    private fun removeHistoryPage(args: JsonObject): JsonObject {
        val id = args.browserString("history_id")
        val before = history(id) ?: return browserFailure("history_not_found")
        val label = pageLabel(before.url, before.title)
        return confirm(tr(R.string.browser_remove_site, label), tr(R.string.browser_history)) {
            if (history(id) != before) return@confirm browserFailure("record_changed")
            if (browser.recent.remove(before.url) && history(id) == null) browserOk("removed", changed = true)
            else browserFailure("save_failed")
        }
    }

    private fun clearHistory(): JsonObject {
        val before = browser.recent.entries.value
        if (before.isEmpty()) return browserOk("unchanged")
        return confirm(R.string.browser_clear_history_q, tr(R.string.browser_history)) {
            if (browser.recent.entries.value != before) return@confirm browserFailure("record_changed")
            browser.recent.clear()
            if (browser.recent.entries.value.isEmpty()) browserOk("cleared", changed = true)
            else browserFailure("save_failed")
        }
    }

    private fun openRecord(args: JsonObject): JsonObject {
        val id = args.browserString("record_id")
        val kind = args.browserString("source")
        val savedUrl = when (kind) {
            "bookmark" -> bookmark(id)?.url
            "history" -> history(id)?.url
            else -> return browserFailure("invalid_source")
        } ?: return browserFailure("record_not_found")
        if (!validPageUrl(savedUrl)) return browserFailure("invalid_url")
        val destination = Redactor.network(url = savedUrl).url.orEmpty().take(1_000)
        return confirm(R.string.browser_open_url, destination) {
            val url = (if (kind == "bookmark") bookmark(id)?.url else history(id)?.url)
                ?: return@confirm browserFailure("record_changed")
            if (url != savedUrl) return@confirm browserFailure("record_changed")
            if (pageInUse) return@confirm browserFailure("page_in_use")
            if (!app.foreground.visible.value) return@confirm browserFailure("foreground_required")
            if (browser.openInNewTab(url, select = true) != null) return@confirm browserFailure("open_failed")
            app.selfUi.requestOpen(screen = SelfScreen.Browser)
            browserOk("navigation_requested", changed = true) {
                put("tab_id", browser.tabs.value.firstOrNull { it.active }?.id)
            }
        }
    }

    private fun newTab(): JsonObject {
        if (pageInUse) return browserFailure("page_in_use")
        browser.newTab()
        val tab = browser.tabs.value.firstOrNull { it.active } ?: return browserFailure("tab_unavailable")
        return browserOk("created", changed = true) { put("tab", tabRecord(tab)) }
    }

    private fun switchTab(args: JsonObject): JsonObject {
        val tab = findTab(args) ?: return browserFailure("tab_not_found")
        if (tab.active) return browserOk("unchanged") { put("tab", tabRecord(tab)) }
        if (pageInUse) return browserFailure("page_in_use")
        browser.selectTab(tab.id)
        val selected = browser.tabs.value.firstOrNull { it.id == tab.id && it.active } ?: return browserFailure("tab_unavailable")
        return browserOk("selected", changed = true) { put("tab", tabRecord(selected)) }
    }

    private fun closeTab(args: JsonObject): JsonObject {
        val before = findTab(args) ?: return browserFailure("tab_not_found")
        if (pageInUse) return browserFailure("page_in_use")
        return confirm(R.string.browser_close_tab, pageLabel(before.url, before.title)) {
            if (findTab(args)?.url != before.url) return@confirm browserFailure("record_changed")
            if (pageInUse) return@confirm browserFailure("page_in_use")
            browser.closeTab(before.id)
            if (findTab(args) == null) browserOk("closed", changed = true) else browserFailure("close_failed")
        }
    }

    private fun findTab(args: JsonObject): BrowserTab? =
        browser.tabs.value.firstOrNull { it.id == args.browserString("tab_id") }

    private fun selectEngine(args: JsonObject): JsonObject {
        val choices = browser.searchEngine.choices.value
        val engine = choices.all.firstOrNull { it.id == args.browserString("engine_id") } ?: return browserFailure("engine_not_found")
        if (choices.selected.id == engine.id) return browserOk("unchanged") { put("engine", engineRecord(engine)) }
        if (engine !is CustomSearchEngine) return selectEngineNow(engine)
        return confirm(R.string.browser_engine_choose, engineDestination(engine)) {
            if (browser.searchEngine.choices.value.custom.none { it == engine }) return@confirm browserFailure("record_changed")
            selectEngineNow(engine)
        }
    }

    private fun selectEngineNow(engine: SearchEngineSpec): JsonObject {
        val before = browser.searchEngine.choices.value.selected.id
        browser.searchEngine.set(engine)
        if (browser.searchEngine.choices.value.selected.id != engine.id) return browserFailure("save_failed")
        return browserOk(if (before == engine.id) "unchanged" else "selected", changed = before != engine.id) {
            put("engine", engineRecord(engine))
        }
    }

    private fun addEngine(args: JsonObject): JsonObject {
        val name = args.browserString("name")?.takeIf { it.length <= 80 } ?: return browserFailure("invalid_name")
        val template = args.browserString("template")?.takeIf { it.length <= MAX_URL_CHARS && it.startsWith("https://") }
            ?: return browserFailure("invalid_template")
        val engine = CustomSearchEngine.create(name, template) ?: return browserFailure("invalid_template")
        if (!validPageUrl(engine.searchUrl("test"))) return browserFailure("invalid_template")
        return confirm(R.string.browser_engine_custom_add, engineDestination(engine)) {
            browser.searchEngine.choices.value.custom.firstOrNull { it.template == template && it.displayName == name }?.let {
                return@confirm selectEngineNow(it)
            }
            browser.searchEngine.addCustom(engine)
            if (browser.searchEngine.choices.value.selected.id != engine.id) return@confirm browserFailure("save_failed")
            browserOk("added", changed = true) { put("engine", engineRecord(engine)) }
        }
    }

    private fun removeEngine(args: JsonObject): JsonObject {
        val engine = browser.searchEngine.choices.value.custom.firstOrNull { it.id == args.browserString("engine_id") }
            ?: return browserFailure("custom_engine_not_found")
        return confirm(tr(R.string.browser_engine_custom_remove, displayBrowserText(engine.displayName)), engineLabel(engine)) {
            if (engine !in browser.searchEngine.choices.value.custom) return@confirm browserFailure("record_changed")
            browser.searchEngine.removeCustom(engine.id)
            if (browser.searchEngine.choices.value.custom.none { it.id == engine.id }) browserOk("removed", changed = true)
            else browserFailure("save_failed")
        }
    }

    private suspend fun findDownload(args: JsonObject): BrowserDownload? {
        val id = args.browserString("download_id")?.toLongOrNull() ?: return null
        return browser.downloads.list(MAX_DOWNLOADS).firstOrNull { it.id == id }
    }

    private suspend fun removeDownload(args: JsonObject): JsonObject {
        val before = findDownload(args) ?: return browserFailure("download_not_found")
        val cancel = when (args.browserString("action")) {
            "cancel" -> true
            "delete" -> false
            else -> return browserFailure("invalid_action")
        }
        if (before.running != cancel) return browserFailure("download_state_mismatch")
        val title = if (cancel) R.string.browser_download_cancel else R.string.browser_download_delete_q
        return confirm(title, displayBrowserText(before.title)) {
            val current = findDownload(args)
            if (current == null || current.title != before.title || current.running != cancel) return@confirm browserFailure("record_changed")
            val removed = withContext(Dispatchers.IO) { browser.downloads.remove(current.id, expectedRunning = cancel) }
            if (!removed) browserFailure("remove_failed")
            else browserOk(if (cancel) "cancelled" else "removed", changed = true)
        }
    }

    private suspend fun presentDownload(args: JsonObject): JsonObject {
        val before = findDownload(args)?.takeIf { it.done } ?: return browserFailure("download_unavailable")
        val share = when (args.browserString("action")) {
            "open" -> false
            "share" -> true
            else -> return browserFailure("invalid_action")
        }
        return confirm(if (share) R.string.share else R.string.browser_download_done, displayBrowserText(before.title)) {
            val current = findDownload(args) ?: return@confirm browserFailure("record_changed")
            if (current != before) return@confirm browserFailure("record_changed")
            if (!app.foreground.visible.value) return@confirm browserFailure("foreground_required")
            val error = if (share) shareDownload(app, browser.downloads, current, newTask = true)
                else openDownload(app, browser.downloads, current, newTask = true)
            if (error != null) browserFailure("present_failed")
            else browserOk(if (share) "share_chooser_opened" else "viewer_opened")
        }
    }

    private fun signOutSite(args: JsonObject): JsonObject {
        val host = args.browserString("host")?.takeIf { it.length <= 253 } ?: return browserFailure("invalid_host")
        val before = app.webSites.list().firstOrNull { it.host == host } ?: return browserFailure("site_not_found")
        return confirm(R.string.web_sign_out_site, "$host\n${tr(R.string.web_logout_partial)}") {
            if (pageInUse) return@confirm browserFailure("page_in_use")
            if (app.webSites.list().none { it.host == before.host }) return@confirm browserFailure("record_changed")
            val count = WebSites.login(app).logout(host)
            browserOk("sign_out_attempted") {
                put("cookie_count", count)
                put("site_registry_cleared", app.webSites.list().none { it.host == host })
            }
        }
    }

    private fun signOutAll(): JsonObject = confirm(R.string.web_logout_all_q, tr(R.string.web_logout_all_body)) {
        if (pageInUse) return@confirm browserFailure("page_in_use")
        WebSites.logoutAll(app)
        browserOk("clear_requested") { put("site_registry_cleared", app.webSites.list().isEmpty()) }
    }

    private fun clearData(args: JsonObject): JsonObject {
        val history = args.browserBoolean("history")
        val siteData = args.browserBoolean("site_data")
        val cache = args.browserBoolean("cache")
        val detail = listOfNotNull(
            if (history) tr(R.string.browser_history) else null,
            if (siteData) tr(R.string.browser_clear_site_data_sub) else null,
            if (cache) tr(R.string.browser_clear_cache) else null,
        ).joinToString("\n")
        if (detail.isBlank()) return browserFailure("no_data_selected")
        if (history && !siteData && !cache) return clearHistory()
        val before = if (history) browser.recent.entries.value else null
        return confirm(R.string.browser_clear_data, detail) {
            if (pageInUse) return@confirm browserFailure("page_in_use")
            if (before != null && browser.recent.entries.value != before) return@confirm browserFailure("record_changed")
            browser.clearBrowsingData(history, siteData, cache)
            browserOk("clear_requested", changed = before?.isNotEmpty() == true && browser.recent.entries.value.isEmpty()) {
                if (history) put("history_cleared", browser.recent.entries.value.isEmpty())
                if (siteData) put("site_registry_cleared", app.webSites.list().isEmpty())
            }
        }
    }

    private fun confirm(@StringRes title: Int, detail: String, perform: suspend () -> JsonObject): JsonObject =
        confirm(tr(title), detail, perform)

    private fun confirm(title: String, detail: String, perform: suspend () -> JsonObject): JsonObject =
        app.confirmProductOperation(title, detail) {
            withContext(Dispatchers.Main.immediate) {
                if (!FeatureFlags.get(app).selfOperate()) browserFailure("self_operate_required") else perform()
            }
        }

    private fun engineRecord(item: SearchEngineSpec): JsonObject = buildJsonObject {
        put("engine_id", item.id)
        put("name", Untrusted.wrap(displayBrowserText(item.displayName)))
        put("custom", item is CustomSearchEngine)
        put("selected", item.id == browser.searchEngine.choices.value.selected.id)
        put("site", WebUrlPolicy.host(item.searchUrl("test")))
    }
}

private const val MAX_URL_CHARS = 4_096
private const val MAX_DOWNLOADS = 500

private fun validPageUrl(url: String): Boolean {
    if (url.length > MAX_URL_CHARS || WebUrlPolicy.checkNavigable(url) != null) return false
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    return uri.rawUserInfo == null && uri.rawAuthority?.contains('@') == false
}

// Keep URL lookups opaque even for small query values that could be guessed offline.
private val browserIdKey by lazy { SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "HmacSHA256") }

private fun browserRecordId(url: String): String = Mac.getInstance("HmacSHA256").apply { init(browserIdKey) }
    .doFinal(url.trim().substringBefore('#').toByteArray()).joinToString("") { "%02x".format(it) }

private fun displayBrowserText(text: String): String = Redactor.evidence(Redactor.pageData(text)).filterNot(Char::isISOControl).take(260)

private fun pageLabel(url: String, title: String): String {
    val host = WebUrlPolicy.host(url)
    // WebView uses the full URL as its fallback title. Do not expose it as page text.
    val safe = if (title.contains("://")) "" else displayBrowserText(title)
    return listOfNotNull(safe.takeIf { it.isNotBlank() && it != host }, host).joinToString(" · ")
}

private fun engineLabel(engine: CustomSearchEngine): String = pageLabel(engine.searchUrl("test"), engine.displayName)

private fun engineDestination(engine: CustomSearchEngine): String =
    "${engineLabel(engine)}\n${Redactor.network(url = engine.searchUrl("…")).url.orEmpty().take(1_000)}"

private fun bookmarkRecord(item: PageBookmark): JsonObject = buildJsonObject {
    put("bookmark_id", browserRecordId(item.url))
    put("title", Untrusted.wrap(pageLabel(item.url, item.title)))
    put("site", WebUrlPolicy.host(item.url))
    put("added_at_ms", item.addedAtMs)
}

private fun historyRecord(item: RecentPage): JsonObject = buildJsonObject {
    put("history_id", browserRecordId(item.url))
    put("title", Untrusted.wrap(pageLabel(item.url, item.title)))
    put("site", WebUrlPolicy.host(item.url))
    put("opened_at_ms", item.openedAtMs)
}

private fun tabRecord(item: BrowserTab): JsonObject = buildJsonObject {
    put("tab_id", item.id)
    put("title", Untrusted.wrap(pageLabel(item.url, item.title)))
    put("site", item.host)
    put("selected", item.active)
}

private fun downloadRecord(item: BrowserDownload): JsonObject = buildJsonObject {
    put("download_id", item.id.toString())
    put("title", Untrusted.wrap(displayBrowserText(item.title)))
    put("transfer_status", when {
        item.done -> "downloaded"
        item.running -> "running"
        item.failed -> "failed"
        else -> "unknown"
    })
    put("downloaded_bytes", item.soFar)
    if (item.total > 0) put("total_bytes", item.total)
}

private fun <T> filtered(rows: List<T>, args: JsonObject, title: (T) -> String, url: (T) -> String): List<T> {
    val query = args.browserString("query")?.take(160).orEmpty()
    return if (query.isBlank()) rows else rows.filter { pageLabel(url(it), title(it)).contains(query, ignoreCase = true) }
}

private fun <T> page(key: String, rows: List<T>, args: JsonObject, render: (T) -> JsonObject): JsonObject {
    val offset = (args.browserInt("offset") ?: 0).coerceIn(0, rows.size)
    val end = (offset + (args.browserInt("limit") ?: 15).coerceIn(1, 25)).coerceAtMost(rows.size)
    return browserOk("ok") {
        put(key, JsonArray(rows.subList(offset, end).map(render)))
        put("total", rows.size)
        if (end < rows.size) put("next_offset", end)
    }
}

private fun JsonObject.browserString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

private fun JsonObject.browserInt(key: String): Int? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private fun JsonObject.browserBoolean(key: String): Boolean =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

private fun browserOk(status: String, changed: Boolean = false, extra: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
    put("ok", true)
    put("status", status)
    put("changed", changed)
    extra()
}

private fun browserFailure(reason: String): JsonObject = buildJsonObject {
    put("ok", false)
    put("status", "failed")
    put("error", reason)
}

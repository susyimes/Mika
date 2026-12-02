package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.str

private val browserPage = mapOf(
    "offset" to int("Item offset for pagination.", 0, 500),
    "limit" to int("Maximum items to return. Defaults to 15.", 1, 25),
)
private val browserSearchPage = browserPage + ("query" to str("Optional title or site filter."))
private val bookmarkId = mapOf("bookmark_id" to str("Opaque bookmark ID from browser_bookmarks."))
private val historyId = mapOf("history_id" to str("Opaque history ID from browser_history."))
private val tabId = mapOf("tab_id" to str("Tab ID from browser_tabs."))
private val engineId = mapOf("engine_id" to str("Engine ID from browser_search_engines."))
private val downloadId = mapOf("download_id" to str("Download ID from browser_downloads."))
private const val BROWSER_ACCESS = " Requires permission for Mika to operate its own app."

internal val mikaBrowserOperations: List<MikaProductOperation> = listOf(
    MikaProductOperation("browser_bookmarks", "List the user's URL bookmarks." + BROWSER_ACCESS, false, browserSearchPage),
    MikaProductOperation("browser_save_bookmark", "Save a URL bookmark or bookmark the current user-browser page." + BROWSER_ACCESS, true,
        mapOf("url" to str("HTTP or HTTPS URL. Omit for the current user-browser page."), "title" to str("Optional title."))),
    MikaProductOperation("browser_rename_bookmark", "Rename a saved URL bookmark." + BROWSER_ACCESS, true,
        bookmarkId + ("title" to str("The new title.")), listOf("bookmark_id", "title")),
    MikaProductOperation("browser_remove_bookmark", "Request user confirmation to remove one URL bookmark." + BROWSER_ACCESS, true,
        bookmarkId, listOf("bookmark_id")),
    MikaProductOperation("browser_history", "List the user's browsing history." + BROWSER_ACCESS, false, browserSearchPage),
    MikaProductOperation("browser_remove_history_page", "Request user confirmation to remove one entry from the user's browser history." + BROWSER_ACCESS, true,
        historyId, listOf("history_id")),
    MikaProductOperation("browser_clear_history", "Request user confirmation to clear the user's browsing history." + BROWSER_ACCESS, true),
    MikaProductOperation("browser_open_record", "Request user confirmation to open a saved bookmark or history entry in a new user-browser tab." + BROWSER_ACCESS, true,
        mapOf("source" to str("Record collection.", listOf("bookmark", "history")), "record_id" to str("Opaque ID from the selected collection.")),
        listOf("source", "record_id")),
    MikaProductOperation("browser_tabs", "List live tabs of the user's browser." + BROWSER_ACCESS, false, browserPage),
    MikaProductOperation("browser_new_tab", "Create and select an empty tab in the user's browser." + BROWSER_ACCESS, true),
    MikaProductOperation("browser_switch_tab", "Select an existing tab in the user's browser." + BROWSER_ACCESS, true, tabId, listOf("tab_id")),
    MikaProductOperation("browser_close_tab", "Request user confirmation to close one of the user's live browser tabs." + BROWSER_ACCESS, true, tabId, listOf("tab_id")),
    MikaProductOperation("browser_search_engines", "List browser search engines and the current selection." + BROWSER_ACCESS, false, browserPage),
    MikaProductOperation("browser_select_search_engine", "Select one of the browser's search engines. Custom providers require confirmation." + BROWSER_ACCESS, true,
        engineId, listOf("engine_id")),
    MikaProductOperation("browser_add_search_engine", "Request user confirmation to add and select a custom search engine in the user's browser." + BROWSER_ACCESS, true,
        mapOf("name" to str("Display name."), "template" to str("HTTPS search URL template with exactly one %s placeholder.")), listOf("name", "template")),
    MikaProductOperation("browser_remove_search_engine", "Request user confirmation to remove one custom search engine." + BROWSER_ACCESS, true,
        engineId, listOf("engine_id")),
    MikaProductOperation("browser_downloads", "List the user's browser download records and transfer status." + BROWSER_ACCESS, false, browserPage),
    MikaProductOperation("browser_remove_download", "Request user confirmation to cancel a running download or delete a finished download and its file." + BROWSER_ACCESS, true,
        downloadId + ("action" to str("Cancellation is for running downloads only.", listOf("cancel", "delete"))), listOf("download_id", "action")),
    MikaProductOperation("browser_present_download", "Request user confirmation to open a completed download or show the system share chooser." + BROWSER_ACCESS, true,
        downloadId + ("action" to str("How to present the file.", listOf("open", "share"))), listOf("download_id", "action")),
    MikaProductOperation("browser_sign_out_site", "Request user confirmation to clear a known website's sign-in state. Some site data can remain." + BROWSER_ACCESS, true,
        mapOf("host" to str("Host from mika_sites.")), listOf("host")),
    MikaProductOperation("browser_sign_out_all", "Request user confirmation to sign out all websites and clear their data in Mika's shared browser profile." + BROWSER_ACCESS, true),
    MikaProductOperation("browser_clear_browsing_data", "Request user confirmation to clear selected types of browser data. Site data includes sign-ins used by Mika's tasks." + BROWSER_ACCESS, true,
        mapOf("history" to bool("Clear browsing history."), "site_data" to bool("Clear cookies and site storage."), "cache" to bool("Clear cached files."))),
)

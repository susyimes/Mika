package com.wangzan101.mika.miniapp

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import com.wangzan101.mika.core.miniapp.FeedDecl
import com.wangzan101.mika.core.miniapp.FeedState
import com.wangzan101.mika.core.miniapp.MiniAppEntry
import com.wangzan101.mika.core.miniapp.MiniAppStore
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.tool.PACKAGE_NAME_RE
import com.wangzan101.mika.miniapp.ui.logBatches
import com.wangzan101.mika.miniapp.ui.logSource
import com.wangzan101.mika.miniapp.ui.shownApps
import com.wangzan101.mika.proactive.NoticeListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZoneId

/** The model receives the same management records as the sheets, without feed rules or database rows. Call on IO. */
internal fun installedAppRecords(context: Context, appId: String, section: String, offset: Int, limit: Int): JsonObject {
    if (section !in setOf("versions", "feeds", "logs")) return recordError("invalid_section")
    if (offset !in 0..1000 || limit !in 1..25) return recordError("invalid_pagination")
    val mini = MiniApps.get(context)
    if (!mini.enabled()) return recordError("miniapps_disabled")
    if (appId.length > 128 || !MiniAppStore.ID.matches(appId)) return recordError("app_not_found")
    return try {
        val entry = mini.store.entry(appId) ?: return recordError("app_not_found")
        when (section) {
            "versions" -> {
                val versions = mini.store.versions(appId).asReversed()
                recordPage(entry, section, versions, offset, limit) { version ->
                    buildJsonObject {
                        put("version", version.version)
                        put("current", version.version == entry.version)
                        put("at_ms", version.atMs)
                        put("note", managementText(version.note, 400))
                    }
                }
            }
            "feeds" -> {
                val access = notificationAccess(context)
                val feeds = mini.store.manifest(appId, entry.version).feeds
                val page = recordPage(entry, section, feeds, offset, limit) { feed ->
                    feedRecord(feed, entry.feeds[feed.id], access)
                }
                JsonObject(page + ("notification_access" to JsonPrimitive(access)))
            }
            else -> {
                val engine = mini.store.engine(appId, ZoneId.systemDefault())
                // The log sheet defines its history as the 100 most recent activity lines.
                val batches = logBatches(engine.recent(100), engine.undone())
                recordPage(entry, section, batches, offset, limit) { batch ->
                    buildJsonObject {
                        put("batch", batch.batch)
                        put("at_ms", batch.atMs)
                        put("source", logSource(batch.source).name.lowercase())
                        put("undoable", batch.undoable)
                        put("actions", JsonArray(batch.actions.take(8).map { JsonPrimitive(managementText(it, 100)) }))
                        put("summary", managementText(batch.summaries.joinToString(" · "), 450))
                        put("actions_truncated", batch.actions.size > 8)
                    }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        recordError("read_failed")
    }
}

private fun feedRecord(feed: FeedDecl, state: FeedState?, access: Boolean): JsonObject = buildJsonObject {
    put("feed_id", feed.id)
    put("title", managementText(feed.title, 240))
    put("enabled", state?.enabled == true)
    val schedule = feed.on.schedule
    val webCheck = feed.on.webCheck
    when {
        schedule != null -> {
            put("kind", "schedule")
            schedule.everyMinutes?.let { put("every_minutes", it) }
            val times = schedule.dailyAt.distinct().sorted()
            put("daily_at", JsonArray(times.take(48).map(::JsonPrimitive)))
            put("daily_at_truncated", times.size > 48)
            put("weekdays", JsonArray(schedule.weekdays.distinct().sorted().map(::JsonPrimitive)))
        }
        webCheck != null -> {
            put("kind", "web_check")
            put("every_minutes", webCheck.everyMinutes)
        }
        else -> {
            put("kind", "notification")
            val apps = shownApps(state, feed)
            val shown = apps.asSequence().filter { it.length <= 255 && PACKAGE_NAME_RE.matches(it) }.take(40).toList()
            put("apps", JsonArray(shown.map(::JsonPrimitive)))
            put("apps_truncated", shown.size < apps.size)
            put("all_apps", apps.isEmpty())
            put("requires_notification_access", !access)
        }
    }
}

private fun notificationAccess(context: Context): Boolean = runCatching {
    context.getSystemService(NotificationManager::class.java)
        .isNotificationListenerAccessGranted(ComponentName(context, NoticeListenerService::class.java))
}.getOrDefault(false)

private fun <T> recordPage(
    entry: MiniAppEntry,
    section: String,
    items: List<T>,
    offset: Int,
    limit: Int,
    encode: (T) -> JsonObject,
): JsonObject = buildJsonObject {
    put("ok", true)
    put("app_id", entry.id)
    put("app_name", managementText(entry.name, 200))
    put("section", section)
    put("current_version", entry.version)
    put("total", items.size)
    put("next_offset", (offset + limit).takeIf { it < items.size })
    put("items", JsonArray(items.drop(offset).take(limit).map(encode)))
}

private val MANAGEMENT_URL = Regex("(?i)(?:https?|wss?)://[^\\s<>\"']+")

private fun managementText(text: String, max: Int): String =
    Untrusted.wrapWithin(Redactor.text(MANAGEMENT_URL.replace(text, "[URL]")), max)

private fun recordError(code: String): JsonObject = buildJsonObject {
    put("ok", false)
    put("error", code)
}

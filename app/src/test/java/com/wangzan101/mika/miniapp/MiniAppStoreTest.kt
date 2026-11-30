package com.wangzan101.mika.miniapp

import com.wangzan101.mika.core.screen.observation.Untrusted
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MiniAppStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun createdAppReopensFromDiskAndIsListedWithoutItsSource() = runBlocking {
        val directory = tmp.newFolder("apps")
        val store = MiniAppStore(directory, clock = { 42L })
        val html = "<!doctype html><title>行李清单</title><button>完成</button><script>let done = 0;</script>"
        val created = store.call("mika_create_app", createArgs(" 行李清单 ", html))
        val id = created.string("app_id")
        assertEquals("mika://local/app/$id", created.string("url"))

        val reopened = MiniAppStore(directory)
        assertEquals(MiniApp(id, "行李清单", "旅行备用", html, 42L), reopened.get(id))
        assertEquals(created.string("revision"), reopened.get(id)?.revision())
        val listed = reopened.call("mika_list_apps", buildJsonObject { put("query", "旅行") })
            .getValue("apps").jsonArray.single().jsonObject
        assertEquals(id, listed.string("app_id"))
        assertFalse(listed.containsKey("html"))
        assertFalse(listed.containsKey("emoji"))
        assertNull(reopened.get("../$id"))
    }

    @Test fun rejectsEmptyDocumentAndReportsFailedPersistence() = runBlocking {
        val store = MiniAppStore(tmp.newFolder("empty"))
        val invalid = store.call("mika_create_app", createArgs("行李清单", "   "))
        assertEquals("invalid_arguments", invalid.string("error"))
        assertTrue(store.list().isEmpty())

        val blocked = MiniAppStore(tmp.newFile("blocked"))
        val failed = blocked.call("mika_create_app", createArgs("行李清单", "<p>用品</p>"))
        assertEquals("app_not_saved", failed.string("error"))
        assertTrue(blocked.list().isEmpty())
    }

    @Test fun pagedSourceKeepsSurrogatePairsTogetherAndPinsTheRevision() = runBlocking {
        val store = MiniAppStore(tmp.newFolder("source"))
        val html = "<p>🎡转盘</p>"
        val created = store.call("mika_create_app", createArgs("转盘", html))
        val id = created.string("app_id")
        val revision = created.string("revision")

        val first = store.call("mika_read_app", buildJsonObject {
            put("app_id", id)
            put("limit", 4)
        })
        assertEquals(revision, first.string("revision"))
        assertEquals(Untrusted.wrap("<p>"), first.string("html"))
        assertEquals(3, first.getValue("next_offset").jsonPrimitive.int)

        val remainder = store.call("mika_read_app", buildJsonObject {
            put("app_id", id)
            put("revision", revision)
            put("offset", 3)
        })
        assertEquals(Untrusted.wrap("🎡转盘</p>"), remainder.string("html"))
        assertEquals(html.length, remainder.getValue("total_chars").jsonPrimitive.int)
        assertFalse(remainder.containsKey("next_offset"))

        val updated = store.call("mika_update_app", updateArgs(id, revision, "<p>新转盘</p>"))
        assertTrue(updated.getValue("ok").jsonPrimitive.boolean)
        val stalePage = store.call("mika_read_app", buildJsonObject {
            put("app_id", id)
            put("revision", revision)
            put("offset", 3)
        })
        assertEquals("revision_conflict", stalePage.string("error"))
    }

    @Test fun concurrentUpdatesToOneRevisionOnlyCommitOnceAndKeepTheSameApp() = runBlocking {
        val directory = tmp.newFolder("updates")
        val store = MiniAppStore(directory, clock = { 42L })
        val created = store.call("mika_create_app", createArgs("转盘", "<p>旧转盘</p>"))
        val id = created.string("app_id")
        val revision = created.string("revision")

        val results = listOf("<p>第一种</p>", "<p>第二种</p>").map { html ->
            async { MiniAppStore(directory).call("mika_update_app", updateArgs(id, revision, html)) }
        }.awaitAll()
        val saved = results.single { it.getValue("ok").jsonPrimitive.boolean }
        val conflict = results.single { !it.getValue("ok").jsonPrimitive.boolean }
        assertEquals("revision_conflict", conflict.string("error"))
        assertEquals(id, saved.string("app_id"))
        assertEquals(created.string("url"), saved.string("url"))
        assertFalse(saved.string("revision") == revision)

        val current = store.list().single()
        assertEquals(id, current.id)
        assertEquals("转盘", current.title)
        assertEquals("旅行备用", current.description)
        assertEquals(42L, current.createdAt)
        assertTrue(current.html in listOf("<p>第一种</p>", "<p>第二种</p>"))
        assertEquals(saved.string("revision"), current.revision())
    }

    @Test fun deletionRequiresCurrentRevisionAndOnlyRemovesTheSelectedApp() = runBlocking {
        val directory = tmp.newFolder("deletion")
        val store = MiniAppStore(directory)
        val selected = store.call("mika_create_app", createArgs("转盘", "<p>旧转盘</p>"))
        val other = store.call("mika_create_app", createArgs("清单", "<p>清单</p>"))
        val id = selected.string("app_id")
        val oldRevision = selected.string("revision")
        val saved = store.call("mika_update_app", updateArgs(id, oldRevision, "<p>新转盘</p>"))
        val currentRevision = saved.string("revision")

        val stale = store.call("mika_delete_app", buildJsonObject {
            put("app_id", id)
            put("revision", oldRevision)
        })
        assertEquals("revision_conflict", stale.string("error"))
        assertEquals("invalid_arguments", store.delete("../$id", currentRevision).string("error"))
        assertEquals(currentRevision, store.get(id)?.revision())

        val deleted = store.call("mika_delete_app", buildJsonObject {
            put("app_id", id)
            put("revision", currentRevision)
        })
        assertTrue(deleted.getValue("ok").jsonPrimitive.boolean)
        assertEquals(id, deleted.string("app_id"))
        assertNull(MiniAppStore(directory).get(id))
        assertEquals("app_not_found", store.delete(id, currentRevision).string("error"))
        val remaining = store.call("mika_list_apps", buildJsonObject {}).getValue("apps").jsonArray
        assertEquals(other.string("app_id"), remaining.single().jsonObject.string("app_id"))
    }

    @Test fun agentUpdatesAnAppTitleAndEmojiWithoutResendingItsDocument() = runBlocking {
        val directory = tmp.newFolder("metadata")
        val store = MiniAppStore(directory, clock = { 42L })
        val html = "<p>清单</p>"
        val created = store.call("mika_create_app", buildJsonObject {
            put("title", "清单")
            put("description", "出游备用")
            put("html", html)
            put("emoji", " 🧳 ")
        })
        val id = created.string("app_id")
        assertEquals("🧳", created.string("emoji"))
        val edited = store.call("mika_update_app", buildJsonObject {
            put("app_id", id)
            put("revision", created.string("revision"))
            put("title", "旅行行李")
            put("emoji", "🏳️‍🌈")
        })
        assertTrue(edited.getValue("ok").jsonPrimitive.boolean)
        assertEquals(created.string("url"), edited.string("url"))
        assertEquals(Untrusted.wrap("旅行行李"), edited.string("title"))
        assertEquals("🏳️‍🌈", edited.string("emoji"))
        val reopened = MiniAppStore(directory)
        assertEquals(MiniApp(id, "旅行行李", "出游备用", html, 42L, "🏳️‍🌈"), reopened.get(id))
        val listed = reopened.call("mika_list_apps", buildJsonObject { put("query", "旅行行李") })
            .getValue("apps").jsonArray.single().jsonObject
        assertEquals("🏳️‍🌈", listed.string("emoji"))
        val read = reopened.call("mika_read_app", buildJsonObject { put("app_id", id) })
        assertEquals("🏳️‍🌈", read.string("emoji"))
        assertEquals(Untrusted.wrap(html), read.string("html"))
        val cleared = store.call("mika_update_app", buildJsonObject {
            put("app_id", id)
            put("revision", edited.string("revision"))
            put("emoji", "")
        })
        assertTrue(cleared.getValue("ok").jsonPrimitive.boolean)
        assertFalse(cleared.containsKey("emoji"))
        assertEquals(MiniApp(id, "旅行行李", "出游备用", html, 42L), reopened.get(id))
    }

    @Test fun emojiAcceptsCommonSequencesAndRejectsNonEmojiAndMultipleIcons() = runBlocking {
        val store = MiniAppStore(tmp.newFolder("emoji"))
        for (emoji in listOf("🎡", "👩🏾‍💻", "🇨🇳", "#️⃣", "❤️", "🧑‍🤝‍🧑")) {
            assertTrue("Expected a single emoji: $emoji", isMiniAppEmoji(emoji))
        }
        for (emoji in listOf("mika", "123", "🎡🎲", "旅行🧳", "🏻", "🇨", "🎡🏽", "🎡\u200D")) {
            val result = store.call("mika_create_app", buildJsonObject {
                put("title", "转盘")
                put("html", "<p>转盘</p>")
                put("emoji", emoji)
            })
            assertEquals("Rejected emoji: $emoji", "invalid_arguments", result.string("error"))
        }
        assertTrue(store.list().isEmpty())
    }

    @Test fun invalidStoredEmojiUsesTheDefault() = runBlocking {
        val directory = tmp.newFolder("legacy-emoji")
        val id = "42f603c5-6613-4c4d-bb20-79c7724383c4"
        val stored = MiniApp(id, "转盘", null, "<p>转盘</p>", 14L, "旧图标文本")
        directory.resolve("$id.json").writeText(Json.encodeToString(MiniApp.serializer(), stored))
        val store = MiniAppStore(directory)
        assertEquals(stored.copy(emoji = null), store.get(id))
        val listed = store.call("mika_list_apps", buildJsonObject {}).getValue("apps").jsonArray.single().jsonObject
        assertFalse(listed.containsKey("emoji"))
    }

    private fun createArgs(title: String, html: String) = buildJsonObject {
        put("title", title)
        put("description", "旅行备用")
        put("html", html)
    }

    private fun updateArgs(id: String, revision: String, html: String) = buildJsonObject {
        put("app_id", id)
        put("revision", revision)
        put("html", html)
    }

    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
}

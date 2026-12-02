package com.wangzan101.mika.agent

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.browser.UserBrowser
import com.wangzan101.mika.core.general.MikaProductOperations
import com.wangzan101.mika.settings.FeatureFlags
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaBrowserOperationsDeviceTest {
    @Test fun bookmarkToolUsesTheBrowserStoreAndDoesNotExposeUrlCredentials() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val flags = FeatureFlags.get(app)
        val originalPermission = flags.selfOperate()
        val port = app.appToolPort("browser-product-test", allowWrites = true)
        val fixtureId = UUID.randomUUID().toString().take(8)
        val title = "Browser tool test $fixtureId"
        val secret = "fixture-token-only"
        val url = "https://example.invalid/test/$fixtureId?token=$secret"
        val browser = withContext(Dispatchers.IO) { UserBrowser.of(app) }
        val search = buildJsonObject { put("query", title) }
        try {
            assertEquals("browser", MikaProductOperations.domainFor("browser_bookmarks"))
            flags.setSelfOperate(false)
            val denied = port.call("browser_bookmarks", search)
            assertEquals("self_operate_required", denied.getValue("error").jsonPrimitive.content)
            flags.setSelfOperate(true)
            val saved = port.call("browser_save_bookmark", buildJsonObject { put("url", url); put("title", title) })
            assertEquals("saved", saved.getValue("status").jsonPrimitive.content)
            assertTrue(browser.bookmarks.contains(url))
            val listed = port.call("browser_bookmarks", search)
            assertFalse(listed.toString().contains(secret))
            val record = listed.getValue("bookmarks").jsonArray.single().jsonObject
            val id = record.getValue("bookmark_id").jsonPrimitive.content
            val renamed = port.call("browser_rename_bookmark", buildJsonObject { put("bookmark_id", id); put("title", "$title edited") })
            assertEquals("renamed", renamed.getValue("status").jsonPrimitive.content)
            assertEquals("$title edited", browser.bookmarks.entries.value.first { it.url == url }.title)
        } finally {
            withContext(Dispatchers.Main) { browser.bookmarks.remove(url) }
            flags.setSelfOperate(originalPermission)
        }
    }
}

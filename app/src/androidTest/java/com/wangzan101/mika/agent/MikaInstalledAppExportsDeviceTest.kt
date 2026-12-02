package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.chat.ui.AttachFiles
import com.wangzan101.mika.core.miniapp.AppOrigin
import com.wangzan101.mika.core.miniapp.MiniAppManifest
import com.wangzan101.mika.core.miniapp.MiniAppPackage
import com.wangzan101.mika.core.workspace.SandboxPaths
import com.wangzan101.mika.miniapp.MiniApps
import com.wangzan101.mika.settings.FeatureFlags
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaInstalledAppExportsDeviceTest {
    @Test fun exportsVerifiedCodeToTheCurrentWorkspaceWithoutOverwritingOrIncludingData() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val mini = MiniApps.get(app)
        val flags = FeatureFlags.get(app)
        val originalMiniApps = flags.miniApps()
        val originalOperate = flags.selfOperate()
        val conversation = "miniapp-export-${UUID.randomUUID()}"
        val dirs = SandboxDirs(app)
        val key = app.workspaceResolver.resolve(conversation)
        val html = "<!doctype html><p>Package export fixture</p>".toByteArray()
        val entry = withContext(Dispatchers.IO) {
            mini.store.create(MiniAppManifest(name = "Export test ${System.nanoTime()}"), mapOf("ui/index.html" to html), AppOrigin.Own, null)
        }
        try {
            val readOnly = app.appToolPort(conversation, allowWrites = false)
            val writable = app.appToolPort(conversation, allowWrites = true)
            val operation = "mika_export_installed_app"
            val args = buildJsonObject {
                put("app_id", entry.id)
                put("mode", "package_to_workspace")
            }
            flags.setMiniApps(true)
            flags.setSelfOperate(false)
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call(operation, args)["error"])
            assertEquals(JsonPrimitive("authorization_required"), writable.call(operation, args)["error"])

            flags.setSelfOperate(true)
            val receipt = writable.call(operation, args)
            assertEquals(receipt.toString(), JsonPrimitive("exported"), receipt["status"])
            assertEquals(JsonPrimitive(false), receipt["includes_data"])
            val path = receipt.getValue("path").jsonPrimitive.content
            assertTrue(path.startsWith("${SandboxPaths.WORKSPACE}/out/miniapps/"))
            val bytes = checkNotNull(AttachFiles.readSent(app, conversation, path, MiniAppPackage.MAX_BYTES))
            val content = MiniAppPackage.read(bytes).getOrThrow()
            assertNull(content.data)
            assertEquals(false, content.meta.withData)
            assertArrayEquals(html, content.files.getValue("ui/index.html"))
            assertNull(AttachFiles.readSent(app, "$conversation-other", path, MiniAppPackage.MAX_BYTES))

            val second = writable.call(operation, args)
            assertEquals(second.toString(), JsonPrimitive("exported"), second["status"])
            assertNotEquals(receipt["path"], second["path"])
            assertArrayEquals(bytes, AttachFiles.readSent(app, conversation, path, MiniAppPackage.MAX_BYTES))
        } finally {
            flags.setSelfOperate(originalOperate)
            flags.setMiniApps(originalMiniApps)
            withContext(Dispatchers.IO) { mini.delete(entry.id) }
            dirs.deleteWorkspace(key)
        }
    }
}

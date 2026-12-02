package com.wangzan101.mika.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.miniapp.AppOrigin
import com.wangzan101.mika.core.miniapp.MiniAppManifest
import com.wangzan101.mika.miniapp.MiniAppMarket
import com.wangzan101.mika.miniapp.MiniApps
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaInstalledAppOperationsDeviceTest {
    @Test fun catalogConfigurationSharesValidatedStorageAndRoundTrips() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val flags = FeatureFlags.get(app)
        val originalEnabled = flags.miniApps()
        val originalConfig = flags.selfConfig()
        val original = MiniAppMarket.repo(app)
        val port = app.appToolPort("miniapp-catalog-test", allowWrites = true)
        fun set(value: String) = buildJsonObject { put("op", "set_repository"); put("repository", value) }
        try {
            flags.setMiniApps(true)
            flags.setSelfConfig(false)
            assertEquals(JsonPrimitive("authorization_required"), port.call("mika_manage_miniapp_catalog", set("mika/example"))["error"])
            flags.setSelfConfig(true)
            assertEquals(JsonPrimitive("invalid_repository"), port.call("mika_manage_miniapp_catalog", set("https://example.test/catalog"))["error"])
            val configured = "mika-example/fixture-${System.nanoTime()}"
            assertEquals(JsonPrimitive(true), port.call("mika_manage_miniapp_catalog", set(" $configured "))["changed"])
            assertEquals(configured, MiniAppMarket.repo(app))
            assertEquals(JsonPrimitive(false), port.call("mika_manage_miniapp_catalog", set(configured))["changed"])
            assertEquals(JsonPrimitive(configured), port.call("mika_miniapp_catalog", buildJsonObject {})["repository"])
        } finally {
            withContext(Dispatchers.IO) { MiniAppMarket.setRepo(app, original) }
            flags.setSelfConfig(originalConfig)
            flags.setMiniApps(originalEnabled)
        }
    }

    @Test fun readsInstalledVersionsAndEnforcesOwnerAuthorization() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MikaApp
        val mini = MiniApps.get(app)
        val flags = FeatureFlags.get(app)
        val originalMiniApps = flags.miniApps()
        val originalOperate = flags.selfOperate()
        val originalConfig = flags.selfConfig()
        val fixture = withContext(Dispatchers.IO) {
            mini.store.create(
                MiniAppManifest(name = "Test package ${System.nanoTime()}"),
                mapOf("ui/index.html" to "<!doctype html><p>Installed version fixture</p>".toByteArray()),
                AppOrigin.Own,
                conversationId = null,
            )
        }
        try {
            flags.setMiniApps(true)
            flags.setSelfOperate(false)
            flags.setSelfConfig(false)
            val readOnly = app.appToolPort("miniapp-operations-test", allowWrites = false)
            val writable = app.appToolPort("miniapp-operations-test", allowWrites = true)
            val versions = readOnly.call("mika_installed_app_records", buildJsonObject {
                put("app_id", fixture.id)
                put("section", "versions")
            })
            assertEquals(JsonPrimitive(true), versions["ok"])
            assertEquals(JsonPrimitive(fixture.version), versions.getValue("items").jsonArray.single().jsonObject["version"])

            val uninstall = buildJsonObject {
                put("app_id", fixture.id)
                put("op", "uninstall")
            }
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_manage_installed_app", uninstall)["error"])
            assertEquals(JsonPrimitive("authorization_required"), writable.call("mika_manage_installed_app", uninstall)["error"])

            val restore = buildJsonObject {
                put("app_id", fixture.id)
                put("op", "restore_version")
                put("version", fixture.version)
            }
            assertEquals(JsonPrimitive("authorization_required"), writable.call("mika_manage_installed_app", restore)["error"])
            flags.setSelfConfig(true)
            assertEquals(JsonPrimitive("already_current"), writable.call("mika_manage_installed_app", restore)["status"])
            assertEquals(fixture.version, withContext(Dispatchers.IO) { mini.store.entry(fixture.id)?.version })
        } finally {
            flags.setSelfConfig(originalConfig)
            flags.setSelfOperate(originalOperate)
            flags.setMiniApps(originalMiniApps)
            withContext(Dispatchers.IO) { mini.delete(fixture.id) }
        }
    }
}

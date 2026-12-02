package com.wangzan101.mika.agent

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.general.MikaProductOperations
import com.wangzan101.mika.core.prompt.PersonaStyle
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.PersonaStore
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MikaPersonaOperationsDeviceTest {
    @Test fun toolsUseSharedPersonaStoreAndGuardUpdates() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MikaApp>()
        val store = withContext(Dispatchers.IO) { app.personas }
        assumeTrue(store.personas.value.size <= PersonaStore.MAX_PERSONAS - 2)
        val flags = FeatureFlags.get(app)
        val originalEnabled = flags.persona()
        val originalAuthorization = flags.selfConfig()
        val originalActive = store.activeId.value
        val originalCount = store.personas.value.size
        val writable = app.appToolPort("persona-product-test", allowWrites = true)
        val readOnly = app.appToolPort("persona-product-test", allowWrites = false)
        val empty = JsonObject(emptyMap())
        val token = UUID.randomUUID().toString().take(8)
        val name = "Persona test $token"
        val updatedName = "Persona updated $token"
        val copiedName = "Persona copy $token"
        val fixtureNames = setOf(name, updatedName, copiedName)
        val instructions = "Summarize key findings first."
        val create = buildJsonObject {
            put("op", "create")
            put("name", name)
        }

        try {
            assertEquals("personas", MikaProductOperations.domainFor("mika_list_personas"))
            assertEquals("personas", MikaProductOperations.domainFor("mika_read_persona"))
            assertTrue(MikaProductOperations.requiresWrite("mika_manage_persona"))
            flags.setPersona(false)
            assertEquals(JsonPrimitive("feature_disabled"), readOnly.call("mika_list_personas", empty)["error"])

            flags.setPersona(true)
            flags.setSelfConfig(false)
            assertEquals(JsonPrimitive(false), readOnly.call("mika_list_personas", empty)["self_configuration_authorized"])
            assertEquals(JsonPrimitive("authorization_required"), writable.call("mika_manage_persona", create)["error"])
            flags.setSelfConfig(true)
            assertEquals(JsonPrimitive("permission_denied"), readOnly.call("mika_manage_persona", create)["error"])
            assertEquals(originalCount, store.personas.value.size)
            assertEquals(originalActive, store.activeId.value)

            val created = writable.call("mika_manage_persona", create)
            assertEquals(JsonPrimitive("created"), created["status"])
            val record = created.getValue("persona").jsonObject
            val id = record.getValue("persona_id").jsonPrimitive.content
            val revision = record.getValue("revision").jsonPrimitive.int
            assertEquals(id, store.activeId.value)
            val list = readOnly.call("mika_list_personas", empty).getValue("personas").jsonArray
            assertTrue(list.any { it.jsonObject["persona_id"] == JsonPrimitive(id) })

            val update = buildJsonObject {
                put("op", "update")
                put("persona_id", id)
                put("revision", revision)
                put("name", updatedName)
                put("prompt", instructions)
                put("nickname", "Nora")
                put("base", "warm")
                put("answer_length", "less")
            }
            val updated = writable.call("mika_manage_persona", update)
            assertEquals(JsonPrimitive("updated"), updated["status"])
            val configured = checkNotNull(store.get(id))
            assertEquals(revision + 1, configured.revision)
            assertEquals(updatedName, configured.name)
            assertEquals("Nora", configured.nickname)
            assertEquals(PersonaStyle.Base.Warm, configured.style.base)
            assertEquals(PersonaStyle.Level.Less, configured.style.length)

            val stale = JsonObject(update + ("prompt" to JsonPrimitive("Stale replacement.")))
            assertEquals(JsonPrimitive("revision_conflict"), writable.call("mika_manage_persona", stale)["error"])
            assertEquals(configured, store.get(id))
            val preview = readOnly.call("mika_read_persona", buildJsonObject {
                put("persona_id", id)
                put("preview", true)
            })
            assertEquals(JsonPrimitive(Untrusted.wrap(instructions)), preview.getValue("persona").jsonObject["prompt"])
            val previewText = preview.getValue("preview").jsonPrimitive.content
            assertTrue(previewText.startsWith(Untrusted.OPEN))
            assertTrue(previewText.contains(instructions))

            val duplicate = writable.call("mika_manage_persona", buildJsonObject {
                put("op", "duplicate")
                put("persona_id", id)
                put("name", copiedName)
            })
            assertEquals(JsonPrimitive("duplicated"), duplicate["status"])
            val copyId = duplicate.getValue("persona").jsonObject.getValue("persona_id").jsonPrimitive.content
            assertNotEquals(id, copyId)
            val copy = checkNotNull(store.get(copyId))
            assertEquals(configured.prompt, copy.prompt)
            assertEquals(configured.style, copy.style)
            assertEquals(configured.nickname, copy.nickname)
            assertEquals(id, store.activeId.value)

            val activated = writable.call("mika_manage_persona", buildJsonObject {
                put("op", "activate")
                put("persona_id", copyId)
            })
            assertEquals(JsonPrimitive("activated"), activated["status"])
            assertEquals(copyId, store.activeId.value)
            val defaults = writable.call("mika_manage_persona", buildJsonObject { put("op", "use_default") })
            assertEquals(JsonPrimitive("default_restored"), defaults["status"])
            assertEquals(JsonNull, defaults["active_persona_id"])
            assertNull(store.activeId.value)
            assertFalse(store.get(copyId)?.builtin ?: true)
        } finally {
            withContext(Dispatchers.IO + NonCancellable) {
                try {
                    store.personas.value.filter { it.name in fixtureNames }.forEach { store.delete(it.id) }
                    store.setActive(originalActive)
                } finally {
                    flags.setSelfConfig(originalAuthorization)
                    flags.setPersona(originalEnabled)
                }
            }
        }
    }
}

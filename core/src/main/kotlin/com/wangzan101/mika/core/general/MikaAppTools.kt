package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.invalid
import com.wangzan101.mika.core.tool.ok
import com.wangzan101.mika.core.tool.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Access to Mika's own records and operations, scoped by the host that opened this run. */
fun interface MikaAppToolPort {
    suspend fun call(name: String, arguments: JsonObject): JsonObject
}

internal object MikaAppTools {
    private const val CAPABILITIES = "mika_capabilities"
    private const val ATTENTION = "mika_attention"
    private const val RUNS = "mika_find_runs"
    private const val FILES = "mika_find_files"
    private const val PLANS = "mika_list_plans"
    private const val PAUSE = "mika_pause_plan"
    private const val RESUME = "mika_resume_plan"
    private const val PROJECTS = "mika_list_projects"
    private const val CREATE_PROJECT = "mika_create_project"
    private const val RENAME_PROJECT = "mika_rename_project"
    private const val PROJECT_CHAT = "mika_start_project_chat"
    private const val APPS = "mika_list_apps"
    private const val CREATE_APP = "mika_create_app"
    private const val READ_APP = "mika_read_app"
    private const val TEST_APP = "mika_test_app"
    private const val UPDATE_APP = "mika_update_app"
    private const val DELETE_APP = "mika_delete_app"
    private const val MAX_LIMIT = 25
    private const val MAX_HTML = 131072
    private const val MAX_EMOJI = 32
    private const val MAX_SOURCE_PAGE = 16000
    private const val MAX_TEST_ACTIONS = 12
    private val projectId = Regex("[A-Za-z0-9_-]+")
    private val appId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val revision = Regex("[0-9a-f]{64}")
    private val textLimits = mapOf(
        "query" to 240,
        "plan_id" to 128,
        "project_id" to 64,
        "app_id" to 36,
        "revision" to 64,
        "name" to 80,
        "title" to 80,
        "message" to 4000,
        "description" to 500,
        "html" to MAX_HTML,
        "emoji" to MAX_EMOJI,
    )

    private val searchArgs = mapOf(
        "query" to str("Optional text to match against the records."),
        "limit" to int("Maximum number of matching records.", 1, MAX_LIMIT),
    )
    private val planArgs = mapOf("plan_id" to str("Stable ID returned by mika_list_plans."))
    private val projectArgs = mapOf("project_id" to str("Stable ID returned by mika_list_projects."))
    private val projectNameArgs = mapOf("name" to str("Project name, up to 80 characters."))
    private val projectChatArgs = projectArgs + mapOf(
        "message" to str("Opening assistant message for the user, up to 4000 characters."),
        "title" to str("Optional short title, up to 80 characters."),
    )
    private val createAppArgs = mapOf(
        "title" to str("Short app title, up to 80 characters."),
        "html" to str("A complete, self-contained HTML document with inline CSS and JavaScript, up to $MAX_HTML characters."),
        "description" to str("Optional description of the app, up to 500 characters."),
        "emoji" to str("One emoji for the app icon, up to $MAX_EMOJI UTF-16 units."),
    )
    private val appArgs = mapOf("app_id" to str("Stable app ID returned by the mini app tools."))
    private val readAppArgs = appArgs + mapOf(
        "offset" to int("UTF-16 offset. Use next_offset from the previous page.", 0, MAX_HTML),
        "limit" to int("Maximum source length in UTF-16 units. Defaults to 8000.", 1, MAX_SOURCE_PAGE),
        "revision" to str("Pin later pages to the revision returned with the first page."),
    )
    private val testAppArgs = appArgs + ("actions" to buildJsonObject {
        put("type", "array")
        put("description", "Optional actions run in order in the same isolated preview.")
        put("maxItems", MAX_TEST_ACTIONS)
        put("items", buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonArray("required") { add("action") }
            put("properties", buildJsonObject {
                put("action", str("Interaction or assertion to perform.", listOf(
                    "click", "inspect", "set_input", "wait", "assert_visible", "assert_text",
                )))
                put("selector", str("CSS selector, up to 256 characters. Required except for wait."))
                put("value", str("Value for set_input, up to 1024 characters."))
                put("text", str("Case-sensitive text to look for with assert_text, up to 1024 characters."))
                put("ms", int("Duration for wait, in milliseconds.", 0, 3000))
            })
        })
    })
    private val appRevisionArgs = appArgs + mapOf(
        "revision" to str("Current revision returned by mika_read_app. The operation fails if the revision is stale."),
    )
    private val updateAppArgs = appRevisionArgs + createAppArgs + mapOf(
        "title" to str("Optional replacement title. Omit to keep the saved title."),
        "html" to str("Optional full replacement HTML document. Omit to keep the saved HTML."),
        "description" to str("Optional replacement description. Omit to keep it or send an empty string to clear it."),
        "emoji" to str("Optional replacement icon, one emoji up to $MAX_EMOJI UTF-16 units. Omit to keep it or send an empty string to restore the default icon."),
    )

    private val operations = listOf(
        AppTool(CAPABILITIES, Verb.MikaAppRead),
        AppTool(ATTENTION, Verb.MikaAppRead),
        AppTool(RUNS, Verb.MikaAppRead, searchArgs),
        AppTool(FILES, Verb.MikaAppRead, searchArgs),
        AppTool(PLANS, Verb.MikaAppRead, searchArgs),
        AppTool(PAUSE, Verb.MikaAppWrite, planArgs, listOf("plan_id")),
        AppTool(RESUME, Verb.MikaAppWrite, planArgs, listOf("plan_id")),
        AppTool(PROJECTS, Verb.MikaAppRead, searchArgs + projectArgs),
        AppTool(CREATE_PROJECT, Verb.MikaAppWrite, projectNameArgs, listOf("name")),
        AppTool(RENAME_PROJECT, Verb.MikaAppWrite, projectArgs + projectNameArgs, listOf("project_id", "name")),
        AppTool(PROJECT_CHAT, Verb.MikaAppWrite, projectChatArgs, listOf("project_id", "message")),
        AppTool(APPS, Verb.MikaAppRead, searchArgs),
        AppTool(CREATE_APP, Verb.MikaAppWrite, createAppArgs, listOf("title", "html")),
        AppTool(READ_APP, Verb.MikaAppRead, readAppArgs, listOf("app_id")),
        AppTool(TEST_APP, Verb.MikaAppRead, testAppArgs, listOf("app_id")),
        AppTool(UPDATE_APP, Verb.MikaAppWrite, updateAppArgs, listOf("app_id", "revision")),
        AppTool(DELETE_APP, Verb.MikaAppWrite, appRevisionArgs, listOf("app_id", "revision")),
    )

    val tools: List<AgentTool> = operations

    private val miniAppTools = setOf(APPS, CREATE_APP, READ_APP, TEST_APP, UPDATE_APP, DELETE_APP)

    fun isMiniAppTool(name: String): Boolean = name in miniAppTools

    fun specs(port: MikaAppToolPort?, writes: Boolean): List<ToolSpec> =
        if (port == null) emptyList() else operations.filter { it.allowed(writes) }.map { it.def.spec() }

    /** Null means the name belongs to another tool family. A known but unavailable name is handled here. */
    suspend fun fromDesk(
        name: String,
        args: JsonObject?,
        port: MikaAppToolPort?,
        writes: Boolean,
        sideChats: Boolean,
    ): ToolExecution? {
        val tool = operations.firstOrNull { it.name == name } ?: return null
        if (port == null || !tool.allowed(writes)) return unavailable()
        return try {
            tool.call(Args(tool.def, args ?: throw ArgError("arguments", "must be a JSON object")), port, writes, sideChats)
        } catch (e: ArgError) {
            invalid(e)
        }
    }

    private class AppTool(
        name: String,
        override val verb: Verb,
        props: Map<String, JsonObject> = emptyMap(),
        required: List<String> = emptyList(),
    ) : AgentTool {
        override val def = ToolDef(name, Prompts.tool(name), props, required)
        override val risk = if (verb == Verb.MikaAppWrite) Risk.Write else Risk.Read
        override val offScreen = true

        fun allowed(writes: Boolean) = risk == Risk.Read || writes

        override fun available(ctx: ToolContext) = ctx.config.mikaAppTools != null && allowed(ctx.config.mikaAppWrites)

        override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
            val port = ctx.config.mikaAppTools ?: return unavailable()
            if (!allowed(ctx.config.mikaAppWrites)) return unavailable()
            return call(a, port, ctx.config.mikaAppWrites, ctx.config.sideChats != null)
        }

        suspend fun call(a: Args, port: MikaAppToolPort, writes: Boolean, sideChats: Boolean): ToolExecution {
            if (name == CAPABILITIES) return catalog(writes, sideChats)
            val args = buildJsonObject {
                a.int("limit", 1, if (name == READ_APP) MAX_SOURCE_PAGE else MAX_LIMIT)?.let { put("limit", it) }
                a.int("offset", 0, MAX_HTML)?.let { put("offset", it) }
                a.o["actions"]?.takeUnless { it == JsonNull }?.let { actions ->
                    if (actions !is JsonArray || actions.size > MAX_TEST_ACTIONS || actions.any { it !is JsonObject }) {
                        throw ArgError("actions", "must be an array of up to $MAX_TEST_ACTIONS objects")
                    }
                    put("actions", actions)
                }
                for ((field, max) in textLimits) {
                    val min = if (name == UPDATE_APP && (field == "description" || field == "emoji")) 0 else 1
                    val raw = a.str(field, min = min, max = max) ?: continue
                    val value = if (field == "html") raw else raw.trim()
                    if (field == "project_id" && !projectId.matches(value)) throw ArgError(field, "must be a project ID returned by mika_list_projects")
                    if (field == "app_id" && !appId.matches(value)) throw ArgError(field, "must be an app ID returned by the mini app tools")
                    if (field == "revision" && !revision.matches(value)) throw ArgError(field, "must be the revision returned by mika_read_app")
                    put(field, value)
                }
            }
            if (name == UPDATE_APP && args.keys.none(createAppArgs::containsKey)) {
                throw ArgError("update", "provide at least one of title, emoji, description, or html")
            }
            return try {
                ToolExecution(port.call(name, args))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail("mika_operation_failed", "Mika could not read or update the local record.")
            }
        }
    }

    private fun unavailable() = fail("mika_tool_unavailable", "This operation is unavailable in this context.", recoverable = false)

    private fun catalog(writes: Boolean, sideChats: Boolean) = ok {
        putJsonArray("current_tools") {
            operations.filter { it.allowed(writes) }.forEach { add(it.name) }
            if (sideChats) add(StartSideChat.NAME)
        }
        putJsonArray("product_capabilities") {
            fun capability(area: String, access: String, detail: String, vararg names: String) = addJsonObject {
                put("area", area)
                put("access", access)
                put("detail", detail)
                if (names.isNotEmpty()) putJsonArray("tools") { names.forEach { add(it) } }
            }
            capability("attention", "current", "Items needing the user's attention and relevant results.", ATTENTION)
            capability("tasks_and_runs", "current_and_task", "Find local records here. A task session handles execution, status and results.", RUNS)
            if (writes) capability("plans", "current_and_task", "Read, pause and resume local plans here. Task sessions can manage schedules where enabled.", PLANS, PAUSE, RESUME)
            else capability("plans", "current_read", "Read local plans here. Updates require an authorized user context.", PLANS)
            capability("files", "current_and_task", "Find saved files here. Processing and export use the task workspace or user-approved file access.", FILES)
            if (sideChats) capability("conversations", "current_or_user", "Start a side discussion here. The conversation drawer manages existing chats and archives.", StartSideChat.NAME)
            else capability("conversations", "user_control", "The conversation drawer manages chats and archives.")
            if (writes) capability("projects", "current", "Find projects and their chats, create or rename projects, or start a chat in a project workspace.", PROJECTS, CREATE_PROJECT, RENAME_PROJECT, PROJECT_CHAT)
            else capability("projects", "current_read", "Find projects and their chats. Changes require an authorized user context.", PROJECTS)
            if (writes) capability("miniapps", "current", "Find, create, read, test, rename, change icons, repair and delete offline mini apps.", APPS, CREATE_APP, READ_APP, TEST_APP, UPDATE_APP, DELETE_APP)
            else capability("miniapps", "current_read", "Find and read saved mini apps or run isolated tests. Changes require an authorized user context.", APPS, READ_APP, TEST_APP)
            capability("memory_skills_and_tools", "task_or_user", "Task tools handle memory, skills and guided operations where enabled. Users manage consent and settings.")
            capability("device_web_media_and_calls", "task_or_user", "Task sessions offer device, web, voice, media and calling operations according to the configured capabilities.")
            capability("notifications_and_connections", "task_or_user", "Tools may read configured notification sources or notify the user. Connecting accounts, granting permissions and revoking access are user controls.")
            capability("settings_and_recovery", "task_or_user", "Supported preferences may be changed through tools when enabled. Credentials, device recovery and sensitive authorization remain user controls.")
        }
    }
}

package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.house.CoreFiles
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
import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.invalid
import com.wangzan101.mika.core.tool.obj
import com.wangzan101.mika.core.tool.ok
import com.wangzan101.mika.core.tool.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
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
    private const val LEARNING_REVIEW = "mika_learning_review"
    private const val SET_LEARNING_REVIEW = "mika_set_learning_review"
    private const val LIST_CORE_FILES = "mika_list_core_files"
    private const val READ_CORE_FILE = "mika_read_core_file"
    private const val SAVE_CORE_FILE = "mika_save_core_file"
    private const val DREAM_STATUS = "mika_dream_status"
    private const val SET_DREAM = "mika_set_dream"
    private const val RUN_DREAM = "mika_run_dream"
    private const val REVIEW_DREAM = "mika_review_dream"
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
    private const val MAX_DREAM_PAGE = 10
    private const val MAX_DREAM_OFFSET = 30
    private val projectId = Regex("[A-Za-z0-9_-]+")
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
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
        "text" to CoreFiles.MAX_TEXT_BYTES,
        "report_id" to 36,
    )

    private val searchArgs = mapOf(
        "query" to str("Optional text to match against the records."),
        "limit" to int("Maximum number of matching records.", 1, MAX_LIMIT),
    )
    private val planArgs = mapOf("plan_id" to str("Stable ID returned by mika_list_plans."))
    private val learningArgs = mapOf("enabled" to bool("Whether periodic skill review is enabled."))
    private val coreFileArgs = mapOf("name" to str("The exact name returned by mika_list_core_files."))
    private val saveCoreFileArgs = coreFileArgs + mapOf(
        "revision" to str("Current revision returned by mika_read_core_file."),
        "text" to str("The complete Markdown document, up to ${CoreFiles.MAX_TEXT_BYTES} UTF-8 bytes."),
    )
    private val dreamArgs = mapOf("enabled" to bool("Whether scheduled Dream is enabled."))
    private val dreamStatusArgs = mapOf(
        "limit" to int("Maximum number of recent reports. Defaults to 5.", 1, MAX_DREAM_PAGE),
        "offset" to int("Number of reports to skip. Use next_offset to continue.", 0, MAX_DREAM_OFFSET),
    )
    private val reviewDreamArgs = mapOf(
        "report_id" to str("Report ID returned by mika_dream_status."),
        "approve" to bool("True to accept the experience or false to dismiss it."),
    )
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
        AppTool(MikaProductOperations.CATALOG, Verb.MikaAppRead, mapOf(
            "query" to str("Optional domain, search terms or exact operation name."),
            "offset" to int("Pagination offset returned by the previous page.", 0),
        )),
        AppTool(MikaProductOperations.READ, Verb.MikaAppRead, productArgs(), listOf("operation")),
        AppTool(MikaProductOperations.CHANGE, Verb.MikaAppWrite, productArgs(), listOf("operation")),
        AppTool(ATTENTION, Verb.MikaAppRead),
        AppTool(RUNS, Verb.MikaAppRead, searchArgs),
        AppTool(FILES, Verb.MikaAppRead, searchArgs),
        AppTool(PLANS, Verb.MikaAppRead, searchArgs),
        AppTool(PAUSE, Verb.MikaAppWrite, planArgs, listOf("plan_id")),
        AppTool(RESUME, Verb.MikaAppWrite, planArgs, listOf("plan_id")),
        AppTool(LEARNING_REVIEW, Verb.MikaAppRead),
        AppTool(SET_LEARNING_REVIEW, Verb.MikaAppWrite, learningArgs, listOf("enabled")),
        AppTool(LIST_CORE_FILES, Verb.MikaAppRead),
        AppTool(READ_CORE_FILE, Verb.MikaAppRead, coreFileArgs, listOf("name")),
        AppTool(SAVE_CORE_FILE, Verb.MikaAppWrite, saveCoreFileArgs, listOf("name", "revision", "text")),
        AppTool(DREAM_STATUS, Verb.MikaAppRead, dreamStatusArgs),
        AppTool(SET_DREAM, Verb.MikaAppWrite, dreamArgs, listOf("enabled")),
        AppTool(RUN_DREAM, Verb.MikaAppWrite),
        AppTool(REVIEW_DREAM, Verb.MikaAppWrite, reviewDreamArgs, listOf("report_id", "approve")),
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
            if (name == MikaProductOperations.CATALOG) return MikaProductOperations.catalog(a, writes)
            if (name == MikaProductOperations.READ || name == MikaProductOperations.CHANGE) {
                return MikaProductOperations.invoke(name, a, port, writes)
            }
            val args = buildJsonObject {
                val booleanField = when (name) {
                    SET_LEARNING_REVIEW, SET_DREAM -> "enabled"
                    REVIEW_DREAM -> "approve"
                    else -> null
                }
                if (booleanField != null) {
                    val value = (a.o[booleanField] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                        ?: throw ArgError(booleanField, "must be a boolean")
                    put(booleanField, value)
                }
                val maxLimit = when (name) {
                    READ_APP -> MAX_SOURCE_PAGE
                    DREAM_STATUS -> MAX_DREAM_PAGE
                    else -> MAX_LIMIT
                }
                val maxOffset = if (name == DREAM_STATUS) MAX_DREAM_OFFSET else MAX_HTML
                a.int("limit", 1, maxLimit)?.let { put("limit", it) }
                a.int("offset", 0, maxOffset)?.let { put("offset", it) }
                a.o["actions"]?.takeUnless { it == JsonNull }?.let { actions ->
                    if (actions !is JsonArray || actions.size > MAX_TEST_ACTIONS || actions.any { it !is JsonObject }) {
                        throw ArgError("actions", "must be an array of up to $MAX_TEST_ACTIONS objects")
                    }
                    put("actions", actions)
                }
                for ((field, max) in textLimits) {
                    val min = if (field == "text" || (name == UPDATE_APP && (field == "description" || field == "emoji"))) 0 else 1
                    val raw = a.str(field, min = min, max = max) ?: continue
                    val value = if (field == "html" || field == "text") raw else raw.trim()
                    if (field == "project_id" && !projectId.matches(value)) throw ArgError(field, "must be a project ID returned by mika_list_projects")
                    if (field == "app_id" && !uuid.matches(value)) throw ArgError(field, "must be an app ID returned by the mini app tools")
                    if (field == "report_id" && !uuid.matches(value)) throw ArgError(field, "must be a report ID returned by mika_dream_status")
                    if (field == "revision" && !revision.matches(value)) {
                        val reader = if (name == SAVE_CORE_FILE) READ_CORE_FILE else READ_APP
                        throw ArgError(field, "must be the revision returned by $reader")
                    }
                    put(field, value)
                }
            }
            if (name == UPDATE_APP && args.keys.none(createAppArgs::containsKey)) {
                throw ArgError("update", "provide at least one of title, emoji, description, or html")
            }
            return try {
                val content = port.call(name, args)
                val committed = content["ok"] == JsonPrimitive(true) && when (name) {
                    SAVE_CORE_FILE -> content["status"] == JsonPrimitive("saved")
                    SET_DREAM -> content["enabled"] == args["enabled"]
                    REVIEW_DREAM -> content["status"] == JsonPrimitive("accepted") || content["status"] == JsonPrimitive("dismissed")
                    else -> false
                }
                ToolExecution(content, committed = committed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail("mika_operation_failed", "Mika could not read or update the local record.")
            }
        }
    }

    private fun unavailable() = fail("mika_tool_unavailable", "This operation is unavailable in this context.", recoverable = false)

    private fun productArgs() = mapOf(
        "operation" to str("Exact operation ID from ${MikaProductOperations.CATALOG}."),
        "arguments" to obj("Use the operation's properties and required fields from the catalog."),
    )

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
            capability(
                "app_operations", "current_and_task",
                "Discover and invoke shared operations for Mika's conversations, tasks, files, settings and other app features.",
                *listOfNotNull(MikaProductOperations.CATALOG, MikaProductOperations.READ,
                    MikaProductOperations.CHANGE.takeIf { writes }).toTypedArray(),
            )
            capability("tasks_and_runs", "current_and_task", "Find local records here. A task session handles execution, status and results.", RUNS)
            if (writes) capability("plans", "current_and_task", "Read, pause and resume local plans here. Task sessions can manage schedules where enabled.", PLANS, PAUSE, RESUME)
            else capability("plans", "current_read", "Read local plans here. Updates require an authorized user context.", PLANS)
            if (writes) capability("learning_review", "current_and_task", "Check or change periodic review of completed tasks for skill drafts.", LEARNING_REVIEW, SET_LEARNING_REVIEW)
            else capability("learning_review", "current_read", "Check periodic skill review. Updates require an authorized user context.", LEARNING_REVIEW)
            if (writes) capability("core_files", "current_and_task", "Inspect Mika's core files and save authorized edits to editable files.", LIST_CORE_FILES, READ_CORE_FILE, SAVE_CORE_FILE)
            else capability("core_files", "current_read", "Inspect Mika's core files.", LIST_CORE_FILES, READ_CORE_FILE)
            if (writes) capability("dream", "current_and_task", "Check Dream status and reports, schedule a run, or review an experience.", DREAM_STATUS, SET_DREAM, RUN_DREAM, REVIEW_DREAM)
            else capability("dream", "current_read", "Check Dream status and reports.", DREAM_STATUS)
            capability("files", "current_and_task", "Find saved files here. Processing and export use the task workspace or user-approved file access.", FILES)
            if (sideChats) capability("conversations", "current_and_task", "Start a side discussion or discover operations for existing conversations.", StartSideChat.NAME, MikaProductOperations.CATALOG)
            else capability("conversations", "current_and_task", "Discover operations for existing conversations.", MikaProductOperations.CATALOG)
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

package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.prompt.PersonaPrompt
import com.wangzan101.mika.core.prompt.PersonaStyle
import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str

private val personaId = str("An ID returned by mika_list_personas.")
private val personaLevels = PersonaStyle.Level.entries.map { it.wire }

internal val mikaPersonaOperations = listOf(
    MikaProductOperation(
        name = "mika_list_personas",
        description = "List Mika's saved personas, their current revisions and the active persona.",
        writes = false,
    ),
    MikaProductOperation(
        name = "mika_read_persona",
        description = "Read a saved persona's name, description, instructions and style, with an optional preview of that persona's prompt layer.",
        writes = false,
        properties = mapOf(
            "persona_id" to personaId,
            "preview" to bool("Include the generated persona prompt layer as shown in Settings."),
        ),
        required = listOf("persona_id"),
    ),
    MikaProductOperation(
        name = "mika_manage_persona",
        description = "Manage app-wide personas. Changes need the user's settings authorization. " +
            "Create selects a new default persona. Duplicate copies one. Update changes only supplied fields. " +
            "Delete queues a user confirmation, which is not a deletion receipt.",
        writes = true,
        properties = mapOf(
            "op" to str("Persona action.", listOf("create", "duplicate", "update", "activate", "use_default", "delete")),
            "persona_id" to personaId,
            "revision" to int("Exact current persona revision. Required for update and delete.", min = 1),
            "name" to str("Name for create, duplicate, or update, up to ${PersonaPrompt.MAX_NAME} characters. Optional for duplicate."),
            "description" to str("Optional new description for update, up to 160 characters. Empty clears it."),
            "prompt" to str("Optional new persona instructions for update, up to ${PersonaPrompt.MAX_PROMPT_CHARS} characters. Empty clears them."),
            "nickname" to str("Optional new assistant name for update. Empty restores Mika."),
            "base" to str("Optional base style for update.", PersonaStyle.Base.entries.map { it.wire }),
            "emoji_level" to str("Optional emoji frequency for update.", personaLevels),
            "answer_length" to str("Optional answer length for update.", personaLevels),
            "progress_detail" to str("Optional progress detail for update.", personaLevels),
        ),
        required = listOf("op"),
    ),
)

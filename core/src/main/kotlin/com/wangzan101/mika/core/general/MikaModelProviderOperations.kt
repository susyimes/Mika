package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str

internal val mikaModelProviderOperations = listOf(
    MikaProductOperation(
        name = "mika_provider_model_list",
        description = "Read the saved model catalog of an existing provider without making a network request. Use mika_model_catalog to get its provider ID. A listing can contain models that are not yet configured in Mika.",
        writes = false,
        properties = mapOf(
            "provider_id" to str("Existing provider ID."),
            "offset" to int("Offset from the previous catalog page. Defaults to 0.", 0, 10_000),
            "limit" to int("Records per page. Defaults to 10.", 1, 20),
        ),
        required = listOf("provider_id"),
    ),
    MikaProductOperation(
        name = "mika_refresh_provider_models",
        description = "Request user confirmation to fetch and save the latest model list from an existing provider. Uses its saved connection and never asks the agent to supply credentials.",
        writes = true,
        properties = mapOf("provider_id" to str("Existing provider ID.")),
        required = listOf("provider_id"),
    ),
    MikaProductOperation(
        name = "mika_test_configured_model",
        description = "Request user confirmation to run a short synthetic tool-call test against an already configured model. Reports whether the model replied and called the test tool.",
        writes = true,
        properties = mapOf("config_id" to str("Existing model config ID from mika_model_catalog.")),
        required = listOf("config_id"),
    ),
)

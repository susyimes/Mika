package com.wangzan101.mika.agent

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.core.selfcheck.CheckOutcome
import com.wangzan101.mika.core.selfcheck.SelfCheck
import com.wangzan101.mika.core.selfcheck.SelfCheckRunner
import com.wangzan101.mika.selfcheck.AndroidSelfCheck
import com.wangzan101.mika.settings.Prerequisites
import com.wangzan101.mika.settings.readSelfCheckSystemStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal suspend fun MikaApp.diagnosticsOperation(name: String): JsonObject = withContext(Dispatchers.IO) {
    if (name != "mika_self_check_status") return@withContext buildJsonObject {
        put("ok", false)
        put("error", "unknown_operation")
    }
    val snapshot = readSelfCheckSystemStatus(this@diagnosticsOperation, phone.shellControl)
    val check = AndroidSelfCheck(this@diagnosticsOperation) { snapshot }
    val device = check.facts()
    val compatibility = SelfCheckRunner.judgeDevice(device)
    val permissions = check.check(SelfCheck.PERMISSIONS)
    buildJsonObject {
        put("ok", true)
        put("status", "read")
        putJsonObject("device") {
            put("android_sdk", device.sdk)
            put("android_release", device.androidRelease)
            put("app_version", device.appVersion)
            put("app_build", device.appBuild)
            put("arm64", device.arm64)
            put("wireless_debugging_present", device.wirelessDebugging)
            put("developer_options_present", device.developerOptionsPage)
            put("phone_control_unavailable", device.phoneControlUnavailable)
            put("phone_helper_running", snapshot.builtinShell == BuiltinShellStatus.Running)
        }
        putJsonArray("checks") {
            diagnosticResult(SelfCheck.DEVICE, compatibility)
            diagnosticResult(SelfCheck.PERMISSIONS, permissions)
        }
        putJsonObject("additional_checks") {
            put("status", "not_run")
            put("available", device.sdk >= Prerequisites.MIN_SDK)
            put("requires_user", true)
            put("operation", "mika_open_maintenance")
            put("section", "self_check")
        }
    }
}

private fun JsonArrayBuilder.diagnosticResult(check: SelfCheck, result: CheckOutcome) = addJsonObject {
    put("check", check.key)
    put("outcome", result.status.name.lowercase())
    put("detail", result.detail)
    result.advice?.let { put("advice_code", it.name) }
}

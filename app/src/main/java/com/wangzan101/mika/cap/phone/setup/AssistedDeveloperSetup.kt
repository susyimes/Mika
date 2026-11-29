package com.wangzan101.mika.cap.phone.setup

import android.content.Context
import android.content.Intent
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.device.shell.BuiltinShellFix
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.core.device.shell.PhoneSetupFlow
import com.wangzan101.mika.settings.MikaPause

/** A single user-initiated setup session. The user confirms USB and WLAN prompts in Android Settings. */
internal suspend fun runAssistedDeveloperSetup(
    phone: PhoneServices,
    source: Context,
    service: ScreenAccessibility,
    profile: DeveloperOptionsProfile,
) {
    val app = service.applicationContext
    val resolver = app.contentResolver
    val pause = MikaPause.get(app)
    fun canContinue(from: Context) = !pause.paused() && ScreenAccessibility.instance.value === service &&
        (from !== service || DeveloperOptionsNavigator.hasForegroundSettings(service))

    var from = source
    if (!canContinue(from)) return
    val progress = PhoneSetupProgress(service)
    try {
        if (!runCatching { DeveloperSettings.developerOptions(resolver) }.getOrDefault(false)) {
            val entry = when (profile.start) {
                DeveloperOptionsStart.AboutPhone -> DeveloperSettings.aboutPhone().take(1)
                DeveloperOptionsStart.DeveloperOptions -> DeveloperSettings.developerOptionsPage().take(1)
            }
            if (!openSetupSettings(from, entry) || !DeveloperOptionsNavigator.enable(app, profile, progress::waitingForConfirmation)) return
            from = service
        }

        fun needsPairing(): Boolean = when (val status = PhoneSetupFlow.effectiveStatus(phone.shellControl.status.value, phone.pairing.repairing.value)) {
            BuiltinShellStatus.NotPaired -> true
            is BuiltinShellStatus.Failed -> status.reason.duringPairing || status.fix == BuiltinShellFix.RePair
            else -> false
        }
        if (!needsPairing() || !canContinue(from)) return
        if (!runCatching { DeveloperSettings.usbDebugging(resolver) }.getOrDefault(false)) {
            if (!openSetupSettings(from, DeveloperSettings.usbDebuggingPage()) ||
                !DeveloperOptionsNavigator.enableUsbDebugging(app, service, progress::waitingForConfirmation)
            ) return
            from = service
        }
        if (!needsPairing() || !canContinue(from) || !openSetupSettings(from, DeveloperSettings.wirelessDebuggingPage())) return
        phone.pairing.begin()
        WirelessPairingNavigator.openPairing(app, profile.wirelessLayout, progress::waitingForConfirmation)
    } finally {
        progress.close()
    }
}

private fun openSetupSettings(source: Context, intents: List<Intent>): Boolean = intents.any { intent ->
    val target = DeveloperOptionsNavigator.trustedSettingsIntent(source, intent) ?: return@any false
    if (source is ScreenAccessibility) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { source.startActivity(target) }.isSuccess
}

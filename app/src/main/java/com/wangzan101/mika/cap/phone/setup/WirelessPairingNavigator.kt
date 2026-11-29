package com.wangzan101.mika.cap.phone.setup

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.SystemPickers
import com.wangzan101.mika.cap.phone.a11y.breadthFirst
import com.wangzan101.mika.cap.phone.a11y.selfAndAncestors
import com.wangzan101.mika.settings.MikaPause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 用户从 Mika 发起配对后，只帮他在系统设置找到「无线调试」和「使用配对码配对设备」。 */
internal object WirelessPairingNavigator {
    private const val TIMEOUT_MS = 60_000L
    private const val CHECK_INTERVAL_MS = 400L
    private const val SCROLL_INTERVAL_MS = 700L
    private const val MAX_NODES = 400
    private const val MAX_SCROLLS = 6
    private const val MAX_ROW_NODES = 24
    private const val MAX_CLICK_ATTEMPTS = 2

    private val developerTitles = setOf("Developer options", "开发者选项", "开发人员选项", "開發人員選項", "開發者選項")
    private val wirelessTitles = setOf("Wireless debugging", "无线调试", "無線偵錯", "無線除錯", "無線調試")
    private val pairingTitles = setOf("Pair device with pairing code", "使用配对码配对设备", "使用配對碼配對裝置")
    private val dialogIds = setOf("android:id/alertTitle", "android:id/button1", "android:id/button2")
    private val consentPackages = setOf("android", "com.android.systemui")

    suspend fun openPairing(context: Context): Boolean = withContext(Dispatchers.Main.immediate) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext false
        val service = ScreenAccessibility.instance.value ?: return@withContext false
        val pm = context.packageManager
        val settings = trustedSettingsPackage(pm) ?: return@withContext false
        val pause = MikaPause.get(context)
        val settingsResources = runCatching { pm.getResourcesForApplication(settings) }.getOrNull()
        val developerLabels = developerTitles + settingsResources.strings(settings, "development_settings_title")
        val wirelessLabels = wirelessTitles + settingsResources.strings(settings, "enable_adb_wireless", "adb_wireless_settings")
        val pairingLabels = pairingTitles + settingsResources.strings(settings, "adb_pair_method_code_title")
        var settingsSeen = false
        var wirelessAttempts = 0
        var pairingRowVisible = false
        var pairingAttempts = 0
        var scrolls = 0
        withTimeoutOrNull(TIMEOUT_MS) {
            delay(CHECK_INTERVAL_MS)
            while (!pause.paused() && ScreenAccessibility.instance.value === service) {
                val window = focusedApplicationWindow(service)
                val root = runCatching { window?.root }.getOrNull()
                val foregroundPackage = root?.packageName?.toString()
                if (settingsSeen && foregroundPackage != null && foregroundPackage != settings && foregroundPackage !in consentPackages) {
                    return@withTimeoutOrNull false
                }
                val nodes = if (root != null && foregroundPackage == settings) {
                    settingsSeen = true
                    settingsNodes(root, settings)
                } else {
                    emptyList()
                }
                // 部分厂商把确认框和设置页放进同一窗口。等用户点完再继续找配对入口。
                if (nodes.isEmpty() || nodes.any { it.viewIdResourceName in dialogIds }) {
                    pairingRowVisible = false
                    delay(CHECK_INTERVAL_MS)
                    continue
                }

                val pairingRow = if (nodes.any { it.matches(wirelessLabels) }) {
                    findRow(nodes, settings, pairingLabels, "adb_pair_method_code_pref")
                } else {
                    null
                }
                // 开关变化期间设置页可能先刷新再弹出 WLAN 确认框。等配对入口稳定后再点。
                if (pairingRow != null && pairingRowVisible) {
                    if (pairingRow.runAction(AccessibilityNodeInfo.ACTION_CLICK)) return@withTimeoutOrNull true
                    if (++pairingAttempts == MAX_CLICK_ATTEMPTS) return@withTimeoutOrNull false
                }
                pairingRowVisible = pairingRow != null

                if (wirelessAttempts < MAX_CLICK_ATTEMPTS && pairingRow == null && nodes.any { it.matches(developerLabels) }) {
                    val wirelessRow = findRow(nodes, settings, wirelessLabels, "toggle_adb_wireless")
                    if (wirelessRow != null) {
                        // 只有主行和开关各自可点时才自动进入子页，避免厂商把整行做成开关。
                        wirelessAttempts++
                        if (!wirelessRow.hasSeparateSwitch(settings, wirelessLabels) ||
                            wirelessRow.runAction(AccessibilityNodeInfo.ACTION_CLICK)
                        ) {
                            wirelessAttempts = MAX_CLICK_ATTEMPTS
                        }
                    } else if (scrolls < MAX_SCROLLS) {
                        val list = nodes.firstOrNull { it.isScrollable && it.canScrollForward() }
                        if (list != null) {
                            scrolls++
                            if (!list.runAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) scrolls = MAX_SCROLLS
                            delay(SCROLL_INTERVAL_MS)
                            continue
                        }
                    }
                }
                delay(CHECK_INTERVAL_MS)
            }
            false
        } ?: false
    }

    private fun trustedSettingsPackage(pm: PackageManager): String? {
        val settings = SystemPickers.settingsPackage(pm) ?: return null
        val developerOptions = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).setPackage(settings)
        return runCatching { pm.resolveActivity(developerOptions, PackageManager.MATCH_SYSTEM_ONLY) }
            .getOrNull()?.activityInfo?.packageName
    }

    /** 使用当前系统语言的设置原文，厂商删改资源名时继续用内置常见译名。 */
    @SuppressLint("DiscouragedApi")
    private fun Resources?.strings(settings: String, vararg names: String): List<String> {
        val resources = this ?: return emptyList()
        return names.mapNotNull { name ->
            runCatching {
                val id = resources.getIdentifier(name, "string", settings)
                if (id == 0) null else resources.getString(id).trim().takeIf(String::isNotEmpty)
            }.getOrNull()
        }
    }

    private fun focusedApplicationWindow(service: ScreenAccessibility): AccessibilityWindowInfo? {
        val window = service.windowsOn(Display.DEFAULT_DISPLAY)
            .filter { it.isActive || it.isFocused }
            .maxByOrNull { it.layer } ?: return null
        return window.takeIf { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive && it.isFocused }
    }

    private fun settingsNodes(root: AccessibilityNodeInfo, settings: String): List<AccessibilityNodeInfo> =
        runCatching {
            root.breadthFirst(MAX_NODES).filter { it.isVisibleToUser && it.packageName?.toString() == settings }.toList()
        }.getOrDefault(emptyList())

    private fun findRow(
        nodes: List<AccessibilityNodeInfo>,
        settings: String,
        titles: Set<String>,
        resourceName: String,
    ): AccessibilityNodeInfo? = runCatching {
        nodes.asSequence()
            .filter { it.isEnabled && !it.isSwitch() && (it.viewIdResourceName == "$settings:id/$resourceName" || it.matches(titles)) }
            .flatMap { it.selfAndAncestors(3) }
            .firstOrNull {
                it.packageName?.toString() == settings && it.isVisibleToUser && it.isEnabled && it.isClickable && !it.isSwitch()
            }
    }.getOrNull()

    private fun AccessibilityNodeInfo.matches(titles: Set<String>): Boolean = titles.any {
        it.equals(text?.toString()?.trim(), ignoreCase = true) ||
            it.equals(contentDescription?.toString()?.trim(), ignoreCase = true)
    }

    private fun AccessibilityNodeInfo.isSwitch(): Boolean = isCheckable || className?.endsWith("Switch") == true

    private fun AccessibilityNodeInfo.hasSeparateSwitch(settings: String, titles: Set<String>): Boolean = runCatching {
        breadthFirst(MAX_ROW_NODES).drop(1).any {
            it.packageName?.toString() == settings && it.isVisibleToUser && it.isSwitch() && it.isClickable && it.matches(titles)
        }
    }.getOrDefault(false)

    private fun AccessibilityNodeInfo.canScrollForward(): Boolean =
        actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }

    private fun AccessibilityNodeInfo.runAction(action: Int): Boolean = runCatching { performAction(action) }.getOrDefault(false)
}

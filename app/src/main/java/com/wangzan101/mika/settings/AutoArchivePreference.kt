package com.wangzan101.mika.settings

import com.wangzan101.mika.MikaApp

/** Apply the new policy and trigger the same archive pass used by the settings screen. */
internal fun MikaApp.updateAutoArchivePreference(days: Int): Boolean {
    if (!FeatureFlags.get(this).setAutoArchiveDays(days)) return false
    autoArchiveNow()
    return true
}

package com.wangzan101.mika.skills

import android.content.Context
import com.wangzan101.mika.core.learn.skills.SkillFetch

/** The market catalog is selected in settings and reused by every market entry point. */
internal class SkillMarketSource(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("skill_market", Context.MODE_PRIVATE)

    fun current(): String? = prefs.getString("repo", null)?.let(::validated)

    fun accepts(value: String): Boolean = validated(value) != null

    fun save(value: String): String? {
        val source = validated(value) ?: return null
        prefs.edit().putString("repo", source).apply()
        return source
    }

    private fun validated(value: String): String? = value.trim()
        .takeIf { SkillFetch.github(it) != null || it.startsWith("https://") }
}

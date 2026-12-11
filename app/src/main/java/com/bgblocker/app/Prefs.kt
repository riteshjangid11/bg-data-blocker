package com.bgblocker.app

import android.content.Context

object Prefs {
    private const val PREF_NAME = "bg_blocker_prefs"
    private const val KEY_ENABLED = "firewall_enabled"
    private const val KEY_ALLOWED_BG = "allowed_bg_apps"
    private const val KEY_INCLUDE_SYSTEM = "include_system_apps"
    private const val KEY_LAST_STATUS = "last_status_text"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        sp(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isIncludeSystem(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_INCLUDE_SYSTEM, false)

    fun setIncludeSystem(ctx: Context, include: Boolean) {
        sp(ctx).edit().putBoolean(KEY_INCLUDE_SYSTEM, include).apply()
    }

    fun getLastStatus(ctx: Context): String? = sp(ctx).getString(KEY_LAST_STATUS, null)

    fun setLastStatus(ctx: Context, status: String?) {
        sp(ctx).edit().putString(KEY_LAST_STATUS, status).apply()
    }

    fun getAllowedBgApps(ctx: Context): MutableSet<String> {
        val saved = sp(ctx).getStringSet(KEY_ALLOWED_BG, emptySet()) ?: emptySet()
        return HashSet(saved)
    }

    fun setAllowedInBg(ctx: Context, pkg: String, allowed: Boolean) {
        val set = getAllowedBgApps(ctx)
        if (allowed) set.add(pkg) else set.remove(pkg)
        sp(ctx).edit().putStringSet(KEY_ALLOWED_BG, set).apply()
    }
}

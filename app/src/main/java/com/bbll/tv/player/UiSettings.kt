package com.bbll.tv.player

import android.content.Context

/** 播放页显示相关的小设置（独立 prefs，不进「清理本地缓存」范围）。 */
object UiSettings {

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("player_ui", Context.MODE_PRIVATE)

    /** 观看时是否定时在右上角显示当前时间（默认关）。 */
    fun clockEnabled(context: Context): Boolean =
        prefs(context).getBoolean("clock", false)

    fun setClockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("clock", enabled).apply()
    }

    /**
     * 闲置屏保延迟（分钟）：0 = 关闭，默认关闭。
     * 兼容旧版布尔开关：只有旧字段开过、还没设置过延迟时，沿用 3 分钟。
     */
    fun screensaverDelayMinutes(context: Context): Int {
        val prefs = prefs(context)
        if (prefs.contains("screensaver_delay_min")) {
            return prefs.getInt("screensaver_delay_min", 0)
        }
        return if (prefs.getBoolean("screensaver", false)) 3 else 0
    }

    fun setScreensaverDelayMinutes(context: Context, minutes: Int) {
        val value = minutes.coerceAtLeast(0)
        prefs(context).edit()
            .putInt("screensaver_delay_min", value)
            // 同步旧字段，避免降级到旧版本后行为突变
            .putBoolean("screensaver", value > 0)
            .apply()
    }

    // ------------------------------------------------------------- 卡片角标

    const val BADGE_SUBTITLE_AI = "badge_subtitle_ai"
    const val BADGE_SUBTITLE_HUMAN = "badge_subtitle_human"
    const val BADGE_VIP = "badge_vip"
    const val BADGE_PAID = "badge_paid"

    /** 卡片角标是否显示；默认全显示，只记录被关掉的项。 */
    fun badgeVisible(context: Context, key: String): Boolean =
        key !in hiddenBadges(context)

    fun setBadgeVisible(context: Context, key: String, visible: Boolean) {
        val hidden = hiddenBadges(context).toMutableSet()
        if (visible) hidden.remove(key) else hidden.add(key)
        prefs(context).edit().putStringSet("hidden_badges", hidden).apply()
    }

    private fun hiddenBadges(context: Context): Set<String> =
        prefs(context).getStringSet("hidden_badges", emptySet())?.toSet().orEmpty()
}

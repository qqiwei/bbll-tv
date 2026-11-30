package com.bbll.tv.player

import android.content.Context

/**
 * 字幕显示设置（独立 prefs，不进「清理本地缓存」范围）。
 *
 * 默认关闭：首次播放不会请求字幕、也不显示；在播放页菜单栏点「字幕」
 * 选一条轨道后才开启，并记住所选语言，下次播放自动套用。
 */
object SubtitleSettings {

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("subtitles", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean =
        prefs(context).getBoolean("enabled", false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled", enabled).apply()
    }

    /** 上次选中的字幕语言（`lan`，如 `ai-zh` / `zh-CN`），空表示没选过。 */
    fun trackLan(context: Context): String =
        prefs(context).getString("lan", "").orEmpty()

    fun setTrackLan(context: Context, lan: String) {
        prefs(context).edit().putString("lan", lan).apply()
    }
}

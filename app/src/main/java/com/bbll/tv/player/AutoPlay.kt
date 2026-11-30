package com.bbll.tv.player

import android.content.Context

/**
 * 连播设置（主页用户名菜单 → 连播设置）。
 *
 * 四种模式：
 *   - 自动停止播放（默认）：播完就停在最后一帧
 *   - 自动连播：播完立即播下一集（UGC 下一个分P / 合集下一支视频 / PGC 下一话）
 *   - 自动连播定时：正常自动连播，但从开始播放起 N 分钟后停止并退出播放页
 *   - 自动重播：播完从头重播当前视频
 *
 * 单独存在 "autoplay" prefs 里：主页「清理本地缓存」清的是播放进度/清晰度/图片缓存，
 * 不应该把用户的连播习惯一起重置。
 */
object AutoPlay {

    const val MODE_STOP = "stop"      // 自动停止播放
    const val MODE_NEXT = "next"      // 自动连播
    const val MODE_TIMER = "timer"    // 自动连播定时
    const val MODE_REPEAT = "repeat"  // 自动重播

    /** 定时连播的等待时长范围（分钟）与档位。 */
    const val MIN_DELAY_MIN = 1
    const val MAX_DELAY_MIN = 120
    const val DEFAULT_DELAY_MIN = 5
    val DELAY_PRESETS = listOf(1, 3, 5, 10, 15, 30)

    private val MODES = setOf(MODE_STOP, MODE_NEXT, MODE_TIMER, MODE_REPEAT)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("autoplay", Context.MODE_PRIVATE)

    fun mode(context: Context): String {
        val value = prefs(context).getString("mode", MODE_STOP)
        return if (value != null && value in MODES) value else MODE_STOP
    }

    fun setMode(context: Context, mode: String) {
        val safe = if (mode in MODES) mode else MODE_STOP
        prefs(context).edit().putString("mode", safe).apply()
    }

    fun delayMinutes(context: Context): Int =
        prefs(context).getInt("delay_min", DEFAULT_DELAY_MIN).coerceIn(MIN_DELAY_MIN, MAX_DELAY_MIN)

    fun setDelayMinutes(context: Context, minutes: Int) {
        prefs(context).edit()
            .putInt("delay_min", minutes.coerceIn(MIN_DELAY_MIN, MAX_DELAY_MIN))
            .apply()
    }

    /** 定时停止的播放时长（毫秒）。 */
    fun delayMs(context: Context): Long = delayMinutes(context) * 60_000L

    /** 菜单里展示的当前设置文案。 */
    fun modeLabel(context: Context): String = when (mode(context)) {
        MODE_NEXT -> "自动连播"
        MODE_TIMER -> "自动连播定时 · ${delayMinutes(context)} 分钟后停止"
        MODE_REPEAT -> "自动重播"
        else -> "自动停止播放"
    }
}

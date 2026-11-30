package com.bbll.tv.audio

import android.content.Context

/** 音频转发设置：接收端地址、开关、手动音画微调。 */
object RelaySettings {

    private const val PREFS = "audio_relay"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("enabled", value).apply()
    }

    fun receiverIp(context: Context): String? =
        prefs(context).getString("ip", null)?.takeIf { it.isNotBlank() }

    fun receiverPort(context: Context): Int =
        prefs(context).getInt("port", AudioRelay.AUDIO_PORT)

    fun receiverName(context: Context): String =
        prefs(context).getString("name", "") ?: ""

    fun setReceiver(context: Context, ip: String, port: Int, name: String) {
        prefs(context).edit()
            .putString("ip", ip)
            .putInt("port", port)
            .putString("name", name)
            .apply()
    }

    /** 手动微调（毫秒）：正数让画面再晚一点，用来补蓝牙没上报的那部分延迟。 */
    fun trimMs(context: Context): Int = prefs(context).getInt("trim_ms", 0)

    fun setTrimMs(context: Context, value: Int) {
        prefs(context).edit().putInt("trim_ms", value.coerceIn(-400, 400)).apply()
    }

    /** 上次测到的延迟，下一次起播先用它当初始值，避免第一秒音画不同步。 */
    /** 播放页左上角是否常驻显示「音频转发 · 延迟」。默认关。 */
    fun showStatus(context: Context): Boolean = prefs(context).getBoolean("show_status", false)

    fun setShowStatus(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("show_status", value).apply()
    }

    fun lastLatencyUs(context: Context): Long =
        prefs(context).getLong("last_latency_us", 0)

    fun setLastLatencyUs(context: Context, value: Long) {
        prefs(context).edit().putLong("last_latency_us", value).apply()
    }
}

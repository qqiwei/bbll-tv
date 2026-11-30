package com.bbll.tv.ui

import android.os.SystemClock
import android.util.SparseLongArray

/**
 * 通用按键限频：同一个 keyCode 在 intervalMs 内只放行第一次，其余由调用方消费掉。
 *
 * 老电视/盒子在连发遥控器时容易把按键事件堆在队列里（焦点切换、快进快退提示都会延迟），
 * 在入口处按 keyCode 做一次频率限制，比在各处零散地防抖更统一。
 */
class KeyEventThrottler(private val defaultIntervalMs: Long = 80L) {

    private val lastAt = SparseLongArray()

    fun allow(keyCode: Int, intervalMs: Long = defaultIntervalMs): Boolean {
        val now = SystemClock.uptimeMillis()
        val last = lastAt.get(keyCode, 0L)
        if (last != 0L && now - last < intervalMs) return false
        lastAt.put(keyCode, now)
        return true
    }
}

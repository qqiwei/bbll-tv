package com.bbll.tv.audio

import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.bbll.tv.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 主菜单里的「音频转发」设置：选接收端、开关、音画微调。 */
object RelayDialogs {

    fun show(activity: AppCompatActivity, onChanged: () -> Unit = {}) {
        val enabled = RelaySettings.enabled(activity)
        val name = RelaySettings.receiverName(activity).ifBlank { "未选择" }
        val latency = RelaySettings.lastLatencyUs(activity).toInt() / 1000
        val items = arrayOf(
            if (enabled) "关闭音频转发（$name · ${latency}ms）"
            else activity.getString(R.string.relay_enable),
            activity.getString(R.string.relay_search),
            activity.getString(R.string.relay_trim, RelaySettings.trimMs(activity)),
            if (RelaySettings.showStatus(activity)) "播放页状态提示：开" else "播放页状态提示：关",
            "手动输入接收端 IP…",
        )
        AlertDialog.Builder(activity)
            .setTitle(R.string.relay_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> if (enabled) {
                        RelaySettings.setEnabled(activity, false)
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.relay_off_toast),
                            Toast.LENGTH_SHORT,
                        ).show()
                        onChanged()
                    } else {
                        searchAndPick(activity, onChanged)
                    }

                    1 -> searchAndPick(activity, onChanged)
                    2 -> showTrim(activity, onChanged)
                    3 -> {
                        val next = !RelaySettings.showStatus(activity)
                        RelaySettings.setShowStatus(activity, next)
                        Toast.makeText(
                            activity,
                            if (next) "播放页会显示延迟，重新进播放页生效" else "已关闭播放页状态提示",
                            Toast.LENGTH_SHORT,
                        ).show()
                        onChanged()
                    }

                    4 -> manualIp(activity, onChanged)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun searchAndPick(activity: AppCompatActivity, onChanged: () -> Unit) {
        val progress = AlertDialog.Builder(activity)
            .setTitle(R.string.relay_searching)
            .setMessage(R.string.relay_hint)
            .setNegativeButton("取消", null)
            .create()
        progress.show()
        activity.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { AudioRelay.discover(activity, 1800) }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            progress.dismiss()
            if (found.isEmpty()) {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.relay_title)
                    .setMessage(R.string.relay_none)
                    .setPositiveButton("知道了", null)
                    .show()
                return@launch
            }
            val labels = found.map { "${it.name}\n${it.ip}:${it.port}" }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle(R.string.relay_list_title)
                .setItems(labels) { _, index ->
                    val receiver = found[index]
                    RelaySettings.setReceiver(activity, receiver.ip, receiver.port, receiver.name)
                    RelaySettings.setEnabled(activity, true)
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.relay_picked, receiver.name),
                        Toast.LENGTH_SHORT,
                    ).show()
                    onChanged()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /** 广播被路由/防火墙挡住时的兜底：直接填 Mac 的 IP。 */
    private fun manualIp(activity: AppCompatActivity, onChanged: () -> Unit) {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(RelaySettings.receiverIp(activity) ?: "")
            hint = "192.168.1.10"
            setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(activity)
            .setTitle("接收端 IP")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.count { it == '.' } != 3 || ip.any { !(it.isDigit() || it == '.') }) {
                    Toast.makeText(activity, "IP 格式不对：$ip", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                RelaySettings.setReceiver(activity, ip, AudioRelay.AUDIO_PORT, "Mac")
                RelaySettings.setEnabled(activity, true)
                Toast.makeText(
                    activity,
                    activity.getString(R.string.relay_picked, ip),
                    Toast.LENGTH_SHORT,
                ).show()
                onChanged()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showTrim(activity: AppCompatActivity, onChanged: () -> Unit) {
        val current = RelaySettings.trimMs(activity)
        val values = (-200..200 step 20).toList()
        val labels = values.map {
            when (it) {
                0 -> "0 ms（只用自动测速）"
                else -> if (it > 0) "+$it ms（画面再晚一点）" else "$it ms（画面早一点）"
            }
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(R.string.relay_trim)
            .setSingleChoiceItems(labels, values.indexOf(current).coerceAtLeast(0)) { dialog, which ->
                RelaySettings.setTrimMs(activity, values[which])
                dialog.dismiss()
                Toast.makeText(
                    activity,
                    activity.getString(R.string.relay_trim, values[which]),
                    Toast.LENGTH_SHORT,
                ).show()
                onChanged()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}

package com.bbll.tv.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import coil.load

/**
 * 闲置屏保：全屏轮播收藏封面（静音、纯本地/缓存图片），任意键或触摸退出。
 *
 * 不使用视频播放，避免写观看历史、收藏置顶、自动连播等副作用，资源开销也最小。
 */
class CoverScreensaver(
    private val activity: Activity,
    private val covers: List<String>,
    private val onDismissed: () -> Unit,
) {

    private var dialog: Dialog? = null
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var front: ImageView
    private lateinit var back: ImageView
    private var showingFront = true
    private var index = 0
    private var finished = false

    fun show() {
        if (covers.isEmpty() || dialog != null) return
        val dm = activity.resources.displayMetrics
        val root = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        back = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0f
        }
        front = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0f
        }
        root.addView(back, matchParent())
        root.addView(front, matchParent())

        val hint = TextView(activity).apply {
            text = "按任意键退出"
            setTextColor(0x99FFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, (8 * dm.density).toInt(), 0, (8 * dm.density).toInt())
        }
        root.addView(
            hint,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = (48 * dm.density).toInt() },
        )
        hint.animate().alpha(0f).setStartDelay(5_000).setDuration(800).start()

        root.setOnClickListener { dismiss() }

        val d = Dialog(activity).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setContentView(root)
            setCancelable(false)
            window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundDrawable(ColorDrawable(Color.BLACK))
                addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            setOnKeyListener { _, _, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    dismiss()
                    true
                } else false
            }
            setOnDismissListener {
                cleanup()
                if (!finished) {
                    finished = true
                    onDismissed()
                }
            }
        }
        dialog = d
        d.show()
        loadFirst()
    }

    fun dismiss() {
        dialog?.dismiss()
    }

    private fun loadFirst() {
        loadSlide(front, covers[0]) {
            front.animate().alpha(1f).setDuration(700).start()
            scheduleNext()
        }
    }

    private fun scheduleNext() {
        if (finished) return
        handler.postDelayed({ next() }, SLIDE_MS)
    }

    private fun next() {
        if (finished) return
        index = (index + 1) % covers.size
        val incoming = if (showingFront) back else front
        val outgoing = if (showingFront) front else back
        incoming.alpha = 0f
        incoming.bringToFront()
        loadSlide(incoming, covers[index]) {
            incoming.animate().alpha(1f).setDuration(800).start()
            outgoing.animate().alpha(0f).setDuration(800).start()
            showingFront = !showingFront
            scheduleNext()
        }
    }

    private fun loadSlide(view: ImageView, url: String, onReady: () -> Unit) {
        view.load(url) {
            crossfade(false)
            listener(
                onSuccess = { _, _ -> if (!finished) onReady() },
                onError = { _, _ ->
                    // 单张失败就跳到下一张，保持当前画面
                    if (!finished) scheduleNext()
                },
            )
        }
    }

    private fun cleanup() {
        finished = true
        handler.removeCallbacksAndMessages(null)
        dialog = null
    }

    private fun matchParent() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )

    private companion object {
        const val SLIDE_MS = 8_000L
    }
}

package com.bbll.tv.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.bbll.tv.audio.AudioRelay
import com.bbll.tv.audio.RelayRenderersFactory
import com.bbll.tv.audio.RelaySettings
import com.bbll.tv.databinding.ActivityLanPlayerBinding
import com.bbll.tv.net.LanLibraryClient
import com.bbll.tv.net.LanVideo
import kotlin.math.abs

/**
 * 播放局域网里的单个视频文件（HTTP + Range）。
 *
 * 交互对齐 B 站播放页：
 *   OK        暂停 / 继续
 *   左 / 右   快退 / 快进 10 秒
 *   上        呼出底部时间线，焦点落在进度条上（左 / 右按片长/120 大步跳转）
 *   下 / BACK 收起控制条（再按 BACK 退出）
 *
 * 进度每 15 秒上报给 `dyt serve`（POST /api/progress），退出/暂停/播完时补一次；
 * 下次打开同一个文件自动续播。
 */
class LanPlayerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_URL = "lan_url"
        private const val EXTRA_TITLE = "lan_title"
        private const val EXTRA_PATH = "lan_path"
        private const val EXTRA_POSITION = "lan_position"
        private const val EXTRA_DURATION = "lan_duration"
        private const val SEEK_STEP_MS = 10_000L
        private const val REPORT_INTERVAL_MS = 15_000L

        fun start(context: Context, video: LanVideo) {
            val startAt = if (video.finished) 0L else video.position
            context.startActivity(
                Intent(context, LanPlayerActivity::class.java)
                    .putExtra(EXTRA_URL, video.url)
                    .putExtra(EXTRA_TITLE, video.name)
                    .putExtra(EXTRA_PATH, video.path)
                    .putExtra(EXTRA_POSITION, startAt)
                    .putExtra(EXTRA_DURATION, video.duration)
            )
        }
    }

    private lateinit var binding: ActivityLanPlayerBinding
    private var player: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())

    private var serverBase: String = ""
    private var videoPath: String = ""
    private var startAt: Long = 0
    private var controlVisible = false
    private var seekingByUser = false

    private val uiTick = object : Runnable {
        override fun run() {
            updateBar()
            handler.postDelayed(this, 500)
        }
    }

    private val autoHide = Runnable { hideControlBar() }

    private val reportTick = object : Runnable {
        override fun run() {
            reportProgress()
            handler.postDelayed(this, REPORT_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLanPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val url = intent.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) {
            finish()
            return
        }
        binding.title.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        videoPath = intent.getStringExtra(EXTRA_PATH).orEmpty()
        startAt = intent.getLongExtra(EXTRA_POSITION, 0L)
        serverBase = baseOf(url)

        // 音频转发开着且接收端在线时，声音走局域网耳机
        AudioRelay.prepare(this)
        startRelayStatusTicker()
        val exo = ExoPlayer.Builder(this)
            .setRenderersFactory(RelayRenderersFactory(this))
            .build()
        player = exo

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                binding.loading.visibility =
                    if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (playbackState == Player.STATE_ENDED) {
                    reportProgress(finished = true)
                }
                if (controlVisible) updateBar()
            }

            override fun onPlayerError(error: PlaybackException) {
                binding.loading.visibility = View.GONE
                binding.error.text =
                    getString(com.bbll.tv.R.string.lan_play_failed, error.errorCodeName)
                binding.error.visibility = View.VISIBLE
            }
        })

        val dataSource = DefaultDataSource.Factory(this)
        val mediaItem = MediaItem.fromUri(url)
        if (startAt > 5_000) {
            exo.setMediaItem(mediaItem, startAt)
            Toast.makeText(this, "从 ${fmt(startAt)} 继续播放", Toast.LENGTH_SHORT).show()
        } else {
            exo.setMediaItem(mediaItem)
        }
        exo.playWhenReady = true
        exo.prepare()
        binding.playerView.player = exo

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                seekingByUser = true
                player?.seekTo(progress.toLong())
                binding.posText.text = fmt(progress.toLong())
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                seekingByUser = false
                scheduleHide()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        handler.postDelayed(reportTick, REPORT_INTERVAL_MS)
    }

    override fun onStop() {
        handler.removeCallbacks(reportTick)
        reportProgress()
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        reportProgress()
        binding.playerView.player = null
        player?.release()
        player = null
        AudioRelay.stop()
        super.onDestroy()
    }

    private fun startRelayStatusTicker() {
        object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                val text = if (RelaySettings.showStatus(this@LanPlayerActivity)) {
                    AudioRelay.status(this@LanPlayerActivity)
                } else {
                    ""
                }
                binding.relayStatus.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
                binding.relayStatus.text = if (text.isBlank()) "" else "🎧 $text"
                handler.postDelayed(this, 1000)
            }
        }.run()
    }

    // ------------------------------------------------------------ 按键
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)

        if (controlVisible) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    hideControlBar()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    hideControlBar()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (currentFocus === binding.seekBar) {
                        seekBy(-barSeekStepMs())
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (currentFocus === binding.seekBar) {
                        seekBy(barSeekStepMs())
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    togglePlayPause()
                    scheduleHide()
                    return true
                }
            }
            scheduleHide()
            return super.dispatchKeyEvent(event)
        }

        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                showControlBar()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                finish()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            -> {
                togglePlayPause()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                seekBy(-SEEK_STEP_MS)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                seekBy(SEEK_STEP_MS)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------ 播放控制
    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) {
            exo.pause()
            flash("已暂停")
        } else {
            exo.play()
            flash("播放中")
        }
        reportProgress()
    }

    /** 画面上的快进/快退：固定 10 秒。 */
    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        if (exo.playbackState == Player.STATE_IDLE) return
        val duration = if (exo.duration == C.TIME_UNSET) Long.MAX_VALUE else exo.duration
        exo.seekTo((exo.currentPosition + deltaMs).coerceIn(0, duration))
        val label = if (deltaMs > 0) "快进" else "快退"
        flash("$label ${abs(deltaMs) / 1000} 秒")
        if (controlVisible) updateBar()
    }

    /** 进度条上的左右步长：片长/120，夹在 30 秒 ~ 5 分钟。 */
    private fun barSeekStepMs(): Long {
        val duration = player?.duration ?: C.TIME_UNSET
        return if (duration != C.TIME_UNSET && duration > 0) {
            (duration / 120).coerceIn(30_000L, 300_000L)
        } else {
            60_000L
        }
    }

    // ------------------------------------------------------------ 控制条
    private fun showControlBar() {
        controlVisible = true
        binding.controlBar.visibility = View.VISIBLE
        binding.seekBar.requestFocus()
        updateBar()
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        scheduleHide()
    }

    private fun hideControlBar() {
        controlVisible = false
        binding.controlBar.visibility = View.GONE
        handler.removeCallbacks(uiTick)
        handler.removeCallbacks(autoHide)
        binding.root.requestFocus()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(autoHide)
        handler.postDelayed(autoHide, 6_000)
    }

    private fun updateBar() {
        val exo = player ?: return
        val duration = if (exo.duration == C.TIME_UNSET || exo.duration <= 0) 0L else exo.duration
        if (duration > 0) {
            binding.seekBar.max = duration.toInt()
            if (!seekingByUser) {
                binding.seekBar.progress = exo.currentPosition.toInt()
                binding.posText.text = fmt(exo.currentPosition)
            }
            binding.durText.text = fmt(duration)
        }
    }

    /** 短暂的状态提示（已暂停 / 快进 10 秒）。 */
    private fun flash(text: String) {
        binding.stateHint.text = text
        binding.stateHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideFlash)
        handler.postDelayed(hideFlash, 800)
    }

    private val hideFlash = Runnable { binding.stateHint.visibility = View.GONE }

    // ------------------------------------------------------------ 进度上报
    private fun reportProgress(finished: Boolean = false) {
        val exo = player ?: return
        val duration = if (exo.duration == C.TIME_UNSET || exo.duration <= 0) 0L else exo.duration
        if (duration <= 0 || videoPath.isBlank() || serverBase.isBlank()) return
        val position = if (finished) duration else exo.currentPosition
        LanLibraryClient.report(serverBase, videoPath, position, duration)
    }

    private fun baseOf(url: String): String {
        val uri = Uri.parse(url)
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "${uri.scheme}://${uri.host}$port"
    }

    private fun fmt(ms: Long): String {
        val total = (ms / 1000).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}

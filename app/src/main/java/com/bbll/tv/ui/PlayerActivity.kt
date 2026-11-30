package com.bbll.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Button
import android.net.Uri
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import java.io.File
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.bbll.tv.audio.AudioRelay
import com.bbll.tv.audio.RelayRenderersFactory
import com.bbll.tv.audio.RelaySettings
import com.bbll.tv.databinding.ActivityPlayerBinding
import com.bbll.tv.model.Page
import com.bbll.tv.model.PlayInfo
import com.bbll.tv.model.Quality
import com.bbll.tv.model.SubtitleCue
import com.bbll.tv.model.SubtitleTrack
import com.bbll.tv.net.Api
import com.bbll.tv.net.Bili
import com.bbll.tv.player.AutoPlay
import com.bbll.tv.player.MpdBuilder
import com.bbll.tv.player.SubtitleSettings
import com.bbll.tv.player.UiSettings
import kotlinx.coroutines.launch

class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private var player: ExoPlayer? = null
    private var playInfo: PlayInfo? = null
    private var currentQn = 80
    private var bvid: String = ""
    private var cid: Long = 0
    private var epId: Long = 0
    private var title: String = ""

    /** HEVC 尝试失败后置 true，改用纯 AVC 轨重试。 */
    private var avcOnly = false

    /** cid 是否由调用方显式指定（显式时不走历史续播）。 */
    private var cidExplicit = false

    /** 标题第二行：当前集/分P 名称。 */
    private var episodeLine = ""

    /** 历史/进度上报用。 */
    private var aid: Long = 0
    private var pgcAid: Long = 0
    private var reportJob: kotlinx.coroutines.Job? = null

    /** 底部控制条（进度条+菜单行）是否可见。 */
    private var controlVisible = false
    private var controlJob: kotlinx.coroutines.Job? = null
    /** 本次播放会话内的缓存：分P（bvid -> parts）、合集列表（懒加载）。 */
    private val partsCache = mutableMapOf<String, List<Page>>()
    private var seasonCache: List<Api.SeasonEpisode>? = null
    private var seasonLoaded = false
    private var lastUserSeek = 0L

    /** 字幕：当前轨道、时间轴与刷新任务。默认关闭，见 [SubtitleSettings]。 */
    private var subtitleTrack: SubtitleTrack? = null
    private var subtitleCues: List<SubtitleCue> = emptyList()
    private var subtitleJob: kotlinx.coroutines.Job? = null
    private var subtitleTickerJob: kotlinx.coroutines.Job? = null
    private var subtitleLoading = false
    private var subtitleText: String? = null

    /** 标题自动隐藏 / 定时时钟。 */
    private var titleHideJob: kotlinx.coroutines.Job? = null
    private var clockJob: kotlinx.coroutines.Job? = null
    private val timeFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())

    /** 快进/快退按键限频 + 合并，避免连发时 Toast/seek 堆积。 */
    private val seekThrottle = KeyEventThrottler(50)
    private var pendingSeekMs = 0L
    private var seekJob: kotlinx.coroutines.Job? = null
    private var hintJob: kotlinx.coroutines.Job? = null

    /** 连播/重播：一次播放结束只处理一次（重播后重新置 false）。 */
    private var endingHandled = false
    /** 「自动连播定时」的到点停止计时器：从开始播放算起，只启动一次。 */
    private var stopTimerJob: kotlinx.coroutines.Job? = null
    private var stopTimerStarted = false

    /** 从「收藏夹」进入播放：第一次上报进度时把该收藏夹里的当前视频置顶，只做一次。 */
    private var fromFavorites = false
    private var favoriteFolderId = 0L
    private var favoriteBumped = false

    /** 「下一集」目标：epId>0 为 PGC 剧集，否则按 UGC 的 bvid + cid。 */
    private data class NextTarget(
        val epId: Long,
        val bvid: String,
        val cid: Long,
        val firstLine: String,
        val secondLine: String,
        val aid: Long = 0,
    )

    private val prefs by lazy { getSharedPreferences("player", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.keepScreenOn = true

        // adb -e 传进来的是 String，这里两种都收
        bvid = intent.getStringExtra(EXTRA_BVID).orEmpty()
        cid = intent.getStringExtra(EXTRA_CID)?.toLongOrNull() ?: intent.getLongExtra(EXTRA_CID, 0)
        cidExplicit = cid > 0
        epId = intent.getStringExtra(EXTRA_EP_ID)?.toLongOrNull() ?: intent.getLongExtra(EXTRA_EP_ID, 0)
        title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        fromFavorites = intent.getBooleanExtra(EXTRA_FROM_FAVORITES, false)
        favoriteFolderId = intent.getLongExtra(EXTRA_FAVORITE_FOLDER_ID, 0)
        currentQn = prefs.getInt("qn", 80)

        binding.title.text = title
        showTitleTemporarily()
        // 部分 ROM（Android 5.1 PPTV）注入按键时 ViewRootImpl 的 focus 状态会不同步，
        // 显式把焦点给到 PlayerView，避免注入的遥控键被 "no window focus" 拒收
        binding.playerView.requestFocus()
        binding.playerView.useController = false
        binding.btnQuality.setOnClickListener { showQualityDialog() }
        binding.btnEpisodes.setOnClickListener { showEpisodeDialog() }
        binding.btnSubtitle.setOnClickListener { showSubtitleDialog() }
        refreshSubtitleButton()
        startSubtitleTicker()
        binding.seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    lastUserSeek = System.currentTimeMillis()
                    player?.seekTo(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })
        binding.seekBar.keyProgressIncrement = 10_000
        binding.error.visibility = View.GONE

        // 音频转发：接收端在线才用转发 sink，否则保持电视扬声器
        if (!AudioRelay.prepare(this) && RelaySettings.enabled(this)) {
            Toast.makeText(this, "音频转发：接收端没有响应，已使用电视扬声器", Toast.LENGTH_LONG).show()
        }
        startRelayStatusTicker()

        lifecycleScope.launch {
            try {
                resolveAndPlay()
            } catch (e: Exception) {
                showError(e.message ?: e.toString())
            }
        }
        startClockTicker()
    }

    // ------------------------------------------------------------------ 播放

    private fun updateTitle() {
        val text = if (episodeLine.isBlank()) title else "$title\n$episodeLine"
        binding.title.text = text
        showTitleTemporarily()
    }

    /** 标题只在开始播放 / 有按键操作时出现，几秒后自动收起。 */
    private fun showTitleTemporarily(durationMs: Long = 4_000) {
        binding.title.visibility = View.VISIBLE
        titleHideJob?.cancel()
        titleHideJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(durationMs)
            binding.title.visibility = View.GONE
        }
    }

    /** 开启「观看时显示当前时间」后，每隔几分钟在右上角闪一下 HH:mm。 */
    private fun startClockTicker() {
        if (!UiSettings.clockEnabled(this)) return
        clockJob?.cancel()
        clockJob = lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(CLOCK_INTERVAL_MS)
                if (binding.title.visibility == View.VISIBLE) continue
                binding.clock.text = timeFormat.format(java.util.Date())
                binding.clock.visibility = View.VISIBLE
                kotlinx.coroutines.delay(CLOCK_SHOW_MS)
                binding.clock.visibility = View.GONE
            }
        }
    }

    private suspend fun resolveAndPlay() {
        binding.loading.visibility = View.VISIBLE

        if (epId > 0) {
            val episode = Api.resolveEpisode(epId) ?: error("取不到剧集信息")
            cid = episode.cid
            pgcAid = episode.aid
            if (title.isBlank()) {
                title = episode.title
                episodeLine = episode.longTitle
                updateTitle()
            } else {
                episodeLine = listOf(episode.title, episode.longTitle)
                    .filter { it.isNotBlank() }.joinToString(" ")
                updateTitle()
            }
        }

        var startPosition = 0L
        var resumedCid = false
        if (epId == 0L) {
            if (!cidExplicit) {
                // 先按历史记录续播：合集里上次看的那个视频/分P + 当时进度
                val resume = runCatching { Api.resumePoint(bvid) }.getOrNull()
                if (resume != null && resume.cid > 0) {
                    if (resume.bvid != bvid) {
                        bvid = resume.bvid
                        title = resume.title
                        binding.title.text = title
                    }
                    cid = resume.cid
                    resumedCid = true
                    if (resume.progressMs > 5_000) startPosition = resume.progressMs
                } else {
                    // 没有历史记录：沿用本视频上次播放的分P，其次第一个 P
                    val lastCid = prefs.getLong("lastcid_$bvid", 0)
                    val pages = Api.pages(bvid)
                    cid = if (lastCid > 0 && pages.any { it.cid == lastCid }) lastCid
                    else pages.firstOrNull()?.cid ?: error("取不到 cid")
                    resumedCid = lastCid > 0
                }
            }
            if (startPosition <= 0) startPosition = savedPosition()
        } else {
            startPosition = savedPosition()
        }

        if (epId == 0L) {
            val pages = runCatching { Api.pages(bvid) }.getOrNull().orEmpty()
            if (pages.isNotEmpty()) partsCache[bvid] = pages
            pages.firstOrNull { it.cid == cid }
                ?.let { episodeLine = "P${it.page} ${it.part}".trim() }
        }
        updateTitle()

        val info = try {
            fetch(currentQn)
        } catch (e: Exception) {
            if (resumedCid) {
                // 续播记录可能指向已删除/失效的分P：退回本视频第一个 P
                android.util.Log.e("BBLL-ERR", "续播 cid 取流失败，回退第一个分P: ${e.message}")
                cid = Api.pages(bvid).firstOrNull()?.cid ?: throw e
                startPosition = 0
                fetch(currentQn)
            } else {
                throw e
            }
        }
        playInfo = info
        if (info.isPreview == 1) {
            val previewMin = info.durl.firstOrNull()?.length?.div(60_000)
            val totalMin = info.timelength.takeIf { it > 0 }?.div(60_000)
            val detail = buildString {
                append("本片为单片付费内容，当前只能播放试看片段")
                if (previewMin != null) append("（约 ${previewMin} 分钟")
                if (previewMin != null && totalMin != null) append(" / 全片 ${totalMin} 分钟")
                if (previewMin != null) append("）")
                append("，购买或开通大会员后可看完整版")
            }
            Toast.makeText(this, detail, Toast.LENGTH_LONG).show()
            if (episodeLine.isNotBlank()) episodeLine = "$episodeLine（试看）"
            updateTitle()
        }
        if (aid <= 0) {
            aid = info.aid.takeIf { it > 0 } ?: runCatching { Api.aidOf(bvid) }.getOrDefault(0)
        }
        autoLoadSubtitles()
        startPlayback(info, startPosition)
        startProgressReporting()
    }

    private suspend fun fetch(qn: Int): PlayInfo {
        android.util.Log.e("BBLL-ERR", "fetch bvid=$bvid cid=$cid ep=$epId qn=$qn")
        val info = if (epId > 0) {
            Api.playUrlPgc(epId, cid, qn)
        } else {
            Api.playUrlUgc(bvid, cid, qn)
        }
        if (info.dash == null && info.durl.isEmpty()) {
            if (info.isDrm) error("该内容只提供 DRM 加密流（需要 Widevine），本应用不支持")
            error(
                "接口没有返回可播放地址" +
                    "（qn=${info.quality}, format=${info.format}, is_drm=${info.isDrm}）"
            )
        }
        return info
    }

    private fun referer(): String = if (epId > 0) {
        "https://www.bilibili.com/bangumi/play/ep$epId"
    } else {
        "https://www.bilibili.com/video/$bvid"
    }

    /** 上次看到的位置（跨启动记忆）。 */
    private fun savedPosition(): Long {
        val position = prefs.getLong("pos_${key()}", 0)
        val duration = playInfo?.timelength ?: 0
        // 看完过或位置超出片长，就从 0 开始
        return if (duration > 0 && position > duration - 3000) 0 else position
    }

    /**
     * 播放器只建一次；Listener 也只挂一次。
     * 起播位置通过 setMediaSource(source, pos) 一次性给定——
     * 之后正常 rebuffer（BUFFERING→READY）不会再把进度拉回去。
     */
    private fun player(): ExoPlayer =
        player ?: ExoPlayer.Builder(this)
            .setRenderersFactory(RelayRenderersFactory(this))
            .build().also { exo ->
        player = exo
        binding.playerView.player = exo
        // HEVC 优先（这台盒子 H.265 硬解见长），设备不支持时 ExoPlayer 自动回落 AVC
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setPreferredVideoMimeTypes(MimeTypes.VIDEO_H265, MimeTypes.VIDEO_H264)
            .build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    binding.loading.visibility = View.GONE
                    startStopTimerIfNeeded()
                }
                if (state == Player.STATE_ENDED) onPlaybackEnded()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!avcOnly) {
                    // HEVC 路径失败（老库解析或设备解码问题）：换 AVC 轨原地重试一次
                    avcOnly = true
                    val position = exo.currentPosition
                    binding.loading.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        playInfo?.let { startPlayback(it, position) }
                    }
                    return
                }
                showError("播放失败：${error.errorCodeName}\n${error.cause?.message.orEmpty()}")
            }
        })
    }

    private fun startPlayback(info: PlayInfo, startPositionMs: Long) {
        // http(s) 分片走 OkHttpDataSource（与 API 同一客户端）；
        // 外层 DefaultDataSource 是为了 data: 的 MPD 能被 DataSchemeDataSource 接住
        val dataSource = DefaultDataSource.Factory(
            this,
            OkHttpDataSource.Factory(Bili.mediaHttp)
                .setDefaultRequestProperties(
                    mapOf(
                        "Referer" to referer(),
                        "User-Agent" to Bili.UA,
                        "Origin" to "https://www.bilibili.com",
                    )
                )
        )

        val source: MediaSource = if (info.dash != null) {
            // MPD 落盘为 file://：data: 是 opaque URI，Media3 1.8 播放中途会抛
            // "This isn't a hierarchical URI"
            cacheDir.listFiles { f -> f.name.startsWith("manifest-") }?.forEach { it.delete() }
            val manifestFile = File(cacheDir, "manifest-${key()}.mpd")
            manifestFile.writeText(MpdBuilder.build(info, avcOnly))
            DashMediaSource.Factory(dataSource)
                .createMediaSource(MediaItem.fromUri(Uri.fromFile(manifestFile)))
        } else {
            // 只有渐进式地址（部分影视/老视频）；http 需升级成 https（禁用明文流量）
            val url = info.durl.first().url.let {
                if (it.startsWith("http://")) "https://" + it.removePrefix("http://") else it
            }
            android.util.Log.e("BBLL-ERR", "progressive durl (https)")
            ProgressiveMediaSource.Factory(dataSource).createMediaSource(MediaItem.fromUri(url))
        }

        val exo = player()
        endingHandled = false
        exo.setMediaSource(source, startPositionMs.coerceAtLeast(0))
        exo.prepare()
        exo.playWhenReady = true
    }

    /** 换清晰度：带着当前进度重建 MediaSource，进度不回退、不闪跳。 */
    private fun switchQuality(qn: Int) {
        if (qn == currentQn) return
        val position = player?.currentPosition ?: 0
        prefs.edit().putInt("qn", qn).apply()
        currentQn = qn
        binding.loading.visibility = View.VISIBLE

        lifecycleScope.launch {
            try {
                val info = fetch(qn)
                playInfo = info
                startPlayback(info, position)
            } catch (e: Exception) {
                showError(e.message ?: e.toString())
            }
        }
    }

    // ------------------------------------------------------------ 连播 / 重播

    /**
     * 播放结束：按「连播设置」决定下一步。
     *   自动停止播放（默认）→ 停在最后一帧
     *   自动重播 → 从头再播当前视频
     *   自动连播 / 自动连播定时 → 立即下一集（定时只是额外挂一个到点停止的计时器）
     */
    private fun onPlaybackEnded() {
        if (endingHandled) return
        endingHandled = true
        when (AutoPlay.mode(this)) {
            AutoPlay.MODE_REPEAT -> {
                endingHandled = false
                player?.seekTo(0)
                player?.play()
                Toast.makeText(this, "自动重播", Toast.LENGTH_SHORT).show()
            }
            AutoPlay.MODE_NEXT, AutoPlay.MODE_TIMER -> playNext()
            else -> Unit
        }
    }

    /** 立即播放下一集（找不到就提示）。 */
    private fun playNext() {
        lifecycleScope.launch {
            val target = runCatching { findNextTarget() }.getOrNull()
            if (target == null) {
                Toast.makeText(this@PlayerActivity, "播放结束 · 没有下一集", Toast.LENGTH_SHORT).show()
                return@launch
            }
            playTarget(target)
        }
    }

    // ------------------------------------------------------------ 定时停止

    /**
     * 「自动连播定时」：正常自动连播，另外从开始播放起计 N 分钟，
     * 到点暂停并退出播放页（计时只启动一次，换集/切清晰度不重置）。
     */
    private fun startStopTimerIfNeeded() {
        if (stopTimerStarted) return
        if (AutoPlay.mode(this) != AutoPlay.MODE_TIMER) return
        stopTimerStarted = true
        val minutes = AutoPlay.delayMinutes(this)
        flashHint("已开启定时停止：$minutes 分钟后停止播放", 3_000)
        stopTimerJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(AutoPlay.delayMs(this@PlayerActivity))
            stopByTimer()
        }
    }

    private fun stopByTimer() {
        val exo = player ?: return
        exo.pause()
        savePosition()
        reportNow()
        Toast.makeText(this, "定时时间到，已停止播放", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun cancelStopTimer() {
        stopTimerJob?.cancel()
        stopTimerJob = null
    }

    /** 用播放页自带的浮层代替 Toast：连续按键时只更新文字，不会排队。 */
    private fun flashHint(text: String, durationMs: Long = 900) {
        binding.overlayHint.text = text
        binding.overlayHint.visibility = View.VISIBLE
        hintJob?.cancel()
        hintJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(durationMs)
            binding.overlayHint.visibility = View.GONE
        }
    }

    /**
     * 解析「下一集」：
     *   PGC → 本季的下一话
     *   UGC → 同一视频的下一个分P；没有则同合集的下一支视频
     * 都没有则返回 null。
     */
    private suspend fun findNextTarget(): NextTarget? {
        if (epId > 0) {
            val episodes = Api.pgcEpisodes(epId)
            val index = episodes.indexOfFirst { it.epId == epId }
            val next = if (index >= 0) episodes.getOrNull(index + 1) else null
            if (next == null) return null
            return NextTarget(
                epId = next.epId,
                bvid = "",
                cid = next.cid,
                firstLine = next.title,
                secondLine = next.longTitle,
                aid = next.aid,
            )
        }
        val pages = partsCache[bvid]
            ?: runCatching { Api.pages(bvid) }.getOrNull()?.also { partsCache[bvid] = it }
            ?: emptyList()
        val partIndex = pages.indexOfFirst { it.cid == cid }
        val nextPart = if (partIndex >= 0) pages.getOrNull(partIndex + 1) else null
        if (nextPart != null) {
            return NextTarget(
                epId = 0,
                bvid = bvid,
                cid = nextPart.cid,
                firstLine = title,
                secondLine = "P${nextPart.page} ${nextPart.part}".trim(),
            )
        }
        val season = runCatching { Api.seasonEpisodes(bvid) }.getOrNull().orEmpty()
        val seasonIndex = season.indexOfFirst { it.bvid == bvid }
        val nextVideo = if (seasonIndex >= 0) season.getOrNull(seasonIndex + 1) else null
        if (nextVideo == null || nextVideo.bvid == bvid) return null
        val nextPages = runCatching { Api.pages(nextVideo.bvid) }.getOrNull().orEmpty()
        partsCache[nextVideo.bvid] = nextPages
        val first = nextPages.firstOrNull()
        return NextTarget(
            epId = 0,
            bvid = nextVideo.bvid,
            cid = first?.cid ?: 0,
            firstLine = nextVideo.label,
            secondLine = first?.let { "P${it.page} ${it.part}".trim() }.orEmpty(),
        )
    }

    /** 播放解析好的下一集（PGC 走剧集接口，UGC 走 playEpisode）。 */
    private fun playTarget(target: NextTarget) {
        savePosition()
        reportNow()
        if (target.epId > 0) {
            playPgcEpisode(target.epId, target.cid, target.aid, target.firstLine, target.secondLine)
        } else {
            playEpisode(target.bvid, target.cid, target.firstLine, target.secondLine)
        }
    }

    /** 切到 PGC 的指定剧集（自动连播用）。 */
    private fun playPgcEpisode(
        targetEpId: Long,
        targetCid: Long,
        targetAid: Long,
        firstLine: String,
        secondLine: String,
    ) {
        binding.loading.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                epId = targetEpId
                bvid = ""
                cid = targetCid
                pgcAid = targetAid
                aid = 0
                avcOnly = false
                if (firstLine.isNotBlank()) title = firstLine
                episodeLine = secondLine
                updateTitle()
                if (cid <= 0) {
                    val episode = Api.resolveEpisode(targetEpId) ?: error("取不到剧集信息")
                    cid = episode.cid
                    if (pgcAid <= 0) pgcAid = episode.aid
                }
                val info = fetch(currentQn)
                playInfo = info
                autoLoadSubtitles()
                startPlayback(info, 0)
            } catch (e: Exception) {
                showError(e.message ?: e.toString())
            }
        }
    }

    // ------------------------------------------------------------------ 杂项

    /** 进度记忆键：多 P/合集按 cid 区分，避免各集互相串进度。 */
    private fun key(): String = when {
        epId > 0 -> "ep$epId"
        cid > 0 -> "${bvid}_$cid"
        else -> bvid
    }

    private fun showError(message: String) {
        android.util.Log.e("BBLL-ERR", "bvid=$bvid cid=$cid ep=$epId qn=$currentQn: $message")
        binding.loading.visibility = View.GONE
        binding.error.visibility = View.VISIBLE
        binding.error.text = message
        setSubtitleText(null)
    }

    /**
     * 按键在 Activity 的 dispatchKeyEvent 层统一接管（比 onKeyDown 早，能盖过
     * PlayerView 自己"按 OK 先弹控制条"的默认行为）：
     *   OK/Enter/播放暂停键 -> 暂停/继续
     *   MENU / M            -> 清晰度菜单
     * 例外：焦点已经落在控制条某个按钮上时放行，让按钮正常点击。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        android.util.Log.d("BBLL-KEY", "dispatch action=${event.action} keyCode=${event.keyCode}")
        if (event.action == KeyEvent.ACTION_DOWN) {
            showTitleTemporarily()
            // MENU 键与上键一致：只呼出/切换控制条，不直接打开清晰度列表
            if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_M) {
                if (controlVisible) {
                    if (focusInSeekBar()) hideControlBar() else binding.seekBar.requestFocus()
                } else {
                    showControlBar()
                }
                return true
            }
            // 控制条可见时：上/下在「菜单行 <-> 进度条」间移动或收起，
            // OK 呼出选中菜单项的选项列表，BACK 收起
            if (controlVisible) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_BACK -> {
                        hideControlBar()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (focusInSeekBar()) hideControlBar()
                        else binding.seekBar.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (focusInSeekBar()) binding.btnQuality.requestFocus()
                        else hideControlBar()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        // 焦点在进度条上才 seek；在菜单栏上则交给焦点系统切换按钮
                        if (focusInSeekBar()) {
                            if (seekThrottle.allow(event.keyCode, 50)) seekBy(-barSeekStepMs())
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (focusInSeekBar()) {
                            if (seekThrottle.allow(event.keyCode, 50)) seekBy(barSeekStepMs())
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    -> {
                        // 焦点在菜单按钮上时放行（点击按钮呼出列表），否则暂停/继续
                        if (!isMenuButton(currentFocus)) {
                            togglePlayPause()
                            return true
                        }
                    }
                }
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
                    if (seekThrottle.allow(event.keyCode, 50)) seekBy(-SEEK_STEP_MS)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (seekThrottle.allow(event.keyCode, 50)) seekBy(SEEK_STEP_MS)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun focusInSeekBar(): Boolean = currentFocus === binding.seekBar

    private fun isMenuButton(view: View?): Boolean =
        view === binding.btnQuality || view === binding.btnEpisodes || view === binding.btnSubtitle

    // ------------------------------------------------------------ 音频转发

    private fun startRelayStatusTicker() {
        lifecycleScope.launch {
            while (true) {
                val show = RelaySettings.showStatus(this@PlayerActivity)
                val text = if (show) AudioRelay.status(this@PlayerActivity) else ""
                binding.relayStatus.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
                binding.relayStatus.text = if (text.isBlank()) "" else "🎧 $text"
                kotlinx.coroutines.delay(1000)
            }
        }
    }


    /**
     * 进度条上的左右键步长：按片长自适应（片长/120，夹在 30s~5min）。
     * 比直接在画面上按左右（10s）快得多，适合长视频快速跳转。
     */
    private fun barSeekStepMs(): Long {
        val duration = player?.duration ?: C.TIME_UNSET
        return if (duration != C.TIME_UNSET && duration > 0) {
            (duration / 120).coerceIn(30_000L, 300_000L)
        } else 60_000L
    }

    /**
     * 左右键快进/快退：多次按键先合并成一段，再按 80ms 的节奏落地。
     * 这样连发时不会每次按键都排队做 seek + Toast。
     */
    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        if (exo.playbackState == Player.STATE_IDLE) return
        pendingSeekMs += deltaMs
        if (seekJob?.isActive == true) return
        seekJob = lifecycleScope.launch {
            while (pendingSeekMs != 0L) {
                val delta = pendingSeekMs
                pendingSeekMs = 0L
                val duration = if (exo.duration == C.TIME_UNSET) Long.MAX_VALUE else exo.duration
                exo.seekTo((exo.currentPosition + delta).coerceIn(0, duration))
                flashHint(seekLabel(delta))
                kotlinx.coroutines.delay(80)
            }
        }
    }

    private fun seekLabel(deltaMs: Long): String {
        val label = if (deltaMs > 0) "快进" else "快退"
        val seconds = kotlin.math.abs(deltaMs) / 1000
        return if (seconds >= 60) {
            val m = seconds / 60
            val s = seconds % 60
            if (s > 0) "$label ${m}分${s}秒" else "$label ${m}分钟"
        } else "$label ${seconds}秒"
    }

    // ------------------------------------------------------------ 字幕

    /** 菜单栏按钮文字直接反映开关状态（首次使用默认「关」）。 */
    private fun refreshSubtitleButton() {
        binding.btnSubtitle.text =
            if (SubtitleSettings.enabled(this)) "字幕：开" else "字幕：关"
    }

    /**
     * 换视频/分P后调用：只有用户开过字幕才自动拉取。
     * 没开时不发任何请求——这就是「默认关闭」。
     */
    private fun autoLoadSubtitles() {
        subtitleJob?.cancel()
        subtitleTrack = null
        subtitleCues = emptyList()
        subtitleLoading = false
        setSubtitleText(null)
        refreshSubtitleButton()
        if (!SubtitleSettings.enabled(this) || cid <= 0) return

        val targetBvid = bvid
        val targetCid = cid
        val targetEp = epId
        val targetAid = if (epId > 0) pgcAid else aid
        subtitleLoading = true
        subtitleJob = lifecycleScope.launch {
            try {
                val tracks = Api.subtitleTracks(targetBvid, targetCid, targetEp, targetAid)
                if (!isCurrentPlayback(targetCid, targetEp)) return@launch
                val track = Api.pickSubtitleTrack(
                    tracks,
                    SubtitleSettings.trackLan(this@PlayerActivity),
                ) ?: return@launch
                fetchAndApplySubtitle(track, targetCid, targetEp, notify = false)
            } catch (e: Exception) {
                android.util.Log.w("BBLL-SUB", "自动获取字幕失败: ${e.message}")
            } finally {
                if (isCurrentPlayback(targetCid, targetEp)) subtitleLoading = false
            }
        }
    }

    /** 下载轨道时间轴并套用；网络异常由调用方提示。 */
    private suspend fun fetchAndApplySubtitle(
        track: SubtitleTrack,
        targetCid: Long,
        targetEp: Long,
        notify: Boolean,
    ): Boolean {
        val cues = Api.subtitleCues(track.subtitleUrl)
        if (!isCurrentPlayback(targetCid, targetEp)) return false
        subtitleTrack = track
        subtitleCues = cues
        SubtitleSettings.setTrackLan(this, track.lan)
        if (cues.isEmpty()) {
            if (notify) flashHint("字幕内容为空", 3_000)
            return false
        }
        if (notify) flashHint("已开启字幕：${track.displayName}", 2_500)
        return true
    }

    /** 用户从菜单栏打开：先拉轨道列表，再弹「关闭 / 各语言」。 */
    private fun showSubtitleDialog() {
        if (cid <= 0) {
            Toast.makeText(this, "还没有解析出分P，稍等一下再试", Toast.LENGTH_SHORT).show()
            return
        }
        if (subtitleLoading) {
            flashHint("正在获取字幕…", 1_200)
            return
        }
        flashHint("正在获取字幕…", 1_200)
        val targetBvid = bvid
        val targetCid = cid
        val targetEp = epId
        val targetAid = if (epId > 0) pgcAid else aid
        lifecycleScope.launch {
            val tracks = try {
                Api.subtitleTracks(targetBvid, targetCid, targetEp, targetAid)
            } catch (e: Exception) {
                Toast.makeText(
                    this@PlayerActivity,
                    "字幕获取失败：${e.message?.take(80).orEmpty()}",
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            if (!isCurrentPlayback(targetCid, targetEp)) return@launch
            if (tracks.isEmpty()) {
                Toast.makeText(
                    this@PlayerActivity,
                    "这个视频没有 B 站字幕（AI 字幕需要登录后才会返回）",
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            showSubtitleChoiceDialog(tracks)
        }
    }

    private fun showSubtitleChoiceDialog(tracks: List<SubtitleTrack>) {
        val currentLan = if (SubtitleSettings.enabled(this)) subtitleTrack?.lan.orEmpty() else ""
        val labels = ArrayList<String>(tracks.size + 1)
        labels.add("关闭字幕")
        tracks.forEach { track ->
            labels.add(track.displayName + if (track.lan == currentLan) " ✓" else "")
        }
        val currentIndex = tracks.indexOfFirst { it.lan == currentLan }
        val checked = if (currentLan.isNotBlank() && currentIndex >= 0) currentIndex + 1 else 0
        val title = if (currentLan.isBlank()) {
            "字幕（当前关闭）"
        } else {
            "字幕（当前：${subtitleTrack?.displayName.orEmpty()}）"
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                if (which == 0) {
                    disableSubtitles()
                } else {
                    tracks.getOrNull(which - 1)?.let { enableSubtitle(it) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 选中一条轨道：开启字幕并立即下载时间轴。 */
    private fun enableSubtitle(track: SubtitleTrack) {
        SubtitleSettings.setEnabled(this, true)
        SubtitleSettings.setTrackLan(this, track.lan)
        refreshSubtitleButton()
        subtitleJob?.cancel()
        subtitleTrack = null
        subtitleCues = emptyList()
        setSubtitleText(null)
        val targetCid = cid
        val targetEp = epId
        subtitleLoading = true
        subtitleJob = lifecycleScope.launch {
            try {
                fetchAndApplySubtitle(track, targetCid, targetEp, notify = true)
            } catch (e: Exception) {
                flashHint("字幕获取失败：${e.message?.take(60).orEmpty()}", 3_000)
            } finally {
                subtitleLoading = false
            }
        }
    }

    private fun disableSubtitles() {
        SubtitleSettings.setEnabled(this, false)
        subtitleJob?.cancel()
        subtitleJob = null
        subtitleTrack = null
        subtitleCues = emptyList()
        subtitleLoading = false
        setSubtitleText(null)
        refreshSubtitleButton()
        flashHint("字幕已关闭", 1_500)
    }

    /** 250ms 轮询一次进度，按时间轴找当前这句；只在文字变化时改 UI。 */
    private fun startSubtitleTicker() {
        subtitleTickerJob?.cancel()
        subtitleTickerJob = lifecycleScope.launch {
            while (true) {
                updateSubtitleOverlay()
                kotlinx.coroutines.delay(250)
            }
        }
    }

    private fun updateSubtitleOverlay() {
        if (!SubtitleSettings.enabled(this) || subtitleCues.isEmpty()) {
            if (subtitleText != null) setSubtitleText(null)
            return
        }
        val position = player?.currentPosition ?: return
        setSubtitleText(cueAt(position)?.text)
    }

    private fun cueAt(positionMs: Long): SubtitleCue? {
        val cues = subtitleCues
        var low = 0
        var high = cues.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val cue = cues[mid]
            when {
                positionMs < cue.fromMs -> high = mid - 1
                positionMs > cue.toMs -> low = mid + 1
                else -> return cue
            }
        }
        return null
    }

    private fun setSubtitleText(text: String?) {
        val next = text?.takeIf { it.isNotBlank() }
        if (next == subtitleText) return
        subtitleText = next
        if (next == null) {
            binding.subtitle.visibility = View.GONE
        } else {
            binding.subtitle.text = next
            binding.subtitle.visibility = View.VISIBLE
        }
    }

    /** 控制条弹出时把字幕抬到它上面，收起后再落回底部。 */
    private fun updateSubtitleMargin() {
        val params = binding.subtitle.layoutParams as android.widget.FrameLayout.LayoutParams
        val margin = if (controlVisible && binding.controlBar.height > 0) {
            binding.controlBar.height + dp(16)
        } else {
            dp(36)
        }
        if (params.bottomMargin == margin) return
        params.bottomMargin = margin
        binding.subtitle.layoutParams = params
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun isCurrentPlayback(targetCid: Long, targetEp: Long): Boolean =
        cid == targetCid && epId == targetEp

    // ------------------------------------------------------------ 底部控制条

    /** 首次展示控制条时预取选集数据，决定「选集」按钮是否显示。 */
    private fun showControlBar() {
        controlVisible = true
        binding.controlBar.visibility = View.VISIBLE
        binding.btnQuality.requestFocus()
        binding.controlBar.post { updateSubtitleMargin() }
        controlJob = lifecycleScope.launch {
            while (controlVisible) {
                updateSeekUi()
                kotlinx.coroutines.delay(500)
            }
        }
        refreshEpisodeButton()
    }

    private fun hideControlBar() {
        controlVisible = false
        controlJob?.cancel()
        controlJob = null
        binding.controlBar.visibility = View.GONE
        updateSubtitleMargin()
        binding.playerView.requestFocus()
    }

    private fun fmtTime(ms: Long): String {
        val total = (ms / 1000).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun updateSeekUi() {
        val exo = player ?: return
        val duration = if (exo.duration == C.TIME_UNSET) 0 else exo.duration
        binding.durText.text = fmtTime(if (duration > 0) duration else 0)
        binding.posText.text = fmtTime(exo.currentPosition)
        if (System.currentTimeMillis() - lastUserSeek < 500) return
        if (duration > 0) {
            binding.seekBar.max = duration.toInt()
            binding.seekBar.progress = exo.currentPosition.toInt()
        }
    }

    /** OK 呼出清晰度选项列表（宽高随内容自适应）。 */
    private fun showQualityDialog() {
        val info = playInfo ?: return
        val videoIds = info.dash?.video
            ?.let { MpdBuilder.pickVideoTracks(it, avcOnly) }
            ?.map { it.id }?.toSet().orEmpty()
        val available = info.acceptQuality.filter { it in videoIds }
        if (available.isEmpty()) {
            Toast.makeText(this, "这个视频没有可选清晰度", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = available.map { qn ->
            val desc = info.acceptDescription.getOrNull(info.acceptQuality.indexOf(qn))
                ?: Quality.name(qn)
            if (qn == currentQn) "$desc ✓" else desc
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("清晰度")
            .setSingleChoiceItems(labels, available.indexOf(currentQn)) { dialog, which ->
                dialog.dismiss()
                switchQuality(available[which])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 「选集」按钮：UGC 一律立即可见（不做网络请求）。
     * 分P 列表在起播时已缓存；合集列表只在用户按左键时才加载。
     */
    private fun refreshEpisodeButton() {
        binding.btnEpisodes.visibility = if (epId == 0L) View.VISIBLE else View.GONE
    }

    /**
     * 二阶选集（免等待版）：
     *   进入即显示当前视频的「分P」列表（来自起播时的缓存），并选中当前分P；
     *   按左键才加载「合集」一级列表；从合集切换到别的视频时才加载其分P。
     * 缓存：partsCache 按 bvid 存在本次播放会话内，合集用 seasonCache。
     */
    private fun showEpisodeDialog() {
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).create()
        val view = layoutInflater.inflate(com.bbll.tv.R.layout.dialog_episodes, null)
        val leftList = view.findViewById<android.widget.ListView>(com.bbll.tv.R.id.leftList)
        val rightList = view.findViewById<android.widget.ListView>(com.bbll.tv.R.id.rightList)
        val rightColumn = view.findViewById<View>(com.bbll.tv.R.id.rightColumn)

        fun adapterOf(labels: List<String>) =
            android.widget.ArrayAdapter(this, com.bbll.tv.R.layout.item_episode, labels)

        var rightParts: List<Page> = partsCache[bvid] ?: emptyList()
        var rightBvid: String = bvid
        var leftItems: List<Api.SeasonEpisode> = emptyList()

        fun renderParts(parts: List<Page>, targetBvid: String) {
            rightParts = parts
            rightBvid = targetBvid
            val labels = parts.map { part ->
                val label = "P${part.page} ${part.part}".trim()
                if (targetBvid == bvid && part.cid == cid) "$label ✓" else label
            }
            rightColumn.visibility = View.VISIBLE
            rightList.adapter = adapterOf(labels)
            val current = parts.indexOfFirst { targetBvid == bvid && it.cid == cid }
            if (current >= 0) {
                rightList.setItemChecked(current, true)
                rightList.setSelection(current)
            }
        }

        fun renderLeft(items: List<Api.SeasonEpisode>) {
            leftItems = items
            leftList.adapter = adapterOf(items.map { it.label })
            val current = items.indexOfFirst { it.bvid == bvid }
            if (current >= 0) {
                leftList.setItemChecked(current, true)
                leftList.setSelection(current)
            }
        }

        fun loadSeason(then: () -> Unit) {
            // 已加载过：把缓存的列表重新渲染到本次弹窗（不能只 then()，否则左列空白）
            val cached = seasonCache
            if (seasonLoaded && cached != null) {
                // 本弹窗已经渲染过就不要再重建：否则会把用户在合集列表里上下选中的位置重置回当前播放视频
                if (leftItems.isEmpty()) renderLeft(cached)
                then()
                return
            }
            leftList.adapter = adapterOf(listOf("加载中…"))
            val currentBvid = bvid
            lifecycleScope.launch {
                val season = runCatching { Api.seasonEpisodes(currentBvid) }.getOrNull()
                if (bvid != currentBvid) return@launch
                val items = season?.takeIf { it.isNotEmpty() }
                    ?: listOf(Api.SeasonEpisode(title.ifBlank { currentBvid }, currentBvid))
                seasonCache = items
                seasonLoaded = true
                renderLeft(items)
                then()
            }
        }

        fun loadPartsFor(item: Api.SeasonEpisode, then: () -> Unit) {
            val cached = partsCache[item.bvid]
            if (cached != null) {
                renderParts(cached, item.bvid)
                then()
                return
            }
            rightColumn.visibility = View.VISIBLE
            rightList.adapter = adapterOf(listOf("加载中…"))
            lifecycleScope.launch {
                val parts = runCatching { Api.pages(item.bvid) }.getOrDefault(emptyList())
                partsCache[item.bvid] = parts
                renderParts(parts, item.bvid)
                then()
            }
        }

        rightList.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                loadSeason { leftList.requestFocus() }
                true
            } else false
        }
        leftList.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                val item = leftItems.getOrNull(leftList.checkedItemPosition.coerceAtLeast(0))
                    ?: leftItems.firstOrNull()
                if (item != null) loadPartsFor(item) { rightList.requestFocus() }
                true
            } else false
        }

        leftList.setOnItemClickListener { _, _, position, _ ->
            leftItems.getOrNull(position)?.let { item ->
                loadPartsFor(item) { rightList.requestFocus() }
            }
        }
        rightList.setOnItemClickListener { _, _, position, _ ->
            val part = rightParts.getOrNull(position) ?: return@setOnItemClickListener
            val firstLine = leftItems.firstOrNull { it.bvid == rightBvid }?.label ?: title
            dialog.dismiss()
            playEpisode(rightBvid, part.cid, firstLine, "P${part.page} ${part.part}".trim())
        }

        renderParts(rightParts, bvid)
        // 合集列是懒加载的：还没拉过就先给一个提示，按左键才真正请求
        val cachedSeason = seasonCache
        if (seasonLoaded && cachedSeason != null) {
            renderLeft(cachedSeason)
        } else {
            leftList.adapter = adapterOf(listOf("← 查看合集"))
        }
        dialog.setView(view)
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            rightList.requestFocus()
        }
        dialog.show()
    }


    /**
     * 播放指定视频的指定分P（cid=0 时取第一个 P）。
     * firstLine = 标题第一行（视频/合集名），secondLine = 第二行（分P 名）。
     */
    private fun playEpisode(
        targetBvid: String,
        targetCid: Long,
        firstLine: String,
        secondLine: String,
    ) {
        binding.loading.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val titleChanged = targetBvid != bvid || title.isBlank()
                // 从 PGC 切到 UGC 时必须把 epId/pgcAid 清掉，否则还会按剧集取流/上报
                epId = 0
                pgcAid = 0
                bvid = targetBvid
                if (titleChanged && firstLine.isNotBlank()) title = firstLine
                episodeLine = secondLine
                updateTitle()
                cid = if (targetCid > 0) targetCid
                else Api.pages(bvid).firstOrNull()?.cid ?: error("取不到 cid")
                avcOnly = false
                val info = fetch(currentQn)
                playInfo = info
                // 切视频后 aid 必须跟着换，否则历史会上报到上一个视频
                aid = info.aid.takeIf { it > 0 } ?: runCatching { Api.aidOf(bvid) }.getOrDefault(0)
                autoLoadSubtitles()
                startPlayback(info, 0)
            } catch (e: Exception) {
                showError(e.message ?: e.toString())
            }
        }
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        android.util.Log.d("BBLL-KEY", "OK 键: isPlaying=${exo.isPlaying} state=${exo.playbackState} pos=${exo.currentPosition}")
        when {
            exo.isPlaying -> {
                exo.pause()
                Toast.makeText(this, "已暂停", Toast.LENGTH_SHORT).show()
            }
            exo.playbackState == Player.STATE_ENDED -> {
                exo.seekTo(0)
                exo.play()
                endingHandled = false
            }
            exo.playbackState != Player.STATE_IDLE -> {
                exo.play()
                Toast.makeText(this, "继续播放", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        savePosition()
        reportNow()
    }

    /** 离开/暂停时立刻上报一次历史（周期性上报每 15 秒一次）。 */
    private fun reportNow() {
        val position = player?.currentPosition ?: return
        if (position <= 5_000 || cid <= 0) return
        bumpFavoriteOnce()
        lifecycleScope.launch {
            if (epId > 0) {
                Api.reportHistoryPgc(epId, pgcAid, cid, position / 1000)
            } else if (aid > 0) {
                Api.reportHistory(aid, cid, position / 1000)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        savePosition()
        player?.pause()
    }

    /** 每 15 秒保存本地进度并上报 B 站历史，保证下次可从上次位置继续。 */
    private fun startProgressReporting() {
        reportJob?.cancel()
        reportJob = lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(15_000)
                val exo = player ?: continue
                val position = exo.currentPosition
                if (position > 5_000) {
                    bumpFavoriteOnce()
                    prefs.edit()
                        .putLong("pos_${key()}", position)
                        .putLong("lastcid_$bvid", cid)
                        .apply()
                    if (epId > 0) {
                        Api.reportHistoryPgc(epId, pgcAid, cid, position / 1000)
                    } else {
                        Api.reportHistory(aid, cid, position / 1000)
                    }
                }
            }
        }
    }

    /**
     * 从收藏夹播放的第一次进度上报：顺手把当前视频在该收藏夹里挪到最前面。
     * 收藏夹按收藏时间排序，先取消再重新收藏就是置顶；番剧没有收藏夹条目，跳过。
     */
    private fun bumpFavoriteOnce() {
        if (!fromFavorites || favoriteBumped) return
        favoriteBumped = true
        if (epId > 0 || bvid.isBlank()) return
        Api.bumpFavoriteToFrontAsync(bvid, favoriteFolderId)
    }

    private fun savePosition() {
        val position = player?.currentPosition ?: return
        if (position > 5000) {
            prefs.edit()
                .putLong("pos_${key()}", position)
                .putLong("lastcid_$bvid", cid)
                .apply()
        }
    }

    override fun onDestroy() {
        reportJob?.cancel()
        cancelStopTimer()
        seekJob?.cancel()
        hintJob?.cancel()
        titleHideJob?.cancel()
        clockJob?.cancel()
        subtitleJob?.cancel()
        subtitleTickerJob?.cancel()
        savePosition()
        player?.release()
        player = null
        AudioRelay.stop()
        super.onDestroy()
    }

    companion object {
        private const val SEEK_STEP_MS = 10_000L
        private const val EXTRA_BVID = "bvid"
        private const val EXTRA_CID = "cid"
        private const val EXTRA_EP_ID = "ep_id"
        private const val EXTRA_TITLE = "title"
        private const val CLOCK_INTERVAL_MS = 5 * 60_000L
        private const val CLOCK_SHOW_MS = 3_000L
        private const val EXTRA_FROM_FAVORITES = "from_favorites"
        private const val EXTRA_FAVORITE_FOLDER_ID = "favorite_folder_id"

        fun ugc(
            context: Context,
            bvid: String,
            title: String,
            fromFavorites: Boolean = false,
            favoriteFolderId: Long = 0L,
        ) = context.startActivity(
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_BVID, bvid)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_FROM_FAVORITES, fromFavorites)
                .putExtra(EXTRA_FAVORITE_FOLDER_ID, favoriteFolderId)
        )

        fun pgc(context: Context, epId: Long, title: String) =
            context.startActivity(
                Intent(context, PlayerActivity::class.java)
                    .putExtra(EXTRA_EP_ID, epId)
                    .putExtra(EXTRA_TITLE, title)
            )
    }
}

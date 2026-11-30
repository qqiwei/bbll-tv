package com.bbll.tv.ui

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bbll.tv.databinding.ActivityMainBinding
import com.bbll.tv.net.Api
import com.bbll.tv.net.SearchServer
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 主页「搜索」tab：左栏二维码 + 搜索历史，右栏视频/番剧结果网格。
 *
 * 搜索历史是一行一条的本地文本文件（最多 [HISTORY_MAX_ROWS] 行，超出轮换），
 * 每行都可以用遥控器选中后直接再次搜索。
 */
class SearchPanel(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val submit: (List<Api.VideoCard>) -> Unit,
    private val ensureVisible: () -> Unit,
) {

    enum class Filter { PGC, VIDEO }

    private var server: SearchServer? = null
    private var keyword = ""
    private var connectedIp: String? = null
    private var filter = Filter.VIDEO
    private var visible = false
    private var serverProblem: String? = null

    private val ugcCards = mutableListOf<Api.VideoCard>()
    private val pgcCards = mutableListOf<Api.VideoCard>()
    private var ugcPage = 1
    private var pgcPage = 1
    private var ugcHasMore = false
    private var pgcHasMore = false
    private var ugcJob: Job? = null
    private var pgcJob: Job? = null

    /** 手机刚发来关键词 / 刚点了历史：第一页回来后把焦点放到结果上。 */
    private var focusPending = false

    /** 本地搜索历史：一行一条，最多 HISTORY_MAX_ROWS 行，超出轮换覆盖最旧的。 */
    private val historyFile: File by lazy { File(activity.filesDir, "search_history.txt") }
    private val historyRows = mutableListOf<TextView>()
    private var history = mutableListOf<String>()
    private var shownHistory: List<String> = emptyList()

    /** 记住左栏最后聚焦的控件（二维码或某条历史），从右栏按左键回到这里。 */
    private var lastLeftFocus: View? = null

    /** 搜索历史删除模式（MENU 进入，BACK 退出）。 */
    private var deleteMode = false
    val isDeleteMode: Boolean get() = deleteMode

    /** 番剧·影视结果追剧模式（MENU 进入，BACK 退出）。 */
    private var followMode = false
    val isFollowMode: Boolean get() = followMode
    private var followJob: Job? = null
    /** 删除/重排过程中抑制“焦点离开历史列表”的自动退出。 */
    internal var restoringFocus = false

    /** 右栏结果列表的条目数（给主页的滚动监听用）。 */
    val itemCount: Int get() = currentCards().size

    init {
        binding.searchTabPgc.setOnClickListener { switchFilter(Filter.PGC) }
        binding.searchTabVideo.setOnClickListener { switchFilter(Filter.VIDEO) }
        updateFilterHighlight()

        buildHistoryRows()
        loadHistory()
        renderHistory()
        binding.qrHistoryList.post { renderHistory() }

        // 二维码也是按钮：OK 放大，右键去右栏
        binding.qr.setOnClickListener { showQrZoom() }
        binding.qr.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) lastLeftFocus = binding.qr
        }
        binding.qr.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                focusRight()
                true
            } else false
        }
    }

    // ------------------------------------------------------------ tab 生命周期

    fun onEnter() {
        visible = true
        ensureServer()
        binding.qrPanel.visibility = View.VISIBLE
        binding.searchRow.visibility = View.VISIBLE
        submit(currentCards())
        updateUi()
        binding.qrHistoryList.post { renderHistory() }
    }

    fun onLeave() {
        if (followMode) exitFollowMode()
        visible = false
        binding.qrPanel.visibility = View.GONE
        binding.tabHint.visibility = View.GONE
    }

    /**
     * 翻页只在「滚动停下来」之后触发：滚动过程中不请求下一页。
     * 老电视上连续上下键 + 连锁翻页 + 封面解码会把主线程/CPU 打满（ANR）。
     */
    private var lastScrollLoadAt = 0L
    private var scrollLoadJob: Job? = null

    fun onScrollBottom() {
        val now = System.currentTimeMillis()
        if (now - lastScrollLoadAt < 900) return
        scrollLoadJob?.cancel()
        scrollLoadJob = activity.lifecycleScope.launch {
            kotlinx.coroutines.delay(350)
            lastScrollLoadAt = System.currentTimeMillis()
            when (filter) {
                Filter.PGC -> loadPgc()
                Filter.VIDEO -> loadUgc()
            }
        }
    }

    fun refreshUi() {
        updateUi()
    }

    fun shutdown() {
        scrollLoadJob?.cancel()
        ugcJob?.cancel()
        pgcJob?.cancel()
        followJob?.cancel()
        ugcJob = null
        pgcJob = null
        followJob = null
        followMode = false
        (binding.tabList.adapter as? CardAdapter)?.setActionMode(CardAdapter.MODE_NONE)
        server?.stop()
        server = null
        visible = false
    }

    // ------------------------------------------------------------ 配对/服务

    private fun ensureServer(): Boolean {
        var srv = server
        if (srv == null || !srv.isRunning) {
            val created = SearchServer(
                onSearch = { q -> activity.runOnUiThread { onPhoneSearch(q) } },
                onConnect = { ip -> activity.runOnUiThread { onPhoneConnected(ip) } },
            )
            if (!created.start()) {
                serverProblem = "搜索服务启动失败"
                binding.qr.visibility = View.GONE
                return false
            }
            server = created
            srv = created
        }

        val ip = SearchServer.localIpv4()
        if (ip == null) {
            serverProblem = "电视没有局域网地址，请检查 WiFi / 网线"
            binding.qr.visibility = View.GONE
            return false
        }
        serverProblem = null
        binding.qr.visibility = View.VISIBLE

        val url = srv.url(ip)
        if (binding.url.text != url) {
            binding.url.text = url
            val side = (180 * activity.resources.displayMetrics.density).toInt().coerceIn(200, 900)
            binding.qr.setImageBitmap(renderQr(url, side))
        }
        return true
    }

    private fun onPhoneConnected(ip: String) {
        connectedIp = ip
        updateUi()
    }

    private fun onPhoneSearch(q: String) {
        if (q.isBlank()) return
        ensureVisible()
        startSearch(q)
    }

    /** 手机提交或点历史条目：清空旧结果，两个类型并行从第一页开始搜。 */
    private fun startSearch(q: String) {
        if (deleteMode) exitDeleteMode()
        if (followMode) exitFollowMode()
        keyword = q
        addHistory(q)
        ugcJob?.cancel()
        pgcJob?.cancel()
        ugcCards.clear()
        pgcCards.clear()
        ugcPage = 1
        pgcPage = 1
        ugcHasMore = true
        pgcHasMore = true
        if (visible) {
            submit(emptyList())
            binding.tabList.scrollToPosition(0)
        }
        loadUgc()
        loadPgc()
        updateUi()
        focusPending = true
        // 先把焦点放到右栏稳定控件上，避免加载期间左栏焦点丢失
        if (visible) currentFilterButton().requestFocus()
    }

    // ------------------------------------------------------------ 筛选/数据

    private fun switchFilter(target: Filter) {
        if (filter == target) return
        if (followMode) exitFollowMode()
        filter = target
        updateFilterHighlight()
        if (visible) {
            insertCards()
            binding.tabList.scrollToPosition(0)
            if (currentCards().isNotEmpty()) binding.tabList.requestFocus()
        }
        if (keyword.isNotBlank()) {
            when (target) {
                Filter.PGC -> if (pgcCards.isEmpty()) loadPgc()
                Filter.VIDEO -> if (ugcCards.isEmpty()) loadUgc()
            }
        }
    }

    private fun updateFilterHighlight() {
        binding.searchTabPgc.isSelected = filter == Filter.PGC
        binding.searchTabVideo.isSelected = filter == Filter.VIDEO
    }

    private fun currentCards(): List<Api.VideoCard> = when (filter) {
        Filter.PGC -> pgcCards
        Filter.VIDEO -> ugcCards
    }

    private fun currentFilterButton() =
        if (filter == Filter.PGC) binding.searchTabPgc else binding.searchTabVideo

    private fun insertCards() {
        if (!visible) return
        submit(currentCards())
        updateUi()
        if (focusPending && ugcJob?.isActive != true && pgcJob?.isActive != true) {
            focusPending = false
            focusResults()
        }
    }

    private fun focusResults() {
        when {
            currentCards().isNotEmpty() -> {
                binding.tabList.post {
                    binding.tabList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        ?: binding.tabList.requestFocus()
                }
            }
            filter == Filter.PGC && ugcCards.isNotEmpty() -> binding.searchTabVideo.requestFocus()
            filter == Filter.VIDEO && pgcCards.isNotEmpty() -> binding.searchTabPgc.requestFocus()
            else -> currentFilterButton().requestFocus()
        }
    }

    private fun submitSoon() {
        binding.root.post { insertCards() }
    }

    private fun updateUi() {
        if (!visible) return
        val cards = currentCards()
        val searching = ugcJob?.isActive == true || pgcJob?.isActive == true
        val anyCards = ugcCards.isNotEmpty() || pgcCards.isNotEmpty()
        binding.splitStatus.text = when {
            followMode -> "追剧模式：OK 追剧，BACK 退出"
            deleteMode -> "删除模式：OK 删除这条历史，BACK 退出"
            else -> when {
                keyword.isBlank() -> serverProblem
                    ?: connectedIp?.let { "手机已连接（$it）· 在手机上输入关键词" }
                    ?: "手机扫码，或选一条搜索历史"
                searching && !anyCards -> "正在搜索「$keyword」…"
                !anyCards -> "没有找到「$keyword」相关视频或番剧/影视"
                else -> "「$keyword」· 视频 ${ugcCards.size} · 番剧/影视 ${pgcCards.size}"
            }
        }
        if (cards.isEmpty()) {
            binding.tabHint.visibility = View.VISIBLE
            binding.tabHint.text = when {
                keyword.isBlank() -> "手机扫码输入关键词\n或直接选择左栏的搜索历史"
                searching -> "正在搜索「$keyword」…"
                anyCards -> "这个标签没有结果，切到「${if (filter == Filter.PGC) "视频" else "番剧·影视"}」看看"
                else -> "没有找到「$keyword」相关视频或番剧/影视"
            }
        } else {
            binding.tabHint.visibility = View.GONE
        }
        updateFilterHighlight()
    }

    private fun loadUgc() {
        if (!ugcHasMore || ugcJob?.isActive == true) return
        val q = keyword
        if (q.isBlank()) return
        val targetPage = ugcPage
        ugcJob = activity.lifecycleScope.launch {
            try {
                val result = Api.searchVideos(q, targetPage)
                if (keyword != q) return@launch
                ugcCards.addAll(result.items)
                ugcHasMore = result.hasMore
                ugcPage = targetPage + 1
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("BBLL-SEARCH", "视频搜索失败: ${e.message}")
                if (keyword == q && visible) {
                    Toast.makeText(activity, "视频搜索失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (keyword == q) submitSoon()
            }
        }
    }

    private fun loadPgc() {
        if (!pgcHasMore || pgcJob?.isActive == true) return
        val q = keyword
        if (q.isBlank()) return
        val targetPage = pgcPage
        pgcJob = activity.lifecycleScope.launch {
            try {
                val result = Api.searchPgc(q, targetPage)
                if (keyword != q) return@launch
                pgcCards.addAll(result.items)
                pgcHasMore = result.hasMore
                pgcPage = targetPage + 1
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("BBLL-SEARCH", "番剧/影视搜索失败: ${e.message}")
                if (keyword == q && visible) {
                    Toast.makeText(activity, "番剧/影视搜索失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (keyword == q) submitSoon()
            }
        }
    }


    // ------------------------------------------------------------ 焦点/放大

    /** 左栏（二维码 / 历史）按右键：进右栏结果 */
    private fun focusRight() {
        val count = binding.tabList.adapter?.itemCount ?: 0
        if (count > 0) {
            binding.tabList.post {
                binding.tabList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: binding.tabList.requestFocus()
            }
        } else {
            currentFilterButton().requestFocus()
        }
    }

    /** 右栏按左键：如果在最左一列，就回到左栏上次聚焦的位置。 */
    fun onLeftEdge(): Boolean {
        if (!visible) return false
        val focus = activity.currentFocus
        if (focus === binding.searchTabVideo || focus === binding.searchTabPgc) {
            focusLeft()
            return true
        }
        val position = gridPosition(focus)
        if (position == RecyclerView.NO_POSITION) return false
        val span = (binding.tabList.layoutManager as? GridLayoutManager)?.spanCount ?: 3
        if (position % span != 0) return false
        focusLeft()
        return true
    }

    private fun focusLeft() {
        (lastLeftFocus ?: binding.qr).requestFocus()
    }

    private fun gridPosition(focus: View?): Int {
        if (focus === binding.tabList) return 0
        var v = focus
        while (v != null) {
            if (v.parent === binding.tabList) {
                return binding.tabList.getChildAdapterPosition(v)
            }
            v = v.parent as? View
        }
        return RecyclerView.NO_POSITION
    }

    /** 二维码放大到 2 倍；BACK / 上下键 / OK 退出。 */
    private fun showQrZoom() {
        val url = binding.url.text?.toString().orEmpty()
        if (url.isBlank()) return
        val dm = activity.resources.displayMetrics
        val size = (360 * dm.density).toInt().coerceAtLeast(240)
        val pad = (12 * dm.density).toInt()
        val frame = FrameLayout(activity).apply {
            setBackgroundColor(Color.argb(225, 0, 0, 0))
        }
        val image = ImageView(activity).apply {
            setImageBitmap(renderQr(url, size))
            setBackgroundColor(Color.WHITE)
            setPadding(pad, pad, pad, pad)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        frame.addView(image, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(frame)
        dialog.window?.apply {
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode in setOf(
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                )
            ) {
                dialog.dismiss()
                true
            } else false
        }
        dialog.setOnDismissListener { binding.qr.requestFocus() }
        dialog.show()
    }

    // ------------------------------------------------------------ 搜索历史

    private fun buildHistoryRows() {
        val pad = (6 * activity.resources.displayMetrics.density).toInt()
        val rowHeight = (30 * activity.resources.displayMetrics.density).toInt()
        repeat(HISTORY_MAX_ROWS) { index ->
            val row = TextView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    rowHeight,
                )
                textSize = HISTORY_TEXT_SP
                setTextColor(ContextCompat.getColor(activity, com.bbll.tv.R.color.text))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(pad, 0, pad, 0)
                setBackgroundResource(com.bbll.tv.R.drawable.bg_item)
                isFocusable = true
                isFocusableInTouchMode = true
                setOnClickListener {
                    if (deleteMode) deleteHistoryAt(index)
                    else shownHistory.getOrNull(index)?.let { startSearch(it) }
                }
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) lastLeftFocus = this
                }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    ) {
                        focusRight()
                        true
                    } else false
                }
            }
            binding.qrHistoryList.addView(row)
            historyRows.add(row)
        }
    }

    private fun loadHistory() {
        val lines = runCatching { historyFile.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        history = lines.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(HISTORY_MAX_ROWS)
            .toMutableList()
    }

    private fun renderHistory() {
        val max = currentMaxChars()
        shownHistory = history.take(HISTORY_MAX_ROWS)
        binding.historyHeader.visibility =
            if (shownHistory.isEmpty()) View.GONE else View.VISIBLE
        val color = ContextCompat.getColor(activity, com.bbll.tv.R.color.text)
        historyRows.forEachIndexed { index, row ->
            val text = shownHistory.getOrNull(index)
            if (text == null) {
                row.visibility = View.GONE
            } else {
                row.visibility = View.VISIBLE
                row.setTextColor(color)
                row.text = if (deleteMode) deleteMarked(text.take(max)) else text.take(max)
            }
        }
    }

    /** 删除模式：给关键词前面加一个大号、半透明的红色 ✕（保留关键词可读）。 */
    private fun deleteMarked(text: String): CharSequence {
        val sp = SpannableString("✕  $text")
        sp.setSpan(RelativeSizeSpan(1.45f), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sp.setSpan(
            ForegroundColorSpan(0xB3FF6B6B.toInt()),
            0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return sp
    }

    /** 焦点在番剧·影视结果上按 MENU：进入追剧模式。 */
    fun enterFollowMode(): Boolean {
        if (followMode || !visible || filter != Filter.PGC || pgcCards.isEmpty()) return false
        if (deleteMode) exitDeleteMode()
        val position = gridPosition(activity.currentFocus)
        followMode = true
        (binding.tabList.adapter as? CardAdapter)?.setActionMode(CardAdapter.MODE_FAVORITE)
        updateUi()
        if (position != RecyclerView.NO_POSITION) {
            binding.tabList.post {
                binding.tabList.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()
            }
        }
        return true
    }

    fun exitFollowMode() {
        if (!followMode) return
        followMode = false
        (binding.tabList.adapter as? CardAdapter)?.setActionMode(CardAdapter.MODE_NONE)
        updateUi()
    }

    /** OK：追当前番剧/影视（B 站追番/追剧接口）。 */
    fun followFocusedCard() {
        if (followJob?.isActive == true) return
        val position = gridPosition(activity.currentFocus)
        val card = (binding.tabList.adapter as? CardAdapter)?.itemAt(position) ?: return
        if (card.seasonId <= 0) {
            Toast.makeText(activity, "这个条目取不到 season_id", Toast.LENGTH_SHORT).show()
            return
        }
        followJob = activity.lifecycleScope.launch {
            try {
                Api.followPgc(card.seasonId)
                Toast.makeText(activity, "已追：${card.title}", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(activity, "追剧失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 焦点在搜索历史行上按 MENU：进入删除模式。 */
    fun enterDeleteMode(): Boolean {
        if (deleteMode || shownHistory.isEmpty()) return false
        if (followMode) exitFollowMode()
        deleteMode = true
        renderHistory()
        binding.splitStatus.text = "删除模式：OK 删除这条历史，BACK 退出"
        return true
    }

    fun exitDeleteMode() {
        if (!deleteMode) return
        deleteMode = false
        renderHistory()
        updateUi()
    }

    private fun deleteHistoryAt(index: Int) {
        val text = shownHistory.getOrNull(index) ?: return
        history.remove(text)
        saveHistory()
        // 先把焦点移到删除后应该停留的那一行，再刷新文字，避免焦点掉出列表而退出删除模式
        val target = index.coerceAtMost(history.lastIndex)
        restoringFocus = true
        if (target >= 0) historyRows.getOrNull(target)?.requestFocus()
        renderHistory()
        binding.qrHistoryList.post { restoringFocus = false }
        Toast.makeText(activity, "已删除这条搜索历史", Toast.LENGTH_SHORT).show()
        if (history.isEmpty()) {
            binding.splitStatus.text = "搜索历史已清空（BACK 退出删除模式）"
        }
    }

    /** 一行最多几个字：左栏宽度（历史行占满左栏）按 14sp 字宽换算。 */
    private fun currentMaxChars(): Int {
        val dm = activity.resources.displayMetrics
        var width = binding.qrHistoryList.width
        if (width <= 0) width = (320 * dm.density).toInt()
        if (width <= 0) return 40
        val textPx = HISTORY_TEXT_SP * dm.scaledDensity
        return (width / textPx).toInt().coerceIn(12, 100)
    }

    private fun addHistory(keyword: String) {
        val text = keyword.trim().take(currentMaxChars())
        if (text.isBlank()) return
        history.remove(text)
        history.add(0, text)
        while (history.size > HISTORY_MAX_ROWS) history.removeAt(history.lastIndex)
        saveHistory()
        renderHistory()
        binding.qrHistoryList.post { renderHistory() }
    }

    private fun saveHistory() {
        runCatching {
            historyFile.writeText(history.joinToString("\n"), Charsets.UTF_8)
        }.onFailure { Log.w("BBLL-SEARCH", "保存搜索历史失败: ${it.message}") }
    }

    private companion object {
        const val HISTORY_MAX_ROWS = 6
        const val HISTORY_TEXT_SP = 14f
    }
}

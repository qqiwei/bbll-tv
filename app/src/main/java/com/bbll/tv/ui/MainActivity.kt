package com.bbll.tv.ui

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.bbll.tv.databinding.ActivityMainBinding
import com.bbll.tv.model.FavFolder
import com.bbll.tv.model.NavData
import com.bbll.tv.net.Api
import com.bbll.tv.net.Bili
import com.bbll.tv.audio.AudioRelay
import com.bbll.tv.audio.RelayDialogs
import com.bbll.tv.audio.RelaySettings
import com.bbll.tv.player.AutoPlay
import com.bbll.tv.player.UiSettings
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 四个主选项：收藏 / 历史 / 搜索 / 局域网。
 * 收藏页 = 文件夹横排 + 视频网格；历史页 = 观看记录（游标分页）；
 * 搜索页 / 局域网页 = 左侧结构面板（二维码+历史 / 合集目录）+ 右侧视频网格。
 */
class MainActivity : AppCompatActivity() {

    private enum class Tab { FAVORITES, HISTORY, BANGUMI, SEARCH, LAN }

    private lateinit var binding: ActivityMainBinding
    private lateinit var searchPanel: SearchPanel
    private lateinit var lanPanel: LanPanel
    private val adapter = CardAdapter { card -> openCard(card) }
    private val tabAdapter = CardAdapter { card -> openCard(card) }
    private val cards = mutableListOf<Api.VideoCard>()

    /** PGC 搜索结果只有 season_id：点开时解析出的第一话 ep_id 缓存。 */
    private val seasonEpCache = mutableMapOf<Long, Long>()

    private var nav: NavData? = null
    private var tab = Tab.FAVORITES

    // 收藏
    private var folders: List<FavFolder> = emptyList()
    private var currentFolder: FavFolder? = null
    private var page = 1
    private var favoritesHasMore = true

    // 历史
    private var historyMax = 0L
    private var historyViewAt = 0L
    private var historyHasMore = true

    // 番剧·影视（我的追番 + 追剧）
    private var bangumiPage = 1
    private var bangumiHasMore = true
    private var bangumiLoading = false
    private var bangumiJob: kotlinx.coroutines.Job? = null

    private var loading = false

    // 遥控器焦点记忆
    private var pendingFocusTag: String? = null
    /** 列表/目录里方向键连发限频，避免焦点切换堆积。 */
    private val navKeyThrottle = KeyEventThrottler(70)
    private var pendingListPos = RecyclerView.NO_POSITION
    private var lastFolderSig = ""
    /** 闲置屏保：最后交互时间 / 监听任务 / 当前屏保。 */
    private var lastInteractionAt = 0L
    /** 收藏/历史列表的删除模式。 */
    private var gridDeleteMode = false
    /** 历史页的收藏模式：OK 收藏当前卡片，成功后焦点右移。 */
    private var gridFavoriteMode = false
    /** 历史页收藏目标；null = 默认收藏夹。仅内存，不持久化（重启恢复默认）。 */
    private var favoriteTarget: FavFolder? = null
    /** 还没进过收藏页时，按需拉到的默认收藏夹兜底。 */
    private var fallbackDefaultFolder: FavFolder? = null
    private var favoriteJob: kotlinx.coroutines.Job? = null
    private val gridActionModeActive: Boolean
        get() = gridDeleteMode || gridFavoriteMode

    private val deleteFocusWatcher =
        android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
            if (newFocus == null) return@OnGlobalFocusChangeListener
            if (searchPanel.isDeleteMode && !searchPanel.restoringFocus &&
                !isInView(newFocus, binding.qrHistoryList)
            ) {
                binding.root.post {
                    if (searchPanel.isDeleteMode &&
                        !isInView(currentFocus, binding.qrHistoryList)
                    ) {
                        searchPanel.exitDeleteMode()
                    }
                }
            }
        }
    private var idleJob: kotlinx.coroutines.Job? = null
    private var screensaver: CoverScreensaver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.list.layoutManager = GridLayoutManager(this, 4)
        binding.list.adapter = adapter
        // 老电视上列表动画会放大翻页时的卡顿，直接关掉
        binding.list.itemAnimator = null
        binding.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as GridLayoutManager
                val last = lm.findLastVisibleItemPosition()
                when (tab) {
                    Tab.FAVORITES -> {
                        if (loading || last < cards.size - 4) return
                        if (favoritesHasMore) loadFavorites()
                    }
                    Tab.HISTORY -> {
                        if (loading || last < cards.size - 4) return
                        if (historyHasMore) loadHistory()
                    }
                    Tab.BANGUMI -> {
                        if (bangumiLoading || last < cards.size - 4) return
                        if (bangumiHasMore) loadBangumi()
                    }
                    Tab.SEARCH, Tab.LAN -> Unit
                }
            }
        })

        binding.tabList.layoutManager = GridLayoutManager(this, 3)
        binding.tabList.adapter = tabAdapter
        binding.tabList.itemAnimator = null
        binding.tabList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (tab != Tab.SEARCH) {
                    if (tab == Tab.LAN) lanPanel.onScrollBottom()
                    return
                }
                val lm = rv.layoutManager as GridLayoutManager
                if (lm.findLastVisibleItemPosition() < searchPanel.itemCount - 6) return
                searchPanel.onScrollBottom()
            }
        })

        searchPanel = SearchPanel(
            activity = this,
            binding = binding,
            submit = { list ->
                tabAdapter.submit(list)
                enrichBadges(list, tabAdapter)
            },
            ensureVisible = { if (tab != Tab.SEARCH) switchTab(Tab.SEARCH) },
        )
        lanPanel = LanPanel(this, binding)
        binding.root.viewTreeObserver.addOnGlobalFocusChangeListener(deleteFocusWatcher)

        // 主菜单需要按 OK 确认后才切换页面
        binding.navFavorites.setOnClickListener { switchTab(Tab.FAVORITES) }
        binding.navHistory.setOnClickListener { switchTab(Tab.HISTORY) }
        binding.navSearch.setOnClickListener { switchTab(Tab.SEARCH) }
        binding.navLan.setOnClickListener { switchTab(Tab.LAN) }
        binding.navBangumi.setOnClickListener { switchTab(Tab.BANGUMI) }
        // 用户菜单：清理本地缓存 + 退出登录
        binding.user.setOnClickListener { showUserMenu() }

        if (!Api.loggedIn()) {
            binding.user.text = getString(com.bbll.tv.R.string.login_action)
            startActivity(android.content.Intent(this, LoginActivity::class.java))
        } else {
            refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        if (Api.loggedIn() && nav == null) {
            refresh()
        } else {
            when (tab) {
                // 从播放器回到页面：补一次状态（搜索二维码 / 局域网进度）
                Tab.SEARCH -> searchPanel.onEnter()
                Tab.LAN -> lanPanel.onEnter()
                else -> Unit
            }
        }
        lastInteractionAt = SystemClock.elapsedRealtime()
        startIdleWatcher()
    }

    override fun onPause() {
        idleJob?.cancel()
        idleJob = null
        screensaver?.dismiss()
        super.onPause()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            lastInteractionAt = SystemClock.elapsedRealtime()
        }
        return super.dispatchTouchEvent(ev)
    }

    // ------------------------------------------------------------------ 主导航

    private fun switchTab(target: Tab) {
        if (tab == target && (target == Tab.SEARCH || target == Tab.LAN || cards.isNotEmpty())) return
        exitGridActionMode()
        searchPanel.exitDeleteMode()
        searchPanel.exitFollowMode()
        searchPanel.onLeave()
        lanPanel.onLeave()
        badgeJob?.cancel()
        tab = target
        updateNavHighlight()
        when (target) {
            Tab.FAVORITES, Tab.HISTORY -> {
                binding.favContent.visibility = View.VISIBLE
                binding.splitContent.visibility = View.GONE
                binding.folderRow.visibility =
                    if (target == Tab.FAVORITES) View.VISIBLE else View.GONE
                cards.clear()
                adapter.submit(emptyList())
                page = 1
                favoritesHasMore = true
                historyMax = 0
                historyViewAt = 0
                historyHasMore = true
                if (target == Tab.FAVORITES) {
                    currentFolder?.let { loadFavorites(reset = true) }
                        ?: folders.firstOrNull()?.let { selectFolder(it) }
                } else {
                    loadHistory()
                }
            }
            Tab.BANGUMI -> {
                binding.favContent.visibility = View.VISIBLE
                binding.splitContent.visibility = View.GONE
                binding.folderRow.visibility = View.GONE
                cards.clear()
                adapter.submit(emptyList())
                bangumiJob?.cancel()
                bangumiLoading = false
                bangumiPage = 1
                bangumiHasMore = true
                loadBangumi()
            }
            Tab.SEARCH -> {
                binding.favContent.visibility = View.GONE
                binding.splitContent.visibility = View.VISIBLE
                binding.searchLeft.visibility = View.VISIBLE
                binding.lanLeft.visibility = View.GONE
                binding.searchRow.visibility = View.VISIBLE
                binding.tabList.adapter = tabAdapter
                binding.splitStatus.text = ""
                searchPanel.onEnter()
            }
            Tab.LAN -> {
                binding.favContent.visibility = View.GONE
                binding.splitContent.visibility = View.VISIBLE
                binding.searchLeft.visibility = View.GONE
                binding.lanLeft.visibility = View.VISIBLE
                binding.searchRow.visibility = View.GONE
                binding.tabList.adapter = lanPanel.adapter
                binding.splitStatus.text = ""
                lanPanel.onEnter()
            }
        }
    }

    private fun updateNavHighlight() {
        binding.navFavorites.isSelected = tab == Tab.FAVORITES
        binding.navHistory.isSelected = tab == Tab.HISTORY
        binding.navSearch.isSelected = tab == Tab.SEARCH
        binding.navLan.isSelected = tab == Tab.LAN
        binding.navBangumi.isSelected = tab == Tab.BANGUMI
    }

    /** 搜索/局域网右栏按左键：最左一列时回到左栏上次的焦点。 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            lastInteractionAt = SystemClock.elapsedRealtime()
            if (gridActionModeActive) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    -> {
                        // 模式是页面级的：焦点暂时离开列表时，OK 仍交给导航按钮/收藏夹行
                        if (isInView(currentFocus, binding.list)) {
                            if (gridFavoriteMode) favoriteFocusedCard() else deleteFocusedCard()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_MENU -> {
                        // 历史页：第 1 次 MENU 进删除，再按一次 MENU 切到收藏模式
                        if (gridDeleteMode && tab == Tab.HISTORY) {
                            enterGridFavoriteMode()
                        }
                        return true
                    }
                }
            } else if (searchPanel.isFollowMode) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    -> if (isInView(currentFocus, binding.tabList)) {
                        searchPanel.followFocusedCard()
                        return true
                    }
                    KeyEvent.KEYCODE_MENU -> return true
                }
            } else if (searchPanel.isDeleteMode) {
                if (event.keyCode == KeyEvent.KEYCODE_MENU) return true
            } else if (event.keyCode == KeyEvent.KEYCODE_MENU && event.repeatCount == 0) {
                val focus = currentFocus
                if (tab == Tab.SEARCH && isInView(focus, binding.tabList) &&
                    searchPanel.enterFollowMode()) return true
                if (tab == Tab.SEARCH && isInView(focus, binding.qrHistoryList) &&
                    searchPanel.enterDeleteMode()) return true
                if ((tab == Tab.FAVORITES || tab == Tab.HISTORY) &&
                    isInView(focus, binding.list) && enterGridDeleteMode()) return true
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                -> if (!navKeyThrottle.allow(event.keyCode, 70)) return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            // 视频网格左右跨行：最右一列右键到下一行第一个，最左一列左键到上一行最后一个
            if (wrapGridFocus(binding.list, event.keyCode, keepFocusAtEdge = true)) return true
            if (wrapGridFocus(binding.tabList, event.keyCode, keepFocusAtEdge = false)) return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            when (tab) {
                Tab.SEARCH -> if (searchPanel.onLeftEdge()) return true
                Tab.LAN -> if (lanPanel.onLeftEdge()) return true
                else -> Unit
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * 视频网格左右跨行循环：最右一列按右键跳到下一行第一个，最左一列按左键跳到上一行最后一个。
     * 没有上一行/下一行时不再移动：[keepFocusAtEdge] 为 true 直接吃掉按键（全屏网格），
     * 为 false 时交回系统（搜索/局域网靠它保留“左键回左栏”的能力）。
     */
    private fun wrapGridFocus(rv: RecyclerView, keyCode: Int, keepFocusAtEdge: Boolean): Boolean {
        if (!rv.isShown) return false
        var child = currentFocus
        while (child != null && child.parent !== rv) child = child.parent as? View
        if (child == null) return false
        val position = rv.getChildAdapterPosition(child)
        if (position == RecyclerView.NO_POSITION) return false
        val span = (rv.layoutManager as? GridLayoutManager)?.spanCount ?: return false
        val count = rv.adapter?.itemCount ?: 0
        val forward = keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (forward) {
            // 已经是最后一项：右键不要再往斜上跳
            if (position >= count - 1) return true
            if (position % span != span - 1) return false
        } else {
            // 已经是第一项：全屏网格里吃掉按键，搜索/局域网交给左栏返回逻辑
            if (position <= 0) return keepFocusAtEdge
            if (position % span != 0) return false
        }
        val target = if (forward) position + 1 else position - 1
        rv.post { focusGridPosition(rv, target, 1) }
        return true
    }

    /** 滚动到指定位置并聚焦：目标行可能还没布局出来，多等一帧再试一次。 */
    private fun focusGridPosition(rv: RecyclerView, position: Int, retries: Int) {
        val holder = rv.findViewHolderForAdapterPosition(position)
        if (holder != null) {
            holder.itemView.requestFocus()
            return
        }
        if (retries <= 0) return
        rv.scrollToPosition(position)
        rv.postDelayed({ focusGridPosition(rv, position, retries - 1) }, 60)
    }

    /** 删除/收藏模式、局域网二级目录里 BACK 先退出当前层。 */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (gridActionModeActive) {
            exitGridActionMode()
            return
        }
        if (tab == Tab.SEARCH && searchPanel.isFollowMode) {
            searchPanel.exitFollowMode()
            return
        }
        if (tab == Tab.SEARCH && searchPanel.isDeleteMode) {
            searchPanel.exitDeleteMode()
            return
        }
        if (tab == Tab.LAN && lanPanel.onBack()) return
        super.onBackPressed()
    }

    // ------------------------------------------------------------ 删除模式

    private fun isInView(view: View?, container: View): Boolean {
        var v = view
        while (v != null) {
            if (v === container) return true
            v = v.parent as? View
        }
        return false
    }

    private fun focusedListPosition(): Int {
        var v = currentFocus
        while (v != null) {
            if (v.parent === binding.list) return binding.list.getChildAdapterPosition(v)
            v = v.parent as? View
        }
        return RecyclerView.NO_POSITION
    }

    private fun enterGridDeleteMode(): Boolean {
        if (tab != Tab.FAVORITES && tab != Tab.HISTORY) return false
        if (cards.isEmpty()) return false
        val focusPos = focusedListPosition()
        badgeJob?.cancel()
        gridFavoriteMode = false
        gridDeleteMode = true
        adapter.setActionMode(CardAdapter.MODE_DELETE)
        if (focusPos != RecyclerView.NO_POSITION) {
            binding.list.post {
                binding.list.findViewHolderForAdapterPosition(focusPos)?.itemView?.requestFocus()
            }
        }
        binding.status.text =
            if (tab == Tab.FAVORITES) "删除模式：OK 取消收藏，BACK 退出"
            else "删除模式：OK 删除历史，BACK 退出"
        return true
    }

    /** 历史页收藏模式：删除模式里再按一次 MENU 进入；OK 收藏后焦点右移。 */
    private fun enterGridFavoriteMode(): Boolean {
        if (tab != Tab.HISTORY || cards.isEmpty()) return false
        val focusPos = focusedListPosition()
        badgeJob?.cancel()
        gridDeleteMode = false
        gridFavoriteMode = true
        adapter.setActionMode(CardAdapter.MODE_FAVORITE)
        if (focusPos != RecyclerView.NO_POSITION) {
            binding.list.post {
                binding.list.findViewHolderForAdapterPosition(focusPos)?.itemView?.requestFocus()
            }
        }
        binding.status.text = favoriteModeStatus()
        return true
    }

    private fun exitGridActionMode() {
        if (!gridActionModeActive) return
        val focusPos = focusedListPosition()
        gridDeleteMode = false
        gridFavoriteMode = false
        adapter.setActionMode(CardAdapter.MODE_NONE)
        binding.status.text = ""
        if (focusPos != RecyclerView.NO_POSITION) {
            binding.list.post {
                binding.list.findViewHolderForAdapterPosition(focusPos)?.itemView?.requestFocus()
            }
        }
    }

    private fun deleteFocusedCard() {
        val position = focusedListPosition()
        if (position == RecyclerView.NO_POSITION) return
        val card = adapter.itemAt(position) ?: return
        val tabAtStart = tab
        val isFav = tabAtStart == Tab.FAVORITES
        binding.status.text = "正在删除…"
        lifecycleScope.launch {
            try {
                if (isFav) {
                    val folderId = currentFolder?.id ?: 0L
                    if (!Api.removeFavorite(card.bvid, folderId)) {
                        error("收藏夹里没找到这个视频")
                    }
                } else {
                    Api.deleteHistory(card.historyKey)
                }
                if (tab != tabAtStart) return@launch
                cards.removeAll { it === card }
                // 选中位置尽量停在原位置：优先下一个（顶上来后会落在同一个下标），
                // 删的是最后一个时就退回前一个。
                val keepMode = gridActionModeActive
                adapter.removeAt(position)
                if (keepMode) {
                    val target = position.coerceAtMost(adapter.itemCount - 1)
                    binding.list.post {
                        val holder = binding.list.findViewHolderForAdapterPosition(target)
                        (holder?.itemView ?: binding.list).requestFocus()
                    }
                }
                Toast.makeText(
                    this@MainActivity,
                    if (isFav) "已取消收藏" else "已删除这条历史",
                    Toast.LENGTH_SHORT,
                ).show()
                if (gridDeleteMode) {
                    binding.status.text =
                        if (isFav) "删除模式：OK 取消收藏，BACK 退出"
                        else "删除模式：OK 删除历史，BACK 退出"
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "删除失败：${e.message}", Toast.LENGTH_SHORT).show()
                if (tab == tabAtStart) binding.status.text = "删除失败：${e.message}"
            }
        }
    }

    // ------------------------------------------------------------ 历史页收藏

    private fun favoriteModeStatus(): String {
        val title = favoriteFolder()?.title ?: "默认收藏夹"
        return "收藏/追剧模式：OK 收藏到「$title」/追剧，BACK 退出"
    }

    /** 默认收藏夹：优先 B 站属性位，其次标题，最后退回列表第一项。 */
    private fun defaultFavoriteFolder(): FavFolder? =
        folders.firstOrNull { it.isDefault }
            ?: folders.firstOrNull { it.title == "默认收藏夹" }
            ?: fallbackDefaultFolder
            ?: folders.firstOrNull()

    /** 历史页当前收藏目标；没有手动选过就是默认收藏夹。 */
    private fun favoriteFolder(): FavFolder? = favoriteTarget ?: defaultFavoriteFolder()

    /**
     * OK：把当前历史卡片收藏到目标收藏夹。
     * 成功后焦点右移一格（行尾时 position+1 正好是下一行第一个）。
     */
    private fun favoriteFocusedCard() {
        if (favoriteJob?.isActive == true) return
        val position = focusedListPosition()
        if (position == RecyclerView.NO_POSITION) return
        val card = adapter.itemAt(position) ?: return
        // PGC（番剧/影视）的“收藏”就是 B 站追番/追剧，不走普通收藏夹
        if (card.seasonId > 0 || card.epId > 0) {
            followPgcFocused(card, position)
            return
        }
        if (card.bvid.isBlank()) {
            Toast.makeText(this, "这个条目没有可收藏的视频", Toast.LENGTH_SHORT).show()
            return
        }
        val folder = favoriteFolder()
        if (folder == null) {
            Toast.makeText(this, "收藏夹还没加载好，请先打开一次收藏页", Toast.LENGTH_SHORT).show()
            return
        }
        binding.status.text = "正在收藏到「${folder.title}」…"
        favoriteJob = lifecycleScope.launch {
            try {
                Api.addFavorite(card.bvid, folder.id, card.aid)
                Toast.makeText(
                    this@MainActivity,
                    "已收藏到「${folder.title}」",
                    Toast.LENGTH_SHORT,
                ).show()
                if (gridFavoriteMode) {
                    binding.status.text = favoriteModeStatus()
                    moveFocusAfterFavorite(position)
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    "收藏失败：${e.message}",
                    Toast.LENGTH_SHORT,
                ).show()
                if (gridFavoriteMode) binding.status.text = favoriteModeStatus()
            }
        }
    }

    /** 历史页 PGC 卡片：调用追番/追剧接口。 */
    private fun followPgcFocused(card: Api.VideoCard, position: Int) {
        binding.status.text = "正在追剧…"
        favoriteJob = lifecycleScope.launch {
            try {
                val seasonId = card.seasonId.takeIf { it > 0 }
                    ?: Api.resolveEpisode(card.epId)?.seasonId?.takeIf { it > 0 }
                    ?: error("取不到剧集 season_id")
                Api.followPgc(seasonId)
                Toast.makeText(
                    this@MainActivity,
                    "已追：${card.title}",
                    Toast.LENGTH_SHORT,
                ).show()
                if (gridFavoriteMode) {
                    binding.status.text = favoriteModeStatus()
                    moveFocusAfterFavorite(position)
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    "追剧失败：${e.message}",
                    Toast.LENGTH_SHORT,
                ).show()
                if (gridFavoriteMode) binding.status.text = favoriteModeStatus()
            }
        }
    }

    /** 收藏成功后焦点右移；已经在最后一张卡片时停在原地。 */
    private fun moveFocusAfterFavorite(position: Int) {
        val rv = binding.list
        val count = rv.adapter?.itemCount ?: 0
        if (position < 0 || position >= count - 1) return
        rv.post { focusGridPosition(rv, position + 1, 1) }
    }

    /** 用户配置：历史页收藏到哪个收藏夹（只改内存，不持久化）。 */
    private fun showFavoriteTargetDialog() {
        if (folders.isNotEmpty()) {
            presentFavoriteTargetDialog(folders)
            return
        }
        val mid = nav?.mid ?: 0
        if (mid <= 0) {
            Toast.makeText(this, "还没加载到账号信息", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在加载收藏夹…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val loaded = runCatching { Api.favFolders(mid) }.getOrNull().orEmpty()
            if (loaded.isEmpty()) {
                Toast.makeText(this@MainActivity, "没有加载到收藏夹", Toast.LENGTH_SHORT).show()
                return@launch
            }
            fallbackDefaultFolder = loaded.firstOrNull { it.isDefault }
                ?: loaded.firstOrNull { it.title == "默认收藏夹" }
                ?: loaded.firstOrNull()
            presentFavoriteTargetDialog(loaded)
        }
    }

    private fun presentFavoriteTargetDialog(list: List<FavFolder>) {
        val default = list.firstOrNull { it.isDefault }
            ?: list.firstOrNull { it.title == "默认收藏夹" }
            ?: list.firstOrNull()
        val selected = favoriteTarget?.takeIf { target -> list.any { it.id == target.id } }
        val selectedId = selected?.id ?: default?.id ?: -1
        val labels = list.map { folder ->
            buildString {
                append(folder.title)
                if (folder.id == default?.id) append("（默认）")
                if (folder.id == selectedId) append(" ✓")
            }
        }.toTypedArray()
        val checked = list.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("历史页收藏到")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val folder = list[which]
                // 选默认收藏夹时存 null，之后跟着默认夹走；这个选择不写 prefs
                favoriteTarget = if (folder.id == default?.id) null else folder
                Toast.makeText(
                    this,
                    "历史页收藏到：${folder.title}",
                    Toast.LENGTH_SHORT,
                ).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private companion object {
        /** 屏保延迟的常用档位（分钟）。 */
        val SCREENSAVER_DELAY_PRESETS = intArrayOf(1, 3, 5, 10, 30, 60)
        /** 屏保倒计时检查间隔。 */
        const val SCREENSAVER_CHECK_MS = 15_000L
    }

    // ------------------------------------------------------------------ 数据

    private fun refresh() {
        lifecycleScope.launch {
            try {
                binding.status.text = getString(com.bbll.tv.R.string.loading)
                val data = Api.nav()
                if (!data.isLogin) {
                    // Cookie 失效（改密码、过期、退出登录）：别留一个空白用户按钮
                    nav = null
                    binding.user.text = getString(com.bbll.tv.R.string.login_action)
                    binding.status.text = getString(com.bbll.tv.R.string.login_expired_hint)
                    startActivity(android.content.Intent(this@MainActivity, LoginActivity::class.java))
                    return@launch
                }
                nav = data
                binding.user.text = data.uname
                val vipActive = data.vipStatus == 1 || data.vip?.status == 1
                binding.vipTag.visibility = if (vipActive) View.VISIBLE else View.GONE
                if (vipActive) {
                    val label = data.vip?.label?.text.orEmpty()
                    binding.vipTag.text = label.ifBlank { "大会员" }
                }
                folders = Api.favFolders(data.mid)
                buildFolderRow()
                updateNavHighlight()
                binding.status.text = ""
                when (tab) {
                    Tab.FAVORITES -> {
                        currentFolder?.let { loadFavorites(reset = true) }
                            ?: folders.firstOrNull()?.let { selectFolder(it) }
                    }
                    Tab.HISTORY -> loadHistory()
                    Tab.BANGUMI -> loadBangumi()
                    Tab.SEARCH -> searchPanel.onEnter()
                    Tab.LAN -> lanPanel.onEnter()
                }
            } catch (e: Exception) {
                if (e is Bili.BiliException && e.code == -101) {
                    // 账号未登录：导航栏给一个能点的「登录」入口
                    nav = null
                    binding.user.text = getString(com.bbll.tv.R.string.login_action)
                    binding.status.text = getString(com.bbll.tv.R.string.login_expired_hint)
                } else {
                    binding.status.text = "加载失败：${e.message}"
                }
            }
        }
    }

    private fun buildFolderRow() {
        val sig = folders.joinToString(",") { "${it.id}:${it.mediaCount}" }
        if (sig == lastFolderSig) {
            highlightSelectedChip()
            return
        }
        val focusTag = captureFocus()
        binding.folderRow.removeAllViews()
        folders.forEach { folder ->
            // 用 XML 里带 Widget.BbllLite.Button 样式的布局，和导航栏按钮保持一致
            val button = layoutInflater
                .inflate(com.bbll.tv.R.layout.item_folder_chip, binding.folderRow, false) as Button
            button.text = "${folder.title} (${folder.mediaCount})"
            button.setOnClickListener { selectFolder(folder) }
            binding.folderRow.addView(button)
        }
        lastFolderSig = sig
        highlightSelectedChip()
        restoreFocus(focusTag)
    }

    private fun highlightSelectedChip() {
        folders.forEachIndexed { index, folder ->
            binding.folderRow.getChildAt(index)?.isSelected = folder.id == currentFolder?.id
        }
    }

    private fun selectFolder(folder: FavFolder) {
        captureFocus()
        currentFolder = folder
        buildFolderRow()
        adapter.submit(emptyList())
        cards.clear()
        page = 1
        favoritesHasMore = true
        loadFavorites()
    }

    private fun loadFavorites(reset: Boolean = false) {
        val folder = currentFolder ?: return
        if (loading) return
        loading = true
        binding.status.text = getString(com.bbll.tv.R.string.loading)

        lifecycleScope.launch {
            try {
                val result = Api.favItems(folder.id, page)
                // 切到别的 tab 后这份结果作废（否则会覆盖搜索/历史列表）
                if (tab != Tab.FAVORITES) return@launch
                if (reset) {
                    cards.clear()
                    adapter.submit(emptyList())
                }
                val mapped = result.medias
                    .filter { it.bvid.isNotEmpty() && it.title != "已失效视频" }
                    .map {
                        Api.VideoCard(
                            title = it.title,
                            cover = it.cover,
                            author = it.upper?.name.orEmpty(),
                            duration = it.duration.toLong(),
                            bvid = it.bvid,
                            cid = 0,
                            epId = 0,
                        )
                    }
                mapped.forEach { android.util.Log.e("BBLL-FAV", "bvid=${it.bvid} | ${it.title}") }
                cards.addAll(mapped)
                adapter.submit(cards.toList())
                favoritesHasMore = result.hasMore
                page += 1
                restoreListFocus()
                enrichBadges()
                binding.status.text =
                    if (cards.isEmpty()) getString(com.bbll.tv.R.string.empty_fav) else ""
            } catch (e: Exception) {
                binding.status.text = "加载失败：${e.message}"
            } finally {
                loading = false
            }
        }
    }

    private fun loadHistory() {
        if (loading) return
        loading = true
        binding.status.text = getString(com.bbll.tv.R.string.loading)

        lifecycleScope.launch {
            try {
                val result = Api.history(historyMax, historyViewAt)
                if (tab != Tab.HISTORY) return@launch
                cards.addAll(result.items)
                adapter.submit(cards.toList())
                historyMax = result.max
                historyViewAt = result.viewAt
                historyHasMore = result.items.isNotEmpty()
                restoreListFocus()
                enrichBadges()
                binding.status.text =
                    if (cards.isEmpty()) getString(com.bbll.tv.R.string.empty_history) else ""
            } catch (e: Exception) {
                binding.status.text = "加载失败：${e.message}"
            } finally {
                loading = false
            }
        }
    }

    /** 主页「番剧·影视」：我的追番 + 追剧，按页追加。 */
    private fun loadBangumi() {
        if (bangumiLoading) return
        val mid = nav?.mid ?: 0
        if (mid <= 0) return
        bangumiLoading = true
        val page = bangumiPage
        binding.status.text = getString(com.bbll.tv.R.string.loading)
        bangumiJob = lifecycleScope.launch {
            try {
                val result = Api.followedPgc(mid, page)
                if (tab != Tab.BANGUMI) return@launch
                cards.addAll(result.items)
                adapter.submit(cards.toList())
                bangumiHasMore = result.hasMore
                bangumiPage = page + 1
                restoreListFocus()
                binding.status.text =
                    if (cards.isEmpty()) "还没有追番或追剧" else "我的追番 / 追剧"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.status.text = "加载失败：${e.message}"
            } finally {
                bangumiLoading = false
            }
        }
    }

    /**
     * 异步补角标：
     *   PGC → 会员 / 付费（按 epId）
     *   UGC → AI字幕 / 字幕（按 bvid，轻量接口 view 的 subtitle.list）
     * 4 个并发 + Api 内部缓存，一页 20 张卡片不用串行等。
     */
    private var badgeJob: kotlinx.coroutines.Job? = null
    private fun enrichBadges(
        list: List<Api.VideoCard> = cards.toList(),
        target: CardAdapter = adapter,
    ) {
        badgeJob?.cancel()
        val snapshot = list.toList()
        if (snapshot.isEmpty() || gridActionModeActive) return
        // 只刷新当前页面的适配器，避免切 tab 后旧回调把角标写到新列表
        if (target === tabAdapter) {
            if (tab != Tab.SEARCH) return
        } else if (tab != Tab.FAVORITES && tab != Tab.HISTORY) {
            return
        }
        badgeJob = lifecycleScope.launch {
            val semaphore = Semaphore(4)
            coroutineScope {
                snapshot.map { card ->
                    async {
                        semaphore.withPermit {
                            if (card.epId > 0 && card.badge == null) {
                                val mark = Api.pgcBadge(card.epId)
                                if (mark != null) {
                                    card.badge = mark
                                    if (!gridActionModeActive) target.notifyCardChanged(card)
                                }
                            } else if (card.epId <= 0 && card.bvid.isNotBlank() &&
                                card.subtitleBadge == null
                            ) {
                                val mark = Api.subtitleBadge(card.bvid)
                                if (mark != null) {
                                    card.subtitleBadge = mark
                                    if (!gridActionModeActive) target.notifyCardChanged(card)
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    // ------------------------------------------------------------ 打开视频

    /** 统一入口：PGC 剧集（epId / seasonId）或 UGC 视频。 */
    private fun openCard(card: Api.VideoCard) {
        // 从收藏夹进播放：第一次上报进度时把当前视频挪到该收藏夹最前
        val fromFavorites = tab == Tab.FAVORITES
        val folderId = if (fromFavorites) currentFolder?.id ?: 0L else 0L
        when {
            card.seasonId > 0 -> openSeason(card)
            card.epId > 0 -> PlayerActivity.pgc(this, card.epId, card.title)
            else -> PlayerActivity.ugc(this, card.bvid, card.title, fromFavorites, folderId)
        }
    }

    /** PGC 搜索结果只有 season_id：解析出第一话再进播放器（连播会接着自动下一话）。 */
    private fun openSeason(card: Api.VideoCard) {
        val seasonId = card.seasonId
        seasonEpCache[seasonId]?.let { episodeId ->
            PlayerActivity.pgc(this, episodeId, card.title)
            return
        }
        binding.status.text = "正在打开：${card.title}"
        lifecycleScope.launch {
            try {
                val episode = Api.pgcEpisodesBySeason(seasonId).firstOrNull()
                if (episode == null) {
                    Toast.makeText(this@MainActivity, "找不到这部剧集的播放信息", Toast.LENGTH_SHORT).show()
                } else {
                    seasonEpCache[seasonId] = episode.epId
                    PlayerActivity.pgc(this@MainActivity, episode.epId, card.title)
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "打开失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                searchPanel.refreshUi()
            }
        }
    }

    // ------------------------------------------------------------ 焦点记忆

    private fun captureFocus(): String? {
        pendingListPos = RecyclerView.NO_POSITION
        val focus = currentFocus ?: return null
        return when (focus.id) {
            com.bbll.tv.R.id.user -> "user"
            com.bbll.tv.R.id.navFavorites -> "navFav"
            com.bbll.tv.R.id.navHistory -> "navHis"
            com.bbll.tv.R.id.navSearch -> "navSearch"
            com.bbll.tv.R.id.navLan -> "navLan"
            com.bbll.tv.R.id.navBangumi -> "navBangumi"
            else -> when {
                focus.parent === binding.folderRow ->
                    "folder:" + binding.folderRow.indexOfChild(focus)
                focus.parent === binding.list -> {
                    pendingListPos = binding.list.getChildAdapterPosition(focus)
                    null
                }
                else -> null
            }
        }
    }

    private fun restoreFocus(tag: String?) {
        val savedTag = tag ?: return
        binding.root.post {
            when {
                savedTag == "user" -> binding.user.requestFocus()
                savedTag == "navFav" -> binding.navFavorites.requestFocus()
                savedTag == "navHis" -> binding.navHistory.requestFocus()
                savedTag == "navSearch" -> binding.navSearch.requestFocus()
                savedTag == "navLan" -> binding.navLan.requestFocus()
                savedTag == "navBangumi" -> binding.navBangumi.requestFocus()
                savedTag.startsWith("folder:") -> {
                    val index = savedTag.removePrefix("folder:").toIntOrNull()
                    if (index != null && index < binding.folderRow.childCount) {
                        binding.folderRow.getChildAt(index)?.requestFocus()
                    }
                }
            }
        }
    }

    private fun restoreListFocus() {
        if (pendingListPos == RecyclerView.NO_POSITION) return
        val position = pendingListPos
        binding.root.post {
            val holder = binding.list.findViewHolderForAdapterPosition(position)
                ?: run {
                    binding.list.scrollToPosition(position)
                    binding.list.findViewHolderForAdapterPosition(position)
                }
            holder?.itemView?.requestFocus()
            pendingListPos = RecyclerView.NO_POSITION
        }
    }

    // ------------------------------------------------------------ 闲置屏保

    private fun startIdleWatcher() {
        idleJob?.cancel()
        if (UiSettings.screensaverDelayMinutes(this) <= 0) return
        idleJob = lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(SCREENSAVER_CHECK_MS)
                // 每轮重新读设置：用户在菜单里改延迟后不需要重启监听
                val minutes = UiSettings.screensaverDelayMinutes(this@MainActivity)
                if (minutes <= 0) break
                if (screensaver != null) continue
                // 有对话框（用户菜单等）时不触发
                if (!binding.root.hasWindowFocus()) continue
                if (SystemClock.elapsedRealtime() - lastInteractionAt < minutes * 60_000L) continue
                lastInteractionAt = SystemClock.elapsedRealtime()
                showScreensaver()
            }
        }
    }

    private fun showScreensaver() {
        lifecycleScope.launch {
            if (screensaver != null) return@launch
            val covers = screensaverCovers()
            if (covers.isEmpty() || isFinishing || isDestroyed) return@launch
            val s = CoverScreensaver(this@MainActivity, covers) {
                screensaver = null
                lastInteractionAt = SystemClock.elapsedRealtime()
            }
            screensaver = s
            s.show()
        }
    }

    private suspend fun screensaverCovers(): List<String> {
        val folder = currentFolder ?: folders.firstOrNull() ?: return emptyList()
        val covers = runCatching { Api.favItems(folder.id, 1, 20).medias.map { it.cover } }
            .getOrDefault(emptyList())
        return covers.filter { it.isNotBlank() }
            .map { screensaverCover(it) }
            .distinct()
    }

    /** 屏保用 960w 的封面：比列表缩略图清晰，又比原图小很多。 */
    private fun screensaverCover(url: String): String {
        val https = when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("http://") -> "https://" + url.removePrefix("http://")
            else -> url
        }
        if (!https.contains("hdslb.com") && !https.contains("biliimg.com")) return https
        if (https.contains("@")) return https
        return "$https@960w_540h_1c.jpg"
    }

    /** 用户名按钮弹出的菜单：未登录时把「扫码登录」放在第一项。 */
    private fun showUserMenu() {
        val loggedIn = nav?.isLogin == true
        val clockOn = UiSettings.clockEnabled(this)
        val screensaverMinutes = UiSettings.screensaverDelayMinutes(this)
        val relayOn = RelaySettings.enabled(this)
        val relayName = RelaySettings.receiverName(this).ifBlank { "未选择接收端" }
        val relayMs = RelaySettings.lastLatencyUs(this).toInt() / 1000
        val settings = arrayOf(
            "连播设置（${AutoPlay.modeLabel(this)}）",
            if (clockOn) "观看时显示当前时间：开" else "观看时显示当前时间：关",
            if (screensaverMinutes <= 0) "闲置屏保（收藏封面）：关闭"
            else "闲置屏保（收藏封面）：${screensaverMinutes} 分钟后启动",
            "历史页收藏到：${favoriteFolder()?.title ?: "默认收藏夹"}",
            "卡片角标显示",
            if (relayOn) "音频转发（蓝牙耳机）：开 · $relayName ${relayMs}ms"
            else "音频转发（蓝牙耳机）：关",
            "清理本地缓存",
        )
        val items = if (loggedIn) settings + "退出登录" else arrayOf("扫码登录") + settings
        AlertDialog.Builder(this)
            .setTitle(if (loggedIn) binding.user.text else "未登录")
            .setItems(items) { _, which ->
                var index = which
                if (!loggedIn) {
                    if (which == 0) {
                        startActivity(android.content.Intent(this, LoginActivity::class.java))
                        return@setItems
                    }
                    index = which - 1
                }
                when (index) {
                    0 -> showAutoPlayDialog()
                    1 -> {
                        UiSettings.setClockEnabled(this, !clockOn)
                        Toast.makeText(
                            this,
                            if (!clockOn) "已开启：观看时每 5 分钟显示一次时间"
                            else "已关闭当前时间显示",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    2 -> showScreensaverDelayDialog()
                    3 -> showFavoriteTargetDialog()
                    4 -> showBadgeSettingsDialog()
                    5 -> RelayDialogs.show(this)
                    6 -> clearLocalTraces()
                    7 -> confirmLogout()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 闲置屏保延迟：关闭屏保，或闲置 1 / 3 / 5 / 10 / 30 / 60 分钟后启动。 */
    private fun showScreensaverDelayDialog() {
        val presets = SCREENSAVER_DELAY_PRESETS
        val current = UiSettings.screensaverDelayMinutes(this)
        val labels = arrayOf("关闭屏保") + presets.map { "$it 分钟" }.toTypedArray()
        val checked = if (current <= 0) {
            0
        } else {
            val index = presets.indexOf(current)
            if (index >= 0) index + 1 else 0
        }
        AlertDialog.Builder(this)
            .setTitle("闲置屏保延迟")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val minutes = if (which == 0) 0 else presets[which - 1]
                UiSettings.setScreensaverDelayMinutes(this, minutes)
                if (minutes <= 0) {
                    screensaver?.dismiss()
                    idleJob?.cancel()
                    idleJob = null
                    Toast.makeText(this, "已关闭闲置屏保", Toast.LENGTH_SHORT).show()
                } else {
                    lastInteractionAt = SystemClock.elapsedRealtime()
                    startIdleWatcher()
                    Toast.makeText(
                        this,
                        "已开启：闲置 $minutes 分钟后轮播收藏封面",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 多选：卡片右上角要显示哪些角标。默认全开。 */
    private fun showBadgeSettingsDialog() {
        val keys = arrayOf(
            UiSettings.BADGE_SUBTITLE_AI,
            UiSettings.BADGE_SUBTITLE_HUMAN,
            UiSettings.BADGE_VIP,
            UiSettings.BADGE_PAID,
        )
        val labels = arrayOf(
            "AI 字幕角标",
            "人工字幕角标",
            "大会员角标",
            "付费视频角标",
        )
        val checked = BooleanArray(keys.size) { UiSettings.badgeVisible(this, keys[it]) }
        AlertDialog.Builder(this)
            .setTitle("卡片角标显示（可多选）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("确定") { _, _ ->
                keys.forEachIndexed { index, key ->
                    UiSettings.setBadgeVisible(this, key, checked[index])
                }
                adapter.refreshBadges()
                tabAdapter.refreshBadges()
                Toast.makeText(this, "已更新角标显示", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 连播设置：自动停止播放（默认）/ 自动连播 / 自动连播定时 / 自动重播。
     * 选中「自动连播定时」后继续弹等待时长（档位 + 自定义分钟数）。
     */
    private fun showAutoPlayDialog() {
        val modes = arrayOf(
            AutoPlay.MODE_STOP,
            AutoPlay.MODE_NEXT,
            AutoPlay.MODE_TIMER,
            AutoPlay.MODE_REPEAT,
        )
        val labels = arrayOf(
            "自动停止播放（默认）：播完停在最后一帧",
            "自动连播：播完立即播放下一集",
            "自动连播定时停止：播到 ${AutoPlay.delayMinutes(this)} 分钟后停止并退出播放页",
            "自动重播：播完从头重播当前视频",
        )
        AlertDialog.Builder(this)
            .setTitle("连播设置")
            .setSingleChoiceItems(labels, modes.indexOf(AutoPlay.mode(this)).coerceAtLeast(0)) { dialog, which ->
                dialog.dismiss()
                AutoPlay.setMode(this, modes[which])
                if (modes[which] == AutoPlay.MODE_TIMER) showAutoPlayDelayDialog()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 自动连播定时的等待时长：常用档位 + 自定义。 */
    private fun showAutoPlayDelayDialog() {
        val presets = AutoPlay.DELAY_PRESETS
        val current = AutoPlay.delayMinutes(this)
        val labels = presets.map { if (it == current) "$it 分钟 ✓" else "$it 分钟" } + "自定义（自己填分钟数）…"
        AlertDialog.Builder(this)
            .setTitle("自动连播定时停止 · 播放时长")
            .setSingleChoiceItems(labels.toTypedArray(), presets.indexOf(current)) { dialog, which ->
                dialog.dismiss()
                if (which in presets.indices) {
                    AutoPlay.setDelayMinutes(this, presets[which])
                    Toast.makeText(this, "将在 ${presets[which]} 分钟后停止播放并退出", Toast.LENGTH_SHORT).show()
                } else {
                    showCustomDelayDialog()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 自定义等待分钟数：可直接用数字键输入，也可用左右键 ±1 微调。 */
    private fun showCustomDelayDialog() {
        val view = layoutInflater.inflate(com.bbll.tv.R.layout.dialog_delay_minutes, null)
        val input = view.findViewById<EditText>(com.bbll.tv.R.id.delayInput)
        input.setText(AutoPlay.delayMinutes(this).toString())
        input.setSelection(input.text.length)
        input.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val step = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -1
                KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                else -> return@setOnKeyListener false
            }
            val current = input.text.toString().toIntOrNull() ?: AutoPlay.DEFAULT_DELAY_MIN
            val next = (current + step).coerceIn(AutoPlay.MIN_DELAY_MIN, AutoPlay.MAX_DELAY_MIN)
            input.setText(next.toString())
            input.setSelection(input.text.length)
            true
        }
        AlertDialog.Builder(this)
            .setTitle("自定义播放时长")
            .setView(view)
            .setPositiveButton("确定") { _, _ ->
                val minutes = input.text.toString().toIntOrNull()
                if (minutes == null || minutes <= 0) {
                    Toast.makeText(this, "请输入 1–120 之间的分钟数", Toast.LENGTH_SHORT).show()
                } else {
                    AutoPlay.setDelayMinutes(this, minutes)
                    Toast.makeText(this, "将在 ${AutoPlay.delayMinutes(this)} 分钟后停止播放并退出", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
        input.requestFocus()
    }

    /**
     * 清理本地痕迹：
     *   - 播放进度/清晰度记忆（SharedPreferences "player"）
     *   - 本地下发的 MPD 缓存（cacheDir 下的 manifest-*.mpd）
     *   - Coil 图片内存/磁盘缓存
     * 不动登录 Cookie（那属于退出登录），也不动连播设置（独立 prefs "autoplay"）。
     */
    private fun clearLocalTraces() {
        getSharedPreferences("player", Context.MODE_PRIVATE).edit().clear().apply()
        cacheDir.listFiles { f -> f.name.startsWith("manifest-") }?.forEach { it.delete() }
        runCatching {
            val loader = coil.Coil.imageLoader(this)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }
        Toast.makeText(this, "已清理本地缓存与播放进度记录", Toast.LENGTH_SHORT).show()
    }

    private fun confirmLogout() {
        AlertDialog.Builder(this)
            .setTitle(com.bbll.tv.R.string.logout)
            .setMessage(com.bbll.tv.R.string.logout_confirm)
            .setPositiveButton("退出") { _, _ ->
                Api.logout()
                searchPanel.shutdown()
                lanPanel.shutdown()
                startActivity(android.content.Intent(this, LoginActivity::class.java))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onDestroy() {
        binding.root.viewTreeObserver.removeOnGlobalFocusChangeListener(deleteFocusWatcher)
        idleJob?.cancel()
        bangumiJob?.cancel()
        screensaver?.dismiss()
        searchPanel.shutdown()
        lanPanel.shutdown()
        super.onDestroy()
    }
}

/** 视频卡片（收藏 / 历史 / 搜索共用）。 */
class CardAdapter(private val onClick: (Api.VideoCard) -> Unit) :
    RecyclerView.Adapter<CardAdapter.Holder>() {

    companion object {
        const val MODE_NONE = 0
        const val MODE_DELETE = 1
        const val MODE_FAVORITE = 2
    }

    private val data = mutableListOf<Api.VideoCard>()
    private var actionMode = MODE_NONE

    fun setActionMode(mode: Int) {
        if (actionMode == mode) return
        actionMode = mode
        // 用 range change 而不是全量重绑，尽量保住当前焦点
        notifyItemRangeChanged(0, itemCount)
    }

    fun itemAt(position: Int): Api.VideoCard? = data.getOrNull(position)

    fun removeAt(position: Int) {
        if (position !in data.indices) return
        data.removeAt(position)
        notifyItemRemoved(position)
    }

    /**
     * 只在末尾追加时用 notifyItemRangeInserted，避免每次翻页/搜索结果回来都全量
     * notifyDataSetChanged（老电视上一次全量重绑 + 重新请求封面很容易卡住输入事件）。
     */
    fun submit(list: List<Api.VideoCard>) {
        val oldSize = data.size
        val appendOnly = list.size >= oldSize &&
            (0 until oldSize).all { data[it] === list[it] }
        if (appendOnly) {
            if (list.size == oldSize) return
            val start = oldSize
            data.addAll(list.subList(start, list.size))
            notifyItemRangeInserted(start, list.size - start)
            return
        }
        if (oldSize == 0 && list.isEmpty()) return
        data.clear()
        data.addAll(list)
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    /** 角标异步回来时按对象身份找回位置，避免列表已翻页/删除导致错位。 */
    fun notifyCardChanged(card: Api.VideoCard) {
        val index = data.indexOfFirst { it === card }
        if (index >= 0) notifyItemChanged(index)
    }

    /** 角标显示开关改变后重绑当前列表。 */
    fun refreshBadges() {
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(com.bbll.tv.R.layout.item_fav, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = data.size

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(data[position])

    inner class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cover: android.widget.ImageView = itemView.findViewById(com.bbll.tv.R.id.cover)
        private val badge: TextView = itemView.findViewById(com.bbll.tv.R.id.badge)
        private val subtitleBadge: TextView = itemView.findViewById(com.bbll.tv.R.id.subtitleBadge)
        private val deleteScrim: View = itemView.findViewById(com.bbll.tv.R.id.deleteScrim)
        private val deleteMark: TextView = itemView.findViewById(com.bbll.tv.R.id.deleteMark)
        private val title: TextView = itemView.findViewById(com.bbll.tv.R.id.title)
        private val author: TextView = itemView.findViewById(com.bbll.tv.R.id.author)
        private val duration: TextView = itemView.findViewById(com.bbll.tv.R.id.duration)

        fun bind(item: Api.VideoCard) {
            title.text = item.title
            author.text = item.author
            // PGC 搜索结果没有时长，留空比显示 0:00 好看
            duration.text = if (item.duration > 0) formatDuration(item.duration.toInt()) else ""
            cover.load(item.cover.thumb()) {
                placeholder(com.bbll.tv.R.color.surface)
            }
            // 删除模式显示 ✕，收藏模式显示 ★；只用一个遮罩层，省一次布局
            val modeActive = actionMode != MODE_NONE
            deleteScrim.visibility = if (modeActive) View.VISIBLE else View.GONE
            deleteMark.visibility = if (modeActive) View.VISIBLE else View.GONE
            if (modeActive) {
                val favorite = actionMode == MODE_FAVORITE
                deleteMark.text = if (favorite) "★" else "✕"
                deleteMark.setTextColor(
                    if (favorite) 0xF2FFD166.toInt() else 0xF2FFFFFF.toInt()
                )
            }
            val pgcMark = item.badge?.takeIf { pgcBadgeVisible(it) }
            bindBadge(badge, pgcMark?.text, pgcMark?.color)
            val subtitleMark = item.subtitleBadge?.takeIf { subtitleBadgeVisible(it) }
            bindBadge(subtitleBadge, subtitleMark?.text, subtitleMark?.color)
            itemView.setOnClickListener { onClick(item) }
        }

        /** 用户菜单里可以按类型关掉角标。 */
        private fun pgcBadgeVisible(mark: Api.PgcBadge): Boolean = when (mark.kind) {
            Api.BadgeKind.VIP ->
                UiSettings.badgeVisible(itemView.context, UiSettings.BADGE_VIP)
            Api.BadgeKind.PAID ->
                UiSettings.badgeVisible(itemView.context, UiSettings.BADGE_PAID)
            else -> true
        }

        private fun subtitleBadgeVisible(mark: Api.SubtitleBadge): Boolean = when (mark.kind) {
            Api.BadgeKind.SUBTITLE_AI ->
                UiSettings.badgeVisible(itemView.context, UiSettings.BADGE_SUBTITLE_AI)
            Api.BadgeKind.SUBTITLE_HUMAN ->
                UiSettings.badgeVisible(itemView.context, UiSettings.BADGE_SUBTITLE_HUMAN)
            else -> true
        }

        /** 右上角角标共用绑定：文字为空时整个隐藏（GONE 不占位）。 */
        private fun bindBadge(view: TextView, text: String?, color: String?) {
            if (text.isNullOrBlank()) {
                view.visibility = View.GONE
                return
            }
            view.visibility = View.VISIBLE
            view.text = text
            runCatching {
                view.backgroundTintList = android.content.res.ColorStateList.valueOf(
                    android.graphics.Color.parseColor(color ?: "#FB7299")
                )
            }
        }

        private fun String.https(): String = when {
            startsWith("//") -> "https:$this"
            startsWith("http://") -> "https://${removePrefix("http://")}"
            else -> this
        }

        /**
         * 向 B 站图床要缩略图：原图动辄几百 KB～2 MB，老电视网络慢，
         * 一页 20 张经常要等很久（表现就是"有些卡片一直没缩略图"）。
         * 加 @480w_270h_1c.jpg 后单张只有 10~30 KB。
         */
        private fun String.thumb(): String {
            val url = https()
            if (!url.contains("hdslb.com") && !url.contains("biliimg.com")) return url
            if (url.contains("@")) return url
            return "$url@480w_270h_1c.jpg"
        }

        private fun formatDuration(seconds: Int): String {
            val m = seconds / 60
            val s = seconds % 60
            return if (m >= 60) "%d:%02d:%02d".format(m / 60, m % 60, s) else "%d:%02d".format(m, s)
        }
    }
}

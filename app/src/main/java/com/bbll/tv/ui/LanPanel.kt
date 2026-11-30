package com.bbll.tv.ui

import android.content.Context
import android.net.wifi.WifiManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.bbll.tv.databinding.ActivityMainBinding
import com.bbll.tv.databinding.ItemFavBinding
import com.bbll.tv.net.LanCollection
import com.bbll.tv.net.LanDiscovery
import com.bbll.tv.net.LanLibrary
import com.bbll.tv.net.LanLibraryClient
import com.bbll.tv.net.LanVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 主页「局域网」tab：左栏服务信息 + 两级合集目录，右栏 4 列视频卡片。
 *
 * 目录最多两级：
 *   一级：分组（服务端 group），二级：分组下的合集；
 *   只有一个分组时直接显示合集。
 * 左右键在父子级之间切换，上下键在兄弟条目之间切换，OK 选中。
 */
class LanPanel(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
) {

    val adapter = LanVideoAdapter { video -> LanPlayerActivity.start(activity, video) }

    private var multicastLock: WifiManager.MulticastLock? = null
    private var server: LanDiscovery.Server? = null
    private var baseUrl = ""
    private var library: LanLibrary? = null
    private var level = 1
    private var selectedGroup: String? = null
    private var selectedCollection: LanCollection? = null
    private var job: Job? = null
    private var visible = false
    private var lastDirFocus: View? = null

    init {
        binding.lanRescan.setOnClickListener { discover() }
    }

    // ------------------------------------------------------------ tab 生命周期

    fun onEnter() {
        visible = true
        acquireMulticast()
        val target = server
        if (target == null) discover() else loadLibrary(target)
    }

    fun onLeave() {
        visible = false
        binding.tabHint.visibility = View.GONE
    }

    /** BACK：二级目录回到一级；已经在一级就交给 Activity。 */
    fun onBack(): Boolean {
        if (!visible) return false
        val lib = library ?: return false
        if (level == 2 && groups(lib).size > 1) {
            level = 1
            selectedGroup = null
            renderDirectory(focusFirst = true)
            return true
        }
        return false
    }

    fun onScrollBottom() = Unit

    /** 右栏按左键：最左一列时回到目录里上次聚焦的条目。 */
    fun onLeftEdge(): Boolean {
        if (!visible) return false
        val position = gridPosition(activity.currentFocus)
        if (position == RecyclerView.NO_POSITION) return false
        val span = (binding.tabList.layoutManager as? GridLayoutManager)?.spanCount ?: 3
        if (position % span != 0) return false
        val target = lastDirFocus
            ?: (0 until binding.lanDirList.childCount)
                .map { binding.lanDirList.getChildAt(it) }
                .firstOrNull { it.visibility == View.VISIBLE }
        target?.requestFocus()
        return true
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

    fun shutdown() {
        job?.cancel()
        job = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    // ------------------------------------------------------------ 服务/数据

    private fun discover() {
        job?.cancel()
        library = null
        level = 1
        selectedGroup = null
        selectedCollection = null
        adapter.submit(emptyList())
        binding.lanDirList.removeAllViews()
        binding.lanDirHeader.text = ""
        binding.tabHint.visibility = View.GONE
        binding.splitStatus.text = activity.getString(com.bbll.tv.R.string.lan_searching)
        binding.lanServerStatus.text = "正在搜索…"

        job = activity.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { LanDiscovery.discover() }
            if (!visible) return@launch
            if (found.isEmpty()) {
                binding.lanServerStatus.text = "未发现服务"
                binding.splitStatus.text = activity.getString(com.bbll.tv.R.string.lan_not_found)
                binding.tabHint.text = activity.getString(com.bbll.tv.R.string.lan_howto)
                binding.tabHint.visibility = View.VISIBLE
                return@launch
            }
            val target = found.first()
            server = target
            baseUrl = target.url
            binding.lanServerStatus.text = "${target.name} · 已发现 ${found.size} 个服务"
            loadLibrary(target)
        }
    }

    private fun loadLibrary(target: LanDiscovery.Server) {
        job?.cancel()
        binding.splitStatus.text =
            activity.getString(com.bbll.tv.R.string.lan_connecting, target.url)
        job = activity.lifecycleScope.launch {
            val loaded = runCatching {
                withContext(Dispatchers.IO) { LanLibraryClient.load(target.url) }
            }.getOrNull()
            if (!visible) return@launch
            if (loaded == null) {
                binding.splitStatus.text = "连接失败"
                binding.tabHint.text = activity.getString(com.bbll.tv.R.string.lan_howto)
                binding.tabHint.visibility = View.VISIBLE
                return@launch
            }
            val previousPath = selectedCollection?.path
            library = loaded
            baseUrl = target.url
            binding.lanServerStatus.text =
                "${target.name} · ${loaded.collections.size} 个合集"
            renderDirectory()
            // 从播放页回来时保持之前选中的合集，不要跳回第一个
            val keep = previousPath?.let { path ->
                loaded.collections.firstOrNull { it.path == path }
            }
            val first = keep ?: loaded.collections.firstOrNull()
            if (first != null) {
                selectCollection(first, focusGrid = false)
            } else {
                binding.splitStatus.text = "这个目录里没有视频"
                binding.tabHint.text = activity.getString(com.bbll.tv.R.string.lan_empty)
                binding.tabHint.visibility = View.VISIBLE
            }
        }
    }

    private fun acquireMulticast() {
        if (multicastLock != null) return
        runCatching {
            val wifi =
                activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("dyt-lan").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    // ------------------------------------------------------------ 目录

    private fun groups(lib: LanLibrary): List<String> =
        lib.collections.map { it.group.ifBlank { DEFAULT_GROUP } }.distinct()

    private fun renderDirectory(focusFirst: Boolean = false) {
        val lib = library ?: return
        binding.lanDirList.removeAllViews()
        val groups = groups(lib)
        when {
            groups.size <= 1 -> {
                binding.lanDirHeader.text = "合集（${lib.collections.size}）"
                lib.collections.forEach { collection ->
                    addRow(collectionLabel(collection), isGroup = false) {
                        selectCollection(collection)
                    }
                }
            }
            level == 1 -> {
                binding.lanDirHeader.text = "目录（${groups.size} 组）"
                groups.forEach { group ->
                    addRow(group, isGroup = true) { enterGroup(group) }
                }
            }
            else -> {
                val group = selectedGroup ?: return
                val inGroup = lib.collections.filter {
                    it.group.ifBlank { DEFAULT_GROUP } == group
                }
                binding.lanDirHeader.text = "分组：$group"
                inGroup.forEach { collection ->
                    addRow(collectionLabel(collection), isGroup = false) {
                        selectCollection(collection)
                    }
                }
            }
        }
        if (focusFirst) {
            binding.lanDirList.post {
                (0 until binding.lanDirList.childCount)
                    .map { binding.lanDirList.getChildAt(it) }
                    .firstOrNull { it.visibility == View.VISIBLE }
                    ?.requestFocus()
            }
        }
    }

    private fun collectionLabel(collection: LanCollection): String =
        if (collection.group.isBlank()) collection.name
        else "${collection.group} / ${collection.name}"

    private fun addRow(text: String, isGroup: Boolean, onClick: () -> Unit) {
        val pad = (10 * activity.resources.displayMetrics.density).toInt()
        val row = TextView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (32 * activity.resources.displayMetrics.density).toInt(),
            )
            this.text = text
            textSize = 14f
            setTextColor(androidx.core.content.ContextCompat.getColor(
                activity, com.bbll.tv.R.color.text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, 0, pad, 0)
            setBackgroundResource(com.bbll.tv.R.drawable.bg_item)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { onClick() }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) lastDirFocus = this
            }
        }
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (isGroup) {
                        onClick()
                    } else if (adapter.itemCount > 0) {
                        binding.tabList.requestFocus()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val lib = library
                    if (!isGroup && level == 2 && lib != null && groups(lib).size > 1) {
                        level = 1
                        selectedGroup = null
                        renderDirectory(focusFirst = true)
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
        binding.lanDirList.addView(row)
    }

    private fun enterGroup(group: String) {
        selectedGroup = group
        level = 2
        renderDirectory(focusFirst = true)
    }

    private fun selectCollection(collection: LanCollection, focusGrid: Boolean = true) {
        selectedCollection = collection
        adapter.baseUrl = baseUrl
        adapter.submit(collection.videos)
        binding.splitStatus.text = "${collection.name} · ${collection.videos.size} 个视频"
        if (collection.videos.isEmpty()) {
            binding.tabHint.text = activity.getString(com.bbll.tv.R.string.lan_empty)
            binding.tabHint.visibility = View.VISIBLE
        } else {
            binding.tabHint.visibility = View.GONE
        }
        if (focusGrid) {
            binding.tabList.post {
                binding.tabList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: binding.tabList.requestFocus()
            }
        }
    }

    companion object {
        private const val DEFAULT_GROUP = "未分组"
    }
}

/** 局域网视频卡片：复用收藏页的 item_fav，封面来自服务端的 thumb。 */
class LanVideoAdapter(private val onClick: (LanVideo) -> Unit) :
    RecyclerView.Adapter<LanVideoAdapter.Holder>() {

    var baseUrl: String = ""
    private val items = mutableListOf<LanVideo>()

    fun submit(list: List<LanVideo>) {
        items.clear()
        items.addAll(list)
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemFavBinding.inflate(android.view.LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    inner class Holder(private val item: ItemFavBinding) : RecyclerView.ViewHolder(item.root) {
        fun bind(video: LanVideo) {
            item.title.text = video.name
            item.author.text = subtitle(video)
            item.duration.text = if (video.duration > 0) fmt(video.duration) else ""
            item.badge.visibility = View.GONE
            item.subtitleBadge.visibility = View.GONE
            val cover = if (video.thumb.isBlank()) "" else baseUrl + video.thumb
            if (cover.isBlank()) {
                item.cover.setImageDrawable(null)
            } else {
                item.cover.load(cover) {
                    placeholder(com.bbll.tv.R.color.surface)
                }
            }
            item.root.setOnClickListener { onClick(video) }
        }

        private fun subtitle(video: LanVideo): String {
            val parts = mutableListOf<String>()
            if (video.size > 0) parts.add(String.format("%.0f MB", video.size / 1048576.0))
            when {
                video.finished -> parts.add("已看完")
                video.started && video.duration > 0 -> parts.add("已看 ${fmt(video.position)}")
            }
            return parts.joinToString(" · ")
        }

        private fun fmt(ms: Long): String {
            val total = (ms / 1000).toInt()
            val h = total / 3600
            val m = (total % 3600) / 60
            val s = total % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
        }
    }
}

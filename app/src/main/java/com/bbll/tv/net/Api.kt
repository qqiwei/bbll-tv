package com.bbll.tv.net

import com.bbll.tv.model.FavFolder
import com.bbll.tv.model.FavPage
import com.bbll.tv.model.NavData
import com.bbll.tv.model.Page
import com.bbll.tv.model.PlayInfo
import com.bbll.tv.model.QrCode
import com.bbll.tv.model.QrPollResult
import com.bbll.tv.model.SubtitleCue
import com.bbll.tv.model.SubtitleTrack
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 只保留三条业务线：登录、收藏夹、取流（UGC + PGC）。
 * 没有任何统计、广告、推送代码。
 */
object Api {

    private val gson = Gson()

    private const val API = "https://api.bilibili.com"
    private const val PASSPORT = "https://passport.bilibili.com"

    /** fnval 4048 = DASH + HDR + 4K + 杜比音频 + 8K，网页端常用的全开值。 */
    private const val FNVAL = "4048"
    private const val FNVERSION = "0"
    private const val FOURK = "1"

    // ------------------------------------------------------------- 登录 / 身份

    suspend fun nav(): NavData = withContext(Dispatchers.IO) {
        val json = Bili.getJson("$API/x/web-interface/nav")
        val data = Bili.payload(json)?.let { gson.fromJson(it, NavData::class.java) } ?: NavData()
        if (data.wbiImg != null) Wbi.update(data.wbiImg.let {
            com.google.gson.JsonObject().apply {
                addProperty("img_url", it.imgUrl)
                addProperty("sub_url", it.subUrl)
            }
        })
        data
    }

    suspend fun qrGenerate(): QrCode = withContext(Dispatchers.IO) {
        val json = Bili.getJson("$PASSPORT/x/passport-login/web/qrcode/generate")
        gson.fromJson(Bili.payload(json), QrCode::class.java)
    }

    suspend fun qrPoll(key: String): QrPollResult = withContext(Dispatchers.IO) {
        val json = Bili.getJson("$PASSPORT/x/passport-login/web/qrcode/poll?qrcode_key=$key&source=main-fe-header")
        val result = gson.fromJson(Bili.payload(json), QrPollResult::class.java) ?: QrPollResult()
        if (result.code == QrPollResult.OK) adoptCookiesFromUrl(result.url)
        result
    }

    /**
     * 扫码成功时 Cookie 同时出现在 Set-Cookie 和返回的 url 上。
     * 两个来源都收一遍，避免某些网络环境下 Set-Cookie 被丢。
     */
    private fun adoptCookiesFromUrl(url: String) {
        if (url.isBlank()) return
        val query = url.substringAfter('?', "")
        if (query.isEmpty()) return
        for (pair in query.split('&')) {
            val name = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            if (name in setOf("SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid")) {
                Bili.cookies.put(name, java.net.URLDecoder.decode(value, "UTF-8"))
            }
        }
        Bili.cookies.put("buvid3", buvid())
    }

    /** 网页端要求有 buvid3/buvid4 才稳定，取不到就算了。 */
    private fun buvid(): String = runCatching {
        val json = Bili.getJson("$API/x/frontend/finger/spi")
        Bili.payload(json)?.get("b_3")?.asString.orEmpty()
    }.getOrDefault("")

    fun logout() {
        Bili.cookies.clear()
    }

    fun loggedIn(): Boolean = Bili.cookies.has("SESSDATA")

    // ------------------------------------------------------------- 收藏夹

    suspend fun favFolders(mid: Long): List<FavFolder> = withContext(Dispatchers.IO) {
        val json = Bili.getJson("$API/x/v3/fav/folder/created/list-all?up_mid=$mid")
        val payload = Bili.payload(json) ?: return@withContext emptyList()
        gson.fromJson(payload.getAsJsonArray("list"), Array<FavFolder>::class.java)?.toList()
            ?: emptyList()
    }

    suspend fun favItems(mediaId: Long, page: Int, pageSize: Int = 20): FavPage =
        withContext(Dispatchers.IO) {
            val url = "$API/x/v3/fav/resource/list?media_id=$mediaId&pn=$page&ps=$pageSize" +
                "&order=mtime&type=0&platform=web"
            val json = Bili.getJson(url)
            gson.fromJson(Bili.payload(json), FavPage::class.java) ?: FavPage()
        }

    /** 收藏夹条目引用：id 是 aid（视频）或 season_id（合集），顺序 = 收藏时间倒序。 */
    data class FavResourceRef(val id: Long, val type: Int, val bvid: String)

    /** 收藏夹里所有条目（含顺序），用来判断当前视频是不是第一项。 */
    suspend fun favResourceIds(mediaId: Long): List<FavResourceRef> = withContext(Dispatchers.IO) {
        val json = Bili.getJson("$API/x/v3/fav/resource/ids?media_id=$mediaId")
        val array = json.arrayOrNull("data") ?: return@withContext emptyList()
        array.mapNotNull { node ->
            val obj = node.asJsonObject
            val id = obj.get("id")?.asLong ?: return@mapNotNull null
            FavResourceRef(
                id = id,
                type = obj.get("type")?.asInt ?: 2,
                bvid = obj.get("bvid")?.asString.orEmpty()
                    .ifBlank { obj.get("bv_id")?.asString.orEmpty() },
            )
        }
    }

    /** fire-and-forget 的收藏置顶，不随播放页关闭而取消。 */
    private val favoriteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun bumpFavoriteToFrontAsync(bvid: String, folderId: Long = 0) {
        if (bvid.isBlank()) return
        favoriteScope.launch {
            runCatching { bumpFavoriteToFront(bvid, folderId) }
                .onSuccess { if (it) android.util.Log.i("BBLL-FAV", "已把 $bvid 移到收藏夹最前") }
                .onFailure { android.util.Log.w("BBLL-FAV", "收藏置顶失败: ${it.message}") }
        }
    }

    /**
     * 把某个视频在它所在的收藏夹里挪到最前面：
     * 收藏夹按收藏时间排序，先取消收藏、再重新收藏，就等于置顶。
     * 已经在第一项、或不在任何收藏夹时返回 false。
     */
    suspend fun bumpFavoriteToFront(bvid: String, onlyFolderId: Long = 0): Boolean =
        withContext(Dispatchers.IO) {
        if (bvid.isBlank()) return@withContext false
        val mid = nav().mid
        if (mid <= 0) return@withContext false
        var moved = false
        val folders = favFolders(mid).filter { onlyFolderId <= 0 || it.id == onlyFolderId }
        for (folder in folders) {
            val ids = runCatching { favResourceIds(folder.id) }.getOrNull() ?: continue
            val index = ids.indexOfFirst {
                it.type == 2 && it.bvid.equals(bvid, ignoreCase = true)
            }
            if (index <= 0) continue   // 不在这个夹，或已经是第一个
            runCatching { favMoveToFront(folder.id, ids[index].id, ids[index].type) }
                .onSuccess { moved = true }
                .onFailure { android.util.Log.w("BBLL-FAV", "移至最前失败: ${it.message}") }
        }
        moved
    }

    private suspend fun favMoveToFront(mediaId: Long, rid: Long, type: Int) {
        val csrf = Bili.cookies.value("bili_jct") ?: error("缺少 bili_jct")
        val base = mapOf(
            "rid" to rid.toString(),
            "type" to type.toString(),
            "platform" to "web",
            "csrf" to csrf,
        )
        // 先取消收藏
        Bili.postForm(
            "$API/x/v3/fav/resource/deal",
            base + mapOf("add_media_ids" to "", "del_media_ids" to mediaId.toString()),
        )
        kotlinx.coroutines.delay(300)
        // 再重新收藏（失败重试一次，避免取消后没加回来）
        var last: Exception? = null
        for (attempt in 0 until 2) {
            try {
                Bili.postForm(
                    "$API/x/v3/fav/resource/deal",
                    base + mapOf("add_media_ids" to mediaId.toString(), "del_media_ids" to ""),
                )
                return
            } catch (e: Exception) {
                last = e
                kotlinx.coroutines.delay(500)
            }
        }
        throw last ?: IllegalStateException("重新收藏失败")
    }

    // ------------------------------------------------------------- 搜索

    data class SearchPage(
        val items: List<VideoCard>,
        val page: Int,
        val total: Long,
        val hasMore: Boolean,
    )

    /**
     * 视频搜索（WBI 版 `search/type`）。
     * 返回的标题带 `<em class="keyword">` 高亮标签和 HTML 实体，这里统一清成纯文本；
     * `duration` 是 "mm:ss" / "h:mm:ss" 字符串，换算成秒（与收藏/历史卡片一致）。
     */
    suspend fun searchVideos(keyword: String, page: Int = 1, pageSize: Int = 20): SearchPage =
        withContext(Dispatchers.IO) {
            if (!Wbi.ready) nav()
            val query = Wbi.signedQuery(
                linkedMapOf(
                    "keyword" to keyword,
                    "search_type" to "video",
                    "page" to page.toString(),
                    "page_size" to pageSize.toString(),
                    "order" to "totalrank",
                    "tids" to "0",
                    "duration" to "0",
                )
            )
            val json = Bili.getJson(
                "$API/x/web-interface/wbi/search/type?$query",
                referer = "https://search.bilibili.com/",
            )
            val payload = Bili.payload(json)
                ?: return@withContext SearchPage(emptyList(), page, 0, false)
            val array = payload.arrayOrNull("result")
                ?: return@withContext SearchPage(emptyList(), page, 0, false)
            val items = mutableListOf<VideoCard>()
            array.forEach { node ->
                val obj = node.asJsonObject
                if (obj.get("type")?.asString != "video") return@forEach
                val bvid = obj.get("bvid")?.asString.orEmpty()
                if (bvid.isEmpty()) return@forEach
                val cover = obj.get("pic")?.asString.orEmpty().let {
                    when {
                        it.startsWith("//") -> "https:$it"
                        it.startsWith("http://") -> "https://" + it.removePrefix("http://")
                        else -> it
                    }
                }
                items.add(
                    VideoCard(
                        title = cleanSearchTitle(obj.get("title")?.asString.orEmpty()),
                        cover = cover,
                        author = obj.get("author")?.asString.orEmpty(),
                        duration = parseSearchDuration(obj.get("duration")?.asString.orEmpty()),
                        bvid = bvid,
                        cid = 0,
                        epId = 0,
                    )
                )
            }
            val total = payload.get("numResults")?.asLong ?: 0
            SearchPage(
                items = items,
                page = page,
                total = total,
                hasMore = items.isNotEmpty() && page.toLong() * pageSize < total,
            )
        }

    /** Gson 的 getAsJsonArray 遇到 JSON null 会抛 ClassCastException，统一转成 null。 */
    private fun JsonObject.arrayOrNull(key: String): JsonArray? {
        val node = get(key) ?: return null
        return if (node.isJsonArray) node.asJsonArray else null
    }

    /** 搜索结果标题去标签 + 反转义。 */
    private fun cleanSearchTitle(raw: String): String = raw
        .replace(Regex("<[^>]*>"), "")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .trim()

    /** "12:34" / "1:02:03" → 秒。 */
    private fun parseSearchDuration(text: String): Long {
        val parts = text.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            2 -> parts[0] * 60 + parts[1]
            1 -> parts[0]
            else -> 0
        }
    }

    data class PgcSearchPage(val items: List<VideoCard>, val hasMore: Boolean)

    /**
     * PGC 搜索：番剧（media_bangumi）+ 影视（media_ft）两个类型并行查，按 season_id 去重。
     * 搜索结果只给 season_id，点开时再解析第一话（见 [pgcEpisodesBySeason]）。
     */
    suspend fun searchPgc(keyword: String, page: Int = 1, pageSize: Int = 20): PgcSearchPage =
        withContext(Dispatchers.IO) {
            if (!Wbi.ready) nav()
            val (bangumi, film) = coroutineScope {
                val a = async { searchPgcType(keyword, "media_bangumi", page, pageSize) }
                val b = async { searchPgcType(keyword, "media_ft", page, pageSize) }
                a.await() to b.await()
            }
            val seen = HashSet<Long>()
            val items = mutableListOf<VideoCard>()
            for (item in bangumi.items + film.items) {
                if (!seen.add(item.seasonId)) continue
                items.add(item)
            }
            PgcSearchPage(items, bangumi.hasMore || film.hasMore)
        }

    private data class PgcTypeResult(val items: List<VideoCard>, val hasMore: Boolean)

    private suspend fun searchPgcType(
        keyword: String,
        type: String,
        page: Int,
        pageSize: Int,
    ): PgcTypeResult = withContext(Dispatchers.IO) {
        val query = Wbi.signedQuery(
            linkedMapOf(
                "keyword" to keyword,
                "search_type" to type,
                "page" to page.toString(),
                "page_size" to pageSize.toString(),
                "order" to "totalrank",
            )
        )
        val json = Bili.getJson(
            "$API/x/web-interface/wbi/search/type?$query",
            referer = "https://search.bilibili.com/",
        )
        val payload = Bili.payload(json) ?: return@withContext PgcTypeResult(emptyList(), false)
        val array = payload.arrayOrNull("result")
        android.util.Log.e(
            "BBLL-SEARCH",
            "pgc type=$type kw=$keyword numResults=${payload.get("numResults")} " +
                "n=${array?.size() ?: -1} keys=${payload.keySet()}",
        )
        if (array == null) return@withContext PgcTypeResult(emptyList(), false)
        val items = mutableListOf<VideoCard>()
        array.forEach { node ->
            val obj = node.asJsonObject
            val seasonId = obj.get("season_id")?.asLong ?: 0L
            if (seasonId <= 0) return@forEach
            val title = cleanSearchTitle(obj.get("title")?.asString.orEmpty())
            if (title.isEmpty()) return@forEach
            val cover = obj.get("cover")?.asString.orEmpty().let {
                when {
                    it.startsWith("//") -> "https:$it"
                    it.startsWith("http://") -> "https://" + it.removePrefix("http://")
                    else -> it
                }
            }
            // 副标题位置：类型（番剧/电影/电视剧）+ 更新进度或题材
            val seasonType = obj.get("season_type_name")?.asString.orEmpty()
            val indexShow = obj.get("index_show")?.asString.orEmpty()
            val styles = obj.get("styles")?.asString.orEmpty()
            val author = listOf(seasonType, indexShow.ifBlank { styles })
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            // 搜索接口的角标在 badges[0]（text / bg_color），不是 badge 字段
            val badgeObj = obj.arrayOrNull("badges")
                ?.firstOrNull() as? JsonObject
            val badgeText = badgeObj?.get("text")?.asString?.takeIf { it.isNotBlank() }
                ?: obj.get("badge")?.asString.orEmpty()
            val badgeColor = badgeObj?.get("bg_color")?.asString.orEmpty()
            val card = VideoCard(
                title = title,
                cover = cover,
                author = author,
                duration = 0,
                bvid = "",
                cid = 0,
                epId = 0,
                seasonId = seasonId,
            )
            if (badgeText.isNotBlank()) {
                val badgeKind = when {
                    badgeText.contains("会员") -> BadgeKind.VIP
                    badgeText.contains("付费") || badgeText.contains("收费") -> BadgeKind.PAID
                    else -> BadgeKind.OTHER
                }
                card.badge = PgcBadge(badgeText, badgeColor.ifBlank { "#FB7299" }, badgeKind)
            }
            items.add(card)
        }
        val total = payload.get("total")?.asLong
            ?: payload.get("numResults")?.asLong
            ?: 0
        PgcTypeResult(
            items = items,
            hasMore = items.isNotEmpty() && page.toLong() * pageSize < total,
        )
    }

    // ------------------------------------------------------------- 取流

    suspend fun pages(bvid: String): List<Page> = withContext(Dispatchers.IO) {
        val json = Bili.getJson("$API/x/player/pagelist?bvid=$bvid")
        val array = json.getAsJsonArray("data") ?: return@withContext emptyList()
        gson.fromJson(array, Array<Page>::class.java)?.toList() ?: emptyList()
    }

    // ------------------------------------------------------------- 字幕

    /**
     * 当前分P的字幕轨道列表（与 bilibili-mcp 的 `get_video_subtitle` 同一条路径）：
     * web 播放器接口 `/x/player/wbi/v2` 的 `data.subtitle.subtitles[]`。
     *
     * 实测注意：
     *  - 必须登录：未登录时 `need_login_subtitle=true`，AI 字幕列表为空；
     *  - 返回的 `subtitle_url` 可能是 `//aisubtitle.hdslb.com/...` 协议相对地址；
     *  - PGC 用 `ep_id`，部分服务端版本认 `epid`，两个都试一次（列表为空才算失败）。
     */
    suspend fun subtitleTracks(
        bvid: String,
        cid: Long,
        epId: Long = 0,
        aid: Long = 0,
    ): List<SubtitleTrack> = withContext(Dispatchers.IO) {
        if (cid <= 0) return@withContext emptyList()
        if (!Wbi.ready) nav()
        val base = linkedMapOf(
            "cid" to cid.toString(),
            "isGaiaAvoided" to "false",
            "web_location" to "1315873",
        )
        val variants: List<Map<String, String>> = when {
            epId > 0 -> {
                // PGC 的 web 播放器同时带 aid，兼容不同服务端版本
                if (aid > 0) base["aid"] = aid.toString()
                listOf(
                    base + mapOf("ep_id" to epId.toString()),
                    base + mapOf("epid" to epId.toString()),
                )
            }
            bvid.isNotBlank() -> listOf(base + mapOf("bvid" to bvid))
            aid > 0 -> listOf(base + mapOf("aid" to aid.toString()))
            else -> listOf(base)
        }
        val referer = if (epId > 0) {
            "https://www.bilibili.com/bangumi/play/ep$epId"
        } else {
            "https://www.bilibili.com/video/$bvid"
        }
        for (params in variants) {
            val tracks = runCatching {
                val query = Wbi.signedQuery(params)
                parseSubtitleTracks(
                    Bili.getJson("$API/x/player/wbi/v2?$query", referer = referer)
                )
            }.getOrElse {
                android.util.Log.w("BBLL-SUB", "字幕列表获取失败: ${it.message}")
                emptyList()
            }
            if (tracks.isNotEmpty()) return@withContext tracks
        }
        emptyList()
    }

    private fun parseSubtitleTracks(json: JsonObject): List<SubtitleTrack> {
        val subtitle = Bili.payload(json)?.get("subtitle") ?: return emptyList()
        if (!subtitle.isJsonObject) return emptyList()
        val array = subtitle.asJsonObject.get("subtitles") ?: return emptyList()
        if (!array.isJsonArray) return emptyList()
        return array.asJsonArray.mapNotNull { node ->
            val obj = node.asJsonObject
            fun text(key: String): String =
                obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val url = normalizeUrl(text("subtitle_url"))
            if (url.isBlank()) return@mapNotNull null
            SubtitleTrack(
                lan = text("lan"),
                lanDoc = text("lan_doc"),
                subtitleUrl = url,
                aiType = obj.get("ai_type")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0,
            )
        }
    }

    /** 字幕 JSON 的 `body[]`：from/to 是秒（浮点），换算成毫秒并按时间排序。 */
    suspend fun subtitleCues(url: String): List<SubtitleCue> = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext emptyList()
        val json = Bili.getJson(normalizeUrl(url), referer = Bili.REFERER_HOME)
        val body = json.get("body") ?: return@withContext emptyList()
        if (!body.isJsonArray) return@withContext emptyList()
        body.asJsonArray.mapNotNull { node ->
            val obj = node.asJsonObject
            val text = obj.get("content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val from = obj.get("from")?.takeIf { it.isJsonPrimitive }?.asDouble ?: return@mapNotNull null
            val to = obj.get("to")?.takeIf { it.isJsonPrimitive }?.asDouble ?: return@mapNotNull null
            if (text.isBlank() || to <= from) return@mapNotNull null
            SubtitleCue(
                fromMs = (from * 1000).toLong(),
                toMs = (to * 1000).toLong(),
                text = text.trim(),
            )
        }.sortedBy { it.fromMs }
    }

    /**
     * 选哪条轨道：优先上次用的语言，其次 AI 中文（与 bilibili-mcp 一致），
     * 再退到任意中文，最后第一条。
     */
    fun pickSubtitleTrack(tracks: List<SubtitleTrack>, preferredLan: String = ""): SubtitleTrack? {
        if (tracks.isEmpty()) return null
        if (preferredLan.isNotBlank()) {
            tracks.firstOrNull { it.lan == preferredLan }?.let { return it }
        }
        tracks.firstOrNull { it.lan == "ai-zh" }?.let { return it }
        tracks.firstOrNull { it.lan.startsWith("zh", ignoreCase = true) }?.let { return it }
        return tracks.first()
    }

    private fun normalizeUrl(raw: String): String = when {
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("http://") -> "https://" + raw.removePrefix("http://")
        else -> raw
    }

    /** UGC：普通 UP 主投稿。必须 WBI 签名。 */
    suspend fun playUrlUgc(bvid: String, cid: Long, qn: Int): PlayInfo = withContext(Dispatchers.IO) {
        if (!Wbi.ready) nav()
        val query = Wbi.signedQuery(
            linkedMapOf(
                "bvid" to bvid,
                "cid" to cid.toString(),
                "qn" to qn.toString(),
                "fnval" to FNVAL,
                "fnver" to FNVERSION,
                "fourk" to FOURK,
                "platform" to "pc",
            )
        )
        val json = Bili.getJson("$API/x/player/wbi/playurl?$query", referer = "https://www.bilibili.com/video/$bvid")
        gson.fromJson(Bili.payload(json), PlayInfo::class.java)
    }

    /**
     * PGC：番剧/影视。走"降级分支"——
     * 不传 from_client、drm_tech_type=2，让服务端返回不加密的 DASH。
     * 与 BBLL r5 的补丁完全等价（那两行 smali 常量）。
     */
    suspend fun playUrlPgc(epId: Long, cid: Long, qn: Int): PlayInfo = withContext(Dispatchers.IO) {
        // 同一集在不同内容/账号下，服务端可能只给 durl 或需要不同参数才降级为明文，
        // 依次尝试三种参数组合，返回第一个真正带播放地址的结果
        val variants = listOf(
            null to 2,          // BBLL r5 的做法：不传 from_client + drm_tech_type=2
            "BROWSER" to 2,     // BBLL-fix 的做法：浏览器路径 + 明文降级
            "BROWSER" to 0,     // 兜底：老版本行为
        )
        var lastError: Exception? = null
        var lastInfo: PlayInfo? = null
        for ((fromClient, drmTechType) in variants) {
            val fromParam = if (fromClient == null) "" else "&from_client=$fromClient"
            val url = "$API/pgc/player/web/playurl?ep_id=$epId&cid=$cid&qn=$qn" +
                "&fnval=$FNVAL&fnver=$FNVERSION&fourk=$FOURK" +
                "&drm_tech_type=$drmTechType$fromParam"
            try {
                val json = Bili.getJson(url, referer = "https://www.bilibili.com/bangumi/play/ep$epId")
                val info = gson.fromJson(Bili.payload(json), PlayInfo::class.java)
                lastInfo = info
                if (info.dash != null || info.durl.isNotEmpty()) {
                    android.util.Log.e(
                        "BBLL-ERR",
                        "pgc ok from_client=$fromClient drm=$drmTechType " +
                            "dash=${info.dash != null} durl=${info.durl.size} qn=${info.quality} " +
                                "preview=${info.isPreview} timelength=${info.timelength}",
                    )
                    return@withContext info
                }
                android.util.Log.e(
                    "BBLL-ERR",
                    "pgc 无地址 from_client=$fromClient drm=$drmTechType qn=${info.quality} " +
                        "format=${info.format} is_drm=${info.isDrm}",
                )
            } catch (e: Exception) {
                lastError = e
                android.util.Log.e("BBLL-ERR", "pgc 失败 from_client=$fromClient drm=$drmTechType: ${e.message}")
            }
        }
        lastInfo ?: throw (lastError ?: IllegalStateException("pgc 取流失败"))
    }

    /**
     * 合集（ugc_season）里的视频列表。返回 null 表示该视频不属于任何合集。
     * 注意：只返回"视频"层级；每个视频内部还可能有多 P（用 pages() 取）。
     */
    suspend fun seasonEpisodes(bvid: String): List<SeasonEpisode>? = withContext(Dispatchers.IO) {
        if (!Wbi.ready) nav()
        val query = Wbi.signedQuery(mapOf("bvid" to bvid))
        val json = Bili.getJson(
            "$API/x/web-interface/wbi/view?$query",
            referer = "https://www.bilibili.com/video/$bvid",
        )
        val payload = Bili.payload(json) ?: return@withContext null
        val season = payload.getAsJsonObject("ugc_season") ?: return@withContext null
        val episodes = mutableListOf<SeasonEpisode>()
        season.getAsJsonArray("sections")?.forEach { section ->
            section.asJsonObject.getAsJsonArray("episodes")?.forEach { ep ->
                val obj = ep.asJsonObject
                val episodeBvid = obj.get("bvid")?.asString ?: return@forEach
                episodes.add(
                    SeasonEpisode(
                        label = obj.get("title")?.asString ?: episodeBvid,
                        bvid = episodeBvid,
                    )
                )
            }
        }
        episodes.ifEmpty { null }
    }

    data class SeasonEpisode(val label: String, val bvid: String)

    /** 取 aid（历史上报需要）。失败返回 0。 */
    suspend fun aidOf(bvid: String): Long = withContext(Dispatchers.IO) {
        runCatching {
            if (!Wbi.ready) nav()
            val query = Wbi.signedQuery(mapOf("bvid" to bvid))
            val json = Bili.getJson(
                "$API/x/web-interface/wbi/view?$query",
                referer = "https://www.bilibili.com/video/$bvid",
            )
            Bili.payload(json)?.get("aid")?.asLong ?: 0
        }.getOrDefault(0)
    }

    /**
     * PGC（番剧/影视/课程）的观看进度上报。
     * 服务端对参数组合挑剔：先试 epid，再试 aid，两条都失败就放弃（只记日志）。
     */
    suspend fun reportHistoryPgc(epId: Long, aid: Long, cid: Long, progressSec: Long) {
        if (epId <= 0 || cid <= 0) return
        val csrf = Bili.cookies.value("bili_jct") ?: return
        withContext(Dispatchers.IO) {
            // 实测：aid + cid + progress + csrf 才返回 0；epid 会被服务端拒绝（-400）
            val variants = mutableListOf<Map<String, String>>()
            if (aid > 0) variants.add(mapOf("aid" to aid.toString()))
            variants.add(mapOf("epid" to epId.toString()))
            for (variant in variants) {
                val form = variant.toMutableMap()
                form["cid"] = cid.toString()
                form["progress"] = progressSec.toString()
                form["csrf"] = csrf
                val result = runCatching {
                    Bili.postForm(
                        "$API/x/v2/history/report",
                        form,
                        referer = "https://www.bilibili.com/bangumi/play/ep$epId",
                    )
                }
                val code = result.getOrNull()?.get("code")?.asInt ?: -1
                android.util.Log.e(
                    "BBLL-ERR",
                    "pgc report keys=${variant.keys} ep=$epId aid=$aid cid=$cid p=$progressSec code=$code",
                )
                if (code == 0) return@withContext
            }
        }
    }

    /** 删除一条观看历史（kid 格式：archive_{aid} / pgc_{ssid} / ...）。 */
    suspend fun deleteHistory(historyKey: String) {
        if (historyKey.isBlank()) throw IllegalArgumentException("缺少历史记录标识")
        val csrf = Bili.cookies.value("bili_jct") ?: error("缺少 bili_jct")
        withContext(Dispatchers.IO) {
            Bili.postForm(
                "$API/x/v2/history/delete",
                mapOf("kid" to historyKey, "csrf" to csrf),
            )
        }
    }

    /**
     * 从指定收藏夹取消收藏。找不到条目时返回 false。
     */
    suspend fun removeFavorite(bvid: String, folderId: Long): Boolean = withContext(Dispatchers.IO) {
        if (bvid.isBlank() || folderId <= 0) return@withContext false
        val target = favResourceIds(folderId)
            .firstOrNull { it.type == 2 && it.bvid.equals(bvid, ignoreCase = true) }
            ?: return@withContext false
        val csrf = Bili.cookies.value("bili_jct") ?: error("缺少 bili_jct")
        Bili.postForm(
            "$API/x/v3/fav/resource/deal",
            mapOf(
                "rid" to target.id.toString(),
                "type" to target.type.toString(),
                "add_media_ids" to "",
                "del_media_ids" to folderId.toString(),
                "platform" to "web",
                "csrf" to csrf,
            ),
        )
        true
    }

    /**
     * 把 UGC 视频收藏到指定收藏夹（默认收藏夹也走这里）。
     * `aid` 已知时直接复用（历史接口的 oid），否则现查一次。
     * 服务端提示“已经收藏”视为成功，方便在收藏模式里连续按 OK。
     */
    suspend fun addFavorite(bvid: String, folderId: Long, aid: Long = 0): Boolean =
        withContext(Dispatchers.IO) {
            if (bvid.isBlank() || folderId <= 0) return@withContext false
            val csrf = Bili.cookies.value("bili_jct") ?: error("缺少 bili_jct")
            val videoAid = aid.takeIf { it > 0 } ?: aidOf(bvid)
            if (videoAid <= 0) error("取不到视频 aid")
            try {
                Bili.postForm(
                    "$API/x/v3/fav/resource/deal",
                    mapOf(
                        "rid" to videoAid.toString(),
                        "type" to "2",
                        "add_media_ids" to folderId.toString(),
                        "del_media_ids" to "",
                        "platform" to "web",
                        "csrf" to csrf,
                    ),
                    referer = "https://www.bilibili.com/video/$bvid",
                )
                true
            } catch (e: Exception) {
                val message = e.message.orEmpty()
                if (message.contains("已收藏") || message.contains("已经收藏")) {
                    true
                } else {
                    throw e
                }
            }
        }

    /** 上报观看进度到 B 站历史（失败静默）。 */
    suspend fun reportHistory(aid: Long, cid: Long, progressSec: Long) {
        if (aid <= 0 || cid <= 0) return
        val csrf = Bili.cookies.value("bili_jct") ?: return
        withContext(Dispatchers.IO) {
            runCatching {
                val json = Bili.postForm(
                    "$API/x/v2/history/report",
                    mapOf(
                        "aid" to aid.toString(),
                        "cid" to cid.toString(),
                        "progress" to progressSec.toString(),
                        "csrf" to csrf,
                    ),
                    referer = "https://www.bilibili.com/",
                )
                android.util.Log.e(
                    "BBLL-ERR",
                    "ugc report aid=$aid cid=$cid p=$progressSec code=" + (json.get("code")?.asInt ?: -1),
                )
            }
        }
    }

    // ------------------------------------------------------------- 历史观看

    /** 列表卡片（收藏与历史共用）。epId>0 表示 PGC 内容。 */
    data class VideoCard(
        val title: String,
        val cover: String,
        val author: String,
        val duration: Long,
        val bvid: String,
        val cid: Long,
        val epId: Long,
        val progressMs: Long = 0,
        /** PGC 搜索结果的季 id：点开时用它解析第一话 ep_id。 */
        val seasonId: Long = 0,
        /** 历史记录的删除标识：business_kid（如 archive_123）。 */
        val historyKey: String = "",
        /** UGC 的 aid（历史接口的 oid）；收藏时可省一次查询。 */
        val aid: Long = 0,
    ) {
        /** 角标：会员 / 付费，命中后才显示。 */
        var badge: PgcBadge? = null
        /** 角标：AI 字幕 / 人工字幕，命中后才显示。 */
        var subtitleBadge: SubtitleBadge? = null
    }

    /** 角标类型：用户设置里按类型控制是否显示。 */
    enum class BadgeKind { SUBTITLE_AI, SUBTITLE_HUMAN, VIP, PAID, OTHER }

    data class PgcBadge(
        val text: String,
        val color: String,
        val kind: BadgeKind = BadgeKind.OTHER,
    ) {
        companion object {
            val VIP = PgcBadge("会员", "#FB7299", BadgeKind.VIP)
        }
    }

    /** 卡片右上角的字幕角标：区分 AI 字幕与人工字幕。 */
    data class SubtitleBadge(
        val text: String,
        val color: String,
        val kind: BadgeKind,
    ) {
        companion object {
            val AI = SubtitleBadge("AI字幕", "#00A1D6", BadgeKind.SUBTITLE_AI)
            val HUMAN = SubtitleBadge("字幕", "#5B7C99", BadgeKind.SUBTITLE_HUMAN)
        }
    }

    private val subtitleBadgeCache =
        java.util.concurrent.ConcurrentHashMap<String, SubtitleBadge>()
    private val subtitleBadgeMiss =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * 卡片列表用的轻量字幕判断：`/x/web-interface/view` 的 `data.subtitle.list`
     * 只返回轨道元数据（lan/type/ai_status），不必再取 cid、也不必下载字幕 JSON。
     *
     * 与 `subtitleTracks` 返回的轨道列表一致（实测同一视频两边相同）。
     * 没有字幕 / 未登录才缓存为“无”；请求失败不缓存，下次滚动或翻页会重试。
     */
    suspend fun subtitleBadge(bvid: String): SubtitleBadge? {
        if (bvid.isBlank()) return null
        subtitleBadgeCache[bvid]?.let { return it }
        if (bvid in subtitleBadgeMiss) return null
        return withContext(Dispatchers.IO) {
            val result = runCatching {
                val json = Bili.getJson(
                    "$API/x/web-interface/view?bvid=$bvid",
                    referer = "https://www.bilibili.com/video/$bvid",
                )
                val list = Bili.payload(json)
                    ?.getAsJsonObject("subtitle")
                    ?.getAsJsonArray("list")
                    ?: return@runCatching null
                var ai = false
                var human = false
                list.forEach { node ->
                    val obj = node.asJsonObject
                    fun intOf(key: String, fallback: Int): Int =
                        obj.get(key)?.takeIf { it.isJsonPrimitive }?.asInt ?: fallback
                    val lan = obj.get("lan")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    val type = intOf("type", 0)
                    val aiType = intOf("ai_type", 0)
                    val isAi = type == 1 || lan.startsWith("ai-") || aiType > 0
                    if (isAi) {
                        // ai_status: 2 = 已生成；处理中的轨道先不显示角标
                        if (intOf("ai_status", 2) >= 2) ai = true
                    } else if (lan.isNotBlank()) {
                        human = true
                    }
                }
                when {
                    ai -> SubtitleBadge.AI
                    human -> SubtitleBadge.HUMAN
                    else -> null
                }
            }
            val badge = result.getOrNull()
            if (result.isSuccess) {
                if (badge != null) subtitleBadgeCache[bvid] = badge else subtitleBadgeMiss.add(bvid)
            } else {
                android.util.Log.w("BBLL-SUB", "字幕角标查询失败 $bvid: ${result.exceptionOrNull()?.message}")
            }
            badge
        }
    }

    private val badgeCache = java.util.concurrent.ConcurrentHashMap<Long, PgcBadge>()
    private val badgeMiss = java.util.Collections.synchronizedSet(mutableSetOf<Long>())

    /** 查询 PGC 内容标识（会员 / 单片付费）；按 ep 缓存，未知返回 null。 */
    suspend fun pgcBadge(epId: Long): PgcBadge? {
        if (epId <= 0) return null
        badgeCache[epId]?.let { return it }
        if (epId in badgeMiss) return null
        return withContext(Dispatchers.IO) {
            val badge = runCatching {
                val json = Bili.getJson(
                    "$API/pgc/view/web/season?ep_id=$epId",
                    referer = "https://www.bilibili.com/bangumi/play/ep$epId",
                )
                val payload = Bili.payload(json) ?: return@runCatching null
                val payment = payload.getAsJsonObject("payment")
                val price = payment?.get("price")?.asString?.toDoubleOrNull() ?: 0.0
                val tip = payment?.get("tip")?.asString.orEmpty()
                val episodeBadge = payload.getAsJsonArray("episodes")
                    ?.firstOrNull()?.asJsonObject?.get("badge")?.asString.orEmpty()
                when {
                    price > 0 -> PgcBadge("付费", "#FF9F1C", BadgeKind.PAID)
                    episodeBadge.contains("会员") || tip.contains("大会员") -> PgcBadge.VIP
                    episodeBadge.isNotBlank() -> PgcBadge(episodeBadge, "#FB7299")
                    else -> null
                }
            }.getOrNull()
            if (badge != null) badgeCache[epId] = badge else badgeMiss.add(epId)
            badge
        }
    }

    /** 续播点：上次看的视频/分P 与进度。 */
    data class ResumePoint(
        val bvid: String,
        val cid: Long,
        val progressMs: Long,
        val title: String,
    )

    data class HistoryPage(val items: List<VideoCard>, val max: Long, val viewAt: Long)

    /**
     * 找**本视频**最近一次观看记录（含它自己的分P），用于"从上次的分P和进度继续"。
     *
     * 注意：不跨合集搜索。收藏夹里收藏的可能是"某个合集里的某个合集"（如 MIT 18.01），
     * 若顺着外层合集找历史，会跳到别的子合集，破坏"从收藏进入就是它自己"的语义。
     */
    suspend fun resumePoint(bvid: String): ResumePoint? = withContext(Dispatchers.IO) {
        val candidates = setOf(bvid)
        var max = 0L
        var viewAt = 0L
        repeat(4) {
            val page = history(max, viewAt)
            val hit = page.items.firstOrNull { it.bvid.isNotEmpty() && it.bvid in candidates }
            if (hit != null) {
                return@withContext ResumePoint(hit.bvid, hit.cid, hit.progressMs, hit.title)
            }
            if (page.items.isEmpty()) return@withContext null
            max = page.max
            viewAt = page.viewAt
        }
        null
    }

    /** 历史记录（游标分页：传上次返回的 max/viewAt）。 */
    suspend fun history(max: Long = 0, viewAt: Long = 0): HistoryPage = withContext(Dispatchers.IO) {
        val url = "$API/x/web-interface/history/cursor?max=$max&view_at=$viewAt&business=&ps=30"
        val json = Bili.getJson(url, referer = "https://www.bilibili.com/")
        val payload = Bili.payload(json) ?: return@withContext HistoryPage(emptyList(), 0, 0)
        val array = payload.getAsJsonArray("list")
        val items = mutableListOf<VideoCard>()
        array?.forEach { node ->
            val obj = node.asJsonObject
            val history = obj.getAsJsonObject("history") ?: return@forEach
            val business = history.get("business")?.asString.orEmpty()
            val historyKid = obj.get("kid")?.asLong ?: 0
            val historyKey =
                if (business.isNotBlank() && historyKid > 0) "${business}_$historyKid" else ""
            val oid = history.get("oid")?.asLong ?: 0
            val epid = history.get("epid")?.asLong ?: 0
            val bvid = history.get("bvid")?.asString.orEmpty()
            val cid = history.get("cid")?.asLong ?: 0
            val title = obj.get("title")?.asString.orEmpty()
            val cover = obj.get("cover")?.asString.orEmpty()
            val author = obj.get("author_name")?.asString
                ?: obj.get("show_title")?.asString.orEmpty()
            val duration = obj.get("duration")?.asLong ?: 0
            val progressMs = (obj.get("progress")?.asLong ?: 0) * 1000
            when {
                // 注意：pgc/cheese 的剧集 id 在 epid 字段；oid 是内部 id（用它请求会 -400）
                business in setOf("pgc", "cheese", "pugv") && (epid > 0 || oid > 0) ->
                    items.add(
                        VideoCard(
                            title, cover, author, duration, "", 0,
                            if (epid > 0) epid else oid, progressMs,
                            historyKey = historyKey,
                        )
                    )
                bvid.isNotEmpty() ->
                    items.add(
                        VideoCard(
                            title, cover, author, duration, bvid, cid, 0, progressMs,
                            historyKey = historyKey,
                            // history.oid 就是 UGC 的 aid，收藏时可直接复用
                            aid = oid,
                        )
                    )
            }
        }
        val cursor = payload.getAsJsonObject("cursor")
        HistoryPage(
            items = items,
            max = cursor?.get("max")?.asLong ?: 0,
            viewAt = cursor?.get("view_at")?.asLong ?: 0,
        )
    }

    /**
     * PGC 某一话所在整季的剧集列表（自动连播找「下一话」用）。
     * 顺序即播放顺序；找不到时返回空列表。
     */
    suspend fun pgcEpisodes(epId: Long): List<PgcEpisode> = withContext(Dispatchers.IO) {
        if (epId <= 0) return@withContext emptyList()
        val json = Bili.getJson(
            "$API/pgc/view/web/season?ep_id=$epId",
            referer = "https://www.bilibili.com/bangumi/play/ep$epId",
        )
        parsePgcEpisodes(json)
    }

    /** 按 season_id 取整季（搜索结果只给 season_id，点开时用它解析第一话）。 */
    suspend fun pgcEpisodesBySeason(seasonId: Long): List<PgcEpisode> = withContext(Dispatchers.IO) {
        if (seasonId <= 0) return@withContext emptyList()
        val json = Bili.getJson(
            "$API/pgc/view/web/season?season_id=$seasonId",
            referer = "https://www.bilibili.com/bangumi/play/ss$seasonId",
        )
        parsePgcEpisodes(json)
    }

    private fun parsePgcEpisodes(json: JsonObject): List<PgcEpisode> {
        val payload = Bili.payload(json) ?: return emptyList()
        val seasonTitle = payload.get("season_title")?.asString
            ?: payload.get("title")?.asString.orEmpty()
        val array = payload.arrayOrNull("episodes") ?: return emptyList()
        return array.mapNotNull { node ->
            val obj = node.asJsonObject
            val id = obj.get("id")?.asLong ?: return@mapNotNull null
            PgcEpisode(
                epId = id,
                cid = obj.get("cid")?.asLong ?: 0,
                aid = obj.get("aid")?.asLong ?: 0,
                title = "$seasonTitle ${obj.get("title")?.asString.orEmpty()}".trim(),
                longTitle = obj.get("long_title")?.asString.orEmpty(),
            )
        }
    }

    data class PgcEpisode(
        val epId: Long,
        val cid: Long,
        val title: String,
        val longTitle: String,
        val aid: Long = 0,
    )

    // ------------------------------------------------------------- PGC 追番/追剧

    /**
     * 追番/追剧（B 站 PGC 的“收藏”）。UGC 收藏夹不适用于番剧/影视。
     * 重复追同一季 B 站返回 code 0，放心连续操作。
     */
    suspend fun followPgc(seasonId: Long): Boolean = withContext(Dispatchers.IO) {
        if (seasonId <= 0) return@withContext false
        val csrf = Bili.cookies.value("bili_jct") ?: error("缺少 bili_jct")
        try {
            Bili.postForm(
                "$API/pgc/web/follow/add",
                mapOf(
                    "season_id" to seasonId.toString(),
                    "csrf" to csrf,
                    // 部分网关同时校验 csrf_token
                    "csrf_token" to csrf,
                ),
                referer = "https://www.bilibili.com/bangumi/play/ss$seasonId",
            )
            true
        } catch (e: Exception) {
            val message = e.message.orEmpty()
            if (message.contains("已追") || message.contains("已经追")) true else throw e
        }
    }

    data class FollowedPgcPage(val items: List<VideoCard>, val hasMore: Boolean)

    /**
     * 用户追番 + 追剧列表：B 站拆成 type=1（番剧/国创）和 type=2（影视/纪录片），
     * 这里并行取同一页再合并，主页「番剧·影视」共用一套网格。
     */
    suspend fun followedPgc(
        mid: Long,
        page: Int,
        pageSize: Int = 15,
    ): FollowedPgcPage = withContext(Dispatchers.IO) {
        if (mid <= 0) return@withContext FollowedPgcPage(emptyList(), false)
        val (animeResult, cinemaResult) = coroutineScope {
            val a = async {
                runCatching { fetchFollowType(mid, 1, page, pageSize) }
                    .onFailure { android.util.Log.w("BBLL-PGC", "追番列表失败: ${it.message}") }
            }
            val b = async {
                runCatching { fetchFollowType(mid, 2, page, pageSize) }
                    .onFailure { android.util.Log.w("BBLL-PGC", "追剧列表失败: ${it.message}") }
            }
            a.await() to b.await()
        }
        if (animeResult.isFailure && cinemaResult.isFailure) {
            throw animeResult.exceptionOrNull() ?: IllegalStateException("追番/追剧列表加载失败")
        }
        val anime = animeResult.getOrDefault(FollowTypePage(emptyList(), false))
        val cinema = cinemaResult.getOrDefault(FollowTypePage(emptyList(), false))
        FollowedPgcPage(
            items = (anime.items + cinema.items).distinctBy { it.seasonId },
            hasMore = anime.hasMore || cinema.hasMore,
        )
    }

    private data class FollowTypePage(val items: List<VideoCard>, val hasMore: Boolean)

    private suspend fun fetchFollowType(
        mid: Long,
        type: Int,
        page: Int,
        pageSize: Int,
    ): FollowTypePage = withContext(Dispatchers.IO) {
        val json = Bili.getJson(
            "$API/x/space/bangumi/follow/list?vmid=$mid&pn=$page&ps=$pageSize" +
                "&type=$type&follow_status=0",
            referer = "https://space.bilibili.com/$mid/bangumi",
        )
        val payload = Bili.payload(json) ?: return@withContext FollowTypePage(emptyList(), false)
        val total = payload.get("total")?.asLong ?: 0
        val array = payload.getAsJsonArray("list")
            ?: return@withContext FollowTypePage(emptyList(), false)
        val items = array.mapNotNull { node ->
            val obj = node.asJsonObject
            val seasonId = obj.get("season_id")?.asLong ?: return@mapNotNull null
            val title = obj.get("title")?.asString.orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val typeName = obj.get("season_type_name")?.asString.orEmpty()
            val update = obj.getAsJsonObject("new_ep")
                ?.get("index_show")?.asString.orEmpty()
                .orEmpty()
                .ifBlank { if (obj.get("is_finish")?.asInt == 1) "已完结" else "" }
            val card = VideoCard(
                title = title,
                cover = obj.get("cover")?.asString.orEmpty(),
                author = listOf(typeName, update).filter { it.isNotBlank() }
                    .joinToString(" · "),
                duration = 0,
                bvid = "",
                cid = 0,
                epId = 0,
                seasonId = seasonId,
            )
            val badgeText = obj.get("badge")?.asString.orEmpty()
            if (badgeText.isNotBlank()) {
                val kind = when {
                    badgeText.contains("会员") -> BadgeKind.VIP
                    badgeText.contains("付费") || badgeText.contains("收费") -> BadgeKind.PAID
                    else -> BadgeKind.OTHER
                }
                card.badge = PgcBadge(badgeText, "#FB7299", kind)
            }
            card
        }
        FollowTypePage(
            items = items,
            hasMore = items.isNotEmpty() && page.toLong() * pageSize < total,
        )
    }

    /** 从 ep_id 解析出 cid / 标题，PGC 取流前要用。 */
    suspend fun resolveEpisode(epId: Long): EpisodeInfo? = withContext(Dispatchers.IO) {
        val json = Bili.getJson(
            "$API/pgc/view/web/season?ep_id=$epId",
            referer = "https://www.bilibili.com/bangumi/play/ep$epId",
        )
        val payload = Bili.payload(json) ?: return@withContext null
        val seasonTitle = payload.get("season_title")?.asString
            ?: payload.get("title")?.asString.orEmpty()
        val episodes = payload.getAsJsonArray("episodes") ?: return@withContext null
        val episode = episodes.firstOrNull { it.asJsonObject.get("id")?.asLong == epId }?.asJsonObject
            ?: episodes.firstOrNull()?.asJsonObject
            ?: return@withContext null
        EpisodeInfo(
            epId = episode.get("id")?.asLong ?: epId,
            cid = episode.get("cid")?.asLong ?: 0,
            title = "$seasonTitle ${episode.get("title")?.asString.orEmpty()}".trim(),
            longTitle = episode.get("long_title")?.asString.orEmpty(),
            aid = episode.get("aid")?.asLong ?: 0,
            seasonId = payload.get("season_id")?.asLong ?: 0,
        )
    }

    data class EpisodeInfo(
        val epId: Long,
        val cid: Long,
        val title: String,
        val longTitle: String,
        val aid: Long = 0,
        val seasonId: Long = 0,
    )
}

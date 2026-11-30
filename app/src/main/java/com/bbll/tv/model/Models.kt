package com.bbll.tv.model

import com.google.gson.annotations.SerializedName

data class NavData(
    @SerializedName("isLogin") val isLogin: Boolean = false,
    @SerializedName("mid") val mid: Long = 0,
    @SerializedName("uname") val uname: String = "",
    @SerializedName("face") val face: String = "",
    @SerializedName("wbi_img") val wbiImg: WbiImg? = null,
    @SerializedName("vipStatus") val vipStatus: Int = 0,
    @SerializedName("vipType") val vipType: Int = 0,
    @SerializedName("vipDueDate") val vipDueDate: Long = 0,
    @SerializedName("vip") val vip: VipInfo? = null,
)

data class VipInfo(
    @SerializedName("type") val type: Int = 0,
    @SerializedName("status") val status: Int = 0,
    @SerializedName("due_date") val dueDate: Long = 0,
    @SerializedName("label") val label: VipLabel? = null,
)

data class VipLabel(
    @SerializedName("text") val text: String = "",
)

data class WbiImg(
    @SerializedName("img_url") val imgUrl: String = "",
    @SerializedName("sub_url") val subUrl: String = "",
)

data class QrCode(
    @SerializedName("url") val url: String = "",
    @SerializedName("qrcode_key") val qrcodeKey: String = "",
)

data class QrPollResult(
    @SerializedName("url") val url: String = "",
    @SerializedName("code") val code: Int = 0,
    @SerializedName("message") val message: String = "",
) {
    companion object {
        const val OK = 0
        const val EXPIRED = 86038
        const val SCANNED = 86090
        const val WAITING = 86101
    }
}

data class FavFolder(
    @SerializedName("id") val id: Long = 0,
    @SerializedName("fid") val fid: Long = 0,
    @SerializedName("title") val title: String = "",
    @SerializedName("media_count") val mediaCount: Int = 0,
    /** B 站收藏夹属性位：最低位 1 表示默认收藏夹。 */
    @SerializedName("attr") val attr: Int = 0,
) {
    val isDefault: Boolean get() = attr and 1 != 0
}

data class FavFolderList(
    @SerializedName("list") val list: List<FavFolder> = emptyList(),
)

data class FavItem(
    @SerializedName("id") val id: Long = 0,
    @SerializedName("type") val type: Int = 0,
    @SerializedName("title") val title: String = "",
    @SerializedName("cover") val cover: String = "",
    @SerializedName("bvid") val bvid: String = "",
    @SerializedName("duration") val duration: Int = 0,
    @SerializedName("attr") val attr: Int = 0,
    @SerializedName(value = "pubtime", alternate = ["ctime"]) val pubtime: Long = 0,
    @SerializedName("upper") val upper: Upper? = null,
) {
    val playable: Boolean get() = bvid.isNotEmpty() && attr == 0
}

data class Upper(
    @SerializedName("mid") val mid: Long = 0,
    @SerializedName("name") val name: String = "",
)

data class FavPage(
    @SerializedName("medias") val medias: List<FavItem> = emptyList(),
    @SerializedName("has_more") val hasMore: Boolean = false,
)

data class Page(
    @SerializedName("cid") val cid: Long = 0,
    @SerializedName("page") val page: Int = 1,
    @SerializedName("part") val part: String = "",
    @SerializedName("duration") val duration: Int = 0,
)

// ------------------------------------------------------------------ 播放地址

data class Dash(
    @SerializedName("duration") val duration: Int = 0,
    @SerializedName("video") val video: List<DashTrack> = emptyList(),
    @SerializedName("audio") val audio: List<DashTrack> = emptyList(),
)

data class DashTrack(
    @SerializedName("id") val id: Int = 0,
    @SerializedName(value = "baseUrl", alternate = ["base_url"]) val baseUrl: String = "",
    @SerializedName(value = "backupUrl", alternate = ["backup_url"]) val backupUrl: List<String> = emptyList(),
    @SerializedName("bandwidth") val bandwidth: Int = 0,
    @SerializedName(value = "mimeType", alternate = ["mime_type"]) val mimeType: String = "",
    @SerializedName("codecs") val codecs: String = "",
    @SerializedName("width") val width: Int = 0,
    @SerializedName("height") val height: Int = 0,
    @SerializedName(value = "frameRate", alternate = ["frame_rate"]) val frameRate: String = "",
    @SerializedName("codecid") val codecid: Int = 0,
    @SerializedName(value = "segmentBase", alternate = ["segment_base"]) val segmentBase: SegmentBase? = null,
)

data class SegmentBase(
    @SerializedName(value = "Initialization", alternate = ["initialization"]) val initialization: String = "",
    @SerializedName(value = "indexRange", alternate = ["index_range"]) val indexRange: String = "",
)

data class Durl(
    @SerializedName("order") val order: Int = 0,
    @SerializedName("url") val url: String = "",
    @SerializedName("backup_url") val backupUrl: List<String> = emptyList(),
    @SerializedName("length") val length: Long = 0,
)

data class PlayInfo(
    @SerializedName("aid") val aid: Long = 0,
    @SerializedName("quality") val quality: Int = 0,
    @SerializedName("format") val format: String = "",
    @SerializedName("timelength") val timelength: Long = 0,
    @SerializedName("accept_quality") val acceptQuality: List<Int> = emptyList(),
    @SerializedName("accept_description") val acceptDescription: List<String> = emptyList(),
    @SerializedName("dash") val dash: Dash? = null,
    @SerializedName("durl") val durl: List<Durl> = emptyList(),
    @SerializedName("is_preview") val isPreview: Int = 0,
    @SerializedName("is_drm") val isDrm: Boolean = false,
    @SerializedName("drm_tech_type") val drmTechType: Int = 0,
)

// ------------------------------------------------------------------ 字幕

/**
 * B 站播放器接口返回的一条字幕轨道（`data.subtitle.subtitles[]`）。
 * `subtitle_url` 指向 aisubtitle.hdslb.com 上的 JSON，由 Api 负责补全协议。
 */
data class SubtitleTrack(
    @SerializedName("lan") val lan: String = "",
    @SerializedName("lan_doc") val lanDoc: String = "",
    @SerializedName("subtitle_url") val subtitleUrl: String = "",
    @SerializedName("ai_type") val aiType: Int = 0,
) {
    /** 弹窗里的展示名：优先用 B 站给的 lan_doc，其次按语言代码兜底。 */
    val displayName: String
        get() = when {
            lanDoc.isNotBlank() -> lanDoc
            lan == "ai-zh" -> "中文（AI）"
            lan.startsWith("zh", ignoreCase = true) -> "中文"
            lan.isNotBlank() -> lan
            else -> "字幕"
        }
}

/** 字幕时间轴上的一句（from/to 已换算成毫秒）。 */
data class SubtitleCue(
    val fromMs: Long,
    val toMs: Long,
    val text: String,
)

/** 清晰度 id → 展示名（播放地址里没给 description 时兜底）。 */
object Quality {
    private val NAMES = mapOf(
        127 to "8K",
        126 to "杜比视界",
        125 to "HDR",
        120 to "4K",
        116 to "1080P60",
        112 to "1080P+",
        80 to "1080P",
        74 to "720P60",
        64 to "720P",
        32 to "480P",
        16 to "360P",
        6 to "240P",
    )

    fun name(id: Int): String = NAMES[id] ?: "qn$id"
}

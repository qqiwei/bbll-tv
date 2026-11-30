package com.bbll.tv.player

import com.bbll.tv.model.DashTrack
import com.bbll.tv.model.PlayInfo

/**
 * 把 B 站 DASH 的 JSON 拼成一份最小可用的 MPD。
 *
 * 为什么需要这一步：B 站给的是 `.m4s` 分片（fragmented mp4），单独一个 URL 喂给
 * ExoPlayer 播不了（缺少 moov），必须通过 SegmentBase 告诉播放器初始化段和 sidx 的位置。
 * 拼好的 MPD 直接用 data: URI 交给 Media3，不落盘。
 */
object MpdBuilder {

    fun build(play: PlayInfo, avcOnly: Boolean = false): String {
        val dash = requireNotNull(play.dash) { "没有 dash 字段" }
        val durationSec = dash.duration

        val videoSet = adaptationSet("video/mp4", pickVideoTracks(dash.video, avcOnly))
        val audioSet = adaptationSet("audio/mp4", dash.audio)

        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""")
            append("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" """)
            append("""profiles="urn:mpeg:dash:profile:isoff-on-demand:2011" """)
            append("""type="static" mediaPresentationDuration="PT${durationSec}S" """)
            append("""minBufferTime="PT1.5S">""")
            append("<Period>")
            append(videoSet)
            append(audioSet)
            append("</Period></MPD>")
        }
    }

    /**
     * 轨道取舍。默认全轨：ExoPlayer 会按设备解码能力自行选（H.265 强的盒子选 HEVC，
     * 只有 AVC 的设备自动回落 AVC），媒体类型偏好由 PlayerActivity 的
     * TrackSelectionParameters 指定。
     *
     * avcOnly=true 是"HEVC 尝试失败后的兜底重试"：只保留 avc1/avc3 轨。
     */
    fun pickVideoTracks(video: List<DashTrack>, avcOnly: Boolean = false): List<DashTrack> {
        if (!avcOnly) return video
        val avc = video.filter { it.codecs.startsWith("avc1") || it.codecs.startsWith("avc3") }
        return avc.ifEmpty { video }
    }

    private fun adaptationSet(mime: String, tracks: List<DashTrack>): String {
        if (tracks.isEmpty()) return ""
        return buildString {
            append("""<AdaptationSet mimeType="$mime" segmentAlignment="true" startWithSAP="1" subsegmentAlignment="true">""")
            tracks.forEach { append(representation(it)) }
            append("</AdaptationSet>")
        }
    }

    private fun representation(track: DashTrack): String = buildString {
        append("""<Representation id="${track.id}" codecs="${esc(track.codecs)}" """)
        append("""bandwidth="${track.bandwidth.coerceAtLeast(1)}" """)
        if (track.width > 0) append("""width="${track.width}" """)
        if (track.height > 0) append("""height="${track.height}" """)
        val frameRate = track.frameRate.trim()
        if (frameRate.matches(Regex("""\d+/\d+"""))) append("""frameRate="$frameRate" """)
        append(">")
        append("<BaseURL>${esc(track.baseUrl.toHttps())}</BaseURL>")
        val segment = track.segmentBase
        if (segment != null && segment.indexRange.isNotBlank()) {
            append("""<SegmentBase indexRange="${esc(segment.indexRange)}">""")
            if (segment.initialization.isNotBlank()) {
                append("""<Initialization range="${esc(segment.initialization)}"/>""")
            }
            append("</SegmentBase>")
        }
        append("</Representation>")
    }

    /** durl/baseUrl 常是 http://，应用禁用明文流量，统一升级为 https。 */
    fun String.toHttps(): String = when {
        startsWith("http://") -> "https://" + removePrefix("http://")
        startsWith("//") -> "https:$this"
        else -> this
    }

    private fun esc(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}

package com.bbll.tv.net

import com.google.gson.Gson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class LanVideo(
    val name: String,
    val url: String,
    val path: String,
    val size: Long,
    val position: Long,   // ms, 0 when never played
    val duration: Long,   // ms, 0 when unknown
    val thumb: String = "",  // 服务端配的海报（相对 /media/... 路径）
) {
    val finished: Boolean get() = duration > 0 && position.toDouble() / duration > 0.95
    val started: Boolean get() = position > 5_000
}

data class LanCollection(
    val name: String,
    val group: String,
    val path: String,
    val videos: List<LanVideo>,
)
data class LanLibrary(val root: String, val collections: List<LanCollection>)

/** Reads the JSON exposed by `dyt serve` and reports playback progress. */
object LanLibraryClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private class Dto(val root: String?, val collections: List<DtoCollection>?)
    private class DtoCollection(
        val name: String?, val group: String?, val path: String?, val videos: List<DtoVideo>?,
    )
    private class DtoVideo(
        val name: String?, val url: String?, val path: String?,
        val size: Long?, val progress: DtoProgress?, val thumb: String?,
    )
    private class DtoProgress(val position: Double?, val duration: Double?)

    /** @param base server root, e.g. http://192.168.1.10:8765 (no trailing slash) */
    fun load(base: String): LanLibrary {
        val request = Request.Builder().url("$base/api/library").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
            val dto = gson.fromJson(response.body?.string() ?: "{}", Dto::class.java)
            val collections = dto.collections.orEmpty().map { c ->
                LanCollection(
                    name = c.name.orEmpty(),
                    group = c.group.orEmpty(),
                    path = c.path.orEmpty(),
                    videos = c.videos.orEmpty().map { v ->
                        val path = v.url.orEmpty()
                        val progress = v.progress
                        LanVideo(
                            name = v.name.orEmpty(),
                            url = if (path.startsWith("http")) path else base + path,
                            path = v.path.orEmpty(),
                            size = v.size ?: 0L,
                            position = ((progress?.position ?: 0.0) * 1000).toLong(),
                            duration = ((progress?.duration ?: 0.0) * 1000).toLong(),
                            thumb = v.thumb.orEmpty(),
                        )
                    },
                )
            }
            return LanLibrary(root = dto.root.orEmpty(), collections = collections)
        }
    }

    /** Fire-and-forget progress report; failures are ignored on purpose. */
    fun report(base: String, path: String, positionMs: Long, durationMs: Long) {
        if (path.isBlank() || durationMs <= 0) return
        val body = JSONObject()
            .put("path", path)
            .put("position", positionMs / 1000.0)
            .put("duration", durationMs / 1000.0)
            .toString()
            .toRequestBody(jsonType)
        val request = Request.Builder().url("$base/api/progress").post(body).build()
        runCatching {
            http.newCall(request).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = Unit
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                }
            })
        }
    }
}

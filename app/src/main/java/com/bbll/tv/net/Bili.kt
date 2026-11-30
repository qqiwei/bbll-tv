package com.bbll.tv.net

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 极简 B 站 API 客户端。
 *
 * 只用 web 端接口 + 网页 UA：Cookie 体系比 App 端简单，也不涉及 appkey 签名。
 * 所有 Cookie 持久化在 SharedPreferences 里，进程重启后仍然登录。
 */
object Bili {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    const val REFERER_HOME = "https://www.bilibili.com/"

    lateinit var cookies: CookieStore
        private set

    lateinit var http: OkHttpClient
        private set

    /** 播放用客户端：默认带上 Referer/UA，媒体分片不带就直接 403。 */
    lateinit var mediaHttp: OkHttpClient
        private set

    fun init(context: Context) {
        if (::http.isInitialized) return
        cookies = CookieStore(context.getSharedPreferences("cookies", Context.MODE_PRIVATE))
        http = OkHttpClient.Builder()
            .cookieJar(cookies)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        mediaHttp = OkHttpClient.Builder()
            .cookieJar(cookies)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    // ---------------------------------------------------------------- 基础请求

    fun getJson(url: String, referer: String = REFERER_HOME): JsonObject {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .build()
        return execute(request)
    }

    fun postForm(url: String, form: Map<String, String>, referer: String = REFERER_HOME): JsonObject {
        val body = form.entries.joinToString("&") { (k, v) -> "$k=${enc(v)}" }
            .toRequestBody("application/x-www-form-urlencoded".toMediaType())
        val request = Request.Builder()
            .url(url)
            .post(body)
            .header("User-Agent", UA)
            .header("Referer", referer)
            .header("Origin", "https://www.bilibili.com")
            .build()
        return execute(request)
    }

    private fun execute(request: Request): JsonObject {
        try {
            return doExecute(request)
        } catch (e: javax.net.ssl.SSLException) {
            // 电视时钟停在过去时，证书校验必挂。给一句人话，别甩堆栈。
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date())
            throw BiliException(
                -2,
                "TLS 握手失败，八成是电视系统时间不对（当前 $now）。" +
                    "请到 设置→设备偏好设置→日期和时间，先关掉「自动获取」再手动改成今天。" +
                    "原始错误：${e.message?.take(160).orEmpty()}"
            )
        }
    }

    private fun doExecute(request: Request): JsonObject {
        http.newCall(request).execute().use { response ->
            learnServerTime(response)
            val text = response.body?.string().orEmpty()
            if (text.isBlank()) throw BiliException(-1, "空响应 HTTP ${response.code}")
            val json = JsonParser.parseString(text).asJsonObject
            if (!json.has("code")) return json
            val code = json.get("code").asInt
            if (code != 0) {
                val message = json.get("message")?.takeIf { !it.isJsonNull }?.asString ?: "code=$code"
                throw BiliException(code, message)
            }
            return json
        }
    }

    /**
     * 从任意响应的 Date 头学习服务器时间，修正 WBI 签名的 wts。
     * 失败就维持原偏移（媒体分片等无 Date 头的请求不受影响）。
     */
    private fun learnServerTime(response: okhttp3.Response) {
        val dateHeader = response.header("Date") ?: return
        runCatching {
            val format = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
            format.timeZone = java.util.TimeZone.getTimeZone("GMT")
            val serverMs = format.parse(dateHeader)?.time ?: return
            Wbi.timeOffsetMs = serverMs - System.currentTimeMillis()
        }
    }

    /** 有些接口用 data，PGC 用 result，统一取一次。 */
    fun payload(json: JsonObject): JsonObject? {
        for (key in arrayOf("data", "result")) {
            val node = json.get(key) ?: continue
            if (!node.isJsonNull && node.isJsonObject) return node.asJsonObject
        }
        return null
    }

    fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    class BiliException(val code: Int, message: String) : Exception(message)
}

/** 把 Cookie 存进 SharedPreferences，登录一次可以一直用。 */
class CookieStore(private val prefs: SharedPreferences) : CookieJar {

    private val baseUrl: HttpUrl =
        HttpUrl.Builder().scheme("https").host("www.bilibili.com").build()

    private val jar = ArrayList<Cookie>()

    init {
        prefs.getString(KEY, null)
            ?.lineSequence()
            ?.filter { it.isNotBlank() }
            ?.forEach { line -> Cookie.parse(baseUrl, line)?.let { jar.add(it) } }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(jar) {
            for (cookie in cookies) {
                jar.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                jar.add(cookie)
            }
            prefs.edit().putString(KEY, jar.joinToString("\n") { it.toString() }).apply()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(jar) {
        jar.filter { it.matches(url) && !it.isExpired() }
    }

    /** 手动塞一条 Cookie（扫码登录轮询返回的 url 里带了 Cookie，比 header 更稳）。 */
    fun put(name: String, value: String) {
        val cookie = Cookie.Builder()
            .name(name).value(value)
            .domain("bilibili.com")
            .path("/")
            .expiresAt(System.currentTimeMillis() + 180L * 24 * 3600 * 1000)
            .build()
        saveFromResponse(baseUrl, listOf(cookie))
    }

    fun value(name: String): String? = synchronized(jar) {
        jar.firstOrNull { it.name == name && !it.isExpired() }?.value
    }

    fun has(name: String): Boolean = synchronized(jar) {
        jar.any { it.name == name && !it.isExpired() }
    }

    fun clear() = synchronized(jar) {
        jar.clear()
        prefs.edit().remove(KEY).apply()
    }

    private fun Cookie.isExpired(): Boolean =
        expiresAt != Long.MAX_VALUE && expiresAt < System.currentTimeMillis()

    private companion object {
        const val KEY = "jar"
    }
}

package com.bbll.tv.net

import java.security.MessageDigest

/**
 * WBI 签名（移植自 BBLL 的 `WbiGenerator.smali`，算法与 B 站网页端一致）。
 *
 * 流程：
 *   1. 从 `x/web-interface/nav` 的 `wbi_img` 取 img_key / sub_key（就是文件名去掉扩展名）；
 *   2. mixinKey = (imgKey + subKey) 按 MIXIN_KEY_ENC_TAB 重排后取前 32 位；
 *   3. 参数按 key 升序、值去除 ! ' ( ) * 后拼成 query，末尾接 wts=秒，md5 得到 w_rid。
 *
 * 每个 endpoint 的签名都要求"发送的 query"和"参与签名的字符串"一致，
 * 所以这里直接产出最终 query string，避免再被 URL builder 二次编码。
 */
object Wbi {

    private val MIXIN_KEY_ENC_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    )

    private const val FILTER = "!'()*"

    @Volatile private var imgKey: String = ""
    @Volatile private var subKey: String = ""

    /**
     * 设备时钟 - 服务器时间 的偏移（毫秒）。
     * 兼容模式下设备时钟可能停在 2015，而 B 站会校验 wts 的时间窗口，
     * 所以 wts 要用「设备时钟 + 偏移」= 服务器时间。偏移由 Bili 从
     * HTTP 响应头的 Date 学习。
     */
    @Volatile var timeOffsetMs: Long = 0

    val ready: Boolean get() = imgKey.isNotEmpty() && subKey.isNotEmpty()

    fun update(wbiImg: com.google.gson.JsonObject?) {
        if (wbiImg == null) return
        val img = wbiImg.get("img_url")?.asString.orEmpty()
        val sub = wbiImg.get("sub_url")?.asString.orEmpty()
        if (img.isNotBlank()) imgKey = img.substringAfterLast('/').substringBefore('.')
        if (sub.isNotBlank()) subKey = sub.substringAfterLast('/').substringBefore('.')
    }

    /** 返回可直接拼到 `?` 后面的完整 query。 */
    fun signedQuery(params: Map<String, String>): String {
        require(ready) { "WBI keys 还没初始化" }
        val timestamp = (System.currentTimeMillis() + timeOffsetMs) / 1000
        val pairs = params.toSortedMap()
            .map { (k, v) -> k to filter(v) }
        val base = pairs.joinToString("&") { (k, v) -> "$k=${Bili.enc(v)}" }
        val signSource = "$base&wts=$timestamp${mixinKey()}"
        val wRid = md5(signSource)
        return "$base&wts=$timestamp&w_rid=$wRid"
    }

    private fun mixinKey(): String {
        val raw = imgKey + subKey
        return buildString(32) {
            for (index in MIXIN_KEY_ENC_TAB) {
                if (length >= 32) break
                append(raw[index])
            }
        }
    }

    private fun filter(value: String): String =
        value.filterNot { it in FILTER }

    private fun md5(input: String): String =
        MessageDigest.getInstance("MD5")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

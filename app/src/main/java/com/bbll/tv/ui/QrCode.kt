package com.bbll.tv.ui

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * 本地渲染二维码（登录链接 / 手机配对地址）。
 * 二维码内容不是图片地址，所以必须用 zxing 自己画。
 */
fun renderQr(content: String, size: Int = 720): Bitmap {
    val side = size.coerceAtLeast(120)
    val matrix = QRCodeWriter().encode(
        content,
        BarcodeFormat.QR_CODE,
        side,
        side,
        mapOf(EncodeHintType.MARGIN to 1),
    )
    val pixels = IntArray(side * side)
    for (y in 0 until side) {
        for (x in 0 until side) {
            pixels[y * side + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
        }
    }
    return Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, side, 0, 0, side, side)
    }
}

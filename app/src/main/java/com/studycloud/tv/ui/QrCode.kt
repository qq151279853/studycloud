package com.studycloud.tv.ui

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** 把一段文本画成二维码位图。纯本地计算，不访问网络。 */
object QrCode {

    fun render(text: String, sizePx: Int): Bitmap {
        val matrix = QRCodeWriter().encode(
            text,
            BarcodeFormat.QR_CODE,
            sizePx,
            sizePx,
            mapOf(EncodeHintType.MARGIN to 1),
        )

        val pixels = IntArray(sizePx * sizePx) { index ->
            if (matrix.get(index % sizePx, index / sizePx)) Color.BLACK else Color.WHITE
        }

        return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.RGB_565)
    }
}

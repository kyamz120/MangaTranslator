package com.example.mangatranslator

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Đổi toạ độ Gemini (chuẩn hoá 0..1000) sang px của ảnh chụp. Thuần tính toán, test được trên JVM. */
object VisionBox {

    /** [ymin, xmin, ymax, xmax] chuẩn hoá 0..1000 → Box px. Trả null nếu hộp vô nghĩa. */
    fun toBox(ymin: Int, xmin: Int, ymax: Int, xmax: Int, w: Int, h: Int): Box? {
        val y0 = min(ymin, ymax).coerceIn(0, 1000); val y1 = max(ymin, ymax).coerceIn(0, 1000)
        val x0 = min(xmin, xmax).coerceIn(0, 1000); val x1 = max(xmin, xmax).coerceIn(0, 1000)
        val box = Box(x0 / 1000f * w, y0 / 1000f * h, x1 / 1000f * w, y1 / 1000f * h)
        return if (box.width >= MIN_SIDE && box.height >= MIN_SIDE) box else null
    }

    /** Ước lượng cỡ chữ gốc (px) từ diện tích khung và số ký tự: mỗi ký tự chiếm ~ một ô vuông. */
    fun charSize(box: Box, textLen: Int): Float =
        (sqrt(box.area / max(1, textLen)) * 0.9f).coerceIn(8f, 120f)

    const val MIN_SIDE = 8f
}

package com.example.mangatranslator

/**
 * Tiền xử lý ảnh để OCR (thuần tính toán trên mảng điểm ảnh, không đụng Android nên test được trên JVM).
 *
 * Dùng cho chữ manga có viền (chữ đen viền trắng) nằm trên nền tranh nhiễu / độ phân giải thấp:
 *  1. [luminance]   : ARGB → xám 0..255.
 *  2. [autoLevels]  : căng mức sáng theo phân vị (bỏ 1% tối nhất / sáng nhất) để ảnh nào cũng dùng hết dải 0..255.
 *  3. [contrastBrightness] : chỉnh tương phản + độ sáng bằng bảng tra 256 mức.
 *  4. [isolateBright] : giữ lại các điểm sáng (viền trắng của chữ) thành nét đen trên nền trắng,
 *     xoá hết nền tranh tối. Đây là bước làm chữ "nổi" nhất.
 */
object ImagePrep {

    /** ARGB → độ sáng 0..255 (trọng số Rec.601). */
    fun luminance(argb: IntArray): IntArray {
        val out = IntArray(argb.size)
        for (i in argb.indices) {
            val p = argb[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            out[i] = (r * 299 + g * 587 + b * 114) / 1000
        }
        return out
    }

    /**
     * Căng mức sáng: điểm ở phân vị [low] thành 0, ở phân vị [high] thành 255.
     * Ảnh phẳng (gần như một màu) thì để nguyên, tránh khuếch đại nhiễu.
     */
    fun autoLevels(lum: IntArray, low: Float = 0.01f, high: Float = 0.99f): IntArray {
        if (lum.isEmpty()) return lum
        val hist = IntArray(256)
        for (v in lum) hist[v]++
        val lo = percentile(hist, lum.size, low)
        val hi = percentile(hist, lum.size, high)
        if (hi - lo < 16) return lum
        val lut = IntArray(256) { ((it - lo) * 255f / (hi - lo)).toInt().coerceIn(0, 255) }
        return IntArray(lum.size) { lut[lum[it]] }
    }

    /** Tương phản [contrast] (1 = giữ nguyên) quanh mức giữa 128, cộng độ sáng [brightness] (-255..255). */
    fun contrastBrightness(lum: IntArray, contrast: Float, brightness: Float): IntArray {
        val lut = IntArray(256) { ((it - 128f) * contrast + 128f + brightness).toInt().coerceIn(0, 255) }
        return IntArray(lum.size) { lut[lum[it]] }
    }

    /** Đảo âm bản (trắng ↔ đen). */
    fun invert(lum: IntArray): IntArray = IntArray(lum.size) { 255 - lum[it] }

    /**
     * Điểm sáng hơn [threshold] → đen (0), còn lại → trắng (255).
     * Với chữ đen viền trắng, viền trắng thành nét đen bao quanh từng chữ, nền tranh tối biến mất.
     */
    fun isolateBright(lum: IntArray, threshold: Int): IntArray =
        IntArray(lum.size) { if (lum[it] >= threshold) 0 else 255 }

    /** Xám 0..255 → ARGB đục, để đưa lại vào Bitmap. */
    fun toArgb(lum: IntArray): IntArray =
        IntArray(lum.size) { val v = lum[it]; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }

    private fun percentile(hist: IntArray, total: Int, p: Float): Int {
        val target = (total * p).toLong()
        var acc = 0L
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= target) return i
        }
        return 255
    }
}

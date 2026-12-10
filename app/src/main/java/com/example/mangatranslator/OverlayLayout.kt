package com.example.mangatranslator

import kotlin.math.max
import kotlin.math.min

/** Kết quả đo: chiều cao khi xếp chữ vào chiều rộng cho trước, và có phải bẻ giữa một từ không. */
data class Measure(val height: Float, val breaksWord: Boolean)

fun interface TextMeasurer {
    fun measure(text: String, width: Float, fontPx: Float): Measure
}

/** Một ô bản dịch đã chốt vị trí và cỡ chữ (toạ độ màn hình). */
class PlacedText(val box: Box, val fontPx: Float, val text: String)

class LayoutSpec(val density: Float, val screenW: Float, val screenH: Float) {
    val coverPad = 3f * density      // nới ô che chữ gốc
    val innerPad = 3f * density      // lề trong của ô
    val gap = 2f * density           // khe tối thiểu giữa hai ô
    val hardMinFont = 6f * density
    val targetMin = 11f * density
    val targetMax = 16f * density
    val maxFont = 22f * density
}

/**
 * Sắp xếp các ô bản dịch sao cho:
 *  1. che kín chữ gốc,
 *  2. KHÔNG ô nào đè lên ô khác,
 *  3. ô hẹp (cột chữ dọc) được nới ra vào khoảng trống xung quanh vừa đủ để đọc được.
 */
object OverlayLayout {

    fun place(
        items: List<Pair<TextBubble, String>>,
        spec: LayoutSpec,
        measurer: TextMeasurer
    ): List<PlacedText> {
        val n = items.size
        val boxes = items.map { Box(it.first.rect) }

        // 1) Nới một chút để che hết nét chữ gốc, cắt theo mép màn hình
        for (i in 0 until n) {
            val p = max(spec.coverPad, items[i].first.charSize * 0.25f)
            boxes[i].inset(-p, -p)
            clampToScreen(boxes[i], spec)
        }

        // 2) Cắt bớt chỗ hai ô chồng nhau (chỉ làm nhỏ nên không sinh thêm chồng lấn)
        separate(boxes)

        // 3) Nới ô hẹp vào khoảng trống. Ô hẹp nhất được chọn trước.
        val done = BooleanArray(n)
        for (i in (0 until n).sortedBy { boxes[it].width }) {
            grow(i, boxes, done, items, spec, measurer)
            done[i] = true
        }

        // 4) Chốt cỡ chữ lớn nhất còn vừa
        return items.indices.map { i ->
            PlacedText(boxes[i], bestFont(items[i], boxes[i], spec, measurer), items[i].second)
        }
    }

    private fun clampToScreen(b: Box, s: LayoutSpec) {
        b.left = max(0f, b.left); b.top = max(0f, b.top)
        b.right = min(s.screenW, b.right); b.bottom = min(s.screenH, b.bottom)
    }

    /** Với mỗi cặp ô chồng nhau, chọn một trong 4 đường cắt làm mất ít diện tích nhất. */
    internal fun separate(boxes: List<Box>) {
        for (i in boxes.indices) for (j in i + 1 until boxes.size) {
            val a = boxes[i]; val c = boxes[j]
            val l = max(a.left, c.left); val r = min(a.right, c.right)
            val t = max(a.top, c.top); val btm = min(a.bottom, c.bottom)
            if (r <= l || btm <= t) continue
            val mx = (l + r) / 2f; val my = (t + btm) / 2f

            var bestLoss = Float.MAX_VALUE
            var best: Array<Box>? = null
            for (opt in 0 until 4) {
                val a2 = Box(a); val c2 = Box(c)
                when (opt) {
                    0 -> { a2.right = min(a.right, mx); c2.left = max(c.left, mx) }
                    1 -> { c2.right = min(c.right, mx); a2.left = max(a.left, mx) }
                    2 -> { a2.bottom = min(a.bottom, my); c2.top = max(c.top, my) }
                    else -> { c2.bottom = min(c.bottom, my); a2.top = max(a.top, my) }
                }
                var loss = (a.area - a2.area) + (c.area - c2.area)
                if (a2.width < 1f || a2.height < 1f || c2.width < 1f || c2.height < 1f) loss += 1e9f
                if (loss < bestLoss) { bestLoss = loss; best = arrayOf(a2, c2) }
            }
            val (a2, c2) = best!!
            a.left = a2.left; a.top = a2.top; a.right = a2.right; a.bottom = a2.bottom
            c.left = c2.left; c.top = c2.top; c.right = c2.right; c.bottom = c2.bottom
        }
    }

    private fun targetFont(b: TextBubble, s: LayoutSpec) =
        (b.charSize * 0.8f).coerceIn(s.targetMin, s.targetMax)

    private fun grow(
        i: Int, boxes: List<Box>, done: BooleanArray,
        items: List<Pair<TextBubble, String>>, spec: LayoutSpec, m: TextMeasurer
    ) {
        val b = boxes[i]
        val bubble = items[i].first
        val text = items[i].second
        val inner = spec.innerPad
        val target = targetFont(bubble, spec)

        fun fits(w: Float, h: Float, font: Float): Boolean {
            val r = m.measure(text, w - 2 * inner, font)
            return !r.breaksWord && r.height <= h - 2 * inner
        }
        if (fits(b.width, b.height, target)) return   // đủ chỗ rồi

        val expX = max(4f * bubble.charSize, 40f * spec.density)
        val expY = max(2f * bubble.charSize, 20f * spec.density)

        // Giới hạn ngang: các ô cùng dải ngang chặn hai bên. Ô chưa xử lý được chừa nửa khe.
        var lmax = max(0f, b.left - expX)
        var rmax = min(spec.screenW, b.right + expX)
        for (j in boxes.indices) {
            if (j == i) continue
            val o = boxes[j]
            if (o.top >= b.bottom || o.bottom <= b.top) continue
            if (o.centerX < b.centerX) {
                val lim = if (done[j]) o.right + spec.gap else (o.right + b.left) / 2f
                lmax = max(lmax, min(lim, b.left))
            } else {
                val lim = if (done[j]) o.left - spec.gap else (o.left + b.right) / 2f
                rmax = min(rmax, max(lim, b.right))
            }
        }

        // Giới hạn dọc phụ thuộc đoạn ngang [x0, x1] đang xét
        fun vLimits(x0: Float, x1: Float): Pair<Float, Float> {
            var tmax = max(0f, b.top - expY)
            var bmax = min(spec.screenH, b.bottom + expY)
            for (j in boxes.indices) {
                if (j == i) continue
                val o = boxes[j]
                if (o.left >= x1 || o.right <= x0) continue
                if (o.centerY < b.centerY) {
                    val lim = if (done[j]) o.bottom + spec.gap else (o.bottom + b.top) / 2f
                    tmax = max(tmax, min(lim, b.top))
                } else {
                    val lim = if (done[j]) o.top - spec.gap else (o.top + b.bottom) / 2f
                    bmax = min(bmax, max(lim, b.bottom))
                }
            }
            return tmax to bmax
        }

        // Duyệt lưới (rộng × cao), lấy ô NHỎ NHẤT mà chữ đạt cỡ chữ đang thử. Không vừa ở cỡ mục tiêu thì
        // hạ dần cỡ chữ (tối thiểu ~9dp) trước khi đành lấy ô lớn nhất (tránh chữ bị xếp từng ký tự một dòng).
        val availW = rmax - lmax
        val wSteps = 8; val hSteps = 4
        var best: Box? = null
        var widest: Box? = null
        val minTry = max(spec.hardMinFont * 1.5f, 9f * spec.density)
        var tryFont = target
        while (true) {
            var bestArea = Float.MAX_VALUE
            for (kh in 0..hSteps) for (kw in 0..wSteps) {
                val w = b.width + (availW - b.width) * kw / wSteps
                val x0 = (b.centerX - w / 2f).coerceIn(lmax, max(lmax, rmax - w))
                val (tmax, bmax) = vLimits(x0, x0 + w)
                val h = b.height + ((bmax - tmax) - b.height) * kh / hSteps
                val y0 = (b.centerY - h / 2f).coerceIn(tmax, max(tmax, bmax - h))
                val cand = Box(x0, y0, x0 + w, y0 + h)
                if (kw == wSteps && kh == hSteps) widest = cand
                if (w * h < bestArea && fits(w, h, tryFont)) { best = cand; bestArea = w * h }
            }
            if (best != null || tryFont <= minTry) break
            tryFont = max(minTry, tryFont * 0.85f)
        }
        val c = best ?: widest!!
        b.left = c.left; b.top = c.top; b.right = c.right; b.bottom = c.bottom
    }

    private fun bestFont(
        item: Pair<TextBubble, String>, box: Box, spec: LayoutSpec, m: TextMeasurer
    ): Float {
        val text = item.second
        val inner = spec.innerPad
        val w = box.width - 2 * inner
        val h = box.height - 2 * inner
        val hi = max(targetFont(item.first, spec), min(spec.maxFont, item.first.charSize * 1.1f))

        fun search(strictWords: Boolean): Float? {
            fun ok(f: Float): Boolean {
                val r = m.measure(text, w, f)
                return r.height <= h && (!strictWords || !r.breaksWord)
            }
            if (ok(hi)) return hi
            var lo = spec.hardMinFont
            if (!ok(lo)) return null
            var up = hi
            repeat(10) { val mid = (lo + up) / 2f; if (ok(mid)) lo = mid else up = mid }
            return lo
        }
        // Ưu tiên không bẻ giữa từ; không được thì chấp nhận bẻ; vẫn tràn thì cỡ nhỏ nhất (view sẽ cắt theo khung)
        return search(true) ?: search(false) ?: spec.hardMinFont
    }
}

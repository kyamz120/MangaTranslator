package com.example.mangatranslator

import kotlin.math.max
import kotlin.math.min

/** Một khung chữ (thường là một bóng thoại) đã nhận dạng. Toạ độ là toạ độ màn hình thật. */
data class TextBubble(
    val rect: Box,
    val text: String,
    val vertical: Boolean,
    val charSize: Float,
    /** Độ tin cậy OCR trung bình 0..1 (0.7 nếu ML Kit không báo). */
    val confidence: Float = 0.7f
) {
    /** Dùng để chọn kết quả tốt hơn khi nhiều lượt OCR cùng thấy một chỗ. */
    val score: Float get() = text.length * confidence
}

/** Các phép gộp / khử trùng / chia ô thuần tính toán, không đụng Android. */
object BubbleOps {

    /** Khoảng cách gộp, tính theo cỡ chữ. Tăng nếu bóng thoại bị tách, giảm nếu bị gộp nhầm. */
    const val MERGE_GAP = 0.8f

    /** Hai kết quả chồng lên nhau quá tỉ lệ này (so với khung nhỏ hơn) thì coi là cùng một chữ. */
    const val DUP_OVERLAP = 0.5f

    /** Cạnh tối đa của một ô cắt (px). Ô nhỏ hơn thì chữ nhỏ được phóng to hơn khi OCR. */
    const val TILE = 1300

    /** Gộp các khối nằm sát nhau (ML Kit hay tách một bóng thoại dọc thành nhiều khối). */
    fun mergeNearby(input: List<TextBubble>): List<TextBubble> {
        val groups = input.map { mutableListOf(it) }.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            loop@ for (i in groups.indices) {
                for (j in i + 1 until groups.size) {
                    if (groups[i].any { a -> groups[j].any { b -> near(a, b) } }) {
                        groups[i].addAll(groups[j])
                        groups.removeAt(j)
                        changed = true
                        break@loop
                    }
                }
            }
        }
        return groups.map { g ->
            if (g.size == 1) g[0] else {
                val vertical = g[0].vertical
                val sorted = if (vertical) g.sortedByDescending { it.rect.centerX }
                             else g.sortedBy { it.rect.top }
                val rect = Box(sorted[0].rect).apply { sorted.forEach { union(it.rect) } }
                val totalLen = g.sumOf { it.text.length }.coerceAtLeast(1)
                TextBubble(
                    rect,
                    sorted.joinToString("") { it.text },
                    vertical,
                    g.map { it.charSize }.average().toFloat(),
                    g.sumOf { (it.confidence * it.text.length).toDouble() }.toFloat() / totalLen
                )
            }
        }
    }

    private fun near(a: TextBubble, b: TextBubble): Boolean {
        if (a.vertical != b.vertical) return false
        val gap = max(a.charSize, b.charSize) * MERGE_GAP
        val grown = Box(a.rect).apply { inset(-gap, -gap) }
        return grown.intersects(b.rect)
    }

    /**
     * Nhiều lượt OCR (cả màn hình + các ô cắt) sẽ thấy cùng một chữ nhiều lần.
     * Chỗ nào trùng nhau thì chỉ giữ kết quả có điểm cao nhất (nhiều chữ × tin cậy).
     */
    fun dedupe(input: List<TextBubble>): List<TextBubble> {
        val kept = mutableListOf<TextBubble>()
        for (b in input.sortedByDescending { it.score }) {
            if (kept.none { overlapRatio(it.rect, b.rect) >= DUP_OVERLAP }) kept += b
        }
        return kept
    }

    fun overlapRatio(a: Box, b: Box): Float {
        val smaller = min(a.area, b.area)
        return if (smaller <= 0f) 0f else a.intersectArea(b) / smaller
    }

    /** true = đọc từ phải sang trái (manga Nhật). false = trái sang phải (webtoon, truyện Âu Mỹ). */
    const val RIGHT_TO_LEFT = true

    /** Kết quả cuối cùng của mọi lượt OCR: bỏ trùng, gộp mảnh bị cắt, rồi xếp theo thứ tự đọc. */
    fun finish(all: List<TextBubble>, rtl: Boolean = RIGHT_TO_LEFT): List<TextBubble> =
        readingOrder(mergeNearby(dedupe(all)), rtl)

    /**
     * Xếp theo thứ tự đọc: chia thành các hàng từ trên xuống; trong mỗi hàng đi từ phải sang trái
     * (hoặc trái sang phải nếu [rtl] = false). Một khung thuộc hàng nào nếu tâm dọc của nó nằm
     * trong dải dọc của khung đầu hàng (neo cố định nên không bị dây chuyền nhiều hàng vào một).
     */
    fun readingOrder(input: List<TextBubble>, rtl: Boolean = RIGHT_TO_LEFT): List<TextBubble> {
        val rows = mutableListOf<MutableList<TextBubble>>()
        for (b in input.sortedBy { it.rect.top }) {
            val row = rows.firstOrNull { r ->
                val anchor = r[0].rect
                b.rect.centerY >= anchor.top && b.rect.centerY <= anchor.bottom
            }
            if (row != null) row += b else rows += mutableListOf(b)
        }
        return rows.sortedBy { r -> r.minOf { it.rect.top } }.flatMap { r ->
            if (rtl) r.sortedByDescending { it.rect.centerX } else r.sortedBy { it.rect.centerX }
        }
    }

    /**
     * Chia ảnh thành các ô chồng lên nhau 50% theo từng chiều (chỉ chia chiều nào dài hơn [size]).
     * Chồng 50% để bóng thoại cao tới nửa ô luôn nằm trọn trong ít nhất một ô.
     */
    fun tiles(width: Int, height: Int, size: Int = TILE): List<IntTile> {
        val xs = starts(width, size)
        val ys = starts(height, size)
        val out = mutableListOf<IntTile>()
        for (y in ys) for (x in xs) {
            out += IntTile(x, y, min(x + size, width), min(y + size, height))
        }
        return out
    }

    internal fun starts(len: Int, size: Int): List<Int> {
        if (len <= size * 1.15f) return listOf(0)
        val stride = size / 2
        val out = mutableListOf<Int>()
        var s = 0
        while (true) {
            if (s + size >= len) { out += len - size; break }
            out += s
            s += stride
        }
        return out.distinct()
    }
}

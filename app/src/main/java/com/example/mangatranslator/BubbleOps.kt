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
    @JvmStatic var RIGHT_TO_LEFT = true

    /**
     * Kết quả cuối cùng của mọi lượt OCR: bỏ trùng, gộp mảnh bị cắt, rồi xếp theo thứ tự đọc.
     *
     * @param growFrom nếu khác null: sau khi gộp xong, mở rộng nhẹ khung chữ DỌC theo các ứng viên đáng tin
     *   (xem [growVertical]) để lấy lại cột/ký tự cuối mà bản thắng ở [dedupe] bỏ sót. Việc mở rộng làm SAU khi gộp
     *   nên không đổi số lượng hay danh tính các khung, chỉ nới cạnh khung.
     * @param log ghi từng lần mở rộng (cho báo cáo debug).
     */
    fun finish(
        all: List<TextBubble>, rtl: Boolean = RIGHT_TO_LEFT,
        growFrom: List<TextBubble>? = null, log: ((String) -> Unit)? = null
    ): List<TextBubble> {
        val merged = mergeNearby(dedupe(all))
        return readingOrder(if (growFrom == null) merged else growVertical(merged, growFrom, log), rtl)
    }

    // ------------------------------------------------------------------ mở rộng khung chữ dọc

    /** Cạnh bị nới tối thiểu (theo cỡ chữ) mới tính: ngang (sang cột bên) / dọc (thêm ký tự đầu-cuối cột). */
    const val GROW_MIN_ACROSS = 0.5f
    const val GROW_MIN_ALONG = 0.8f
    /** Nới tối đa (theo cỡ chữ): khoảng lớn hơn là gộp nhầm sang bóng thoại/vật khác nên bỏ cả ứng viên. */
    const val GROW_MAX_ACROSS = 2.2f
    const val GROW_MAX_ALONG = 3.0f
    /** Ứng viên phải có chung ít nhất ngần này ký tự (và >= GROW_MIN_SHARE độ dài của nó) với khung đang xét. */
    const val GROW_MIN_COMMON = 3
    const val GROW_MIN_SHARE = 0.4f

    /**
     * Lỗi gốc: [dedupe] chỉ giữ ứng viên điểm cao nhất (số chữ x độ tin cậy) và vứt các bản trùng, kể cả khi bản
     * bị vứt đọc được thêm một cột nhỏ ("领域") hoặc vài ký tự cuối cột ("宝藏") mà bản thắng không thấy. Ở đây,
     * với mỗi khung chữ dọc [items], xét các ứng viên [cands] chồng lên nó (>= [DUP_OVERLAP]) và cùng nội dung
     * (chung chữ) rồi nới cạnh khung ra tới mép ứng viên. An toàn nhờ:
     *  - chỉ khung DỌC, chỉ ứng viên DỌC; chỉ ứng viên từ các lượt đọc sạch (nên do người gọi lọc, bỏ lượt OUTLINE nhiều rác);
     *  - mỗi cạnh chỉ nới nếu vượt >= [GROW_MIN_ACROSS]/[GROW_MIN_ALONG] cỡ chữ (bỏ qua sai số mép) và không quá
     *    [GROW_MAX_ACROSS]/[GROW_MAX_ALONG] cỡ chữ; vượt thì bỏ cả ứng viên (có thể là cả bóng thoại bên cạnh);
     *  - mọi khoảng nới tính theo khung gốc nên không "leo thang" qua nhiều ứng viên.
     * Chữ ([TextBubble.text]) giữ nguyên: ở chế độ kết hợp nó chỉ làm gợi ý, Gemini đọc lại từ ảnh cắt.
     */
    fun growVertical(
        items: List<TextBubble>, cands: List<TextBubble>, log: ((String) -> Unit)? = null
    ): List<TextBubble> {
        val ordered = cands.sortedByDescending { it.score }
        return items.map { k ->
            if (!k.vertical) return@map k
            val orig = k.rect
            val grown = Box(orig)
            for (b in ordered) {
                if (!b.vertical || b.rect.area <= 0f || overlapRatio(orig, b.rect) < DUP_OVERLAP) continue
                if (!sharesText(k.text, b.text)) continue
                val next = growBy(orig, grown, b.rect, max(k.charSize, b.charSize)) ?: continue
                grown.left = next.left; grown.top = next.top; grown.right = next.right; grown.bottom = next.bottom
            }
            if (grown.left == orig.left && grown.top == orig.top && grown.right == orig.right && grown.bottom == orig.bottom) k
            else {
                log?.invoke("  mở rộng khung $orig → $grown \"${k.text.take(12)}\"")
                k.copy(rect = grown)
            }
        }
    }

    /** [cur] mở rộng theo [b] (so với khung gốc [orig]); null nếu [b] nới quá mức cho phép hoặc không nới gì. */
    private fun growBy(orig: Box, cur: Box, b: Box, cs: Float): Box? {
        val out = Box(cur)
        var any = false
        // Một cạnh: [ext] = độ nới (px) của ứng viên so với khung gốc. Nhỏ hơn [minExt] cỡ chữ: bỏ qua; lớn hơn
        // [maxExt] cỡ chữ: false (loại cả ứng viên); còn lại chạy [act] để nới cạnh đó.
        fun side(ext: Float, minExt: Float, maxExt: Float, act: () -> Unit): Boolean {
            if (ext < minExt * cs) return true
            if (ext > maxExt * cs) return false
            act(); any = true
            return true
        }
        val ok = side(orig.left - b.left, GROW_MIN_ACROSS, GROW_MAX_ACROSS) { out.left = min(out.left, b.left) } &&
            side(b.right - orig.right, GROW_MIN_ACROSS, GROW_MAX_ACROSS) { out.right = max(out.right, b.right) } &&
            side(orig.top - b.top, GROW_MIN_ALONG, GROW_MAX_ALONG) { out.top = min(out.top, b.top) } &&
            side(b.bottom - orig.bottom, GROW_MIN_ALONG, GROW_MAX_ALONG) { out.bottom = max(out.bottom, b.bottom) }
        return if (ok && any) out else null
    }

    private fun sharesText(a: String, b: String): Boolean {
        if (b.isEmpty()) return false
        val set = a.toHashSet()
        val common = b.count { it in set }
        return common >= GROW_MIN_COMMON && common >= GROW_MIN_SHARE * b.length
    }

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

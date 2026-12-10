package com.example.mangatranslator

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Một cột chữ dọc tìm được: vùng cắt (toạ độ ảnh chụp) và cỡ một ký tự (px). */
data class TextColumn(val tile: IntTile, val charSize: Float)

/**
 * Tìm các cột chữ dọc viền trắng trên ảnh chụp, để làm khung gửi Gemini.
 *
 * Thuần tính toán trên mảng độ sáng nên không phụ thuộc Android.
 *  1. Mặt nạ điểm sáng (viền trắng của chữ) ở nửa độ phân giải.
 *  2. [stripLines]: xoá các đường sáng dài (khung tranh, viền giao diện) và mảng sáng đặc.
 *     LỖI CŨ: ở trang 2 khung tranh trắng dính vào phần giao diện trắng tạo thành MỘT thành phần liên thông
 *     phủ cả màn hình 1080x2400 → bị coi là "mảng giao diện khổng lồ" và loại luôn mọi chữ nằm trong
 *     hộp bao của nó → 0 cột. Xoá đường dài trước khi tách thành phần là gỡ đúng chỗ đó.
 *  3. Hai cách tìm cột, rồi hợp lại:
 *     A. Thành phần liên thông → gom các thành phần thẳng hàng theo chiều dọc (như bản cũ).
 *        Cỡ chữ tham chiếu = trung vị các thành phần cỡ ký tự (bản cũ dùng phân vị 75 nên bị kéo thấp
 *        bởi mảnh vụn/furigana, làm cột có furigana bị loại).
 *     B. "Đóng" hình thái (nối các nét đứt theo chiều dọc) → mỗi cột là một khối, kể cả furigana dính liền.
 *        B bắt được cột A bỏ sót (vd "視力を" có furigana) ; A bắt được chữ to / chữ trên nền rối mà B làm dính.
 *  4. [requireOcrLine]: hình học thuần tuý không phân biệt được chữ với nét vẽ cùng dáng đứng, nên khi có
 *     danh sách dòng OCR thì chỉ giữ cột có ít nhất một dòng OCR nằm trong hoặc sát nó.
 */
object ColumnFinder {

    /** Đường sáng dài hơn mức này (điểm ở nửa độ phân giải, ≈ 200px thật) bị coi là khung, không phải chữ. */
    private const val LINE_MIN = 100

    /** Dòng OCR cách cột không quá mức này (theo cỡ chữ của cột) vẫn tính là "sát" cột. */
    private const val OCR_NEAR = 0.5f

    /** Tối thiểu bao nhiêu phần diện tích dòng OCR phải nằm trong vùng cột (đã nới [OCR_NEAR]). */
    private const val OCR_MIN_INSIDE = 0.3f

    private class Comp(val x: Int, val y: Int, val w: Int, val h: Int, val area: Int) {
        val cx get() = x + w / 2f
        val cy get() = y + h / 2f
    }

    /**
     * @param ocrLines các dòng chữ OCR đã đọc được (toạ độ ảnh chụp). Khác null thì cột nào không có dòng OCR
     *   nào nằm trong hoặc sát nó bị loại (xem [requireOcrLine]); null thì giữ nguyên hành vi cũ (chỉ theo hình học).
     *   Bộ lọc chạy trước khi cắt còn [maxColumns] cột, nên nét vẽ không chiếm mất chỗ của cột thật.
     * @param log nhận một dòng cho mỗi cột bị loại (để ghi vào báo cáo debug).
     */
    fun find(
        lum: IntArray, width: Int, height: Int, threshold: Int, maxColumns: Int,
        ocrLines: List<Box>? = null, log: ((String) -> Unit)? = null
    ): List<TextColumn> {
        val hw = width / 2
        val hh = height / 2
        if (hw == 0 || hh == 0) return emptyList()

        val mask = buildMask(lum, width, hw, hh, threshold)
        stripLines(mask, hw, hh, LINE_MIN)

        val comps = components(mask.copyOf(), hw, hh)

        // Mảng sáng đặc khổng lồ = thẻ giao diện. Nhưng nếu hộp bao chiếm phần lớn màn hình thì đó chỉ là
        // các thứ dính nhau tình cờ, không được dùng để loại chữ nằm trong hộp bao.
        val screenArea = width.toLong() * height
        val giants = comps.filter {
            val box = it.w.toLong() * it.h
            box > 40_000 && it.area.toFloat() / (it.w * it.h) > 0.3f && box < screenArea / 2
        }
        val kept = comps.filter { c ->
            if (c.w < 8 || c.h < 8 || c.w > 190 || c.h > 900) return@filter false
            if (c.area.toFloat() / (c.w * c.h) > 0.7f) return@filter false
            giants.none { g -> c.cx >= g.x && c.cx <= g.x + g.w && c.cy >= g.y && c.cy <= g.y + g.h }
        }
        if (kept.isEmpty()) return emptyList()

        val thickness = kept.map { min(it.w, it.h) }.sorted()
        val glyphs = thickness.filter { it >= 24 }
        val sRef = if (glyphs.size >= 3) glyphs[glyphs.size / 2]
                   else thickness[(thickness.size * 0.75f).toInt().coerceAtMost(thickness.size - 1)]

        val byBlobs = fromBlobs(mask, hw, hh, width, height, sRef)
        val byComps = fromComponents(kept, width, height, sRef)

        val all = ArrayList<TextColumn>(byBlobs)
        for (c in byComps) if (all.none { overlapOfSmaller(it.tile, c.tile) >= 0.5f }) all += c

        val supported = if (ocrLines == null) all else requireOcrLine(all, ocrLines, log)

        // Thứ tự: trên xuống, phải sang trái; giới hạn số cột để không quá lâu
        return supported.sortedWith(compareBy<TextColumn>({ it.tile.top / 300 }, { -it.tile.left })).take(maxColumns)
    }

    // ---------------------------------------------------------------- A: thành phần liên thông

    private fun fromComponents(kept: List<Comp>, width: Int, height: Int, sRef: Int): List<TextColumn> {
        val big = kept.filter { min(it.w, it.h) >= 0.5f * sRef }.take(400)

        // Union-find: gom các thành phần thẳng hàng theo chiều dọc
        val parent = IntArray(big.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (i in big.indices) for (j in i + 1 until big.size) {
            val a = big[i]; val b = big[j]
            val overlap = min(a.x + a.w, b.x + b.w) - max(a.x, b.x)
            if (overlap < 0.4f * min(a.w, b.w)) continue
            if (abs(a.cx - b.cx) > 0.3f * max(a.w, b.w)) continue
            val gap = max(a.y, b.y) - min(a.y + a.h, b.y + b.h)
            if (gap <= 1.3f * sRef) parent[root(i)] = root(j)
        }

        val groups = big.indices.groupBy { root(it) }.values
        val padX = (0.15f * sRef).toInt()
        val padTop = (0.3f * sRef).toInt()
        val padBottom = (1.0f * sRef).toInt()   // dấu 。、 nằm dưới ký tự cuối, cách một khoảng
        val columns = mutableListOf<TextColumn>()
        for (g in groups) {
            val x0 = g.minOf { big[it].x }
            val y0 = g.minOf { big[it].y }
            val x1 = g.maxOf { big[it].x + big[it].w }
            val y1 = g.maxOf { big[it].y + big[it].h }
            val w = x1 - x0
            val h = y1 - y0
            // Ít nhất ~2 ký tự xếp dọc. Cột đơn: cao >= 1.6 lần rộng. Hai cột dính nhau qua furigana
            // (rộng hơn nhưng vẫn cao >= 2.2 cỡ chữ) cũng được nhận; ký tự lẻ của tiêu đề ngang thì không.
            if (h < 1.5f * sRef || !(h >= 1.6f * w || (w <= 2.2f * sRef && h >= 2.2f * sRef))) continue
            columns += TextColumn(
                IntTile(max(0, x0 - padX), max(0, y0 - padTop), min(width, x1 + padX), min(height, y1 + padBottom)),
                sRef.toFloat()
            )
        }
        return columns
    }

    // ---------------------------------------------------------------- B: đóng hình thái

    private fun fromBlobs(mask: BooleanArray, hw: Int, hh: Int, width: Int, height: Int, sRef: Int): List<TextColumn> {
        val vr = (0.4f * sRef).toInt().coerceIn(8, 24)   // nối các nét đứt theo chiều dọc (đơn vị nửa độ phân giải)
        val hr = 2
        var m = morph1D(mask, hw, hh, hr, horizontal = true, dilate = true)
        m = morph1D(m, hw, hh, vr, horizontal = false, dilate = true)
        m = morph1D(m, hw, hh, vr, horizontal = false, dilate = false)
        m = morph1D(m, hw, hh, hr, horizontal = true, dilate = false)

        val padX = (0.15f * sRef).toInt()
        val padTop = (0.3f * sRef).toInt()
        val padBottom = (1.0f * sRef).toInt()   // dấu 。、 nằm dưới ký tự cuối, cách một khoảng
        val out = mutableListOf<TextColumn>()
        for (b in components(m, hw, hh)) {
            // Cột đơn hoặc cột kèm furigana: không quá hẹp / quá rộng, đủ cao, dáng đứng.
            if (b.w < 0.5f * sRef || b.w > 3.8f * sRef) continue
            if (b.h < 1.8f * sRef || b.h < 1.4f * b.w) continue
            out += TextColumn(
                IntTile(max(0, b.x - padX), max(0, b.y - padTop), min(width, b.x + b.w + padX), min(height, b.y + b.h + padBottom)),
                sRef.toFloat()
            )
        }
        return out
    }

    // ---------------------------------------------------------------- lọc nét vẽ theo OCR

    /**
     * Chỉ giữ cột có ít nhất một dòng OCR nằm trong hoặc sát nó.
     *
     * Cột tìm theo hình học (viền sáng, dáng đứng) nên nét vẽ dài và hẹp (áo choàng, dây đai, vết sáng...)
     * cũng lọt vào. Chữ thật thì ML Kit gần như luôn đọc được ít nhất một dòng quanh đó (cùng bóng thoại),
     * còn nét vẽ thì không có dòng OCR nào.
     *
     * "Nằm trong hoặc sát": vùng cột được nới [OCR_NEAR] cỡ chữ mỗi phía, và dòng OCR phải có ít nhất
     * [OCR_MIN_INSIDE] diện tích của chính nó nằm trong vùng đó. Tính theo diện tích CỦA DÒNG nên dòng chữ
     * ngang dài vắt ngang một vệt vẽ dọc hẹp không làm vệt đó được giữ lại.
     *
     * Hệ quả: một cột chữ thật mà xung quanh không có dòng OCR nào (ML Kit mù hoàn toàn ở đó) cũng bị loại.
     */
    fun requireOcrLine(columns: List<TextColumn>, ocrLines: List<Box>, log: ((String) -> Unit)? = null): List<TextColumn> =
        columns.filter { c ->
            val near = OCR_NEAR * c.charSize
            val zone = Box(c.tile.left - near, c.tile.top - near, c.tile.right + near, c.tile.bottom + near)
            val supported = ocrLines.any { ln -> ln.area > 0f && ln.intersectArea(zone) / ln.area >= OCR_MIN_INSIDE }
            if (!supported) {
                log?.invoke("  loại cột box=[${c.tile.left},${c.tile.top},${c.tile.right},${c.tile.bottom}] cỡ chữ=${c.charSize.toInt()}: " +
                    "không có dòng OCR nào trong/sát (nghi nét vẽ)")
            }
            supported
        }

    // ---------------------------------------------------------------- dùng chung

    private fun overlapOfSmaller(a: IntTile, b: IntTile): Float {
        val ix = min(a.right, b.right) - max(a.left, b.left)
        val iy = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (ix <= 0 || iy <= 0) return 0f
        val sa = (a.right - a.left).toLong() * (a.bottom - a.top)
        val sb = (b.right - b.left).toLong() * (b.bottom - b.top)
        return ix.toLong() * iy / min(sa, sb).coerceAtLeast(1L).toFloat()
    }

    /** Mặt nạ điểm sáng ở nửa độ phân giải (một điểm sáng trong ô 2x2 là đủ). */
    private fun buildMask(lum: IntArray, width: Int, hw: Int, hh: Int, threshold: Int): BooleanArray {
        val mask = BooleanArray(hw * hh)
        for (y in 0 until hh) for (x in 0 until hw) {
            val i = (y * 2) * width + x * 2
            mask[y * hw + x] = lum[i] >= threshold || lum[i + 1] >= threshold ||
                lum[i + width] >= threshold || lum[i + width + 1] >= threshold
        }
        return mask
    }

    /**
     * Xoá mọi đoạn sáng liên tục (ngang hoặc dọc) dài >= [minLen] cùng một viền 1 điểm quanh nó:
     * khung tranh, viền giao diện, mảng trắng đặc. Nét chữ thật luôn ngắn hơn nhiều (cỡ một ký tự).
     */
    private fun stripLines(mask: BooleanArray, w: Int, h: Int, minLen: Int) {
        val kill = BooleanArray(w * h)
        for (y in 0 until h) {
            var x = 0
            while (x < w) {
                if (!mask[y * w + x]) { x++; continue }
                var e = x
                while (e < w && mask[y * w + e]) e++
                if (e - x >= minLen) for (k in x until e) kill[y * w + k] = true
                x = e
            }
        }
        for (x in 0 until w) {
            var y = 0
            while (y < h) {
                if (!mask[y * w + x]) { y++; continue }
                var e = y
                while (e < h && mask[e * w + x]) e++
                if (e - y >= minLen) for (k in y until e) kill[k * w + x] = true
                y = e
            }
        }
        for (p in kill.indices) {
            if (!kill[p]) continue
            val px = p % w
            val py = p / w
            for (dy in -1..1) for (dx in -1..1) {
                val nx = px + dx
                val ny = py + dy
                if (nx in 0 until w && ny in 0 until h) mask[ny * w + nx] = false
            }
        }
    }

    /** Giãn (dilate) hoặc co (erode) theo một chiều, bán kính [r]; ngoài biên: giãn coi là tắt, co coi là bật. */
    private fun morph1D(src: BooleanArray, w: Int, h: Int, r: Int, horizontal: Boolean, dilate: Boolean): BooleanArray {
        val out = BooleanArray(w * h)
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val pre = IntArray(len + 1)
        for (l in 0 until lines) {
            for (i in 0 until len) {
                val idx = if (horizontal) l * w + i else i * w + l
                pre[i + 1] = pre[i] + if (src[idx]) 1 else 0
            }
            for (i in 0 until len) {
                val a = max(0, i - r)
                val b = min(len - 1, i + r)
                val cnt = pre[b + 1] - pre[a]
                val v = if (dilate) cnt > 0 else cnt == b - a + 1
                val idx = if (horizontal) l * w + i else i * w + l
                out[idx] = v
            }
        }
        return out
    }

    /** Thành phần liên thông (8 hướng) của [mask] (bị dùng hết), toạ độ quy về ảnh gốc (x2). */
    private fun components(mask: BooleanArray, hw: Int, hh: Int): List<Comp> {
        val queue = IntArray(hw * hh)
        val out = mutableListOf<Comp>()
        for (start in mask.indices) {
            if (!mask[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            mask[start] = false
            var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var maxX = 0; var maxY = 0
            var area = 0
            while (head < tail) {
                val p = queue[head++]
                val px = p % hw
                val py = p / hw
                area++
                if (px < minX) minX = px
                if (px > maxX) maxX = px
                if (py < minY) minY = py
                if (py > maxY) maxY = py
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = px + dx
                    val ny = py + dy
                    if (nx < 0 || ny < 0 || nx >= hw || ny >= hh) continue
                    val n = ny * hw + nx
                    if (mask[n]) { mask[n] = false; queue[tail++] = n }
                }
            }
            out += Comp(minX * 2, minY * 2, (maxX - minX + 1) * 2, (maxY - minY + 1) * 2, area * 4)
        }
        return out
    }
}

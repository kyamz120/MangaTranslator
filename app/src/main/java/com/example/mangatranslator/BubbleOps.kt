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

    // ------------------------------------------------------------------ tách khung bị gộp quá lớn (dịch offline)

    /** Một dòng OCR sạch phải có ít nhất ngần này diện tích (của chính dòng) nằm trong khung thì mới tính là thuộc khung. */
    const val SPLIT_LINE_INSIDE = 0.6f
    /**
     * Hai cột (chữ dọc) hoặc hai dòng (chữ ngang) liền kề chỉ thuộc cùng một bóng thoại nếu chồng nhau ít nhất
     * ngần này (so với cột/dòng ngắn hơn) theo chiều chạy của chữ. Hai cột sát nhau nhưng chồng 0% theo chiều
     * dọc là hai cụm xếp so le (hai câu / hai bóng thoại), không phải hai cột của một câu.
     */
    const val SPLIT_ALONG_OVERLAP = 0.25f
    /**
     * Chỉ tách khi các dòng sạch tìm được trong khung chứa ít nhất ngần này độ dài chữ của khung gốc.
     * Nếu thấp hơn, khung gốc còn chữ mà các lượt sạch không thấy (chỉ lượt OUTLINE đọc được); tách lúc đó
     * sẽ làm mất chữ nên giữ nguyên.
     */
    const val SPLIT_MIN_COVER = 0.6f

    /**
     * Tách các khung chữ bị gộp quá lớn trước khi dịch offline.
     *
     * Lỗi gốc: [dedupe] giữ ứng viên điểm cao nhất, và ứng viên đó có thể là một khối do lượt OUTLINE ghép nhầm
     * nhiều cụm chữ khác nhau (kể cả chữ ngang lẫn chữ dọc) thành MỘT khung, với chữ đọc sai và trộn lẫn các cột.
     * Dịch nguyên khung đó thì bản dịch trộn chữ của nhiều câu.
     *
     * Cách làm: với mỗi khung trong [items], lấy các dòng OCR sạch [lines] (từng dòng = một cột chữ dọc hoặc một
     * dòng ngang, đã khử trùng, từ các lượt nguyên ảnh + ENHANCED) nằm trong khung, rồi gom lại bằng [sameBubble]:
     * khác hướng chữ, cách nhau quá [MERGE_GAP] cỡ chữ, hoặc không chồng nhau theo chiều chữ thì là cụm khác.
     * Từ 2 cụm trở lên thì thay khung đó bằng mỗi cụm một khung (chữ ghép lại từ chính các dòng sạch). Khung chỉ
     * có 0-1 cụm, hoặc không đủ chữ sạch để thay thế ([SPLIT_MIN_COVER]), được giữ nguyên.
     * Mỗi dòng chỉ dùng cho một khung (dòng đã tách xong không bị khung sau lấy lại).
     */
    fun splitMerged(
        items: List<TextBubble>, lines: List<TextBubble>, log: ((String) -> Unit)? = null
    ): List<TextBubble> {
        val taken = BooleanArray(lines.size)
        val out = ArrayList<TextBubble>()
        for (b in items) {
            val idx = lines.indices.filter { i ->
                val r = lines[i].rect
                !taken[i] && r.area > 0f && b.rect.intersectArea(r) / r.area >= SPLIT_LINE_INSIDE
            }
            if (idx.size < 2) { out += b; continue }
            val groups = clusterLines(idx.map { lines[it] })
            if (groups.size < 2) { out += b; continue }
            val cover = groups.sumOf { g -> g.sumOf { it.text.length } }
            if (cover < SPLIT_MIN_COVER * b.text.length) {
                log?.invoke("  giữ nguyên khung ${b.rect} (${groups.size} cụm nhưng chữ sạch chỉ $cover/${b.text.length} ký tự)")
                out += b; continue
            }
            idx.forEach { taken[it] = true }
            val parts = groups.map { joinLines(it) }
            log?.invoke("  tách khung ${b.rect} \"${b.text.take(16)}\" thành ${parts.size} khung:")
            parts.forEach { log?.invoke("    → ${it.rect} ${if (it.vertical) "DỌC" else "NGANG"} \"${it.text}\"") }
            out += parts
        }
        return out
    }

    // ------------------------------------------------------------------ loại vùng Gemini đọc lặp + chữ Hán sót trong bản dịch

    /** So khớp mờ chỉ áp dụng khi chữ Gemini đọc của vùng bị xét dài ít nhất ngần này ký tự (tránh nhầm câu ngắn giống nhau). */
    const val ECHO_MIN_FUZZY = 6
    /** Tỉ lệ cụm 3 ký tự của vùng bị xét nằm trong vùng kề bên để coi là "lặp lại" (>= 80%). */
    const val ECHO_COVER = 0.8f

    /**
     * Hai vùng sát nhau mà chữ Gemini đọc của vùng này nằm trong vùng kia thì bỏ vùng ngắn hơn (trùng hệt nhau
     * thì bỏ vùng sau). "Nằm trong" gồm cả:
     *  - nằm trọn (chuỗi con), ví dụ một cột bị lặp trong khối lớn hơn;
     *  - nằm gần trọn: >= [ECHO_COVER] số cụm 3 ký tự của vùng ngắn có mặt trong vùng dài ([ECHO_MIN_FUZZY] ký tự
     *    trở lên). Đây là trường hợp Gemini đọc từ ảnh cắt lấn sang bóng thoại bên cạnh rồi thêm/bớt vài ký tự
     *    ("络……" + câu của bóng kề + câu đó lặp lại lần nữa), nên không còn là chuỗi con đúng nghĩa.
     */
    fun dropEchoes(
        items: List<Pair<TextBubble, String>>, log: ((String) -> Unit)? = null
    ): List<Pair<TextBubble, String>> {
        fun norm(t: String) = t.filter { it.isLetterOrDigit() }
        val keys = items.map { norm(it.first.text) }
        val drop = BooleanArray(items.size)
        for (i in items.indices) for (j in items.indices) {
            if (i == j || drop[j] || keys[i].length < 3 || keys[i].length > keys[j].length) continue
            if (keys[i].length == keys[j].length && i < j) continue
            val a = items[i].first; val b = items[j].first
            val near = max(a.charSize, b.charSize) * 1.5f
            val ra = Box(a.rect).also { it.inset(-near, -near) }
            if (!ra.intersects(b.rect)) continue
            val exact = keys[j].contains(keys[i])
            val fuzzy = !exact && keys[i].length >= ECHO_MIN_FUZZY && gramCoverage(keys[i], keys[j]) >= ECHO_COVER
            if (exact || fuzzy) {
                drop[i] = true
                log?.invoke("  vùng lặp: ${a.rect} \"${keys[i].take(14)}\" đã nằm ${if (exact) "trọn" else "gần trọn"} trong ${b.rect}")
                break
            }
        }
        return items.filterIndexed { i, _ -> !drop[i] }
    }

    /** Tỉ lệ cụm 3 ký tự liên tiếp của [small] có mặt trong [big]. */
    private fun gramCoverage(small: String, big: String): Float {
        val grams = (0..small.length - 3).map { small.substring(it, it + 3) }
        if (grams.isEmpty()) return 0f
        return grams.count { big.contains(it) }.toFloat() / grams.size
    }

    /** Có chữ Hán hoặc Kana (hiragana/katakana) lẫn trong [s] không. Dấu câu CJK như 「」…、 KHÔNG tính. */
    fun hasCjk(s: String): Boolean = s.any { c ->
        c in '\u3400'..'\u9FFF' || c in '\uF900'..'\uFAFF' || c in '\u3041'..'\u30FF'
    }

    // ------------------------------------------------------------------ loại biểu tượng giao diện (mũi tên, nút menu...)

    /** Dải sát mép TRÊN màn hình (tỉ lệ chiều cao) coi là thanh trạng thái / thanh công cụ của ứng dụng đọc truyện. */
    const val UI_TOP_FRAC = 0.06f
    /** Từ đây trở xuống (tỉ lệ chiều cao) là thanh điều hướng của ứng dụng đọc truyện (mũi tên, menu, trang chủ...). */
    const val UI_BOTTOM_FRAC = 0.88f
    /**
     * ML Kit hay đọc các biểu tượng (←, →, ☰, nhà...) thành MỘT ký tự giống chữ Hán/Nhật: "个", "三", "一"...
     * Khi ra hai ký tự thì chỉ coi là biểu tượng nếu cả hai thuộc nhóm nét đơn giản này.
     */
    private const val ICON_GLYPHS = "个三一二十口回人入凵囗〇○"

    /**
     * Khung này có phải biểu tượng giao diện không: nằm trọn trong dải mép trên/dưới màn hình ([UI_TOP_FRAC],
     * [UI_BOTTOM_FRAC]), chỉ có 0-1 ký tự (hoặc 2 ký tự nét đơn giản) và nhỏ cỡ một ký tự.
     * Chữ truyện nhiều ký tự ở sát mép (kể cả hai chữ như "哦哦") KHÔNG bị loại.
     */
    fun isUiIcon(b: TextBubble, screenH: Int): Boolean {
        val inStrip = b.rect.top >= screenH * UI_BOTTOM_FRAC || b.rect.bottom <= screenH * UI_TOP_FRAC
        if (!inStrip) return false
        val glyphs = b.text.filter { it.isLetterOrDigit() }
        val tiny = glyphs.length <= 1 || (glyphs.length == 2 && glyphs.all { it in ICON_GLYPHS })
        return tiny && max(b.rect.width, b.rect.height) <= 3f * max(b.charSize, 1f)
    }

    /** Bỏ các biểu tượng giao diện ([isUiIcon]) khỏi danh sách khung, ghi log từng khung bị bỏ. */
    fun dropUiIcons(items: List<TextBubble>, screenH: Int, log: ((String) -> Unit)? = null): List<TextBubble> =
        items.filter { b ->
            val icon = isUiIcon(b, screenH)
            if (icon) log?.invoke("  bỏ biểu tượng giao diện ${b.rect} \"${b.text}\"")
            !icon
        }

    /** Hai dòng OCR chồng lên nhau ít nhất ngần này (so với dòng nhỏ hơn) là cùng một chữ được đọc hai lần. */
    const val SPLIT_SAME_TEXT_OVERLAP = 0.10f
    /** Dòng dài hơn rộng ít nhất ngần này lần thì coi là hướng rõ rệt (hàng ngang / cột dọc), còn lại là chưa rõ. */
    private const val ORIENT_RATIO = 1.8f

    /** 1 = hàng ngang rõ rệt, -1 = cột dọc rõ rệt, 0 = chưa rõ (gần vuông, vd một ký tự). */
    private fun orient(r: Box): Int = when {
        r.width >= ORIENT_RATIO * r.height -> 1
        r.height >= ORIENT_RATIO * r.width -> -1
        else -> 0
    }

    /**
     * Hai dòng OCR có thuộc cùng một bóng thoại không (xem [SPLIT_ALONG_OVERLAP], [MERGE_GAP]).
     *
     * Hướng chữ lấy từ HÌNH DẠNG của từng dòng chứ không từ cờ DỌC/NGANG của khối: ML Kit hay đọc chữ dọc
     * thành các HÀNG ngang cắt ngang qua các cột (vd "锻好既", "炼歹然"), và các lượt quét khác nhau cho ra cả hai
     * kiểu đọc của cùng một bóng thoại. Vì vậy:
     *  - hai dòng chồng lên nhau (cùng một chữ bị đọc hai kiểu) luôn là cùng cụm;
     *  - hai cột dọc kề nhau phải chồng nhau theo chiều dọc; hai hàng ngang kề nhau phải chồng nhau theo chiều ngang;
     *  - một hàng ngang rõ rệt và một cột dọc rõ rệt mà không chồng nhau thì là hai cụm khác;
     *  - các trường hợp còn lại (có dòng gần vuông) chỉ cần chồng nhau theo một chiều nào đó.
     * Trong mọi trường hợp khe hở giữa hai dòng không quá [MERGE_GAP] cỡ chữ ở cả hai trục.
     */
    internal fun sameBubble(a: TextBubble, b: TextBubble): Boolean {
        val ra = a.rect; val rb = b.rect
        val smaller = min(ra.area, rb.area)
        if (smaller > 0f && ra.intersectArea(rb) / smaller >= SPLIT_SAME_TEXT_OVERLAP) return true
        val gap = max(a.charSize, b.charSize) * MERGE_GAP
        val gapX = max(ra.left, rb.left) - min(ra.right, rb.right)
        val gapY = max(ra.top, rb.top) - min(ra.bottom, rb.bottom)
        if (gapX > gap || gapY > gap) return false
        val okY = min(ra.bottom, rb.bottom) - max(ra.top, rb.top) >= SPLIT_ALONG_OVERLAP * min(ra.height, rb.height)
        val okX = min(ra.right, rb.right) - max(ra.left, rb.left) >= SPLIT_ALONG_OVERLAP * min(ra.width, rb.width)
        val oa = orient(ra); val ob = orient(rb)
        return when {
            oa == -1 && ob == -1 -> okY          // hai cột dọc kề nhau
            oa == 1 && ob == 1 -> okX            // hai hàng ngang chồng lên nhau
            oa != 0 && ob != 0 -> false          // một hàng ngang, một cột dọc, không chồng nhau
            else -> okX || okY
        }
    }

    private fun clusterLines(ls: List<TextBubble>): List<List<TextBubble>> {
        val parent = IntArray(ls.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (i in ls.indices) for (j in i + 1 until ls.size) if (sameBubble(ls[i], ls[j])) parent[root(i)] = root(j)
        return ls.indices.groupBy { root(it) }.values.map { g -> g.map { ls[it] } }
    }

    /** Ghép các dòng của một cụm thành một khung: cột dọc đọc phải→trái, dòng ngang đọc trên→dưới. */
    private fun joinLines(g: List<TextBubble>): TextBubble {
        // Cờ dọc/ngang lấy theo số đông các dòng; thứ tự đọc theo hình dạng thật: cột dọc phải→trái, hàng ngang trên→dưới
        val vertical = g.count { it.vertical } * 2 >= g.size
        val tallLines = g.count { it.rect.height > it.rect.width } * 2 >= g.size
        val sorted = if (tallLines) g.sortedByDescending { it.rect.centerX } else g.sortedBy { it.rect.top }
        val rect = Box(sorted[0].rect).apply { sorted.forEach { union(it.rect) } }
        val totalLen = g.sumOf { it.text.length }.coerceAtLeast(1)
        return TextBubble(
            rect, sorted.joinToString("") { it.text }, vertical,
            g.map { it.charSize }.average().toFloat(),
            g.sumOf { (it.confidence * it.text.length).toDouble() }.toFloat() / totalLen
        )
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

package com.example.mangatranslator

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlin.math.min

/**
 * OCR tiếng Nhật nhiều lượt để không sót chữ:
 *  - Lượt 1: nguyên ảnh chụp.
 *  - Các lượt sau: cắt ảnh thành ô chồng lên nhau, phóng to rồi tiền xử lý ngầm (xem [ImagePrep]):
 *      ENHANCED : xám + căng mức sáng + tương phản/độ sáng.
 *      OUTLINE  : chỉ giữ viền trắng của chữ (chữ đen viền trắng) thành nét đen trên nền trắng,
 *                 xoá nền tranh nhiễu. Hiệu quả nhất với chữ viền trắng, độ phân giải thấp.
 *      INVERTED : bản đảo màu của ENHANCED (tuỳ chọn, cho chữ trắng trên nền tối).
 *    Ảnh tiền xử lý chỉ để OCR; bản dịch vẫn vẽ lên ảnh màn hình gốc (toạ độ được quy về ảnh gốc).
 * Kết quả các lượt được khử trùng rồi gộp lại (xem [BubbleOps]).
 */
class JapaneseOcr(val debug: DebugDump? = null, private val source: String = "ja") {
    /** Chọn bộ nhận dạng theo ngôn ngữ truyện: bộ tiếng Nhật đọc sai nhiều chữ Hán giản thể. */
    private val recognizer =
        if (source == "zh") TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        else TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())

    /** Cỡ chữ tối thiểu: chữ Trung trong bóng thoại thường nhỏ hơn nên hạ ngưỡng. */
    private val minCharSize get() = if (source == "zh") MIN_CHAR_SIZE_ZH else MIN_CHAR_SIZE

    private enum class Variant { ORIGINAL, ENHANCED, OUTLINE, INVERTED }

    /**
     * Khung ML Kit của lần [recognize] gần nhất sau khi đã tách các khung bị gộp quá lớn
     * (xem [BubbleOps.splitMerged]): nhiều cụm chữ khác nhau dính làm một khung, chữ trộn giữa các cột.
     * Cả dịch offline lẫn chế độ Gemini kết hợp đều dùng danh sách này làm khung vẽ, vì khung ML Kit ôm sát
     * chữ thật (khối cột hình học có thể to hơn chữ, lệch khỏi chữ hoặc nối nhiều bóng thoại làm một).
     */
    private var lastUnits: List<TextBubble> = emptyList()

    /** Khung dùng để dịch offline: các khung ML Kit đã tách của lần quét gần nhất, xếp theo thứ tự đọc. */
    fun offlineBubbles(): List<TextBubble> {
        val out = BubbleOps.readingOrder(lastUnits)
        debug?.line("=== Dịch offline: dùng ${out.size} khung ML Kit đã tách ===")
        return out
    }

    /**
     * @param columnBlocks true (chế độ Gemini kết hợp): các cột chữ dọc tự tìm được ([ColumnFinder]) được
     *   dùng trực tiếp làm khung, dù ML Kit có đọc được chữ hay không; chữ ML Kit đọc được chỉ làm gợi ý.
     *   Việc này không phụ thuộc vào ML Kit nhận ra chữ dọc.
     */
    suspend fun recognize(bitmap: Bitmap, columnBlocks: Boolean = false): List<TextBubble> {
        debug?.begin()
        debug?.line("Ngôn ngữ truyện: ${if (source == "zh") "Trung giản thể (ML Kit Chinese)" else "Nhật (ML Kit Japanese)"}")
        debug?.line("Ảnh chụp ${bitmap.width}x${bitmap.height}; chế độ ${if (columnBlocks) "KẾT HỢP (khung theo cột)" else "ML Kit"}")
        debug?.saveBitmap("00-screen", bitmap)
        val all = mutableListOf<TextBubble>()
        // Kết quả các lượt "sạch" (nguyên ảnh + ENHANCED): dùng làm ứng viên mở rộng khung (xem BubbleOps.growVertical).
        // Lượt OUTLINE/INVERTED nhiều rác nên không dùng để nới khung.
        val clean = mutableListOf<TextBubble>()
        // Từng dòng chữ OCR (toạ độ ảnh chụp) của mọi khối đã qua bộ lọc: ColumnFinder đòi mỗi cột phải có dòng
        // nào đó nằm trong/sát nó, để loại các vùng nét vẽ hình học giống cột chữ.
        val ocrLines = mutableListOf<Box>()
        // Từng dòng OCR (một cột dọc / một dòng ngang) của các lượt sạch, kèm chữ: dùng để tách khung bị gộp quá lớn.
        val cleanLines = mutableListOf<TextBubble>()
        timed("full-original") { scan(bitmap, null, Variant.ORIGINAL, "full-original", lineSink = ocrLines, lineBubbles = cleanLines) }.let { all += it; clean += it }
        for ((i, tile) in BubbleOps.tiles(bitmap.width, bitmap.height).withIndex()) {
            timed("tile$i-enhanced") { scan(bitmap, tile, Variant.ENHANCED, "tile$i-enhanced", lineSink = ocrLines, lineBubbles = cleanLines) }.let { all += it; clean += it }
            if (OUTLINE_PASS) all += timed("tile$i-outline") { scan(bitmap, tile, Variant.OUTLINE, "tile$i-outline", lineSink = ocrLines) }
            if (INVERTED_PASS) all += timed("tile$i-inverted") { scan(bitmap, tile, Variant.INVERTED, "tile$i-inverted", lineSink = ocrLines) }
        }

        var columns = emptyList<TextColumn>()
        if (COLUMN_OCR || columnBlocks) {
            debug?.line("=== ${ocrLines.size} dòng OCR dùng để kiểm tra cột ===")
            columns = ColumnFinder.find(
                ImagePrep.luminance(pixelsOf(bitmap)), bitmap.width, bitmap.height, OUTLINE_THRESHOLD, MAX_COLUMNS,
                ocrLines = ocrLines, log = { s -> debug?.line(s) }
            )
            debug?.line("=== Tìm thấy ${columns.size} cột chữ dọc (mỗi cột có dòng OCR trong/sát) ===")
            columns.forEachIndexed { i, c ->
                debug?.line("  cột$i box=[${c.tile.left},${c.tile.top},${c.tile.right},${c.tile.bottom}] cỡ chữ=${c.charSize.toInt()}")
            }
            debug?.saveAnnotated("01-columns", bitmap, columns.mapIndexed { i, c ->
                "c$i" to Box(c.tile.left.toFloat(), c.tile.top.toFloat(), c.tile.right.toFloat(), c.tile.bottom.toFloat())
            })
        }
        if (COLUMN_OCR) {
            for ((i, c) in columns.withIndex()) {
                val colScale = (COLUMN_GLYPH_PX / c.charSize).coerceIn(1f, 3f)
                all += timed("col$i") { scan(bitmap, c.tile, Variant.OUTLINE, "col$i", colScale, 1) }
            }
        }

        // Mở rộng khung chữ dọc (lấy lại cột nhỏ / ký tự cuối cột bị bản thắng bỏ sót) chỉ ở chế độ kết hợp,
        // nơi chữ OCR chỉ là gợi ý và Gemini đọc lại từ ảnh cắt; các chế độ khác giữ nguyên hành vi cũ.
        val growOn = GROW_BOXES && columnBlocks
        val growLines = mutableListOf<String>()
        val mlkit = BubbleOps.finish(all, growFrom = if (growOn) clean else null, log = { s -> growLines.add(s) })
        debug?.line("=== OCR ML Kit: ${mlkit.size} khung từ ${all.size} khối sau các lượt ===")
        mlkit.forEach { debug?.line("  ${fmt(it)}") }
        growLines.forEach { debug?.line(it) }

        // Tách khung ML Kit bị gộp quá lớn, dựa trên các dòng OCR sạch (từng cột / dòng) nằm trong khung.
        val lines = BubbleOps.dedupe(cleanLines)
        debug?.line("=== Tách khung bị gộp: ${mlkit.size} khung ML Kit, ${lines.size} dòng OCR sạch làm chứng ===")
        val split = BubbleOps.splitMerged(mlkit, lines) { s -> debug?.line(s) }
        debug?.line("  → ${split.size} khung (${split.size - mlkit.size} khung thêm do tách)")
        // Biểu tượng giao diện (mũi tên, nút menu ở thanh điều hướng) bị ML Kit đọc thành 1 ký tự: bỏ cho mọi chế độ.
        val units = BubbleOps.dropUiIcons(split, bitmap.height) { s -> debug?.line(s) }
        lastUnits = units

        val result = if (columnBlocks) assembleBlocks(units, columns, bitmap.height) else units
        if (columnBlocks) {
            debug?.line("=== KHUNG GỬI CHO GEMINI (${result.size}) ===")
            result.forEachIndexed { i, b -> debug?.line("  #${i + 1} ${fmt(b)}") }
        }
        debug?.saveAnnotated("99-final-boxes", bitmap, result.mapIndexed { i, b -> "#${i + 1}" to b.rect })
        return result
    }

    /**
     * Khung chế độ kết hợp = các khung ML Kit (đã tách khung gộp, ôm sát chữ thật, chữ OCR làm gợi ý) cộng
     * với những khối cột mà ML Kit KHÔNG thấy chữ nào (chữ to, chữ cách điệu...), để Gemini đọc từ ảnh cắt.
     *
     * Khối cột không còn dùng làm khung vẽ ở chỗ ML Kit đã có chữ: khối cột nối chuỗi các cột kề nhau nên có thể
     * thành một khung khổng lồ trùm nhiều bóng thoại (chữ bị trộn), hoặc lệch khỏi chữ thật nên bản dịch
     * không che hết chữ gốc. Khối cột nào chứa/đè lên một khung ML Kit (>= [HINT_OVERLAP]) thì bỏ.
     */
    private fun assembleBlocks(units: List<TextBubble>, columns: List<TextColumn>, screenH: Int): List<TextBubble> {
        val blocks = joinColumns(columns)
        val extra = blocks.filter { b ->
            units.none { u -> BubbleOps.overlapRatio(u.rect, b.rect) >= HINT_OVERLAP } && !BubbleOps.isUiIcon(b, screenH)
        }
        debug?.line("  khối cột: ${blocks.size} khối, giữ ${extra.size} khối ở chỗ ML Kit không thấy chữ, bỏ ${blocks.size - extra.size} khối đã có chữ ML Kit")
        // Chữ bị cắt ở mép dưới màn hình thì bỏ, lần cuộn sau sẽ dịch đủ
        return BubbleOps.readingOrder(mergeAdjacent((units + extra).filter { it.rect.bottom < screenH - 2 }))
    }

    /**
     * Gộp các khung chữ DỌC sát nhau (khe <= [ADJ_GAP] cỡ chữ), cùng dải dọc (chồng nhau >= [ADJ_VOVERLAP]
     * chiều cao khung ngắn hơn) và đều hẹp cỡ một vài cột: đó là các cột của cùng một bóng thoại bị tách thành
     * nhiều khung (ML Kit chỉ đọc 1-2 cột mỗi lần). Khối rộng (cả bóng thoại nhiều cột) không bị gộp thêm.
     */
    private fun mergeAdjacent(items: List<TextBubble>): List<TextBubble> {
        val parent = IntArray(items.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (i in items.indices) for (j in i + 1 until items.size) {
            val a = items[i]; val b = items[j]
            if (!a.vertical || !b.vertical) continue
            val cs = maxOf(a.charSize, b.charSize)
            if (a.rect.width > ADJ_MAX_WIDTH * cs || b.rect.width > ADJ_MAX_WIDTH * cs) continue
            val hGap = maxOf(a.rect.left, b.rect.left) - minOf(a.rect.right, b.rect.right)
            val vOverlap = minOf(a.rect.bottom, b.rect.bottom) - maxOf(a.rect.top, b.rect.top)
            val shorter = minOf(a.rect.height, b.rect.height)
            if (hGap <= ADJ_GAP * cs && vOverlap >= ADJ_VOVERLAP * shorter) parent[root(i)] = root(j)
        }
        return items.indices.groupBy { root(it) }.values.map { g ->
            if (g.size == 1) items[g[0]] else {
                val members = g.map { items[it] }
                val rect = Box(members[0].rect)
                for (m in members) rect.union(m.rect)
                val ordered = if (BubbleOps.RIGHT_TO_LEFT) members.sortedByDescending { it.rect.centerX }
                              else members.sortedBy { it.rect.centerX }
                TextBubble(rect, ordered.joinToString("") { it.text }, true,
                    members.map { it.charSize }.average().toFloat(), members.maxOf { it.confidence })
            }
        }
    }

    /**
     * Gộp các cột của cùng một đoạn thoại: cột kế nhau theo chiều ngang (cách nhau không quá [COLUMN_JOIN_GAP]
     * cỡ chữ, tính cả khoảng furigana ở giữa) VÀ cùng nằm trong một dải dọc (chồng nhau >= 25% chiều cao cột ngắn hơn).
     * Điều kiện dải dọc ngăn gộp nhầm các bóng thoại khác khung tranh nằm lệch nhau.
     */
    private fun joinColumns(columns: List<TextColumn>): List<TextBubble> {
        val parent = IntArray(columns.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (i in columns.indices) for (j in i + 1 until columns.size) {
            val a = columns[i]; val b = columns[j]
            val hGap = maxOf(a.tile.left, b.tile.left) - minOf(a.tile.right, b.tile.right)
            val vOverlap = minOf(a.tile.bottom, b.tile.bottom) - maxOf(a.tile.top, b.tile.top)
            val shorter = minOf(a.tile.height, b.tile.height)
            if (hGap <= COLUMN_JOIN_GAP * maxOf(a.charSize, b.charSize) && vOverlap >= 0.25f * shorter) {
                parent[root(i)] = root(j)
            }
        }
        return columns.indices.groupBy { root(it) }.values.map { g ->
            val rect = Box(columns[g[0]].tile.left.toFloat(), columns[g[0]].tile.top.toFloat(),
                columns[g[0]].tile.right.toFloat(), columns[g[0]].tile.bottom.toFloat())
            for (k in g) rect.union(Box(columns[k].tile.left.toFloat(), columns[k].tile.top.toFloat(),
                columns[k].tile.right.toFloat(), columns[k].tile.bottom.toFloat()))
            TextBubble(rect, "", true, g.map { columns[it].charSize }.average().toFloat(), 0f)
        }
    }

    private suspend fun <T> timed(label: String, block: suspend () -> T): T {
        val t0 = System.currentTimeMillis()
        val r = block()
        debug?.line("  ($label: ${System.currentTimeMillis() - t0} ms)")
        return r
    }

    /** Toàn bộ điểm ảnh ARGB của [b]; qua một bản sao phần mềm phòng khi bitmap là loại phần cứng. */
    private fun pixelsOf(b: Bitmap): IntArray {
        val soft = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        val px = IntArray(soft.width * soft.height)
        soft.getPixels(px, 0, soft.width, 0, 0, soft.width, soft.height)
        if (soft !== b) soft.recycle()
        return px
    }

    private fun fmt(b: TextBubble) =
        "box=[${b.rect.left.toInt()},${b.rect.top.toInt()},${b.rect.right.toInt()},${b.rect.bottom.toInt()}] " +
            "${if (b.vertical) "DỌC" else "NGANG"} cỡ=${b.charSize.toInt()} tin cậy=${"%.2f".format(b.confidence)} \"${b.text}\""

    fun close() = recognizer.close()

    private suspend fun scan(
        src: Bitmap, tile: IntTile?, variant: Variant, label: String,
        scaleOverride: Float? = null, roundsOverride: Int? = null,
        lineSink: MutableList<Box>? = null, lineBubbles: MutableList<TextBubble>? = null
    ): List<TextBubble> {
        val region = tile ?: IntTile(0, 0, src.width, src.height)
        val scale = scaleOverride ?: if (variant == Variant.ORIGINAL) 1f else scaleFor(region)
        val image = if (variant == Variant.ORIGINAL && tile == null) src
                    else prepare(src, region, scale, variant)
        // Lượt OUTLINE chạy nhiều vòng: ML Kit chỉ chịu đọc 1-2 cột dọc mỗi lần, nên sau mỗi vòng
        // xoá (tô nền) các dòng đã đọc được rồi đọc lại để các cột còn lại lộ ra.
        val rounds = roundsOverride ?: if (variant == Variant.OUTLINE) OUTLINE_ROUNDS else 1
        val strict = variant != Variant.ORIGINAL
        val acc = mutableListOf<TextBubble>()
        try {
            if (debug != null && image !== src) debug.saveBitmap(label, image, jpeg = variant != Variant.OUTLINE)
            for (round in 0 until rounds) {
                val result = recognizer.process(InputImage.fromBitmap(image, 0)).await()
                debug?.line("--- $label vòng ${round + 1} (vùng ${region.left},${region.top}-${region.right},${region.bottom}, phóng ${"%.2f".format(scale)}x) ML Kit trả ${result.textBlocks.size} khối ---")
                if (debug != null) for (blk in result.textBlocks) for (ln in blk.lines) {
                    debug.line("  dòng box=${ln.boundingBox?.toShortString()} conf=${"%.2f".format(ln.confidence)} \"${ln.text}\"")
                }
                val found = toBubbles(result, region, scale, strict, lineSink, lineBubbles)
                debug?.line("  → giữ ${found.size} khung")
                acc += found
                if (rounds == 1) break
                val rects = erasableLines(result)
                if (rects.isEmpty()) break
                val paint = Paint().apply { color = if (OUTLINE_WHITE_ON_BLACK) Color.BLACK else Color.WHITE }
                val canvas = Canvas(image)
                for (r in rects) canvas.drawRect(
                    (r.left - 3).toFloat(), (r.top - 3).toFloat(), (r.right + 3).toFloat(), (r.bottom + 3).toFloat(), paint
                )
            }
            return BubbleOps.mergeNearby(acc)
        } finally {
            if (image !== src) image.recycle()
        }
    }

    /** Các dòng chữ Nhật đã đọc được (đủ tin cậy) để tô nền đi ở vòng OUTLINE kế tiếp. */
    private fun erasableLines(result: Text): List<Rect> {
        val out = mutableListOf<Rect>()
        for (block in result.textBlocks) for (line in block.lines) {
            val box = line.boundingBox ?: continue
            if (line.text.length < 2 || !JP_REGEX.containsMatchIn(line.text)) continue
            if (line.confidence in 0.0001f..MIN_CONF_EXTRA) continue
            out += box
        }
        return out
    }

    /** Xám → căng mức sáng → tương phản/độ sáng. */
    private fun enhance(gray: IntArray): IntArray =
        ImagePrep.contrastBrightness(ImagePrep.autoLevels(gray, LEVEL_LOW, LEVEL_HIGH), CONTRAST, BRIGHTNESS)

    private fun scaleFor(r: IntTile): Float =
        min(MAX_SCALE, MAX_SIDE / maxOf(r.width, r.height).toFloat()).coerceAtLeast(1f)

    /**
     * Cắt vùng [r], phóng to [scale] lần, rồi tiền xử lý theo [variant]:
     * OUTLINE: cắt ngưỡng sáng cố định; ENHANCED/INVERTED: xám → căng mức sáng → tương phản/độ sáng.
     */
    private fun prepare(src: Bitmap, r: IntTile, scale: Float, variant: Variant): Bitmap {
        val w = (r.width * scale).toInt().coerceAtLeast(1)
        val h = (r.height * scale).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        Canvas(out).drawBitmap(src, Rect(r.left, r.top, r.right, r.bottom), Rect(0, 0, w, h), paint)

        val pixels = IntArray(w * h)
        out.getPixels(pixels, 0, w, 0, 0, w, h)
        val gray = ImagePrep.luminance(pixels)
        val lum = when (variant) {
            // Tách viền: cắt ngưỡng cố định trên độ sáng gốc (tương đương PTS: Brightness -100, Contrast 100, Legacy).
            // Không căng mức sáng / tăng tương phản trước đó, vì sẽ đẩy nền hạt lên qua ngưỡng.
            Variant.OUTLINE -> {
                val mask = ImagePrep.isolateBright(gray, OUTLINE_THRESHOLD)   // viền trắng → đen, nền → trắng
                if (OUTLINE_WHITE_ON_BLACK) ImagePrep.invert(mask) else mask
            }
            Variant.INVERTED -> ImagePrep.invert(enhance(gray))
            else -> enhance(gray)
        }
        out.setPixels(ImagePrep.toArgb(lum), 0, w, 0, 0, w, h)
        return out
    }

    /**
     * Đổi kết quả ML Kit sang [TextBubble], quy toạ độ về ảnh chụp gốc.
     * [lineSink] (nếu có) nhận khung từng dòng chữ Nhật/Trung của các khối được giữ lại, cũng ở toạ độ ảnh gốc.
     */
    private fun toBubbles(
        result: Text, region: IntTile, scale: Float, strict: Boolean,
        lineSink: MutableList<Box>? = null, lineBubbles: MutableList<TextBubble>? = null
    ): List<TextBubble> {
        val bubbles = mutableListOf<TextBubble>()
        for (block in result.textBlocks) {
            val box = block.boundingBox ?: continue
            val lines = block.lines.filter { it.boundingBox != null }
            if (lines.isEmpty()) continue

            val vertical = isVertical(lines, box)
            // Chữ dọc: đọc cột từ phải sang trái. Chữ ngang: từ trên xuống.
            val ordered = if (vertical) lines.sortedByDescending { it.boundingBox!!.centerX() }
                          else lines.sortedBy { it.boundingBox!!.top }
            // Bỏ furigana (dòng kana ngắn, nhỏ hơn hẳn dòng chính) khỏi nội dung; khung chữ vẫn bao cả furigana để che chữ gốc
            val kept = dropFurigana(ordered, vertical)
            val text = cleanup(kept.joinToString("") { it.text }, vertical)
            if (text.isBlank() || !JP_REGEX.containsMatchIn(text)) continue
            // Chữ giao diện (m.facebook.com, "571", "018"...) lẫn vài ký tự giống chữ Nhật:
            // bỏ nếu chữ Latin nhiều hơn chữ Nhật, có Latin mà chữ Nhật dưới 3 ký tự, hoặc có số mà chỉ 1 chữ Nhật ("第377話" vẫn giữ)
            val jp = text.count { JP_REGEX.matches(it.toString()) }
            val latin = text.count { it in 'A'..'Z' || it in 'a'..'z' }
            val digits = text.count { it in '0'..'9' }
            if (latin > jp || (latin > 0 && jp < 3 && latin + digits >= jp) || (digits > 0 && jp < 2)) continue

            // Độ tin cậy trung bình theo độ dài dòng (0 = ML Kit không báo → dùng mặc định)
            var confSum = 0f; var lenSum = 0
            for (l in kept) {
                if (l.confidence > 0f) { confSum += l.confidence * l.text.length; lenSum += l.text.length }
            }
            val confidence = if (lenSum > 0) confSum / lenSum else 0.7f

            // Các lượt phụ dễ sinh rác trên nền tranh: lọc chặt hơn
            if (strict && (text.length < 2 || confidence < MIN_CONF_EXTRA)) continue

            val sizes = kept.map { lineSize(it, vertical) }.sorted()
            val charSize = sizes[sizes.size / 2] / scale
            // Chữ quá nhỏ (nút, biểu tượng, furigana lẻ loi) không phải lời thoại
            if (charSize < minCharSize) continue
            val rect = Box(
                box.left / scale + region.left, box.top / scale + region.top,
                box.right / scale + region.left, box.bottom / scale + region.top
            )
            bubbles += TextBubble(rect, text, vertical, charSize, confidence)
            // Từng dòng của khối đã được giữ (kèm chữ + độ tin cậy riêng) để sau này tách khung bị gộp.
            if (lineBubbles != null) for (l in kept) {
                val lb = l.boundingBox ?: continue
                val lt = cleanup(l.text, vertical)
                if (!JP_REGEX.containsMatchIn(lt)) continue
                lineBubbles += TextBubble(
                    Box(
                        lb.left / scale + region.left, lb.top / scale + region.top,
                        lb.right / scale + region.left, lb.bottom / scale + region.top
                    ),
                    lt, vertical, lineSize(l, vertical) / scale,
                    if (l.confidence > 0f) l.confidence else 0.7f
                )
            }
            if (lineSink != null) for (l in kept) {
                val lb = l.boundingBox ?: continue
                if (!JP_REGEX.containsMatchIn(l.text)) continue
                lineSink += Box(
                    lb.left / scale + region.left, lb.top / scale + region.top,
                    lb.right / scale + region.left, lb.bottom / scale + region.top
                )
            }
        }
        return bubbles
    }

    private fun lineSize(l: Text.Line, vertical: Boolean): Int =
        if (vertical) l.boundingBox!!.width() else l.boundingBox!!.height()

    /**
     * Furigana: dòng ngắn (<= 6 ký tự), toàn kana, nhỏ hơn [FURIGANA_RATIO] lần dòng lớn nhất của khối.
     * Nếu bỏ hết thì giữ nguyên (khối chỉ có chữ nhỏ thì để bộ lọc cỡ chữ quyết định).
     */
    private fun dropFurigana(lines: List<Text.Line>, vertical: Boolean): List<Text.Line> {
        if (lines.size < 2 || source == "zh") return lines
        val maxSize = lines.maxOf { lineSize(it, vertical) }
        val kept = lines.filter {
            val small = lineSize(it, vertical) < maxSize * FURIGANA_RATIO
            !(small && it.text.length <= 6 && it.text.all { c -> c in '\u3040'..'\u30ff' || c == '。' || c == '、' })
        }
        return kept.ifEmpty { lines }
    }

    private fun isVertical(lines: List<Text.Line>, block: Rect): Boolean {
        var v = 0
        var h = 0
        for (l in lines) {
            if (l.text.length < 2) continue
            val b = l.boundingBox!!
            if (b.height() > b.width()) v++ else h++
        }
        return if (v + h == 0) block.height() > block.width() * 1.3 else v > h
    }

    /** Chuẩn hoá dấu câu dạng dọc và bỏ khoảng trắng. */
    private fun cleanup(raw: String, vertical: Boolean): String {
        val sb = StringBuilder()
        for (c in raw) {
            val mapped = when (c) {
                ' ', '\n', '\t', '　' -> null
                '︒' -> '。'; '︑' -> '、'
                '﹁' -> '「'; '﹂' -> '」'; '﹃' -> '『'; '﹄' -> '』'
                '︵' -> '（'; '︶' -> '）'; '︙' -> '…'; '︰' -> '：'
                '丨', '|', '｜', 'Ⅰ', 'l' -> if (vertical && source != "zh") 'ー' else c
                else -> c
            }
            if (mapped != null) sb.append(mapped)
        }
        return sb.toString()
    }

    companion object {
        /** Ghi ảnh + báo cáo OCR từng lượt vào Download/MangaDebug (chậm hơn, chỉ bật khi cần tìm lỗi). */
        const val DEBUG_DUMP = true
        /**
         * Đưa từng cột (cắt riêng) vào ML Kit. Mặc định TẮT: thử thực tế ML Kit gần như không đọc được
         * ảnh cắt một cột (0/11 cột). Cột vẫn được dùng làm khung ở chế độ Gemini kết hợp (không cần ML Kit).
         */
        const val COLUMN_OCR = false
        /**
         * Chế độ kết hợp: nới khung chữ dọc theo các bản OCR trùng đọc được thêm cột nhỏ / ký tự cuối cột
         * (xem [BubbleOps.growVertical]). Đặt false nếu thấy khung bị nới thừa.
         */
        const val GROW_BOXES = true
        /** Chữ ML Kit chồng lên khối cột quá tỉ lệ này (so với khung chữ ML Kit) thì chỉ làm gợi ý. */
        const val HINT_OVERLAP = 0.5f
        /** Hai cột cách nhau không quá mức này (theo cỡ chữ) và cùng dải dọc thì thuộc cùng một đoạn thoại. */
        const val COLUMN_JOIN_GAP = 1.3f
        /** Tối đa bao nhiêu cột được đọc riêng mỗi lần dịch. */
        const val MAX_COLUMNS = 32
        /** Gộp khung dọc kề nhau: khe tối đa (theo cỡ chữ), độ chồng dọc tối thiểu, bề ngang tối đa mỗi khung (theo cỡ chữ). */
        const val ADJ_GAP = 0.35f
        const val ADJ_VOVERLAP = 0.6f
        const val ADJ_MAX_WIDTH = 3.2f
        /** Phóng cột sao cho một ký tự cao khoảng chừng này (px) trước khi đưa vào ML Kit. */
        const val COLUMN_GLYPH_PX = 80f
        /** Số vòng đọc-rồi-xoá của lượt OUTLINE (1 = đọc một lần). Tăng nếu vẫn sót cột, nhưng chậm thêm. */
        const val OUTLINE_ROUNDS = 4
        /** Lượt tách viền trắng (chữ đen viền trắng trên nền tranh nhiễu). Tắt để OCR nhanh hơn. */
        const val OUTLINE_PASS = true
        /** Điểm sáng hơn mức này (0..255, độ sáng gốc) được coi là viền chữ. Tăng nếu dính nền, giảm nếu đứt nét. */
        const val OUTLINE_THRESHOLD = 228
        /** false: nét đen trên nền trắng. true: nét trắng trên nền đen (giống ảnh chỉnh trên PTS). Thử đổi nếu OCR kém. */
        const val OUTLINE_WHITE_ON_BLACK = false
        /** Bật/tắt lượt đảo màu (cho chữ trắng trên nền tối). Mặc định tắt vì lượt OUTLINE đã thay phần lớn. */
        const val INVERTED_PASS = false
        /** Căng mức sáng theo phân vị: bỏ phần tối nhất / sáng nhất này của ảnh. */
        const val LEVEL_LOW = 0.01f
        const val LEVEL_HIGH = 0.99f
        /** Độ tương phản (1 = giữ nguyên) và độ sáng cộng thêm (-255..255) của ảnh đưa vào các lượt phụ. */
        const val CONTRAST = 1.5f
        const val BRIGHTNESS = 0f
        /** Phóng to tối đa và cạnh dài tối đa (px) của ảnh đưa vào ML Kit ở các lượt phụ. */
        const val MAX_SCALE = 2f
        const val MAX_SIDE = 2000f
        /** Ở các lượt phụ, bỏ kết quả có độ tin cậy thấp hơn mức này (chống rác trên nền tranh). */
        const val MIN_CONF_EXTRA = 0.15f

        /** Cỡ chữ tối thiểu (px màn hình thật) của một lời thoại; nhỏ hơn là nút/biểu tượng/furigana. */
        const val MIN_CHAR_SIZE = 22f
        const val MIN_CHAR_SIZE_ZH = 15f
        /** Dòng kana ngắn nhỏ hơn mức này (so với dòng lớn nhất cùng khối) được coi là furigana. */
        const val FURIGANA_RATIO = 0.6f

        private val JP_REGEX = Regex("[\\u3040-\\u30ff\\u3400-\\u9fff\\uff66-\\uff9f]")
    }
}

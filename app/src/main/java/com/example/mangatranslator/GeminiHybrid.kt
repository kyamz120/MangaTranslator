package com.example.mangatranslator

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.SSLException
import kotlin.math.max
import kotlin.math.min

/**
 * Chế độ kết hợp: app tự tìm vị trí từng khung chữ ([JapaneseOcr] + [ColumnFinder]), còn Gemini chỉ
 * ĐỌC và DỊCH các khung chữ, trong MỘT lần gọi. Các ảnh cắt của từng khung được ghép thành vài "tờ" có nhãn #id để tiết kiệm token. Khác "Gemini đọc ảnh":
 *  - Toạ độ ô dịch do app tính (khít với chữ), không phụ thuộc Gemini đoán toạ độ.
 *  - Mỗi ảnh cắt chỉ có một khối chữ nên Gemini đọc dễ và ít sai hơn, ít token hơn gửi cả trang.
 *  - Gemini được kèm bản OCR thô làm gợi ý và một ảnh toàn trang để hiểu mạch hội thoại.
 * Gemini có thể bỏ một khung (translation rỗng) nếu đó không phải chữ truyện (giao diện, rác OCR).
 * Lưu ý: các ảnh cắt và ảnh toàn trang thu nhỏ được gửi lên Google.
 */
class GeminiHybridTranslator(
    private val apiKey: String,
    private val model: String,
    private val target: String,
    private val debug: DebugDump? = null,
    private val source: String = "ja"
) {
    suspend fun translate(page: Bitmap, bubbles: List<TextBubble>): List<Pair<TextBubble, String>> {
        if (bubbles.isEmpty()) return emptyList()
        val t0 = System.currentTimeMillis()
        val shots = withContext(Dispatchers.Default) { buildShots(page, bubbles) }
        debug?.line("=== GEMINI KẾT HỢP: ${bubbles.size} vùng, mô hình $model, đích $target ===")
        debug?.line("  chuẩn bị ảnh: ${System.currentTimeMillis() - t0} ms; ảnh toàn trang ${shots.page.length / 1024} KB base64; " +
            "${shots.sheets.size} tờ ghép: " + shots.sheets.mapIndexed { k, sh -> "tờ${k + 1}=${sh.base64.length / 1024}KB (${sh.ids.size} vùng)" }.joinToString(" "))
        var last: IOException? = null
        for (attempt in 0 until 3) {
            try {
                return callOnce(page, bubbles, shots, finalAttempt = attempt == 2)
            } catch (e: RetryableException) {
                debug?.line("  lần ${attempt + 1} lỗi tạm thời: ${e.message}")
                last = e
                if (attempt < 2) delay(1000L shl attempt)
            } catch (e: IOException) {
                if (isTransientNetwork(e)) {
                    // Mạng chập chờn (vd "Software caused connection abort"): thử lại thay vì bỏ cả trang sang dịch offline
                    debug?.line("  lần ${attempt + 1} lỗi mạng tạm thời: ${e.message}")
                    last = e
                    if (attempt < 2) delay(1000L shl attempt)
                } else {
                    debug?.line("  lần ${attempt + 1} lỗi: ${e.message}")
                    throw e
                }
            }
        }
        throw last ?: IOException("Gemini lỗi")
    }

    /** Lỗi do đường truyền (rớt kết nối, hết thời gian chờ, bắt tay TLS hỏng): thử lại được. Lỗi HTTP/nội dung thì không. */
    private fun isTransientNetwork(e: IOException): Boolean =
        e is SocketException || e is SocketTimeoutException || e is EOFException || e is SSLException

    private class Sheet(val ids: List<Int>, val base64: String)
    private class Shots(val page: String, val sheets: List<Sheet>)
    /** [tintFrom]: hàng điểm (trong ảnh đã phóng) bắt đầu dải lân cận ngoài khung; -1 = không có. */
    private class Cell(val id: Int, val bmp: Bitmap, val tintFrom: Int = -1)

    /** Ảnh toàn trang thu nhỏ (cạnh dài <= 900px), chỉ để Gemini hiểu bối cảnh. */
    private fun encodePage(bmp: Bitmap): String = jpeg(bmp, min(1f, PAGE_SIDE / max(bmp.width, bmp.height).toFloat()))

    private fun buildShots(page: Bitmap, bubbles: List<TextBubble>): Shots {
        val cells = bubbles.mapIndexed { i, b -> cropCell(page, b, i + 1) }
        return Shots(encodePage(page), packSheets(cells))
    }

    /**
     * Cắt khung (kèm lề) rồi phóng/thu sao cho một ký tự cao khoảng [GLYPH_PX]px (đủ rõ để đọc, không lãng phí),
     * cạnh dài nằm trong [CROP_MIN]..[CROP_MAX] và vừa bề ngang một tờ.
     */
    private fun cropCell(bmp: Bitmap, b: TextBubble, id: Int): Cell {
        val pad = max(8f, b.charSize * 0.4f)
        // Chữ dọc: OCR hay làm tròn mất vài ký tự cuối cột (nhỏ, nhạt, nằm trên nền tranh). Chừa thêm một dải
        // [TAIL_MARGIN] cỡ chữ ở đáy để Gemini đọc nốt phần đuôi; dải này được tô xanh nhạt (xem packSheets)
        // và prompt dặn chỉ đọc nếu là đuôi nối tiếp của cột cuối. Các cạnh khác giữ nguyên nên không kéo
        // thêm chữ của ô bên cạnh.
        val tail = if (b.vertical) min(b.charSize, TAIL_CS_MAX) * TAIL_MARGIN else 0f
        val l = (b.rect.left - pad).toInt().coerceIn(0, bmp.width - 1)
        val t = (b.rect.top - pad).toInt().coerceIn(0, bmp.height - 1)
        val r = (b.rect.right + pad).toInt().coerceIn(l + 1, bmp.width)
        val btm = (b.rect.bottom + pad + tail).toInt().coerceIn(t + 1, bmp.height)
        val coreBottom = (b.rect.bottom + pad).toInt().coerceIn(t + 1, btm)
        val crop = Bitmap.createBitmap(bmp, l, t, r - l, btm - t)
        val longSide = max(crop.width, crop.height).toFloat()
        var scale = (GLYPH_PX / max(b.charSize, 1f)).coerceIn(0.5f, 2f)
        if (longSide * scale > CROP_MAX) scale = CROP_MAX / longSide
        if (longSide * scale < CROP_MIN) scale = CROP_MIN / longSide
        val maxW = (SHEET_W - 2 * GAP).toFloat()
        if (crop.width * scale > maxW) scale = maxW / crop.width
        val scaled = if (scale == 1f) crop else
            Bitmap.createScaledBitmap(crop, max(1, (crop.width * scale).toInt()), max(1, (crop.height * scale).toInt()), true)
        val tintFrom = if (coreBottom < btm - 2)
            ((coreBottom - t).toFloat() / (btm - t) * scaled.height).toInt().coerceIn(0, scaled.height - 1) else -1
        if (crop !== bmp && crop !== scaled) crop.recycle()
        return Cell(id, scaled, tintFrom)
    }

    /**
     * Ghép các ô vào vài tờ (xếp theo hàng, ô cao xếp trước). Mỗi ô có dải nhãn đỏ "#id" ở trên; nền tờ màu xám
     * để Gemini thấy rõ ranh giới giữa các ô. Một tờ chỉ tính cỡ một ảnh nên token giảm mạnh so với mỗi khung một ảnh.
     */
    private fun packSheets(cells: List<Cell>): List<Sheet> {
        val sheets = mutableListOf<Sheet>()
        val remaining = cells.sortedByDescending { it.bmp.height }.toMutableList()
        val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD32F2F.toInt() }
        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = LABEL_H * 0.72f; typeface = Typeface.DEFAULT_BOLD
        }
        // Dải lân cận ngoài khung (đuôi cột chữ dọc): phủ xanh nhạt trong suốt, chữ đen vẫn đọc rõ
        val tint = Paint().apply { color = 0x552F7BFF }
        while (remaining.isNotEmpty()) {
            val placed = ArrayList<Triple<Cell, Int, Int>>()
            var x = GAP; var y = GAP; var rowH = 0; var maxRight = 0
            val it = remaining.iterator()
            while (it.hasNext()) {
                val c = it.next()
                val cw = max(c.bmp.width, LABEL_MIN_W)
                val ch = c.bmp.height + LABEL_H
                if (x + cw + GAP > SHEET_W && x > GAP) { x = GAP; y += rowH + GAP; rowH = 0 }
                if (y + ch + GAP > SHEET_MAX_H && placed.isNotEmpty()) continue
                placed += Triple(c, x, y)
                it.remove()
                x += cw + GAP
                rowH = max(rowH, ch)
                maxRight = max(maxRight, x)
            }
            val w = max(maxRight, 2 * GAP + LABEL_MIN_W)
            val h = placed.maxOf { (c, _, py) -> py + c.bmp.height + LABEL_H } + GAP
            val sheet = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val cv = Canvas(sheet)
                cv.drawColor(0xFF9E9E9E.toInt())
                for ((c, px, py) in placed) {
                    val cw = max(c.bmp.width, LABEL_MIN_W)
                    cv.drawRect(px.toFloat(), py.toFloat(), (px + cw).toFloat(), (py + LABEL_H).toFloat(), tag)
                    cv.drawText("#${c.id}", px + 6f, py + LABEL_H * 0.76f, txt)
                    cv.drawBitmap(c.bmp, px.toFloat(), (py + LABEL_H).toFloat(), null)
                    if (c.tintFrom in 0 until c.bmp.height) cv.drawRect(
                        px.toFloat(), (py + LABEL_H + c.tintFrom).toFloat(),
                        (px + c.bmp.width).toFloat(), (py + LABEL_H + c.bmp.height).toFloat(), tint
                    )
                }
                debug?.saveBitmap("gem-sheet${sheets.size + 1}", sheet, jpeg = true)
                sheets += Sheet(placed.map { it.first.id }.sorted(), jpeg(sheet, 1f))
            } finally {
                sheet.recycle()
                for ((c, _, _) in placed) c.bmp.recycle()
            }
        }
        return sheets
    }

    private fun jpeg(src: Bitmap, scale: Float): String {
        val img = if (scale != 1f)
            Bitmap.createScaledBitmap(src, max(1, (src.width * scale).toInt()), max(1, (src.height * scale).toInt()), true)
        else src
        try {
            val out = ByteArrayOutputStream()
            img.compress(Bitmap.CompressFormat.JPEG, 88, out)
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (img !== src) img.recycle()
        }
    }

    private suspend fun callOnce(
        page: Bitmap, bubbles: List<TextBubble>, shots: Shots, finalAttempt: Boolean
    ): List<Pair<TextBubble, String>> = withContext(Dispatchers.IO) {
        val langName = if (target == "vi") "tiếng Việt" else "English"
        val srcName = SourceLang.name(source)
        val zhNote = if (source == "zh")
            "Chữ Hán trong truyện là GIẢN THỂ: ghi text đúng chữ giản thể như trong ảnh, TUYỆT ĐỐI không đổi sang tiếng Nhật, " +
            "không đổi sang phồn thể, không dịch sang ngôn ngữ khác trong text. " else ""
        val missedRule = if (RECOVER_MISSED)
            "Sau khi xử lý các vùng đã đánh số, hãy nhìn ảnh toàn trang và liệt kê trong missed MỌI chữ truyện " +
            "(bóng thoại, ô dẫn truyện, chữ ngoài bóng) chưa nằm trong khung của vùng id nào (khung mỗi vùng được ghi trong mô tả). " +
            "Mỗi phần tử: {\"box_2d\": [ymin, xmin, ymax, xmax] chuẩn hoá 0..1000 theo ảnh toàn trang, bao khít chữ, " +
            "\"text\": nguyên văn, \"translation\": bản dịch, \"vertical\": true/false}. Không lặp lại vùng đã có id; " +
            "bỏ giao diện ứng dụng, số trang và hiệu ứng âm thanh vẽ trong tranh; không có thì để missed là mảng rỗng. "
        else "missed luôn là mảng rỗng. "
        val direction = if (BubbleOps.RIGHT_TO_LEFT) "phải sang trái, từ trên xuống (manga)"
                        else "trái sang phải, từ trên xuống"
        val system = "Bạn là dịch giả manga chuyên nghiệp kiêm công cụ OCR. Bạn nhận: (a) một ảnh toàn trang thu nhỏ " +
            "để hiểu bối cảnh, rồi (b) một hoặc vài ảnh ghép; mỗi ô trong ảnh ghép là MỘT vùng chữ $srcName do app xác định, có nhãn đỏ #id ở góc trên trái, " +
            "các ô ngăn cách bằng nền xám (chỉ đọc chữ nằm trong ô của id đó, không lấn sang ô khác), " +
            "đánh số id, kèm bản OCR thô (có thể sai nhiều chữ, hãy đọc lại từ ảnh, chỉ dùng OCR làm gợi ý). " +
            "Hướng đọc của trang: $direction. Quy tắc: " +
            "(1) Với mỗi id, đọc nguyên văn $srcName trong ô của id đó vào text. Chữ dọc nhiều cột đọc từ phải sang trái, " +
            "mỗi cột từ trên xuống. Chữ có viền trắng trên nền tranh vẫn là chữ cần đọc. " +
            "(2) Furigana (chữ chú âm nhỏ cạnh chữ Hán) chỉ để tham khảo cách đọc, không đưa vào text. " +
            "(3) translation là bản dịch $langName tự nhiên, ngắn gọn (ô chữ nhỏ nên cần ngắn), đúng mạch hội thoại giữa " +
            "các vùng, xưng hô và giọng nhân vật. Dịch mỗi id độc lập, KHÔNG gộp hay tách id. " +
            "translation phải viết HOÀN TOÀN bằng $langName: không để sót chữ Hán/Nhật/Trung nào (kể cả từ như 情报), " +
            "tên riêng thì phiên âm. " +
            "(4) Nếu vùng không phải chữ của truyện (giao diện ứng dụng, số lượt thích, rác do OCR) thì để text và translation là chuỗi rỗng. " +
            "(5) $zhNote" +
            "Một ô có thể chỉ chứa MỘT PHẦN bóng thoại (app có thể sót cột): vẫn đọc và dịch phần nhìn thấy. " +
            "(6) $missedRule" +
            "(7) Một số ô chữ dọc có dải phủ xanh nhạt ở đáy: đó là vùng lân cận NGOÀI khung app xác định, chừa thêm " +
            "để khỏi cắt mất vài ký tự cuối cột. Chỉ đọc chữ trong dải xanh nếu rõ ràng là phần đuôi nối tiếp trực tiếp " +
            "của cột chữ cuối cùng trong ô (cùng cỡ chữ, cùng bóng thoại, không bị viền khung ngăn cách); " +
            "mọi thứ khác trong dải xanh (chữ của bóng thoại khác, chữ hiệu ứng, nét tranh) thì bỏ qua. " +
            "Chỉ trả về MỘT đối tượng JSON {\"regions\": [{\"id\": số, \"text\": chuỗi, \"translation\": chuỗi}, ...], " +
            "\"missed\": [...]}, mỗi id trong regions đúng một lần, không giải thích."

        val parts = JSONArray()
        parts.put(JSONObject().put("text", "Ảnh toàn trang (chỉ để tham khảo bối cảnh), kích thước gốc ${page.width}x${page.height}:"))
        parts.put(inline(shots.page))
        for ((k, sh) in shots.sheets.withIndex()) {
            parts.put(JSONObject().put("text",
                "Ảnh ghép ${k + 1}/${shots.sheets.size}, gồm các vùng id=${sh.ids.joinToString(",")}:"))
            parts.put(inline(sh.base64))
        }
        val meta = StringBuilder("Thông tin từng vùng:\n")
        for ((i, b) in bubbles.withIndex()) {
            val hint = b.text.replace("\n", " ").take(80)
            meta.append("id=${i + 1} (${if (b.vertical) "chữ dọc" else "chữ ngang"}, ")
                .append("khung (${pct(b.rect.left, page.width)}%,${pct(b.rect.top, page.height)}%)-(${pct(b.rect.right, page.width)}%,${pct(b.rect.bottom, page.height)}%) của trang, ")
                .append("OCR thô: \"$hint\")\n")
        }
        parts.put(JSONObject().put("text", meta.toString()))
        parts.put(JSONObject().put("text", "Đọc và dịch ${bubbles.size} vùng trên sang $langName, rồi liệt kê chữ còn sót vào missed."))

        fun type(t: String) = JSONObject().put("type", t)
        val regionItem = type("OBJECT")
            .put("properties", JSONObject()
                .put("id", type("INTEGER"))
                .put("text", type("STRING"))
                .put("translation", type("STRING")))
            .put("required", JSONArray().put("id").put("text").put("translation"))
        val missedItem = type("OBJECT")
            .put("properties", JSONObject()
                .put("box_2d", type("ARRAY").put("items", type("INTEGER")))
                .put("text", type("STRING"))
                .put("translation", type("STRING"))
                .put("vertical", type("BOOLEAN")))
            .put("required", JSONArray().put("box_2d").put("text").put("translation"))
        val schema = type("OBJECT")
            .put("properties", JSONObject()
                .put("regions", type("ARRAY").put("items", regionItem))
                .put("missed", type("ARRAY").put("items", missedItem)))
            .put("required", JSONArray().put("regions").put("missed"))

        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system + GeminiSafety.FAITHFUL_RULE))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("safetySettings", GeminiSafety.settings())
            .put("generationConfig", JSONObject()
                .put("temperature", 0.2)
                .put("responseMimeType", "application/json")
                .put("responseSchema", schema)
            )

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/" +
            URLEncoder.encode(model, "UTF-8") + ":generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 20000
            conn.readTimeout = 90000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            val payload = body.toString().toByteArray(Charsets.UTF_8)
            val tReq = System.currentTimeMillis()
            conn.outputStream.use { it.write(payload) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
            debug?.line("  gửi ${payload.size / 1024} KB, HTTP $code sau ${System.currentTimeMillis() - tReq} ms, phản hồi ${resp.length} ký tự" +
                usageInfo(resp))
            if (code == 429) throw IOException("Gemini: hết lượt miễn phí, đợi một lúc rồi thử lại")
            if (code == 500 || code == 503 || code == 504)
                throw RetryableException("Gemini quá tải ($code), đang thử lại…")
            if (code !in 200..299) throw IOException("Gemini lỗi $code: ${errorMessage(resp)}")

            val rawText = GeminiSafety.extractText(resp)
            debug?.line("  phản hồi thô: ${rawText.take(4000)}")
            val root = try {
                val t = rawText.trim()
                if (t.startsWith("[")) JSONObject().put("regions", JSONArray(t)) else JSONObject(t)
            } catch (e: RetryableException) { throw e }
                catch (e: GeminiBlockedException) { throw e }
                catch (e: Exception) { throw RetryableException("Gemini trả về dữ liệu không hợp lệ") }
            val arr = root.optJSONArray("regions") ?: JSONArray()
            val missedArr = root.optJSONArray("missed") ?: JSONArray()

            val byId = HashMap<Int, Pair<String, String>>()
            for (k in 0 until arr.length()) {
                val o = arr.optJSONObject(k) ?: continue
                val id = o.optInt("id", -1)
                if (id in 1..bubbles.size) byId[id] = o.optString("text", "").trim() to o.optString("translation", "").trim()
            }
            // Thiếu id: thử lại; lần cuối thì chấp nhận kết quả thiếu thay vì mất cả trang
            val missing = (1..bubbles.size).count { it !in byId }
            if (missing > 0 && !finalAttempt)
                throw RetryableException("Gemini thiếu $missing/${bubbles.size} vùng, đang thử lại…")

            val out = mutableListOf<Pair<TextBubble, String>>()
            for ((i, b) in bubbles.withIndex()) {
                val got = byId[i + 1]
                if (got == null) { debug?.line("  #${i + 1} THIẾU trong phản hồi (OCR thô \"${b.text}\")"); continue }
                val (ja, vi) = got
                debug?.line("  #${i + 1} OCR thô \"${b.text}\" → Gemini đọc \"$ja\" → dịch \"$vi\"" + if (vi.isEmpty()) "  [BỎ: không phải chữ truyện]" else "")
                if (vi.isEmpty()) continue                      // Gemini coi là không phải chữ truyện
                out += b.copy(text = ja.ifEmpty { b.text }) to vi
            }
            debug?.line("  → hiển thị ${out.size}/${bubbles.size} khung")
            val kept = BubbleOps.dropEchoes(out) { s -> debug?.line(s) }
            if (kept.size != out.size) debug?.line("  → bỏ ${out.size - kept.size} vùng lặp (chữ đã nằm trong vùng kề bên)")
            out.clear(); out.addAll(kept)
            if (RECOVER_MISSED) out += recoverMissed(missedArr, bubbles, page.width, page.height)
            repairLeftovers(out)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Bản dịch còn sót chữ Hán/Nhật (vd "dị类") thì nhờ Gemini viết lại RIÊNG các vùng đó trong một lần gọi
     * chỉ có chữ (không ảnh, rất nhẹ). Lỗi ở bước này không làm mất trang: giữ nguyên bản dịch cũ.
     * Bản viết lại mà vẫn còn chữ Hán/Nhật hoặc rỗng thì cũng giữ bản cũ.
     */
    private suspend fun repairLeftovers(items: List<Pair<TextBubble, String>>): List<Pair<TextBubble, String>> {
        val bad = items.indices.filter { BubbleOps.hasCjk(items[it].second) }
        if (bad.isEmpty()) return items
        debug?.line("  → ${bad.size} bản dịch còn sót chữ Hán/Nhật, nhờ Gemini viết lại riêng các vùng này: " +
            bad.joinToString { "#${it + 1}" })
        val fixed = try {
            callRepair(bad.map { it to items[it] })
        } catch (e: Exception) {
            debug?.line("  lỗi khi sửa chữ sót, giữ bản dịch cũ: ${e.message}")
            return items
        }
        return items.mapIndexed { i, item ->
            val f = fixed[i]
            if (f != null && f.isNotBlank() && !BubbleOps.hasCjk(f)) {
                debug?.line("  #${i + 1} sửa: \"${item.second}\" → \"$f\"")
                item.first to f
            } else item
        }
    }

    /** Một lần gọi chỉ có chữ: viết lại bản dịch của các vùng [bad] (chỉ số trong danh sách → (khung, bản dịch)) cho sạch chữ Hán/Nhật. */
    private suspend fun callRepair(bad: List<Pair<Int, Pair<TextBubble, String>>>): Map<Int, String> = withContext(Dispatchers.IO) {
        val langName = if (target == "vi") "tiếng Việt" else "English"
        val system = "Bạn là dịch giả manga chuyên nghiệp. Mỗi mục gồm: id, text gốc (${SourceLang.name(source)}) và bản dịch hiện tại " +
            "còn sót chữ Hán/Nhật/Trung lẫn trong câu $langName. Hãy viết lại bản dịch HOÀN TOÀN bằng $langName: dịch nghĩa " +
            "các từ còn sót (tên riêng thì phiên âm), giữ nguyên phần đã dịch tốt, giữ nguyên xuống dòng và dấu câu. " +
            "Chỉ trả về MỘT đối tượng JSON {\"items\": [{\"id\": số, \"translation\": chuỗi}, ...]}, đúng mỗi id một lần, không giải thích." +
            GeminiSafety.FAITHFUL_RULE
        val list = JSONArray()
        for ((idx, pair) in bad) {
            list.put(JSONObject().put("id", idx + 1).put("text", pair.first.text).put("translation", pair.second))
        }
        fun type(t: String) = JSONObject().put("type", t)
        val item = type("OBJECT")
            .put("properties", JSONObject().put("id", type("INTEGER")).put("translation", type("STRING")))
            .put("required", JSONArray().put("id").put("translation"))
        val schema = type("OBJECT")
            .put("properties", JSONObject().put("items", type("ARRAY").put("items", item)))
            .put("required", JSONArray().put("items"))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts",
                JSONArray().put(JSONObject().put("text", list.toString())))))
            .put("safetySettings", GeminiSafety.settings())
            .put("generationConfig", JSONObject()
                .put("temperature", 0.2)
                .put("responseMimeType", "application/json")
                .put("responseSchema", schema))
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/" +
            URLEncoder.encode(model, "UTF-8") + ":generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("Gemini lỗi $code: ${errorMessage(resp)}")
            val root = JSONObject(GeminiSafety.extractText(resp).trim())
            val arr = root.optJSONArray("items") ?: JSONArray()
            val out = HashMap<Int, String>()
            for (k in 0 until arr.length()) {
                val o = arr.optJSONObject(k) ?: continue
                val id = o.optInt("id", -1)
                if (id >= 1) out[id - 1] = o.optString("translation", "").trim()
            }
            out
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Chữ Gemini thấy trên ảnh toàn trang mà app không có khung (vd cột bị sót): thêm khung theo toạ độ
     * Gemini (nở lề nhẹ vì toạ độ Gemini hơi chặt). Bỏ khung quá to, bị cắt ở mép dưới, hoặc trùng khung đã có.
     */
    private fun recoverMissed(arr: JSONArray, known: List<TextBubble>, w: Int, h: Int): List<Pair<TextBubble, String>> {
        val out = mutableListOf<Pair<TextBubble, String>>()
        for (k in 0 until arr.length()) {
            val o = arr.optJSONObject(k) ?: continue
            val translation = o.optString("translation", "").trim()
            if (translation.isEmpty()) continue
            val bx = o.optJSONArray("box_2d") ?: continue
            if (bx.length() < 4) continue
            val box = VisionBox.toBox(bx.optInt(0), bx.optInt(1), bx.optInt(2), bx.optInt(3), w, h) ?: continue
            if (box.area > 0.3f * w * h || box.bottom >= h - 2) continue
            if (known.any { BubbleOps.overlapRatio(it.rect, box) >= 0.3f } ||
                out.any { BubbleOps.overlapRatio(it.first.rect, box) >= 0.3f }) continue
            val pad = max(4f, 0.006f * w)
            box.inset(-pad, -pad)
            box.left = max(0f, box.left); box.top = max(0f, box.top)
            box.right = min(w.toFloat(), box.right); box.bottom = min(h.toFloat(), box.bottom)
            val text = o.optString("text", "").trim()
            val vertical = o.optBoolean("vertical", box.height > box.width * 1.3f)
            debug?.line("  + sót, Gemini thêm box=$box \"$text\" → \"$translation\"")
            out += TextBubble(box, text, vertical, VisionBox.charSize(box, text.length)) to translation
        }
        debug?.line("  + Gemini phát hiện thêm ${out.size} vùng bị sót")
        return out
    }

    /** Số token Gemini báo đã dùng (nếu có), để biết chi phí mỗi trang. */
    private fun usageInfo(resp: String): String = try {
        val u = JSONObject(resp).optJSONObject("usageMetadata")
        if (u == null) "" else ", token: vào=${u.optInt("promptTokenCount")} ra=${u.optInt("candidatesTokenCount")}"
    } catch (e: Exception) { "" }

    private fun inline(b64: String) = JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", b64))

    private fun pct(v: Float, total: Int) = Math.round(v / total.coerceAtLeast(1) * 100f)

    private fun errorMessage(resp: String): String = try {
        JSONObject(resp).getJSONObject("error").optString("message", resp).take(200)
    } catch (e: Exception) { resp.take(200) }

    companion object {
        private const val PAGE_SIDE = 900f
        private const val CROP_MAX = 860f
        private const val CROP_MIN = 160f
        /** Một ký tự trong ảnh gửi đi cao khoảng chừng này (px). */
        private const val GLYPH_PX = 34f
        /** Chữ dọc: chừa thêm dải này (theo cỡ chữ) ở đáy ảnh cắt để đọc nốt vài ký tự cuối cột bị OCR cắt mất. */
        private const val TAIL_MARGIN = 2.0f
        /** Cỡ chữ OCR thường <= 30px; khối dựng từ ColumnFinder có cỡ ước lượng lớn gấp đôi nên chặn lại để dải không quá dài. */
        private const val TAIL_CS_MAX = 30f
        /** Kích thước tờ ghép (px), khoảng cách giữa ô, chiều cao dải nhãn #id. */
        private const val SHEET_W = 1280
        private const val SHEET_MAX_H = 1664
        private const val GAP = 12
        private const val LABEL_H = 30
        private const val LABEL_MIN_W = 64
        /** Cho Gemini liệt kê thêm chữ bị app bỏ sót (xem [recoverMissed]). Đặt false nếu thấy khung thừa. */
        const val RECOVER_MISSED = true
    }
}

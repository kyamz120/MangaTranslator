package com.example.mangatranslator

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.max
import kotlin.math.min

/**
 * Chế độ kết hợp: app tự tìm vị trí từng khung chữ ([JapaneseOcr] + [ColumnFinder]), còn Gemini chỉ
 * ĐỌC và DỊCH các ảnh cắt nhỏ của từng khung, trong MỘT lần gọi. Khác "Gemini đọc ảnh":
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
    private val debug: DebugDump? = null
) {
    suspend fun translate(page: Bitmap, bubbles: List<TextBubble>): List<Pair<TextBubble, String>> {
        if (bubbles.isEmpty()) return emptyList()
        val t0 = System.currentTimeMillis()
        val shots = withContext(Dispatchers.Default) {
            Shots(encodePage(page), bubbles.mapIndexed { i, b -> encodeCrop(page, b, i + 1) })
        }
        debug?.line("=== GEMINI KẾT HỢP: ${bubbles.size} vùng, mô hình $model, đích $target ===")
        debug?.line("  chuẩn bị ảnh: ${System.currentTimeMillis() - t0} ms; ảnh toàn trang ${shots.page.length / 1024} KB base64; " +
            "ảnh cắt: " + shots.crops.mapIndexed { i, c -> "#${i + 1}=${c.length / 1024}KB" }.joinToString(" "))
        var last: IOException? = null
        for (attempt in 0 until 3) {
            try {
                return callOnce(page, bubbles, shots, finalAttempt = attempt == 2)
            } catch (e: RetryableException) {
                debug?.line("  lần ${attempt + 1} lỗi tạm thời: ${e.message}")
                last = e
                if (attempt < 2) delay(1000L shl attempt)
            } catch (e: IOException) {
                debug?.line("  lần ${attempt + 1} lỗi: ${e.message}")
                throw e
            }
        }
        throw last ?: IOException("Gemini lỗi")
    }

    private class Shots(val page: String, val crops: List<String>)

    /** Ảnh toàn trang thu nhỏ (cạnh dài <= 900px), chỉ để Gemini hiểu bối cảnh. */
    private fun encodePage(bmp: Bitmap): String = jpeg(bmp, min(1f, PAGE_SIDE / max(bmp.width, bmp.height).toFloat()))

    /** Cắt khung (kèm lề), phóng/thu để cạnh dài nằm trong 200..640px, rồi nén JPEG. */
    private fun encodeCrop(bmp: Bitmap, b: TextBubble, id: Int): String {
        val pad = max(8f, b.charSize * 0.4f)
        val l = (b.rect.left - pad).toInt().coerceIn(0, bmp.width - 1)
        val t = (b.rect.top - pad).toInt().coerceIn(0, bmp.height - 1)
        val r = (b.rect.right + pad).toInt().coerceIn(l + 1, bmp.width)
        val btm = (b.rect.bottom + pad).toInt().coerceIn(t + 1, bmp.height)
        val crop = Bitmap.createBitmap(bmp, l, t, r - l, btm - t)
        try {
            val longSide = max(crop.width, crop.height).toFloat()
            val scale = when {
                longSide > CROP_MAX -> CROP_MAX / longSide
                longSide < CROP_MIN -> CROP_MIN / longSide
                else -> 1f
            }
            // Debug: lưu đúng ảnh cắt sẽ gửi (cùng kích thước sau phóng/thu) để xem Gemini "nhìn thấy" gì
            if (debug != null) {
                val shown = Bitmap.createScaledBitmap(crop, max(1, (crop.width * scale).toInt()), max(1, (crop.height * scale).toInt()), true)
                debug.saveBitmap("gem-crop${id}", shown)
                if (shown !== crop) shown.recycle()
            }
            return jpeg(crop, scale)
        } finally {
            if (crop !== bmp) crop.recycle()
        }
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
        val direction = if (BubbleOps.RIGHT_TO_LEFT) "phải sang trái, từ trên xuống (manga Nhật)"
                        else "trái sang phải, từ trên xuống"
        val system = "Bạn là dịch giả manga chuyên nghiệp kiêm công cụ OCR. Bạn nhận: (a) một ảnh toàn trang thu nhỏ " +
            "để hiểu bối cảnh, rồi (b) nhiều ảnh cắt, mỗi ảnh là MỘT vùng chữ tiếng Nhật đã được app xác định, " +
            "đánh số id, kèm bản OCR thô (có thể sai nhiều chữ, hãy đọc lại từ ảnh, chỉ dùng OCR làm gợi ý). " +
            "Hướng đọc của trang: $direction. Quy tắc: " +
            "(1) Với mỗi id, đọc nguyên văn tiếng Nhật trong ảnh cắt vào text. Chữ dọc nhiều cột đọc từ phải sang trái, " +
            "mỗi cột từ trên xuống. Chữ có viền trắng trên nền tranh vẫn là chữ cần đọc. " +
            "(2) Furigana (chữ chú âm nhỏ cạnh chữ Hán) chỉ để tham khảo cách đọc, không đưa vào text. " +
            "(3) translation là bản dịch $langName tự nhiên, ngắn gọn (ô chữ nhỏ nên cần ngắn), đúng mạch hội thoại giữa " +
            "các vùng, xưng hô và giọng nhân vật. Dịch mỗi id độc lập, KHÔNG gộp hay tách id. " +
            "(4) Nếu vùng không phải chữ của truyện (giao diện ứng dụng, số lượt thích, rác do OCR) thì để text và translation là chuỗi rỗng. " +
            "Chỉ trả về mảng JSON gồm các đối tượng {\"id\": số, \"text\": chuỗi, \"translation\": chuỗi}, mỗi id đúng một lần, không giải thích."

        val parts = JSONArray()
        parts.put(JSONObject().put("text", "Ảnh toàn trang (chỉ để tham khảo bối cảnh), kích thước gốc ${page.width}x${page.height}:"))
        parts.put(inline(shots.page))
        for ((i, b) in bubbles.withIndex()) {
            val hint = b.text.replace("\n", " ").take(80)
            parts.put(JSONObject().put("text",
                "Vùng id=${i + 1} (${if (b.vertical) "chữ dọc" else "chữ ngang"}, " +
                    "vị trí ${pct(b.rect.left, page.width)}%,${pct(b.rect.top, page.height)}% của trang, OCR thô: \"$hint\"):"))
            parts.put(inline(shots.crops[i]))
        }
        parts.put(JSONObject().put("text", "Đọc và dịch ${bubbles.size} vùng trên sang $langName."))

        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("safetySettings", GeminiSafety.settings())
            .put("generationConfig", JSONObject()
                .put("temperature", 0.2)
                .put("responseMimeType", "application/json")
                .put("responseSchema", JSONObject()
                    .put("type", "ARRAY")
                    .put("items", JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject()
                            .put("id", JSONObject().put("type", "INTEGER"))
                            .put("text", JSONObject().put("type", "STRING"))
                            .put("translation", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("id").put("text").put("translation"))))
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
            val arr = try { JSONArray(rawText) } catch (e: RetryableException) { throw e }
                catch (e: GeminiBlockedException) { throw e }
                catch (e: Exception) { throw RetryableException("Gemini trả về dữ liệu không hợp lệ") }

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
            out
        } finally {
            conn.disconnect()
        }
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
        private const val CROP_MAX = 640f
        private const val CROP_MIN = 200f
    }
}

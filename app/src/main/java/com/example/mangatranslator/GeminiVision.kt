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

/**
 * Chế độ "Gemini đọc ảnh": gửi nguyên ảnh chụp màn hình cho Gemini. Gemini tự tìm các vùng chữ
 * tiếng Nhật (kể cả chữ dọc nhiều cột và furigana), trả về vị trí + bản dịch từng vùng.
 * Không dùng ML Kit OCR nên không bị lỗi bỏ sót/vỡ chữ dọc của OCR.
 * Lưu ý: ảnh chụp màn hình được gửi lên Google.
 */
class GeminiVisionTranslator(
    private val apiKey: String,
    private val model: String,
    private val target: String,
    private val source: String = "ja"
) {
    suspend fun translatePage(bmp: Bitmap): List<Pair<TextBubble, String>> {
        val jpeg = withContext(Dispatchers.Default) { encode(bmp) }
        var last: IOException? = null
        for (attempt in 0 until 3) {
            try {
                return callOnce(jpeg, bmp.width, bmp.height)
            } catch (e: RetryableException) {
                last = e
                if (attempt < 2) delay(1000L shl attempt)
            }
        }
        throw last ?: IOException("Gemini lỗi")
    }

    /** Thu nhỏ (cạnh dài <= 1600px) và nén JPEG để gửi nhanh; toạ độ trả về là chuẩn hoá nên không lệch. */
    private fun encode(bmp: Bitmap): String {
        val scale = minOf(1f, MAX_SIDE / maxOf(bmp.width, bmp.height).toFloat())
        val src = if (scale < 1f)
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
        else bmp
        try {
            val out = ByteArrayOutputStream()
            src.compress(Bitmap.CompressFormat.JPEG, 85, out)
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (src !== bmp) src.recycle()
        }
    }

    private suspend fun callOnce(jpegBase64: String, w: Int, h: Int): List<Pair<TextBubble, String>> =
        withContext(Dispatchers.IO) {
            val langName = if (target == "vi") "tiếng Việt" else "English"
            val srcName = SourceLang.name(source)
            val zhNote = if (source == "zh") "Chữ Hán trong truyện là GIẢN THỂ: ghi text đúng chữ giản thể trong ảnh, không đổi sang tiếng Nhật hay phồn thể. " else ""
            val direction = if (BubbleOps.RIGHT_TO_LEFT) "phải sang trái, từ trên xuống (manga)"
                            else "trái sang phải, từ trên xuống"
            val system = "Bạn là dịch giả manga chuyên nghiệp kiêm công cụ OCR. Bạn nhận ảnh chụp màn hình một trang truyện " +
                "(có thể kèm giao diện ứng dụng như Facebook). Hãy tìm MỌI vùng chữ $srcName của truyện: bóng thoại, " +
                "ô dẫn truyện, tiêu đề, số chương, chữ nhỏ. Quy tắc: " +
                "(1) Mỗi vùng là một câu hoặc đoạn liền mạch. Chữ dọc gồm nhiều cột phải gộp thành MỘT vùng, đọc các cột " +
                "từ phải sang trái, mỗi cột từ trên xuống. " +
                "(2) Furigana (chữ chú âm nhỏ bên cạnh chữ Hán) chỉ để tham khảo cách đọc, không đưa vào text, nhưng khung " +
                "phải bao khít toàn bộ vùng chữ KỂ CẢ furigana để che được chữ gốc. " +
                "(3) Bỏ qua mọi chữ không thuộc truyện: giao diện ứng dụng, tên trang, số lượt thích, bình luận, thanh trạng thái. " +
                "(4) box_2d = [ymin, xmin, ymax, xmax], chuẩn hoá về 0..1000 theo kích thước ảnh. " +
                "(5) $zhNote" + "text là nguyên văn $srcName bạn đọc được; translation là bản dịch $langName tự nhiên, ngắn gọn " +
                "(ô chữ nhỏ nên cần ngắn), đúng mạch hội thoại, xưng hô và giọng nhân vật. " +
                "(6) vertical = true nếu vùng chữ viết dọc. " +
                "(7) Trả về mảng theo thứ tự đọc của trang (hướng đọc: $direction). " +
                "Chỉ trả về mảng JSON, không giải thích. Nếu không có chữ truyện nào, trả về mảng rỗng."

            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system + GeminiSafety.FAITHFUL_RULE))))
                .put("contents", JSONArray().put(JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray()
                        .put(JSONObject().put("inlineData", JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", jpegBase64)))
                        .put(JSONObject().put("text", "Tìm và dịch toàn bộ chữ $srcName của trang truyện này sang $langName.")))))
                .put("safetySettings", GeminiSafety.settings())
                .put("generationConfig", JSONObject()
                    .put("temperature", 0.2)
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", JSONObject()
                        .put("type", "ARRAY")
                        .put("items", JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject()
                                .put("box_2d", JSONObject().put("type", "ARRAY")
                                    .put("items", JSONObject().put("type", "INTEGER")))
                                .put("text", JSONObject().put("type", "STRING"))
                                .put("translation", JSONObject().put("type", "STRING"))
                                .put("vertical", JSONObject().put("type", "BOOLEAN")))
                            .put("required", JSONArray().put("box_2d").put("text").put("translation")))))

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
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
                if (code == 429) throw IOException("Gemini: hết lượt miễn phí, đợi một lúc rồi thử lại")
                if (code == 500 || code == 503 || code == 504)
                    throw RetryableException("Gemini quá tải ($code), đang thử lại…")
                if (code !in 200..299) throw IOException("Gemini lỗi $code: ${errorMessage(resp)}")

                val raw = GeminiSafety.extractText(resp)

                val arr = try { JSONArray(raw) } catch (e: Exception) {
                    throw RetryableException("Gemini trả về dữ liệu không hợp lệ")
                }

                val out = mutableListOf<Pair<TextBubble, String>>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val translation = o.optString("translation", "").trim()
                    if (translation.isEmpty()) continue
                    val b = o.optJSONArray("box_2d") ?: continue
                    if (b.length() < 4) continue
                    val box = VisionBox.toBox(b.optInt(0), b.optInt(1), b.optInt(2), b.optInt(3), w, h) ?: continue
                    val ja = o.optString("text", "")
                    val vertical = o.optBoolean("vertical", box.height > box.width * 1.3f)
                    out += TextBubble(box, ja, vertical, VisionBox.charSize(box, ja.length)) to translation
                }
                out
            } finally {
                conn.disconnect()
            }
        }

    private fun errorMessage(resp: String): String = try {
        JSONObject(resp).getJSONObject("error").optString("message", resp).take(200)
    } catch (e: Exception) { resp.take(200) }

    companion object {
        private const val MAX_SIDE = 1600f
    }
}

package com.example.mangatranslator

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object Prefs {
    const val NAME = "settings"
    const val TARGET = "target_lang"   // "vi" | "en"
    const val ENGINE = "engine"        // "mlkit" | "cloud" | "gemini"
    const val API_KEY = "api_key"
    const val GEMINI_KEY = "gemini_key"
    const val GEMINI_MODEL = "gemini_model"
    const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
    const val SOURCE = "source_lang"  // "ja" | "zh" (giản thể) | "zht" (phồn thể)
    const val RTL = "rtl"              // true = đọc từ phải sang trái
    const val DEBUG_ZIP = "debug_zip"  // true = lưu file zip kiểm tra sau mỗi lần dịch
}

/** Ngôn ngữ gốc của truyện: "ja" (tiếng Nhật) hoặc "zh" (tiếng Trung giản thể). */
object SourceLang {
    fun isChinese(src: String) = src == "zh" || src == "zht"

    /** Tên ngôn ngữ trong lời nhắc Gemini: không khẳng định trước giản thể hay phồn thể, để Gemini tự phân biệt. */
    fun promptName(src: String) = if (isChinese(src)) "tiếng Trung" else name(src)

    /** Dặn Gemini chép nguyên chữ ngôn ngữ khác (không dịch hay bỏ qua), để [LanguageCheck] phát hiện được. */
    fun foreignRule(src: String) = " Nếu chữ truyện KHÔNG phải ${promptName(src)}, vẫn đọc đủ, ghi text đúng " +
        "nguyên văn bằng chính ngôn ngữ đó (không đổi sang ${promptName(src)}) và vẫn dịch bình thường. "

    /** Quy tắc phân biệt giản thể / phồn thể, dùng chung cho mọi lời gọi Gemini. Rỗng nếu truyện không phải tiếng Trung. */
    fun scriptRule(src: String): String {
        if (!isChinese(src)) return ""
        val hint = if (src == "zht") "PHỒN THỂ" else "GIẢN THỂ"
        return " PHÂN BIỆT CHỮ HÁN: hãy tự xác định truyện dùng chữ GIẢN THỂ hay PHỒN THỂ dựa trên nét chữ thật " +
            "(ví dụ giản/phồn: 这/這, 说/說, 国/國, 们/們, 爱/愛, 后/後). Người dùng chọn $hint, đó chỉ là gợi ý: " +
            "nếu chữ thật khác thì theo chữ thật. Chữ gốc phải được giữ đúng từng ký tự, TUYỆT ĐỐI không chuyển " +
            "giản thể thành phồn thể hay ngược lại, không đổi sang chữ Hán kiểu Nhật. Bản OCR có thể lẫn hai kiểu " +
            "chữ do nhận nhầm. Khi dịch, hiểu từ ngữ theo đúng cách dùng của vùng tương ứng (truyện phồn thể thường " +
            "theo cách nói Đài Loan hoặc Hồng Kông, có thể có từ Quảng Đông). "
    }
    fun name(src: String) = when (src) {
        "zh" -> "tiếng Trung giản thể"
        "zht" -> "tiếng Trung phồn thể"
        else -> "tiếng Nhật"
    }
    fun mlKit(src: String): String =
        if (isChinese(src)) TranslateLanguage.CHINESE else TranslateLanguage.JAPANESE
    fun cloud(src: String) = when (src) {
        "zh" -> "zh-CN"
        "zht" -> "zh-TW"
        else -> "ja"
    }
}

/** Thông tin trang truyện đi kèm các bóng thoại (để bộ dịch hiểu bố cục). */
class PageInfo(val width: Int, val height: Int, val rightToLeft: Boolean)

interface TextTranslator {
    suspend fun translate(texts: List<String>): List<String>

    /**
     * Dịch các bóng thoại kèm vị trí/hướng chữ. Mặc định chỉ dịch phần văn bản;
     * [GeminiTranslator] ghi đè để gửi dữ liệu có cấu trúc. Kết quả cùng thứ tự với [bubbles].
     */
    suspend fun translateBubbles(bubbles: List<TextBubble>, page: PageInfo): List<String> =
        translate(bubbles.map { it.text })

    fun close() {}
}

/** Google Translate offline qua ML Kit: miễn phí, cần tải mô hình một lần. */
class MlKitTranslator(target: String, source: String = "ja") : TextTranslator {
    private val client = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(SourceLang.mlKit(source))
            .setTargetLanguage(target)
            .build()
    )

    suspend fun ensureModel() {
        client.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
    }

    override suspend fun translate(texts: List<String>): List<String> {
        ensureModel()
        return texts.map { client.translate(it).await() }
    }

    override fun close() = client.close()
}

/** Google Cloud Translation API v2 (chính là Google Dịch, chất lượng cao nhất). */
class GoogleCloudTranslator(
    private val apiKey: String,
    private val target: String,
    private val source: String = "ja"
) : TextTranslator {
    override suspend fun translate(texts: List<String>): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val url = URL("https://translation.googleapis.com/language/translate/v2?key=" +
            URLEncoder.encode(apiKey, "UTF-8"))
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val body = JSONObject()
                .put("q", JSONArray(texts))
                .put("source", SourceLang.cloud(source))
                .put("target", target)
                .put("format", "text")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("Google Dịch lỗi $code: $resp")

            val arr = JSONObject(resp).getJSONObject("data").getJSONArray("translations")
            List(arr.length()) { arr.getJSONObject(it).getString("translatedText") }
        } finally {
            conn.disconnect()
        }
    }
}

/** Lỗi tạm thời (503, 500, 504, kết quả hỏng...) – đáng để thử lại. */
internal class RetryableException(msg: String) : IOException(msg)

/**
 * Gemini API (Google AI Studio): có gói miễn phí, không cần billing.
 * Dịch cả trang trong một lần gọi nên hiểu được ngữ cảnh hội thoại.
 * Tự thử lại (1s, 2s, 4s) khi server quá tải (503) hoặc khi model trả về nguyên văn tiếng Nhật.
 */
class GeminiTranslator(
    private val apiKey: String,
    private val model: String,
    private val target: String,
    private val source: String = "ja"
) : TextTranslator {

    private val japanese = Regex("[\\u3040-\\u30FF\\u4E00-\\u9FFF]")

    // Đường dịch cũ (chỉ văn bản). Vẫn dùng cho ai gọi translate() trực tiếp.
    override suspend fun translate(texts: List<String>): List<String> {
        val bubbles = texts.map { TextBubble(Box(0f, 0f, 1f, 1f), it, false, 1f) }
        return translateBubbles(bubbles, PageInfo(1, 1, false))
    }

    /**
     * Gửi TOÀN BỘ văn bản đã quét trong một lần gọi. Mỗi bóng thoại là một đối tượng JSON riêng
     * có id, văn bản, hướng chữ và vị trí (% so với trang). Gemini tự quyết thứ tự đọc dựa trên
     * vị trí + hướng đọc, rồi trả về bản dịch gắn theo id nên thứ tự trả về không quan trọng.
     * Tự thử lại (1s, 2s, 4s) khi server quá tải (503), thiếu id, hoặc model không chịu dịch.
     */
    override suspend fun translateBubbles(bubbles: List<TextBubble>, page: PageInfo): List<String> {
        if (bubbles.isEmpty()) return emptyList()
        var last: IOException? = null
        for (attempt in 0 until 4) {
            try {
                return callOnce(bubbles, page)
            } catch (e: RetryableException) {
                last = e
                if (attempt < 3) delay(1000L shl attempt)
            }
        }
        throw last ?: IOException("Gemini lỗi")
    }

    private fun pct(v: Float, total: Int) = Math.round(v / total.coerceAtLeast(1) * 1000f) / 10.0

    /** Một bóng thoại → một đối tượng JSON. Thứ tự trong mảng chỉ là gợi ý (theo thuật toán của app). */
    private fun bubbleJson(i: Int, b: TextBubble, page: PageInfo) = JSONObject()
        .put("id", i + 1)
        .put("text", b.text)
        .put("orientation", if (b.vertical) "vertical" else "horizontal")
        .put("x_percent", pct(b.rect.left, page.width))
        .put("y_percent", pct(b.rect.top, page.height))
        .put("w_percent", pct(b.rect.width, page.width))
        .put("h_percent", pct(b.rect.height, page.height))

    private suspend fun callOnce(bubbles: List<TextBubble>, page: PageInfo): List<String> = withContext(Dispatchers.IO) {
        val langName = if (target == "vi") "tiếng Việt" else "English"
        val srcName = SourceLang.promptName(source)
        val direction = if (page.rightToLeft) "phải sang trái, từ trên xuống (manga)"
                        else "trái sang phải, từ trên xuống"
        val system = "Bạn là dịch giả manga chuyên nghiệp. Bạn nhận một trang truyện đã được OCR, gồm nhiều bóng thoại, " +
            "mỗi bóng thoại là một đối tượng JSON có: id, text ($srcName), orientation (vertical = chữ dọc, " +
            "horizontal = chữ ngang) và vị trí x_percent, y_percent, w_percent, h_percent (phần trăm so với cả trang, " +
            "gốc ở góc trên trái). Hướng đọc của trang: $direction. " +
            "Thứ tự trong mảng chỉ là gợi ý, hãy tự xác định thứ tự đọc thật dựa trên vị trí và hướng đọc để hiểu mạch hội thoại, " +
            "ai nói với ai, xưng hô và giọng nhân vật. Văn bản do OCR đọc nên có thể sai vài chữ hoặc dính nhầm chữ " +
            "(chữ hiệu ứng, số trang), hãy đoán theo ngữ cảnh. " +
            "Nhiệm vụ: DỊCH từng bóng thoại sang $langName tự nhiên, ngắn gọn (bóng thoại nhỏ nên cần ngắn). " +
            "Tuyệt đối không giữ nguyên $srcName. Mỗi bóng thoại dịch độc lập, KHÔNG gộp hay tách bóng thoại. " +
            "Chỉ trả về mảng JSON gồm đúng ${bubbles.size} đối tượng {\"id\": số, \"translation\": chuỗi}, " +
            "mỗi id đầu vào xuất hiện đúng một lần, không giải thích." + SourceLang.scriptRule(source)
        val payload = JSONObject()
            .put("page", JSONObject()
                .put("width_px", page.width)
                .put("height_px", page.height)
                .put("reading_direction", if (page.rightToLeft) "right-to-left" else "left-to-right"))
            .put("bubbles", JSONArray().also { arr -> bubbles.forEachIndexed { i, b -> arr.put(bubbleJson(i, b, page)) } })
        val userText = "Dịch ${bubbles.size} bóng thoại sau sang $langName:\n" + payload.toString()

        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system + GeminiSafety.FAITHFUL_RULE))))
            .put("contents", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userText)))))
            .put("safetySettings", GeminiSafety.settings())
            .put("generationConfig", JSONObject()
                .put("temperature", 0.3)
                .put("responseMimeType", "application/json")
                .put("responseSchema", JSONObject()
                    .put("type", "ARRAY")
                    .put("items", JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject()
                            .put("id", JSONObject().put("type", "INTEGER"))
                            .put("translation", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("id").put("translation")))))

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
            // Ghép bản dịch về đúng bóng thoại theo id (không phụ thuộc thứ tự Gemini trả về)
            val byId = HashMap<Int, String>()
            for (k in 0 until arr.length()) {
                val o = arr.optJSONObject(k) ?: continue
                val id = o.optInt("id", -1)
                if (id in 1..bubbles.size) byId[id] = o.optString("translation", "")
            }
            val missing = (1..bubbles.size).count { byId[it].isNullOrBlank() }
            if (missing > 0)
                throw RetryableException("Gemini thiếu $missing/${bubbles.size} bóng thoại, đang thử lại…")
            val out = List(bubbles.size) { i -> byId[i + 1]!! }

            // Nếu hầu hết câu vẫn y nguyên tiếng Nhật => model "đọc lại" thay vì dịch
            val needs = bubbles.indices.filter { japanese.containsMatchIn(bubbles[it].text) }
            val unchanged = needs.count { out[it].trim() == bubbles[it].text.trim() }
            if (needs.isNotEmpty() && unchanged * 2 >= needs.size)
                throw RetryableException("Gemini không dịch, đang thử lại…")
            out
        } finally {
            conn.disconnect()
        }
    }

    private fun errorMessage(resp: String): String = try {
        JSONObject(resp).getJSONObject("error").optString("message", resp).take(200)
    } catch (e: Exception) { resp.take(200) }
}

/** Thử bộ dịch chính; nếu lỗi (quá tải, hết lượt...) thì tự chuyển sang bộ dịch dự phòng. */
class FallbackTranslator(
    private val primary: TextTranslator,
    private val fallback: TextTranslator,
    private val onFallback: (String) -> Unit
) : TextTranslator {
    override suspend fun translate(texts: List<String>): List<String> = try {
        primary.translate(texts)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onFallback(e.message ?: "lỗi")
        fallback.translate(texts)
    }

    override suspend fun translateBubbles(bubbles: List<TextBubble>, page: PageInfo): List<String> = try {
        primary.translateBubbles(bubbles, page)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onFallback(e.message ?: "lỗi")
        fallback.translateBubbles(bubbles, page)
    }

    override fun close() { primary.close(); fallback.close() }
}

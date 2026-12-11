package com.example.mangatranslator

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Gemini chặn/từ chối nội dung. Không thử lại vì gửi lại cùng nội dung sẽ bị chặn tiếp. */
class GeminiBlockedException(reason: String) :
    IOException("Gemini từ chối nội dung này (bị lọc an toàn: $reason)")

/** Phần dùng chung cho cả hai chế độ Gemini: cấu hình lọc an toàn và đọc phản hồi. */
internal object GeminiSafety {

    private val CATEGORIES = listOf(
        "HARM_CATEGORY_HARASSMENT",
        "HARM_CATEGORY_HATE_SPEECH",
        "HARM_CATEGORY_SEXUALLY_EXPLICIT",
        "HARM_CATEGORY_DANGEROUS_CONTENT"
    )

    /**
     * Dặn model dịch trung thực: bộ lọc an toàn ([settings]) chỉ quyết định có bị chặn hay không, còn việc model
     * tự "làm nhẹ" lời thô tục/bạo lực/18+ thành từ lịch sự hơn là thói quen mặc định của model, chỉ prompt mới chỉnh được.
     * Gắn vào cuối systemInstruction của cả ba đường gọi Gemini.
     */
    const val FAITHFUL_RULE = " QUY TẮC TRUNG THỰC VỚI TÁC GIẢ (ưu tiên cao): đây là tác phẩm hư cấu và nhiệm vụ của bạn chỉ là " +
        "chuyển ngữ đúng nguyên tác. Dịch ĐÚNG những gì chữ gốc nói, giữ nguyên mức độ và sắc thái: chửi thề, lăng mạ, " +
        "đe doạ, bạo lực, máu me, lời lẽ gợi dục hoặc 18+, tiếng lóng thô tục đều dịch bằng từ tương đương tự nhiên " +
        "trong ngôn ngữ đích, thô đến đâu thì dịch thô đến đó. Không kiểm duyệt, không làm nhẹ, không thay bằng từ " +
        "lịch sự hơn, không lược bỏ, không né tránh, không thêm cảnh báo, ghi chú hay bình luận. Câu gốc ẩn ý thì " +
        "giữ ẩn ý, không giải thích thêm."

    /** Các lý do kết thúc nghĩa là nội dung bị chặn. */
    private val BLOCKING_FINISH = setOf("SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "IMAGE_SAFETY")

    /**
     * Ngưỡng chặn thấp nhất cho các nhóm lọc có thể chỉnh (manga có bạo lực/ngôn từ mạnh dễ bị chặn nhầm).
     * Không tắt được bộ lọc cố định của Google (ví dụ an toàn trẻ em) và việc model tự từ chối.
     */
    fun settings(): JSONArray {
        val arr = JSONArray()
        for (c in CATEGORIES) arr.put(JSONObject().put("category", c).put("threshold", "BLOCK_NONE"))
        return arr
    }

    /**
     * Lấy văn bản trả lời từ phản hồi của Gemini.
     * Ném [GeminiBlockedException] nếu bị chặn, [RetryableException] nếu rỗng bất thường.
     */
    fun extractText(resp: String): String {
        val root = JSONObject(resp)

        val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason", "") ?: ""
        if (blockReason.isNotEmpty()) throw GeminiBlockedException(blockReason)

        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0)
            throw GeminiBlockedException("không có kết quả trả về")

        val cand = candidates.getJSONObject(0)
        val finish = cand.optString("finishReason", "")
        if (finish in BLOCKING_FINISH) throw GeminiBlockedException(finish)

        val parts = cand.optJSONObject("content")?.optJSONArray("parts")
        val text = buildString {
            if (parts != null) for (i in 0 until parts.length()) append(parts.getJSONObject(i).optString("text", ""))
        }.replace(Regex("^```(json)?|```$"), "").trim()

        if (text.isEmpty()) throw RetryableException("Gemini trả về rỗng${if (finish.isNotEmpty()) " ($finish)" else ""}, đang thử lại…")
        return text
    }
}

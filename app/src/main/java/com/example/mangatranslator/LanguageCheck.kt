package com.example.mangatranslator

/**
 * Đoán ngôn ngữ của toàn bộ chữ gốc đọc được trên một trang, để báo khi khác ngôn ngữ đang chọn.
 * Thuần Kotlin (không phụ thuộc Android), dựa trên loại chữ nên chạy được ở mọi bộ dịch, kể cả offline.
 */
object LanguageCheck {
    private const val SIMPLIFIED = "这说们爱还过时会来对发么样见开关问让认应该点经头长门间听话车东马书气两"
    private const val TRADITIONAL = "這說們愛還過時會來對發麼樣見開關問讓認應該點經頭長門間聽話車東馬書氣兩"

    /** Câu cảnh báo cho người dùng, hoặc null nếu đúng ngôn ngữ / chưa đủ chữ để kết luận. */
    fun warning(texts: List<String>, source: String): String? {
        val all = texts.joinToString("")
        val kana = all.count { it in '\u3041'..'\u30FA' }
        val han = all.count { it in '\u3400'..'\u9FFF' }
        val hangul = all.count { it in '\uAC00'..'\uD7A3' }
        val latin = all.count { it.isLetter() && it < '\u0250' }
        val cyrillic = all.count { it in '\u0400'..'\u04FF' }
        val thai = all.count { it in '\u0E01'..'\u0E4E' }
        val total = kana + han + hangul + latin + cyrillic + thai
        if (total < 8) return null

        val found = when {
            hangul * 10 > total * 3 -> "ko"
            latin * 10 > total * 7 -> "latin"
            cyrillic * 2 > total -> "ru"
            thai * 2 > total -> "th"
            kana * 100 >= (kana + han) * 15 && kana >= 3 -> "ja"
            // Tiếng Nhật gần như luôn có kana; nhiều chữ Hán mà không có kana là tiếng Trung
            han >= 12 && kana * 50 <= han -> chineseKind(all)
            else -> return null
        }
        val ok = found == source || (found == "chinese" && SourceLang.isChinese(source))
        if (ok) return null
        val name = when (found) {
            "ko" -> "tiếng Hàn"
            "latin" -> "chữ Latinh (có thể là tiếng Anh)"
            "ru" -> "chữ Cyrillic (có thể là tiếng Nga)"
            "th" -> "tiếng Thái"
            "chinese" -> "tiếng Trung"
            else -> SourceLang.name(found)
        }
        return "Chữ trong trang có vẻ là $name, bạn đang chọn ${SourceLang.name(source)}. " +
            "Bấm giữ nút 訳 để đổi ngôn ngữ."
    }

    private fun chineseKind(s: String): String {
        val simp = s.count { it in SIMPLIFIED }
        val trad = s.count { it in TRADITIONAL }
        return when {
            simp >= 2 && simp > trad * 2 -> "zh"
            trad >= 2 && trad > simp * 2 -> "zht"
            else -> "chinese"   // chưa phân biệt được
        }
    }
}

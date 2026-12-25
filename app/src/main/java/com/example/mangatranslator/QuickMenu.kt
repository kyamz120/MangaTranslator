package com.example.mangatranslator

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.widget.LinearLayout
import android.widget.TextView

/** Menu nhỏ hiện ra khi bấm giữ nút 訳: chọn ngôn ngữ dịch ra, ngôn ngữ gốc của truyện, bật/tắt lưu zip kiểm tra, hoặc dừng ứng dụng. */
object QuickMenu {
    val TARGETS = listOf("vi" to "Tiếng Việt", "en" to "English")
    val SOURCES = listOf("ja" to "Tiếng Nhật", "zh" to "Tiếng Trung (giản thể)", "zht" to "Tiếng Trung (phồn thể)")
    const val WIDTH_DP = 220
    /** Chiều cao ước lượng (dp), chỉ dùng để menu không tràn khỏi đáy màn hình. */
    const val HEIGHT_DP = 430

    fun targetName(key: String) = TARGETS.firstOrNull { it.first == key }?.second ?: key

    /** Icon vector bên trái chữ; [res] = 0 thì chừa chỗ trống để các dòng thẳng hàng. */
    private fun TextView.icon(res: Int, color: Int) {
        val size = (20 * resources.displayMetrics.density).toInt()
        val d = if (res == 0) ColorDrawable(0) else context.getDrawable(res)!!.mutate().apply { setTint(color) }
        d.setBounds(0, 0, size, size)
        setCompoundDrawablesRelative(d, null, null, null)
        compoundDrawablePadding = size / 2
    }

    fun build(
        ctx: Context, target: String, source: String,
        onTarget: (String) -> Unit, onSource: (String) -> Unit,
        debugZip: Boolean, onDebugZip: (Boolean) -> Unit, onStop: () -> Unit
    ): LinearLayout {
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xF2212121.toInt())
            }
        }

        fun section(title: String, options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
            box.addView(TextView(ctx).apply {
                text = title
                textSize = 12f
                setTextColor(0xFFB0B0B0.toInt())
                setPadding(dp(4), dp(8), 0, dp(2))
            })
            for ((key, name) in options) {
                val on = key == current
                box.addView(TextView(ctx).apply {
                    text = name
                    icon(if (on) R.drawable.ic_check else 0, 0xFF6FD6C8.toInt())
                    textSize = 16f
                    setTextColor(if (on) 0xFF6FD6C8.toInt() else 0xFFFFFFFF.toInt())
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                    setOnClickListener { onPick(key) }
                })
            }
        }

        section("Dịch ra", TARGETS, target, onTarget)
        section("Ngôn ngữ truyện (đang dịch)", SOURCES, source, onSource)

        box.addView(TextView(ctx).apply {
            text = "Lưu zip kiểm tra: " + if (debugZip) "Bật" else "Tắt"
            icon(if (debugZip) R.drawable.ic_check else 0, 0xFF6FD6C8.toInt())
            textSize = 16f
            setTextColor(if (debugZip) 0xFF6FD6C8.toInt() else 0xFFFFFFFF.toInt())
            setPadding(dp(4), dp(14), dp(4), dp(10))
            setOnClickListener { onDebugZip(!debugZip) }
        })

        // Đường kẻ + nút dừng ứng dụng (tắt nút nổi, dừng chụp màn hình)
        box.addView(android.view.View(ctx).apply {
            setBackgroundColor(0x33FFFFFF)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                .apply { topMargin = dp(8); bottomMargin = dp(2) }
        })
        box.addView(TextView(ctx).apply {
            text = "Dừng ứng dụng"
            icon(R.drawable.ic_stop, 0xFFFF5252.toInt())
            textSize = 16f
            setTextColor(0xFFFF5252.toInt())
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setOnClickListener { onStop() }
        })
        return box
    }
}
